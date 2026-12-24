#!/usr/bin/env python3
"""Fine-tune PP-OCRv6 medium rec with K new kanji classes (CTC), PyTorch.

Frozen LCNetV4 backbone; trainable: new head rows (high LR), SVTR encoder (low LR), old head rows (tiny / 0 LR).
Regression guard: KL distillation from the frozen original model on general (non-new-kanji) lines.
usage: python 03_train.py --hf-dir HF_MEDIUM --dict DICT.txt --dict-ext DICT_EXT.txt --jmdict J --examples E \
         --missing MISSING.json --out OUT_DIR --steps 400 --batch 32
"""
import argparse, copy, json, math, os, shutil, time
import numpy as np, torch, torch.nn.functional as F
import ocrlib, synth
from exthead import ExtHead


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--hf-dir", required=True); ap.add_argument("--dict", required=True); ap.add_argument("--dict-ext", required=True)
    ap.add_argument("--jmdict", required=True); ap.add_argument("--examples", required=True); ap.add_argument("--missing", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--steps", type=int, default=400); ap.add_argument("--batch", type=int, default=32)
    ap.add_argument("--lr-new", type=float, default=3e-3); ap.add_argument("--lr-enc", type=float, default=1e-4)
    ap.add_argument("--lr-old-head", type=float, default=0.0); ap.add_argument("--train-backbone", action="store_true")
    ap.add_argument("--lr-backbone", type=float, default=2e-5)
    ap.add_argument("--new-frac", type=float, default=0.5); ap.add_argument("--kl", type=float, default=1.0)
    ap.add_argument("--workers", type=int, default=12); ap.add_argument("--seed", type=int, default=0)
    a = ap.parse_args()
    torch.manual_seed(a.seed)
    dev = torch.device("cuda")
    print("GPU:", torch.cuda.get_device_name(0), "capability", torch.cuda.get_device_capability(0), "torch", torch.__version__, "cuda", torch.version.cuda)

    vocab = ocrlib.load_vocab(a.dict_ext)
    new = [x["ch"] for x in json.load(open(a.missing, encoding="utf-8")) if 0x3400 <= ord(x["ch"]) <= 0x9FFF]
    K = len(new); assert len(vocab) == 18710 + K, (len(vocab), K)
    src = synth.TextSources(vocab, a.jmdict, a.examples, new)
    fonts = synth.discover_fonts()
    ds = synth.SynthDataset(src, fonts, vocab, a.steps * a.batch, seed=a.seed + 1, new_frac=a.new_frac)
    dl = torch.utils.data.DataLoader(ds, batch_size=a.batch, shuffle=False, num_workers=a.workers, collate_fn=synth.collate,
                                     drop_last=True, persistent_workers=False, prefetch_factor=4)

    model = ocrlib.load_hf_model(a.hf_dir, dev)
    teacher = copy.deepcopy(model).eval().requires_grad_(False)
    head = ExtHead(model.head.head.cpu(), K).to(dev); model.head.head.to(dev)
    old_idx = head.old_index().to(dev)
    model.eval()  # BatchNorm keeps its running stats (affine params still train)
    for p in model.parameters(): p.requires_grad_(False)
    groups = []
    for p in model.head.encoder.parameters(): p.requires_grad_(True)
    groups.append({"params": list(model.head.encoder.parameters()), "lr": a.lr_enc})
    if a.train_backbone:
        for p in model.model.parameters(): p.requires_grad_(True)
        groups.append({"params": list(model.model.parameters()), "lr": a.lr_backbone})
    groups.append({"params": [head.new_w, head.new_b], "lr": a.lr_new})
    head.old_w.requires_grad_(a.lr_old_head > 0); head.old_b.requires_grad_(a.lr_old_head > 0)
    if a.lr_old_head > 0: groups.append({"params": [head.old_w, head.old_b], "lr": a.lr_old_head})
    base = [g["lr"] for g in groups]
    opt = torch.optim.AdamW(groups, weight_decay=0.0, betas=(0.9, 0.98))
    ntrain = sum(p.numel() for g in groups for p in g["params"])
    print(f"K={K} new classes; trainable params {ntrain/1e6:.2f}M; classes {18710+K}; steps {a.steps}; batch {a.batch}")

    def forward_logits(m, x, h):
        if a.train_backbone:
            feat = m.model(x).last_hidden_state
        else:
            with torch.no_grad(): feat = m.model(x).last_hidden_state
        return h(m.head.encoder(feat).last_hidden_state)

    log = []
    t0 = time.time(); warm = max(1, a.steps // 20)
    for step, (x, labels, lens, isnew) in enumerate(dl, 1):
        lr_mult = step / warm if step <= warm else 0.5 * (1 + math.cos(math.pi * (step - warm) / max(1, a.steps - warm)))
        for g, b in zip(opt.param_groups, base): g["lr"] = b * lr_mult
        x, labels, isnew = x.to(dev, non_blocking=True), labels.to(dev), isnew.to(dev)
        with torch.autocast("cuda", dtype=torch.bfloat16):
            logits = forward_logits(model, x, head)
        logits = logits.float()
        T = logits.shape[1]
        lp = F.log_softmax(logits, -1).transpose(0, 1)
        ctc = F.ctc_loss(lp, labels, torch.full((x.shape[0],), T, dtype=torch.long), lens, blank=0, reduction="none", zero_infinity=True)
        ctc = (ctc / lens.clamp(min=1).to(dev)).mean()
        kl = torch.zeros((), device=dev)
        gen = ~isnew
        if a.kl > 0 and gen.any():
            with torch.no_grad(), torch.autocast("cuda", dtype=torch.bfloat16):
                tl = teacher.head.head(teacher.head.encoder(teacher.model(x[gen]).last_hidden_state).last_hidden_state).float()
            sl = logits[gen][:, :, old_idx]
            kl = F.kl_div(F.log_softmax(sl, -1), F.softmax(tl, -1), reduction="none").sum(-1).mean()
        loss = ctc + a.kl * kl
        opt.zero_grad(set_to_none=True); loss.backward()
        torch.nn.utils.clip_grad_norm_([p for g in groups for p in g["params"]], 5.0)
        opt.step()
        if step % 20 == 0 or step == 1:
            rec = dict(step=step, loss=float(loss), ctc=float(ctc), kl=float(kl), lr_new=opt.param_groups[-1]["lr"], sec=round(time.time() - t0, 1),
                       gpu_mem_gb=round(torch.cuda.max_memory_allocated() / 1e9, 2))
            log.append(rec); print(json.dumps(rec), flush=True)

    # save as a transformers dir with the extended head (loadable with config.head_out_channels = 18710+K)
    os.makedirs(a.out, exist_ok=True)
    model.head.head = head.to_linear().to(dev)
    cfg = json.load(open(os.path.join(a.hf_dir, "config.json"))); cfg["head_out_channels"] = 18710 + K
    json.dump(cfg, open(os.path.join(a.out, "config.json"), "w"), indent=2)
    from safetensors.torch import save_file
    save_file({k: v.detach().cpu().contiguous() for k, v in model.state_dict().items()}, os.path.join(a.out, "model.safetensors"))
    json.dump(log, open(os.path.join(a.out, "train_log.json"), "w"), indent=1)
    shutil.copy(a.dict_ext, os.path.join(a.out, "dict.txt"))
    print("saved", a.out)


if __name__ == "__main__":
    main()
