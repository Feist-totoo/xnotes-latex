"""Freeze balanced, human-only MathWriting subsets for local Q8 adaptation."""
import gzip
import hashlib
import html
import json
import re
import sys
import tarfile
from collections import Counter
from pathlib import Path
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "build/ocr-adaptation"
ARCHIVE = ROOT / "build/accuracy-v4/mathwriting-2024.tgz"
sys.path.insert(0, str(ROOT / "build/references/GryphOne"))
from gryph.codec import tex_to_sym

VOCAB = json.loads((ROOT / "app/src/main/assets/offline-math/vocabulary.json").read_text(encoding="utf8"))
TOKEN = re.compile(r"\\(?:mathbb{\w}|begin{\w+}|end{\w+}|operatorname\*|[a-zA-Z]+|.)|.")
LABEL = re.compile(rb'<annotation type="normalizedLabel">(.*?)</annotation>', re.S)
LIMIT = {"train": 512, "valid": 16, "test": 32}
GROUPS = ["matrix", "long", "trig", "scripts"]


def category(tokens, length):
    if r"\begin{matrix}" in tokens:
        return "matrix" if "&" in tokens else None
    text = "".join(tokens)
    trig = re.search(r"sin|cos|tan|cot|sec", text)
    focus = trig or re.search(r"\\(?:i?int|oint|partial|vec|sum|nabla)|lim|\\frac\{d", text)
    if not focus:
        return None
    if length >= 18:
        return "long"
    if trig:
        return "trig"
    if text.count("^") + text.count("_") >= 2:
        return "scripts"


def ink(raw):
    return [[[float(z) for z in point.split()[:2]] for point in trace.text.split(",")]
            for trace in ElementTree.fromstring(raw).findall("{*}trace")]


def ink_digest(strokes):
    return hashlib.sha256(json.dumps(strokes, separators=(",", ":")).encode()).hexdigest()


def read_partition(split, *, with_ink=False):
    """Reject a mixed or truncated local run before training or comparing models."""
    source = (OUT / f"{split}-manifest.json").read_bytes()
    report = json.loads((OUT / "split.json").read_text(encoding="utf8"))
    if hashlib.sha256(source).hexdigest() != report[split + "_sha256"]:
        raise ValueError(f"Invalid {split} manifest")
    manifest = json.loads(source)
    if Counter(r["group"] for r in manifest) != {g: LIMIT[split] for g in GROUPS}:
        raise ValueError(f"Incomplete {split} manifest")
    if not with_ink:
        return manifest
    rows = json.loads((OUT / f"{split}.json").read_text(encoding="utf8"))
    for record, row in zip(manifest, rows, strict=True):
        if (not record.items() <= row.items() or
                ink_digest(row["ink"]) != record["ink_sha256"]):
            raise ValueError(f"Stale {split} data for {record['id']}")
    return rows


def main():
    OUT.mkdir(exist_ok=True)
    previous = set()
    for folder in ("accuracy-v3/mathwriting-test", "accuracy-v3/mathwriting-valid",
                   "accuracy-v4/subject-valid", "accuracy-v4/subject-test",
                   "accuracy-v4/confirmation", "accuracy-v5/confirmation"):
        manifest = ROOT / "build" / folder / "manifest.json"
        previous.update(r["id"] for r in json.loads(manifest.read_text(encoding="utf8")))
    with ARCHIVE.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    if digest != "f1977f120b0efa8abf715ac544b0596b213b099133da99b5e64f946730929269":
        raise ValueError("Unexpected source archive")
    print("Verified MathWriting archive", flush=True)
    # Store a bounded pool. Prefer unseen IDs and keep only one instance per label.
    pools = {(s, g): {} for s in LIMIT for g in GROUPS}
    seen = Counter()
    with gzip.open(ARCHIVE, "rb") as stream, tarfile.open(fileobj=stream, mode="r|", bufsize=65536) as archive:
        for member in archive:
            parts = member.name.split("/")
            if len(parts) != 3 or parts[1] not in LIMIT or not parts[2].endswith(".inkml"):
                continue
            split = parts[1]
            sample = parts[2][:-6]
            raw = archive.extractfile(member).read()
            if b'<annotation type="inkCreationMethod">human</annotation>' not in raw:
                continue
            seen[split] += 1
            if seen[split] % 25000 == 1:
                print("Human", dict(seen), flush=True)
            label = html.unescape(LABEL.search(raw)[1].decode())
            tokens = [t for t in TOKEN.findall(label) if not t.isspace()]
            items = tex_to_sym(tokens)
            group = category(tokens, len(items["sym"]))
            if group is None:
                continue
            pool = pools[split, group]
            key = " ".join(tokens)
            priority = (sample in previous, hashlib.sha256(("undergrad-q8-01/" + sample).encode()).digest())
            if key in pool and pool[key][0] <= priority:
                continue
            pool[key] = (priority, sample, raw)
            if len(pool) > 4 * LIMIT[split]:
                for discard in sorted(pool, key=lambda k: pool[k][0])[3 * LIMIT[split]:]:
                    del pool[discard]
    print("Distinct labels per pool", {str(k):len(v) for k,v in pools.items()}, flush=True)
    report = {"archive_sha256": digest, "human_records": dict(seen), "groups": {}, "previous_ids": {}}
    used_labels, used_ink, used_ids = set(), set(), set()
    for split in ("test", "valid", "train"):
        rows = []
        for group in GROUPS:
            pool = pools[split, group]
            count = 0
            for label, (priority, sample, raw) in sorted(pool.items(), key=lambda item: item[1][0]):
                if label in used_labels or sample in used_ids:
                    continue
                strokes = ink(raw)
                ink_hash = ink_digest(strokes)
                if ink_hash in used_ink:
                    continue
                used_ink.add(ink_hash)
                used_labels.add(label)
                used_ids.add(sample)
                rows.append(dict(id=sample, group=group, truth=label, ink=strokes, ink_sha256=ink_hash,
                                 previously_used=priority[0]))
                count += 1
                if count == LIMIT[split]:
                    break
            if count != LIMIT[split]:
                raise ValueError((split, group, count))
        report["groups"][split] = dict(Counter(r["group"] for r in rows))
        report["previous_ids"][split] = dict(Counter(r["group"] for r in rows if r["previously_used"]))
        manifest = [{k: v for k, v in r.items() if k != "ink"} for r in rows]
        data = json.dumps(manifest, indent=2).encode()
        report[split + "_sha256"] = hashlib.sha256(data).hexdigest()
        (OUT / f"{split}-manifest.json").write_bytes(data)
        (OUT / f"{split}.json").write_text(json.dumps(rows, separators=(",", ":")), encoding="utf8")
    print(json.dumps(report, indent=2), flush=True)
    (OUT / "split.json").write_text(json.dumps(report, indent=2), encoding="utf8")


if __name__ == "__main__":
    main()
