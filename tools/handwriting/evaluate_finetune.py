"""Paired offline model screening. No labels are passed to inference or routing."""
import argparse
import hashlib
import json
import math
import time
from concurrent.futures import ThreadPoolExecutor

import numpy as np

from finetune_heads import BASE_HASH, IDS, OUT, ROOT, VOCAB, raster, session, verified
from prepare_finetune import GROUPS, read_partition
from score_candidates import rerank, route
from score_formula_structure import measure

PACKS = [json.loads((ROOT / "formula-packs" / f"{subject}.json").read_text(encoding="utf8"))
         for subject in ("calculus", "linear_algebra")]
WEIGHTS = {p["id"]: [([IDS[t] for t in phrase.split()], weight)
                     for phrase, weight in p["recognition"]["symbolBias"].items()]
           for p in PACKS}


def masks(steps, beams):
    # Same xorshift32 order as FormulaMaskRandom on Android, independent of NumPy RNG.
    state = np.array([1, 17, 37, 101][:beams], dtype=np.uint32)
    result = np.empty((steps, 2, beams, 150), dtype=bool)
    for i in range(steps):
        for head in range(2):
            for pos in range(150):
                state ^= state << 13
                state ^= state >> 17
                state ^= state << 5
                result[i, head, :, pos] = state / 4294967296. < 1 - (i + 1) / steps
    return result


def end(s, m):
    stop = np.flatnonzero((s == 0) | (m == 0))
    return int(stop[0]) if len(stop) else 150


def tex(s, m):
    out = []
    for symbol, modifier in zip(s, m):
        if symbol == 0 or modifier == 0:
            break
        out.extend(ch for ch in VOCAB[modifier] if ch in "{^_")
        out.append(VOCAB[symbol])
        out.extend(ch for ch in VOCAB[modifier] if ch == "}")
    return " ".join(out).strip()


def apply_weights(symbols, modifiers, masked, logits, rules):
    length = end(symbols, modifiers)
    predicted = symbols[:length].copy()
    scores = logits[np.arange(length), predicted].copy()
    for phrase, amount in rules:
        if len(phrase) == 1:
            token = phrase[0]
            score = logits[:length, token] + amount
            keep = masked[:length] & (score > scores)
            predicted[keep] = token
            scores[keep] = score[keep]
            continue
        for start in range(length - len(phrase) + 1):
            if any("}" in VOCAB[modifiers[i - 1]] or any(c in VOCAB[modifiers[i]] for c in "{^_")
                   for i in range(start + 1, start + len(phrase))):
                continue
            missing = [j for j, token in enumerate(phrase) if symbols[start+j] != token]
            if len(missing) > 1:
                continue
            for j in missing or range(len(phrase)):
                pos, token = start + j, phrase[j]
                score = logits[pos, token] + amount
                if masked[pos] and score > scores[pos]:
                    scores[pos] = score
                    predicted[pos] = token
    symbols[:length] = predicted


def recognize(decoder, memory, schedule):
    steps, _, beams, _ = schedule.shape
    symbols = np.ones((beams, 150), dtype=np.int64)
    modifiers = symbols.copy()
    weights = []
    def run(s, m):
        return decoder.run(None, dict(symbols=s, modifiers=m, keys=memory[0], values=memory[1]))
    for i, mask in enumerate(schedule):
        sl, ml = run(symbols, modifiers)
        eligible = symbols == 1
        symbols = np.where(eligible, sl.argmax(-1), symbols)
        modifiers = np.where(modifiers == 1, ml.argmax(-1), modifiers)
        if i == steps // 2:
            weights = WEIGHTS.get(route(tex(symbols[0], modifiers[0]), PACKS), [])
        if weights:
            for k in range(1 if beams > 1 else 0, beams):
                apply_weights(symbols[k], modifiers[k], eligible[k], sl[k], weights)
        symbols[mask[0]] = 1
        modifiers[mask[1]] = 1
    ends = [end(s, m) for s, m in zip(symbols, modifiers)]
    distinct = {(tuple(s[:n]), tuple(m[:n])) for s, m, n in zip(symbols, modifiers, ends)}
    scores = np.zeros(beams)
    if len(distinct) > 1:
        for phase in range(4):
            mask = np.arange(150) % 4 == phase
            logits = run(np.where(mask, 1, symbols), np.where(mask, 1, modifiers))
            for k, n in enumerate(ends):
                ix = np.arange(phase, min(n + 1, 150), 4)
                for ids, output in zip((symbols, modifiers), logits):
                    values = output[k, ix].astype(np.float64)
                    values -= values.max(-1, keepdims=True)
                    scores[k] += (values[np.arange(len(ix)), ids[k, ix]] - np.log(np.exp(values).sum(-1))).sum()
        scores /= 2 * np.minimum(np.array(ends) + 1, 150)
    candidates = []
    for s, m, n, score in zip(symbols, modifiers, ends, scores):
        if n in (0, 150) or 1 in s[:n] or 1 in m[:n]:
            continue
        candidates.append(dict(latex=tex(s, m), visual_score=float(score),
                               symbols=s[:n].tolist(), modifiers=m[:n].tolist()))
    ranked, _ = rerank(candidates, PACKS)
    return ranked[0]["latex"] if ranked else ""


