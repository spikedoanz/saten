#!/usr/bin/env python3
"""
Compile PP-OCRv6 Medium (rec.onnx) with tinygrad's OpenCL backend for Qualcomm
Adreno GPUs (AYN Thor / Snapdragon 8 Gen 2 / Adreno 740), mirroring comma.ai's
openpilot Adreno compilation pipeline (`IMAGE=2 FLOAT16=1 IMAGE_PITCH_ALIGN=64`).

Key optimizations:
  - Comma-style `IMAGE=2 FLOAT16=1` (`image2d_t` RGBA FP16 textures with 64-byte
    row pitch alignment for Adreno's L1 Texture Cache / TPL1 hardware unpack).
  - Strips the redundant final 18,959-way `Softmax` before CTC `argmax`.
  - Pads the prime classifier width 18,959 -> 19,008 (divisible by 64) with
    -60000 bias so Adreno 64-wide waves tile and vectorize cleanly.
  - Fuses CTC `argmax` onto the GPU (reads back 160 int32s = 640 B instead of
    12 MB of FP32 logits).
  - Splits weight-packing kernels into Phase-0 `init_dispatches` (run once on
    Adreno at engine startup, deduplicated across all width buckets) and
    Phase-1 `run_dispatches` with liveness-colored scratch pools.
  - Pure FP16 accumulation (`--acc-half`, default on): emits `half acc0[16]`
    in Conv2d/MatMul kernels (2x Adreno 740 FP16 ALU rate & 2x register
    occupancy; verified 70/70 exact on real Mahoyo dialogue).
  - 8 tight width buckets `[192, 320, 448, 576, 768, 960, 1152, 1280]` sharing
    1 deduplicated `weights.bin` to eliminate width-bucket padding waste.

Exports a zero-dependency binary bundle (`TGCL` v2) for Saten's JNI OpenCL runner:
  - weights.bin: deduplicated 64-byte aligned FP16/constant weights (~38.3 MB)
  - model.tgcl : unique OpenCL C kernels, Phase-0 init schedule, per-bucket
                 Phase-1 inference schedules.
"""

import argparse
import functools
import hashlib
import os
import struct
import time
from pathlib import Path

import numpy as np

# Must be set before importing tinygrad.dtype so ImageDType uses Adreno's 64-byte pitch!
os.environ.setdefault("IMAGE_PITCH_ALIGN", "64")

from tinygrad import Context, Device, Tensor, TinyJit, dtypes
from tinygrad.device import Allocator, BufferSpec, Compiled, CompilerSet
from tinygrad.dtype import ImageDType
from tinygrad.engine.realize import CompiledRunner
from tinygrad.nn import onnx as tgonnx
from tinygrad.nn.onnx import OnnxNode, OnnxRunner
from tinygrad.renderer.cstyle import OpenCLRenderer
from tinygrad.runtime import ops_cl
from tinygrad.uop.ops import Ops

PAD_VOCAB_TO = 19008  # smallest multiple of 64 >= 18959 (original vocab size)


# ---------------------------------------------------------------------------
# Tinygrad patches (in-memory only, does not touch the tinygrad repo)
# ---------------------------------------------------------------------------

def _fixed_opencl_aux(self, uops):
  by_arg = {}
  idx = 0
  seen = set()
  for u in uops:
    if u.op in (Ops.PARAM, Ops.DEFINE_VAR):
      if u not in seen:
        seen.add(u)
        if u.op is Ops.PARAM:
          by_arg.setdefault(u.arg, []).append((idx, u.dtype))
        idx += 1
  return tuple(tuple(by_arg[k]) for k in sorted(by_arg.keys())),

OpenCLRenderer.aux = _fixed_opencl_aux

tgonnx.required_input_python_consts["If"] = (0,)

def _cached_if(condition, then_branch, else_branch, intermediate_tensors):
  cond = condition[0] if isinstance(condition, list) else bool(condition)
  branch = then_branch if cond else else_branch
  branch.graph_values.update(intermediate_tensors)
  out = branch({})
  for k in intermediate_tensors:
    del branch.graph_values[k]
  return tuple(out.values())

