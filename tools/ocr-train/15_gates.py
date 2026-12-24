#!/usr/bin/env python3
"""Combine baseline + candidate results into metrics.json and evaluate the v1 gates.
usage: python 15_gates.py RESULTS_DIR BASE_TAG CAND_TAG OUT_metrics.json CAND.onnx ORIG.onnx
expects RESULTS_DIR/{tag}_suites.json, {tag}_db.json, {tag}_lat.json"""
import json, os, sys, unicodedata, re
rd, bt, ct, out, cand_onnx, orig_onnx = sys.argv[1:7]
L = lambda t, k: json.load(open(f"{rd}/{t}_{k}.json", encoding="utf-8"))
B = dict(suites=L(bt, "suites"), db=L(bt, "db"), lat=L(bt, "lat")); C = dict(suites=L(ct, "suites"), db=L(ct, "db"), lat=L(ct, "lat"))
norm = lambda s: re.sub(r"\s+", "", re.sub(r"[.．･・]{2,}", "…", unicodedata.normalize("NFC", s or "")))
def slim(R):
    s = R["suites"]; d = R["db"]
    return dict(
        a_new_recall=s["a_new"]["recall"], a_new_cer=s["a_new"]["cer"], a_new_zero_hit_kanji=s["a_new"]["kanji_with_zero_hits"],
        a_fallback_recall=s["a_fallback"]["recall"], a_fallback_cer=s["a_fallback"]["cer"],
        b_general_cer=s["b_general"]["cer"], f_modern_cer=s["f_modern"]["cer"], c_rare_cer=s["c_rare"]["cer"],
        d_pairs_acc_all=s["d_pairs"]["acc_all"], d_pairs_acc_old=s["d_pairs"]["acc_old"], d_pairs_acc_new=s["d_pairs"]["acc_new"],
        e_phone_gen_cer=s["e_phone_gen"]["cer"], e_phone_gen_cer_by_cond=s["e_phone_gen"]["by_cond"],
        e_phone_new_recall=s["e_phone_new"]["recall"], e_phone_new_cer=s["e_phone_new"]["cer"], e_phone_new_recall_by_cond=s["e_phone_new"]["recall_by_cond"],
        db_micro_cer=d["all"]["micro_cer"], db_mean_cer=d["all"]["cer"], db_exact=d["all"]["exact"], db_rare_kanji_hit=d["all"]["hard_hit"], db_target_hit=d["all"]["target_hit"],
        real_lines=d["real_lines"], real_taku_line_exact=norm(d["real_lines"][1]["pred"]) == norm(d["real_lines"][1]["truth"]),
        real_all_lines_exact_normalised=[norm(r["pred"]) == norm(r["truth"]) for r in d["real_lines"]],
        latency_ms=R["lat"], size_bytes=None)
b, c = slim(B), slim(C)
b["size_bytes"] = os.path.getsize(orig_onnx); c["size_bytes"] = os.path.getsize(cand_onnx)
pp = lambda x, y: (x - y) * 100
g = {
 "new_kanji_recall>=95% (a_new, held-out fonts)": (c["a_new_recall"] >= 0.95, f"{c['a_new_recall']*100:.2f}%"),
 "real 躾 line read exactly": (c["real_taku_line_exact"], c["real_lines"][1]["pred"]),
 "general CER <= base+0.05pp": (pp(c["b_general_cer"], b["b_general_cer"]) <= 0.05, f"{b['b_general_cer']*100:.3f} -> {c['b_general_cer']*100:.3f}"),
 "phone-screen general CER <= base+0.05pp": (pp(c["e_phone_gen_cer"], b["e_phone_gen_cer"]) <= 0.05, f"{b['e_phone_gen_cer']*100:.3f} -> {c['e_phone_gen_cer']*100:.3f}"),
 "modern/punctuation CER (f_modern, added after run 1) <= base+0.05pp": (pp(c["f_modern_cer"], b["f_modern_cer"]) <= 0.05, f"{b['f_modern_cer']*100:.3f} -> {c['f_modern_cer']*100:.3f}"),
 "real comment screenshot: 4/4 lines exact (normalised) >= baseline": (sum(c["real_all_lines_exact_normalised"]) >= max(sum(b["real_all_lines_exact_normalised"]), 4), f"{sum(b['real_all_lines_exact_normalised'])}/4 -> {sum(c['real_all_lines_exact_normalised'])}/4"),
 "old rare-symbol CER <= base+0.3pp": (pp(c["c_rare_cer"], b["c_rare_cer"]) <= 0.3, f"{b['c_rare_cer']*100:.3f} -> {c['c_rare_cer']*100:.3f}"),
 "confusable-pairs accuracy >= base (all and old members)": (c["d_pairs_acc_all"] >= b["d_pairs_acc_all"] and c["d_pairs_acc_old"] >= b["d_pairs_acc_old"], f"all {b['d_pairs_acc_all']*100:.1f} -> {c['d_pairs_acc_all']*100:.1f}; old {b['d_pairs_acc_old']*100:.1f} -> {c['d_pairs_acc_old']*100:.1f}"),
 "eval-DB micro CER < baseline": (c["db_micro_cer"] < b["db_micro_cer"], f"{b['db_micro_cer']*100:.2f} -> {c['db_micro_cer']*100:.2f}"),
 "eval-DB rare-kanji hit > baseline": (c["db_rare_kanji_hit"][0] > b["db_rare_kanji_hit"][0], f"{b['db_rare_kanji_hit']} -> {c['db_rare_kanji_hit']}"),
 "size within +1 MB": (c["size_bytes"] - b["size_bytes"] <= 1_000_000 * 1.048576, f"{b['size_bytes']} -> {c['size_bytes']}"),
 "CPU latency within +10%": (all(c["latency_ms"][k] <= b["latency_ms"][k] * 1.10 for k in b["latency_ms"]), f"{b['latency_ms']} -> {c['latency_ms']}"),
}
json.dump(dict(baseline=b, v1=c, gates={k: dict(pass_=bool(v[0]), detail=v[1]) for k, v in g.items()}, all_pass=all(v[0] for v in g.values()),
               suites_baseline=B["suites"], suites_v1=C["suites"]), open(out, "w", encoding="utf-8"), ensure_ascii=False, indent=1, default=str)
for k, v in g.items(): print("PASS" if v[0] else "FAIL", k, "|", v[1])
print("ALL PASS" if all(v[0] for v in g.values()) else "GATES FAILED")