def verify_predictions(records, expected, fingerprint):
    if len(records) > len(expected):
        raise ValueError("Unexpected extra records")
    for result, row in zip(records, expected):
        if (result["decoder_sha256"] != fingerprint or
                any(result[k] != row[k] for k in ("id", "group", "truth"))):
            raise ValueError(f"Stale prediction for {row['id']}")


def compare(label):
    def load(name):
        path = OUT / f"{label}-{name}-scored.json"
        return json.loads(path.read_text(encoding="utf8"))
    base, tuned = load("base"), load("tuned")
    expected = read_partition(label.split("-")[0])
    if len(base) != len(expected) or len(tuned) != len(expected):
        raise ValueError("Incomplete paired evaluation")
    training = json.loads((OUT / "training.json").read_text(encoding="utf8"))
    verify_predictions(base, expected, BASE_HASH["decoder"])
    verify_predictions(tuned, expected, training["model_sha256"])
    results = {}
    for group in ["all", *GROUPS]:
        pairs = [(a["structure_match"], b["structure_match"]) for a, b in zip(base, tuned)
                 if group == "all" or a["group"] == group]
        fixes, regressions = pairs.count((False, True)), pairs.count((True, False))
        changed = fixes + regressions
        p = min(1., 2 * sum(math.comb(changed, x) for x in range(min(fixes, regressions)+1)) / 2**changed)
        results[group] = dict(count=len(pairs), base=sum(x for x, _ in pairs), tuned=sum(y for _, y in pairs),
                              fixed=fixes, regressed=regressions, paired_p=p)
    total = results["all"]
    gain = (total["tuned"] - total["base"]) / total["count"]
    results["ready_for_device_confirmation"] = (
        gain >= .05 and total["paired_p"] < .05 and
        all(results[g]["tuned"] >= results[g]["base"] - 1 for g in GROUPS)
    )
    print(json.dumps(results, indent=2))
    (OUT / f"{label}-result.json").write_text(json.dumps(results, indent=2), encoding="utf8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=["base", "tuned", "compare"])
    parser.add_argument("--split", choices=["valid", "test"], required=True)
    parser.add_argument("--workers", type=int, default=2)
    parser.add_argument("--mode", choices=["fast", "accurate"], default="accurate")
    args = parser.parse_args()
    label = f"{args.split}-{args.mode}"
    if args.stage == "compare":
        compare(label)
        return
    model = verified("decoder") if args.stage == "base" else OUT / "decoder-adapted-q8.onnx"
    fingerprint = hashlib.sha256(model.read_bytes()).hexdigest()
    path = OUT / f"{label}-{args.stage}.json"
    rows = read_partition(args.split, with_ink=True)
    schedule = masks(20, 4) if args.mode == "accurate" else masks(10, 1)
    encoder, decoder = session(str(verified("encoder"))), session(str(model))
    def predict(row):
        started = time.monotonic()
        memory = encoder.run(None, {"pixels": raster(row["ink"])})
        prediction = recognize(decoder, memory, schedule)
        return dict(id=row["id"], group=row["group"], truth=row["truth"], latex=prediction,
                    seconds=time.monotonic() - started, decoder_sha256=fingerprint)
    results = json.loads(path.read_text(encoding="utf8")) if path.exists() else []
    verify_predictions(results, rows, fingerprint)
    start = time.monotonic()
    with ThreadPoolExecutor(max_workers=args.workers) as pool:
        for result in pool.map(predict, rows[len(results):]):
            results.append(result)
            temp = path.with_suffix(".tmp")
            temp.write_text(json.dumps(results, indent=2), encoding="utf8")
            temp.replace(path)
            if len(results) % 8 == 0 or len(results) == 1:
                print(label, args.stage, len(results), round(time.monotonic() - start, 1), flush=True)
    measure(path)


if __name__ == "__main__":
    main()