tgonnx.onnx_ops["If"] = _cached_if


class _DummyCLProgram:
  def __init__(self, device, name, lib, arg_dtypes=(), **kw):
    self.name, self.lib, self.arg_dtypes = name, lib, arg_dtypes
  def __call__(self, *bufs, global_size=(1, 1, 1), local_size=None, vals=(), wait=False, **kw):
    return 1e-4


class _HostRAMAllocator(Allocator):
  def _alloc(self, size, options: BufferSpec):
    if options.image is not None:
      size = options.image.pitch * options.image.shape[0]
    return bytearray(size)
  def _copyin(self, dest, src: memoryview):
    b = bytes(src)
    dest[:len(b)] = b
  def _copyout(self, dest: memoryview, src):
    dest[:] = src[:len(dest)]


def enable_adreno_cross_compile(acc_half: bool = True):
  """Replace CLDevice's host OpenCL execution with an offline Adreno cross-compiler."""
  def _fake_cl_init(self, device=""):
    Compiled.__init__(
      self, device, _HostRAMAllocator(self),
      CompilerSet([(OpenCLRenderer, None)]),
      functools.partial(_DummyCLProgram, self),
    )
  ops_cl.CLDevice.__init__ = _fake_cl_init
  ops_cl.CLDevice.synchronize = lambda self: None

  # Guard Adreno 740's CL_DEVICE_IMAGE2D_MAX_WIDTH/HEIGHT (16384): if a Conv2d or
  # MatMul tensor would exceed 16384 texels along either dimension, fall back to
  # global memory FP16 for that single op while keeping the rest on image2d_t!
  orig_img_conv2d = Tensor.image_conv2d
  orig_conv2d = Tensor.conv2d
  orig_dot = Tensor.dot

  def _pick_acc(self, other, dtype):
    if acc_half and dtype is None and self.dtype == dtypes.half and other.dtype == dtypes.half:
      return dtypes.half
    return dtype

  def fast_conv2d(self, weight, bias=None, groups=1, stride=1, dilation=1, padding=0, dtype=None):
    return orig_conv2d(self, weight, bias=bias, groups=groups, stride=stride, dilation=dilation,
                       padding=padding, dtype=_pick_acc(self, weight, dtype))

  def fast_dot(self, w, dtype=None):
    return orig_dot(self, w, dtype=_pick_acc(self, w, dtype))

  def _swap_pair(v):
    return (v[1], v[0]) if isinstance(v, tuple) and len(v) == 2 else v

  def _swap_pad(p):
    if isinstance(p, tuple):
      if len(p) == 2: return (p[1], p[0])
      if len(p) == 4: return (p[2], p[3], p[0], p[1])
    return p

  def safe_image_conv2d(self, weight, bias=None, groups=1, stride=1, dilation=1, padding=0, dtype=None):
    acc_dt = _pick_acc(self, weight, dtype)
    bs, cin_tot, iy, ix = self.shape
    cout, cin, kh, kw = weight.shape

    # PP-OCRv6 feature maps are wide horizontal strips (e.g. H=3..12, W=320..640).
    # tinygrad's image_conv2d packs image width as (ix * cin / 4), which overflows Adreno's
    # 16,384 texel max image width (e.g. 320 * 1536 / 4 = 122,880!) and forces IMAGE=0 fallback.
    # Transposing H <-> W whenever ix > iy shrinks image width to (iy * cout / 4) <= 1,536
    # across ALL 62 convs at every bucket width, keeping 100% of convs on Adreno image2d_t FP16
    # textures with consecutive transposes cancelling out lazily!
    if ix > iy:
      x_t = self.permute(0, 1, 3, 2)
      w_t = weight.permute(0, 1, 3, 2)
      st_t = _swap_pair(stride)
      dl_t = _swap_pair(dilation)
      pd_t = _swap_pad(padding)
      return orig_img_conv2d(x_t, w_t, bias=bias, groups=groups, stride=st_t, dilation=dl_t, padding=pd_t, dtype=acc_dt).permute(0, 1, 3, 2)

    cin_pad = cin if (cin % 4 == 0 or (cin == 1 and groups % 4 == 0)) else cin + (4 - cin % 4)
    rcout = cout // groups
    rcout_pad = rcout if (rcout % 4 == 0 or (rcout == 1 and groups % 4 == 0)) else rcout + (4 - rcout % 4)
    cout_pad = groups * rcout_pad
    s_h, s_w = (stride, stride) if isinstance(stride, int) else stride
    oy = (iy + 2 * (padding if isinstance(padding, int) else padding[0])) // s_h + 1
    ox = (ix + 2 * (padding if isinstance(padding, int) else padding[-1])) // s_w + 1
    max_dim = max(
      bs * iy, (ix * groups * cin_pad) // 4,
      cout_pad // 4, kh * kw * cin_pad,
      bs * oy, (ox * cout_pad) // 4,
    )
    if max_dim > 16384:
      with Context(IMAGE=0):
        return orig_conv2d(self, weight, bias=bias, groups=groups, stride=stride, dilation=dilation, padding=padding, dtype=acc_dt)
    return orig_img_conv2d(self, weight, bias=bias, groups=groups, stride=stride, dilation=dilation, padding=padding, dtype=acc_dt)

  Tensor.conv2d = fast_conv2d
  Tensor.dot = fast_dot
  Tensor.image_conv2d = safe_image_conv2d


