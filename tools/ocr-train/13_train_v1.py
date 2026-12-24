#!/usr/bin/env python3
"""v1 training: PP-OCRv6 medium rec + 249 new kanji classes (CTC) with distillation to the original model.
Trainable: new head rows (high LR) + SVTR encoder (low LR) [+ optionally the backbone]. Old head rows are frozen.
Loss = CTC(true labels) + kl * KL(teacher || student over the EXTENDED class set) on lines that contain no new kanji
(teacher probs are zero-padded onto the new classes, so any probability mass the student gives new classes on old lines is penalised).
Resumable: ckpt.pt every --save-every steps; item i of the dataset depends only on (seed, i).
usage: python 13_train_v1.py --out DIR [--steps 12000 --batch 64 ...]"""
import argparse, sys, copy, json, math, os, shutil, time
import numpy as np, torch, torch.nn.functional as F
import ocrlib, vlib
from exthead import ExtHead

W = os.path.expanduser(os.environ.get("GATEN_OCR_TRAIN_DIR", os.environ.get("W", "~/gaten-ocr-train")))
GATEN = os.path.expanduser(os.environ.get("GATEN", os.path.abspath(os.path.join(os.path.dirname(__file__), "../.."))))
ap = argparse.ArgumentParser()
ap.add_argument("--out", required=True); ap.add_argument("--hf-dir", default=W + "/hf_medium"); ap.add_argument("--dict-ext", default=W + "/dict_ext.txt")
ap.add_argument("--missing", default=W + "/missing_kanji.json"); ap.add_argument("--neighbors", default=W + "/neighbors.json")
ap.add_argument("--jmdict", default=GATEN + "/app/src/main/assets/db/jmdict.sqlite")
ap.add_argument("--steps", type=int, default=14000); ap.add_argument("--batch", type=int, default=64)
ap.add_argument("--lr-new", type=float, default=3e-3); ap.add_argument("--lr-enc", type=float, default=1e-4)
ap.add_argument("--train-backbone", action="store_true"); ap.add_argument("--lr-backbone", type=float, default=2e-5)
ap.add_argument("--kl", type=float, default=3.0); ap.add_argument("--workers", type=int, default=26); ap.add_argument("--seed", type=int, default=1)
ap.add_argument("--save-every", type=int, default=2000); ap.add_argument("--resume", action="store_true"); ap.add_argument("--stop-step", type=int, default=0)
a = ap.parse_args()
torch.manual_seed(a.seed); dev = torch.device("cuda")
os.makedirs(a.out, exist_ok=True)
vocab = ocrlib.load_vocab(a.dict_ext)
new = [x["ch"] for x in json.load(open(a.missing, encoding="utf-8")) if 0x3400 <= ord(x["ch"]) <= 0x9FFF]
K = len(new); assert len(vocab) == 18710 + K
text = vlib.Text(vocab, new, json.load(open(a.neighbors, encoding="utf-8")), a.jmdict)
train_fonts, _ = vlib.split_fonts(vlib.build_font_table())
ds = vlib.V1Dataset(text, train_fonts, vocab, a.steps * a.batch, seed=a.seed)

model = ocrlib.load_hf_model(a.hf_dir, dev); teacher = copy.deepcopy(model).eval().requires_grad_(False)
head = ExtHead(model.head.head.cpu(), K).to(dev); model.head.head.to(dev)
old_idx = head.old_index().to(dev)
model.eval()
for p in model.parameters(): p.requires_grad_(False)
head.old_w.requires_grad_(False); head.old_b.requires_grad_(False)
for p in model.head.encoder.parameters(): p.requires_grad_(True)
groups = [{"params": list(model.head.encoder.parameters()), "lr": a.lr_enc}]
if a.train_backbone:
    for p in model.model.parameters(): p.requires_grad_(True)
    groups.append({"params": list(model.model.parameters()), "lr": a.lr_backbone})
groups.append({"params": [head.new_w, head.new_b], "lr": a.lr_new})
base = [g["lr"] for g in groups]
opt = torch.optim.AdamW(groups, weight_decay=0.0, betas=(0.9, 0.98))
trainable = [p for g in groups for p in g["params"]]
start = 0; ck = a.out + "/ckpt.pt"
def save_ckpt(step):
    torch.save(dict(step=step, enc=model.head.encoder.state_dict(), bb=model.model.state_dict() if a.train_backbone else None,
                    new_w=head.new_w.data, new_b=head.new_b.data, opt=opt.state_dict()), ck + ".tmp"); os.replace(ck + ".tmp", ck)
    if step % (a.save_every * 2) == 0: shutil.copy(ck, a.out + f"/ckpt_{step}.pt")
