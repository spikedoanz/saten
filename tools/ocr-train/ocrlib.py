"""Shared helpers: the app's exact recogniser preprocessing and CTC decoding (PpOcrEngine.kt),
the extended vocabulary layout, and the HF-weights -> PyTorch model loader.

Vocabulary layout (PpOcrVocabulary.load): ["blank"] + dict.txt lines + [" "].
The SPACE CLASS IS ALWAYS LAST. So when K symbols are appended to dict.txt, the old space row
(class 18709) moves to class 18709+K and the K new rows take 18709..18709+K-1.
"""
import math
import numpy as np
from PIL import Image

MODEL_HEIGHT, MIN_WIDTH, MAX_WIDTH = 48, 320, 1280


def load_vocab(dict_path):
    return ["blank"] + [l.rstrip("\n") for l in open(dict_path, encoding="utf-8")] + [" "]


def plan(w, h):
    """PpOcrGeometry.plan (line crops are wider than tall; the app rotates tall crops)."""
    natural = max(1, math.ceil(MODEL_HEIGHT * w / h))
    return min(max(natural, MIN_WIDTH), MAX_WIDTH), min(natural, MAX_WIDTH)


def preprocess(img):
    """PpOcrPreprocess.toModelInput: bilinear resize to 48 x resizedWidth, planar BGR,
    px*2/255-1, left aligned on a zero (= mid-grey) canvas of the planned width. -> float32 [3,48,W]."""
    img = img.convert("RGB")
    width, resized = plan(*img.size)
    arr = np.asarray(img.resize((resized, MODEL_HEIGHT), Image.BILINEAR), dtype=np.float32)
    out = np.zeros((3, MODEL_HEIGHT, width), np.float32)
    out[0, :, :resized] = arr[:, :, 2] * 2 / 255 - 1  # B
    out[1, :, :resized] = arr[:, :, 1] * 2 / 255 - 1  # G
    out[2, :, :resized] = arr[:, :, 0] * 2 / 255 - 1  # R
    return out


def ctc_decode(probs, vocab):
    """PpOcrCtc.decode: argmax per step, drop class 0, collapse repeats, ignore class >= len(vocab)."""
    best = probs.argmax(-1)
    text, prev = [], -1
    for b in best:
        if b != 0 and b != prev and b < len(vocab):
            text.append(vocab[b])
        prev = b
    return "".join(text)


def edit_distance(a, b):
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        cur = [i]
        for j, cb in enumerate(b, 1):
            cur.append(min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (ca != cb)))
        prev = cur
    return prev[-1]


def cer(refs, hyps):
    return sum(edit_distance(r, h) for r, h in zip(refs, hyps)) / max(1, sum(len(r) for r in refs))


def load_hf_model(model_dir, device="cpu"):
    """PP-OCRv6 medium rec from PaddlePaddle/PP-OCRv6_medium_rec_safetensors (config.json +
    model.safetensors in model_dir), via transformers' PPOCRV6SmallRecForTextRecognition."""
    from transformers import PPOCRV6SmallRecForTextRecognition
    return PPOCRV6SmallRecForTextRecognition.from_pretrained(model_dir).to(device).eval()


def logits_of(model, x):
    """Pre-softmax logits [N,T,C] (the HF forward applies the softmax inside the head)."""
    feat = model.model(x).last_hidden_state
    import torch.nn.functional as F  # noqa: F401
    enc = model.head.encoder(feat).last_hidden_state
    return model.head.head(enc)