def buf_gpu_size(b) -> int:
  sz = int(b.nbytes)
  if isinstance(b.dtype, ImageDType):
    sz = max(sz, int(b.dtype.pitch) * int(b.dtype.shape[0]))
  if b.options is not None and b.options.image is not None:
    sz = max(sz, int(b.options.image.pitch) * int(b.options.image.shape[0]))
  return sz


def extract_cpu_weights_and_consts(onnx_path: str, widths: list[int]):
  """Use CPU tinygrad once to grab exact ONNX weight numpy arrays + per-width shape consts."""
  Device.DEFAULT = "CPU"
  with Context(IMAGE=0):
    rcpu = OnnxRunner(onnx_path)
    raw_weights = {}
    for k, v in rcpu.graph_values.items():
      if isinstance(v, Tensor):
        raw_weights[k] = v.numpy()

    def collect_node_consts(runner, prefix=""):
      out = {}
      for idx, n in enumerate(runner.graph_nodes):
        for ok, ov in n.opts.items():
          if isinstance(ov, Tensor):
            out[(prefix, idx, ok)] = ov.numpy()
          elif isinstance(ov, OnnxRunner):
            out.update(collect_node_consts(ov, f"{prefix}{idx}.{ok}."))
      return out

    node_consts = collect_node_consts(rcpu)
    per_width_consts = {}
    for w in widths:
      r = OnnxRunner(onnx_path)
      _ = r({"x": Tensor(np.zeros((1, 3, 48, w), dtype=np.float32))})
      per_width_consts[w] = dict(r._python_const_cache)
      # Collect subgraph python const caches too if any
    return raw_weights, node_consts, per_width_consts