if a.resume and os.path.exists(ck):
    s = torch.load(ck, map_location=dev); start = s["step"]
    model.head.encoder.load_state_dict(s["enc"]); head.new_w.data.copy_(s["new_w"]); head.new_b.data.copy_(s["new_b"]); opt.load_state_dict(s["opt"])
    if s.get("bb") is not None: model.model.load_state_dict(s["bb"])
    print("resumed at step", start)
sub = torch.utils.data.Subset(ds, range(start * a.batch, len(ds)))
dl = torch.utils.data.DataLoader(sub, batch_size=a.batch, shuffle=False, num_workers=a.workers, collate_fn=vlib.collate, drop_last=True, prefetch_factor=4)
print(f"K={K}; trainable {sum(p.numel() for p in trainable)/1e6:.2f}M; steps {start}->{a.steps}; batch {a.batch}; train fonts {len(train_fonts)} faces; train lines {len(text.train)}", flush=True)
logf = open(a.out + "/train_log.jsonl", "a"); t0 = time.time(); warm = max(1, a.steps // 25); acc = dict(loss=0., ctc=0., kl=0., n=0)
for step, (x, labels, lens, isnew, dist_only) in enumerate(dl, start + 1):
    lr_mult = step / warm if step <= warm else 0.02 + 0.98 * 0.5 * (1 + math.cos(math.pi * (step - warm) / max(1, a.steps - warm)))
    for g, b in zip(opt.param_groups, base): g["lr"] = b * lr_mult
    x, labels, isnew, dist_only = x.to(dev, non_blocking=True), labels.to(dev), isnew.to(dev), dist_only.to(dev)
    with torch.autocast("cuda", dtype=torch.bfloat16):
        if a.train_backbone: feat = model.model(x).last_hidden_state
        else:
            with torch.no_grad(): feat = model.model(x).last_hidden_state
        logits = head(model.head.encoder(feat).last_hidden_state)
    logits = logits.float(); T = logits.shape[1]
    lp = F.log_softmax(logits, -1)
    ctc = F.ctc_loss(lp.transpose(0, 1), labels, torch.full((x.shape[0],), T, dtype=torch.long), lens, blank=0, reduction="none", zero_infinity=True)
    keep = (~dist_only).float()
    ctc = ((ctc / lens.clamp(min=1).to(dev)) * keep).sum() / keep.sum().clamp(min=1)   # distillation-only lines carry no CTC term
    kl = torch.zeros((), device=dev); gen = ~isnew
    if a.kl > 0 and gen.any():
        with torch.no_grad(), torch.autocast("cuda", dtype=torch.bfloat16):
            tf = teacher.model(x[gen]).last_hidden_state if a.train_backbone else feat[gen]
            tp = F.softmax(teacher.head.head(teacher.head.encoder(tf).last_hidden_state).float(), -1)
        tfull = torch.zeros_like(lp[gen]); tfull[:, :, old_idx] = tp
        kl = (tfull * (torch.log(tfull.clamp_min(1e-9)) - lp[gen])).sum(-1).mean()
    loss = ctc + a.kl * kl
    opt.zero_grad(set_to_none=True); loss.backward()
    torch.nn.utils.clip_grad_norm_(trainable, 5.0); opt.step()
    acc["loss"] += float(loss); acc["ctc"] += float(ctc); acc["kl"] += float(kl); acc["n"] += 1
    if step % 50 == 0 or step == start + 1:
        rec = dict(step=step, loss=acc["loss"] / acc["n"], ctc=acc["ctc"] / acc["n"], kl=acc["kl"] / acc["n"], lr_new=opt.param_groups[-1]["lr"], sec=round(time.time() - t0, 1), new_frac=float(isnew.float().mean()))
        acc = dict(loss=0., ctc=0., kl=0., n=0); logf.write(json.dumps(rec) + "\n"); logf.flush(); print(json.dumps(rec), flush=True)
    if step % a.save_every == 0 and step < a.steps: save_ckpt(step)
    if a.stop_step and step >= a.stop_step and step < a.steps:
        save_ckpt(step); print("paused cleanly at step", step, flush=True); sys.exit(0)
save_ckpt(a.steps)
model.head.head = head.to_linear().to(dev)
cfg = json.load(open(a.hf_dir + "/config.json")); cfg["head_out_channels"] = 18710 + K
json.dump(cfg, open(a.out + "/config.json", "w"), indent=2)
from safetensors.torch import save_file
save_file({k: v.detach().cpu().contiguous() for k, v in model.state_dict().items()}, a.out + "/model.safetensors")
shutil.copy(a.dict_ext, a.out + "/dict.txt"); json.dump(vars(a), open(a.out + "/args.json", "w"), indent=1)
print("saved", a.out, flush=True)