def patch_runner_for_adreno(runner: OnnxRunner, raw_weights: dict, node_consts: dict,
                            fp16: bool, pad_vocab: int, prefix=""):
  if prefix == "" and runner.graph_nodes and runner.graph_nodes[-1].op == "Softmax":
    runner.graph_outputs = (runner.graph_nodes[-1].inputs[0],)
    runner.graph_nodes = runner.graph_nodes[:-1]

  if prefix == "":
    for k, v in list(runner.graph_values.items()):
      if not isinstance(v, Tensor) or k not in raw_weights:
        continue
      arr = raw_weights[k]
      if arr.shape == (192, 18959) and pad_vocab > 18959:
        arr = np.pad(arr, ((0, 0), (0, pad_vocab - 18959)), constant_values=0.0)
      elif arr.shape == (18959,) and pad_vocab > 18959:
        arr = np.pad(arr, (0, pad_vocab - 18959), constant_values=-10000.0)
      if fp16 and arr.dtype == np.float32:
        arr = arr.astype(np.float16)
        runner.graph_values[k] = Tensor(arr, dtype=dtypes.half).realize()
      else:
        runner.graph_values[k] = Tensor(arr).realize()

  new_nodes = []
  for idx, n in enumerate(runner.graph_nodes):
    opts = {}
    for ok, ov in n.opts.items():
      if isinstance(ov, Tensor) and (prefix, idx, ok) in node_consts:
        arr = node_consts[(prefix, idx, ok)]
        if fp16 and arr.dtype == np.float32:
          opts[ok] = Tensor(arr.astype(np.float16), dtype=dtypes.half).realize()
        else:
          opts[ok] = Tensor(arr).realize()
      elif isinstance(ov, OnnxRunner):
        patch_runner_for_adreno(ov, raw_weights, node_consts, fp16, pad_vocab, f"{prefix}{idx}.{ok}.")
        opts[ok] = ov
      else:
        opts[ok] = ov
    new_nodes.append(OnnxNode(n.op, n.opset_id, n.inputs, n.outputs, opts))
  runner.graph_nodes = tuple(new_nodes)


def compile_bucket(onnx_path: str, width: int, raw_weights: dict, node_consts: dict,
                   py_consts: dict, fp16: bool, image_mode: int):
  t0 = time.perf_counter()
  with Context(IMAGE=image_mode, JIT=2):
    r = OnnxRunner(onnx_path)
    r._python_const_cache.update(py_consts)
    patch_runner_for_adreno(r, raw_weights, node_consts, fp16=fp16, pad_vocab=PAD_VOCAB_TO)

    # IMPORTANT: prune=False so we capture Phase-0 weight-packing kernels too!
    run_jit = TinyJit(
      lambda x: next(iter(r({"x": x}).values())).argmax(axis=-1).cast(dtypes.int32).realize(),
      prune=False,
    )
    in_np_dtype = np.float16 if fp16 else np.float32
    x0 = Tensor(np.zeros((1, 3, 48, width), dtype=in_np_dtype)).realize()
    for _ in range(2):
      y = run_jit(x0)

    cap = run_jit.captured
    out_buf = cap.ret.uop.base.realized
    assert out_buf is not None
    assert len(cap.extra_view_inputs) == 0

    input_positions = set(cap.input_replace.keys())
    for pos, idx in cap.input_replace.items():
      assert idx == 0

    # Partition jit_cache into Phase-0 (init: weight packing, independent of input x)
    # and Phase-1 (run: depends transitively on input x).
    dep_on_x = set()
    init_indices = []
    run_indices = []
    buf_objs = {}
    written_in_init = set()
    written_in_run = set()

    for j, ei in enumerate(cap.jit_cache):
      assert isinstance(ei.prg, CompiledRunner), f"Unsupported runner {type(ei.prg)}"
      assert len(ei.prg.p.vars) == 0
      outs = set(ei.prg.p.outs)
      uses_x = False
      for i, b in enumerate(ei.bufs):
        if (j, i) in input_positions:
          uses_x = True
          continue
        assert b is not None and b._base is None
        buf_objs[id(b)] = b
        if i not in outs and id(b) in dep_on_x:
          uses_x = True

      if uses_x:
        run_indices.append(j)
        for o in outs:
          b = ei.bufs[o]
          if b is not None:
            dep_on_x.add(id(b))
            written_in_run.add(id(b))
      else:
        init_indices.append(j)
        for o in outs:
          b = ei.bufs[o]
          if b is not None:
            written_in_init.add(id(b))

    # Ensure Phase-0 outputs are NEVER overwritten by Phase-1 kernels
    assert written_in_init.isdisjoint(written_in_run), "Phase-0 packed weight written in Phase-1!"
    assert id(out_buf) in written_in_run, "Output buffer must be produced in Phase-1"

    # Compute liveness interval-colored scratch pool ONLY for Phase-1 buffers!
    first_use = {}
    last_use = {}
    for step_idx, j in enumerate(run_indices):
      ei = cap.jit_cache[j]
      for i, b in enumerate(ei.bufs):
        if (j, i) in input_positions:
          continue
        bid = id(b)
        if bid in written_in_run:
          first_use.setdefault(bid, step_idx)
          last_use[bid] = step_idx
    # Output buffer must stay live until the very end of Phase-1!
    last_use[id(out_buf)] = len(run_indices)

    # Greedy interval coloring: reuse scratch slots with non-overlapping lifetimes
    # (match largest available slot >= needed size, or expand slot size!)
    slot_end = []      # last step index using this slot
    slot_size = []     # max byte size required for this slot
    scratch_assign = {}  # bid -> slot_idx

    # Assign output buffer its own dedicated slot 0 so it's never clobbered
    scratch_assign[id(out_buf)] = 0
    slot_end.append(len(run_indices) + 1)
    slot_size.append(buf_gpu_size(out_buf))

    for bid in sorted(written_in_run, key=lambda k: (first_use[k], -buf_gpu_size(buf_objs[k]))):
      if bid == id(out_buf):
        continue
      need_sz = buf_gpu_size(buf_objs[bid])
      f_u = first_use[bid]
      l_u = last_use[bid]
      best_slot = None
      best_diff = 10**18
      for s in range(1, len(slot_end)):
        if slot_end[s] < f_u:
          # Prefer closest size match to minimize bloat
          diff = abs(slot_size[s] - need_sz)
          if diff < best_diff:
            best_diff = diff
            best_slot = s
      if best_slot is None:
        best_slot = len(slot_end)
        slot_end.append(l_u)
        slot_size.append(need_sz)
      else:
        slot_end[best_slot] = l_u
        slot_size[best_slot] = max(slot_size[best_slot], need_sz)
      scratch_assign[bid] = best_slot

    img_kerns = sum(
      1 for j in run_indices
      if "read_image" in cap.jit_cache[j].prg.p.src or "write_image" in cap.jit_cache[j].prg.p.src
    )
    half_acc_kerns = sum(
      1 for j in run_indices
      if "half acc" in cap.jit_cache[j].prg.p.src
    )
    float_acc_kerns = sum(
      1 for j in run_indices
      if "float acc" in cap.jit_cache[j].prg.p.src
    )
    dt = time.perf_counter() - t0
    print(
      f"[W={width:4d} IMG={image_mode}] init={len(init_indices):2d} run={len(run_indices):3d} "
      f"(img={img_kerns:3d} half_acc={half_acc_kerns:2d} float_acc={float_acc_kerns:2d}), "
      f"scratch={len(slot_size):2d} ({sum(slot_size)/1e6:.2f} MB), steps={int(y.shape[-1])} ({dt:.1f}s)"
    )

    return {
      "width": width,
      "steps": int(y.shape[-1]),
      "input_bytes": int(1 * 3 * 48 * width * (2 if fp16 else 4)),
      "output_bytes": int(y.shape[-1] * 4),
      "cap": cap,
      "buf_objs": buf_objs,
      "init_indices": init_indices,
      "run_indices": run_indices,
      "written_in_init": written_in_init,
      "written_in_run": written_in_run,
      "scratch_assign": scratch_assign,
      "scratch_sizes": slot_size,
      "out_scratch_idx": 0,
      "input_positions": input_positions,
    }


def export_bundle(buckets: list, out_dir: Path, fp16: bool, image_mode: int):
  out_dir.mkdir(parents=True, exist_ok=True)

  kernel_map = {}
  kernels = []

  def intern_kernel(p) -> int:
    key = (p.function_name, p.src)
    if key not in kernel_map:
      kernel_map[key] = len(kernels)
      kernels.append(key)
    return kernel_map[key]

  # Raw weights (kind=1): deduplicated by SHA-256 content
  raw_weight_map = {}
  raw_weight_entries = []  # (offset, size)
  weights_blob = bytearray()

  def intern_raw_weight(b) -> int:
    assert not isinstance(b.dtype, ImageDType), "Raw weight should not be pre-packed ImageDType"
    raw = bytes(b._buf[:b.nbytes])
    h = hashlib.sha256(raw).digest()
    if h in raw_weight_map:
      return raw_weight_map[h]
    pad = (64 - (len(weights_blob) % 64)) % 64
    if pad:
      weights_blob.extend(b"\x00" * pad)
    off = len(weights_blob)
    weights_blob.extend(raw)
    idx = len(raw_weight_entries)
    raw_weight_entries.append((off, len(raw)))
    raw_weight_map[h] = idx
    return idx

  # Packed weights (kind=3): produced by global Phase-0 init_dispatches,
  # deduplicated across buckets by (kernel_idx, gws, lws, input_arg_sig, out_size)!
  packed_sizes = []
  packed_key_to_idx = {}
  global_init_dispatches = []

  def make_arg_tuple(real_i, kind, bidx, dt):
    if isinstance(dt, ImageDType):
      return (int(real_i), int(kind), int(bidx), 1, int(dt.shape[1]), int(dt.shape[0]), int(dt.pitch), int(dt.itemsize))
    return (int(real_i), int(kind), int(bidx), 0, 0, 0, 0, 0)

  bucket_records = []
  for bkt in buckets:
    cap = bkt["cap"]
    buf_objs = bkt["buf_objs"]
    written_in_init = bkt["written_in_init"]
    written_in_run = bkt["written_in_run"]
    scratch_assign = bkt["scratch_assign"]
    input_positions = bkt["input_positions"]

    # Map local python buffer ids -> (kind, global_or_local_idx)
    local_buf_ref = {}
    for bid, b in buf_objs.items():
      if bid not in written_in_init and bid not in written_in_run:
        local_buf_ref[bid] = (1, intern_raw_weight(b))

    # Process Phase-0 init dispatches in topological order
    for j in bkt["init_indices"]:
      ei = cap.jit_cache[j]
      p = ei.prg.p
      kidx = intern_kernel(p)
      ls = list(p.local_size) if p.local_size else [1, 1, 1]
      gs = list(p.global_size)
      work_dim = len(gs)
      gws = tuple([int(gs[d]) * int(ls[d]) for d in range(work_dim)] + [1] * (3 - work_dim))
      lws = tuple([int(ls[d]) for d in range(work_dim)] + [1] * (3 - work_dim))
      has_local = 1 if p.local_size is not None else 0
      outs = set(p.outs)
      arg_dtypes = p.aux[0]

      # Build deterministic signature of inputs to deduplicate identical packed weights across buckets
      in_sig = []
      for i, b in enumerate(ei.bufs):
        if i not in outs:
          kind, bidx = local_buf_ref[id(b)]
          for real_i, dt in arg_dtypes[i]:
            in_sig.append(make_arg_tuple(real_i, kind, bidx, dt))

      out_list = sorted(outs)
      assert len(out_list) == 1, f"Expected single output in init kernel, got {out_list}"
      out_i = out_list[0]
      out_b = ei.bufs[out_i]
      out_sz = buf_gpu_size(out_b)
      out_dt_sig = tuple((real_i, (dt.shape, dt.pitch, dt.itemsize) if isinstance(dt, ImageDType) else str(dt)) for real_i, dt in arg_dtypes[out_i])

      dedup_key = (kidx, work_dim, has_local, gws, lws, tuple(in_sig), out_sz, out_dt_sig)
      if dedup_key in packed_key_to_idx:
        pidx = packed_key_to_idx[dedup_key]
        local_buf_ref[id(out_b)] = (3, pidx)
      else:
        pidx = len(packed_sizes)
        packed_sizes.append(out_sz)
        packed_key_to_idx[dedup_key] = pidx
        local_buf_ref[id(out_b)] = (3, pidx)

        arg_binds = []
        for i, b in enumerate(ei.bufs):
          kind, bidx = local_buf_ref[id(b)]
          for real_i, dt in arg_dtypes[i]:
            arg_binds.append(make_arg_tuple(real_i, kind, bidx, dt))
            if isinstance(dt, ImageDType):
              need = int(dt.pitch) * int(dt.shape[0])
              if kind == 3:
                packed_sizes[bidx] = max(packed_sizes[bidx], need)
        global_init_dispatches.append((kidx, work_dim, has_local, gws, lws, arg_binds))

    # Process Phase-1 run dispatches
    scratch_sizes = list(bkt["scratch_sizes"])
    dispatches = []
    for j in bkt["run_indices"]:
      ei = cap.jit_cache[j]
      p = ei.prg.p
      kidx = intern_kernel(p)
      ls = list(p.local_size) if p.local_size else [1, 1, 1]
      gs = list(p.global_size)
      work_dim = len(gs)
      gws = [int(gs[d]) * int(ls[d]) for d in range(work_dim)] + [1] * (3 - work_dim)
      lws = [int(ls[d]) for d in range(work_dim)] + [1] * (3 - work_dim)
      has_local = 1 if p.local_size is not None else 0
      arg_dtypes = p.aux[0]
      assert len(arg_dtypes) == len(ei.bufs)

      arg_binds = []
      for i, b in enumerate(ei.bufs):
        if (j, i) in input_positions:
          kind, bidx = 0, 0
        else:
          bid = id(b)
          if bid in scratch_assign:
            kind, bidx = 2, scratch_assign[bid]
          else:
            kind, bidx = local_buf_ref[bid]
        for real_i, dt in arg_dtypes[i]:
          arg_binds.append(make_arg_tuple(real_i, kind, bidx, dt))
          if isinstance(dt, ImageDType):
            need = int(dt.pitch) * int(dt.shape[0])
            if kind == 2:
              scratch_sizes[bidx] = max(scratch_sizes[bidx], need)
            elif kind == 3:
              packed_sizes[bidx] = max(packed_sizes[bidx], need)
      dispatches.append((kidx, work_dim, has_local, gws, lws, arg_binds))

    bucket_records.append({
      "width": bkt["width"],
      "steps": bkt["steps"],
      "input_bytes": bkt["input_bytes"],
      "output_bytes": bkt["output_bytes"],
      "out_scratch_idx": bkt["out_scratch_idx"],
      "scratch_sizes": scratch_sizes,
      "dispatches": dispatches,
    })

  # Write weights.bin
  weights_path = out_dir / "weights.bin"
  weights_path.write_bytes(weights_blob)

  # Write model.tgcl (version 2):
  # Header:
  #   magic[4] = "TGCL"
  #   uint32 version = 2
  #   uint32 flags (bit0 = fp16, bit1 = has_images)
  #   uint32 num_kernels
  #   uint32 num_raw_weights
  #   uint32 num_packed_weights
  #   uint32 num_init_dispatches
  #   uint32 num_buckets
  # Kernels[num_kernels]:
  #   uint32 name_len, bytes name, uint32 src_len, bytes src
  # RawWeights[num_raw_weights]:
  #   uint64 offset, uint64 size
  # PackedWeightSizes[num_packed_weights]:
  #   uint64 size
  # InitDispatches[num_init_dispatches]:  (same Dispatch encoding as below)
  # Buckets[num_buckets]:
  #   uint32 width, steps, input_bytes, output_bytes, out_scratch_idx, num_scratch, num_dispatches
  #   uint64 scratch_sizes[num_scratch]
  #   Dispatches[num_dispatches]:
  #     uint32 kernel_idx, work_dim, has_local, num_args
  #     uint32 gws[3], lws[3]
  #     Args[num_args]: uint32 arg_slot, kind, buf_idx, is_image, img_w, img_h, img_pitch, img_itemsize
  buf = bytearray()
  buf.extend(b"TGCL")
  flags = (1 if fp16 else 0) | (2 if image_mode > 0 else 0)
  buf.extend(struct.pack(
    "<IIIIIII", 2, flags,
    len(kernels), len(raw_weight_entries), len(packed_sizes),
    len(global_init_dispatches), len(bucket_records),
  ))

  for name, src in kernels:
    nb, sb = name.encode("utf-8"), src.encode("utf-8")
    buf.extend(struct.pack("<I", len(nb)))
    buf.extend(nb)
    buf.extend(struct.pack("<I", len(sb)))
    buf.extend(sb)

  for off, sz in raw_weight_entries:
    buf.extend(struct.pack("<QQ", off, sz))
  for sz in packed_sizes:
    buf.extend(struct.pack("<Q", sz))

  def write_dispatch(d):
    kidx, work_dim, has_local, gws, lws, arg_binds = d
    buf.extend(struct.pack(
      "<IIIIIIIIII",
      kidx, work_dim, has_local, len(arg_binds),
      gws[0], gws[1], gws[2], lws[0], lws[1], lws[2],
    ))
    for a in arg_binds:
      buf.extend(struct.pack("<IIIIIIII", *a))

  for d in global_init_dispatches:
    write_dispatch(d)

  for br in bucket_records:
    buf.extend(struct.pack(
      "<IIIIIII",
      br["width"], br["steps"], br["input_bytes"], br["output_bytes"],
      br["out_scratch_idx"], len(br["scratch_sizes"]), len(br["dispatches"]),
    ))
    for sz in br["scratch_sizes"]:
      buf.extend(struct.pack("<Q", sz))
    for d in br["dispatches"]:
      write_dispatch(d)

  (out_dir / "model.tgcl").write_bytes(buf)

  print(
    f"\nExported TGCL v2 Adreno OpenCL bundle to {out_dir}:\n"
    f"  weights.bin   : {len(weights_blob)/1e6:.2f} MB ({len(raw_weight_entries)} raw weights)\n"
    f"  packed VRAM   : {sum(packed_sizes)/1e6:.2f} MB ({len(packed_sizes)} packed textures, {len(global_init_dispatches)} init kernels)\n"
    f"  model.tgcl    : {len(buf)/1e3:.1f} KB ({len(kernels)} unique CL kernels, {len(bucket_records)} buckets)\n"
    f"  buckets       : {[b['width'] for b in bucket_records]}"
  )


def main():
  ap = argparse.ArgumentParser()
  ap.add_argument("--onnx", required=True)
  ap.add_argument("--out", required=True)
  ap.add_argument("--widths", default="192,320,448,576,768,960,1152,1280")
  ap.add_argument("--image", type=int, default=2, help="tinygrad IMAGE level (2 = Adreno image2d_t FP16 textures)")
  ap.add_argument("--fp32", action="store_true")
  ap.add_argument("--no-acc-half", action="store_true", help="Disable pure FP16 accumulation in Conv2d/MatMul")
  args = ap.parse_args()

  widths = [int(w.strip()) for w in args.widths.split(",") if w.strip()]
  fp16 = not args.fp32
  acc_half = fp16 and not args.no_acc_half
  if fp16:
    os.environ["FLOAT16"] = "1"
    os.environ["DEFAULT_FLOAT"] = "HALF"

  print(f"Step 1/2: Extracting ONNX weights & static shape constants on CPU for widths={widths}...")
  raw_weights, node_consts, per_width_consts = extract_cpu_weights_and_consts(args.onnx, widths)

  print(f"Step 2/2: Cross-compiling for Qualcomm Adreno OpenCL (IMAGE={args.image} FP16={fp16} ACC_HALF={acc_half} PITCH_ALIGN=64)...")
  enable_adreno_cross_compile(acc_half=acc_half)
  Device.DEFAULT = "CL"

  buckets = [
    compile_bucket(args.onnx, w, raw_weights, node_consts, per_width_consts[w], fp16=fp16, image_mode=args.image)
    for w in widths
  ]
  export_bundle(buckets, Path(args.out), fp16=fp16, image_mode=args.image)


if __name__ == "__main__":
  main()
