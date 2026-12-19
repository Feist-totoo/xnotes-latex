"""Adapt both classifier heads using the shipped Q8 encoder and masked decoder."""
import argparse
import hashlib
import json
import math
import time

import numpy as np
import onnx
from onnx import helper, numpy_helper
import onnxruntime as ort

from prepare_finetune import ROOT, OUT, VOCAB, read_partition, tex_to_sym

BASE = ROOT / "build/accuracy-v4/onnx"
HEADS = ("sym", "mod")
IDS = {s: i for i, s in enumerate(VOCAB)}
BASE_HASH = {"encoder": "7ed2dbc6a9248c8fa57a33af1c833d34f48b5855f512928b32773dc68034e456",
             "decoder": "e8b06ed1f3337872e2f85f6f10e3478a49d3f0eeb1ff912b592594d410a4c0c8"}


def verified(name):
    path = BASE / f"{name}-q8.onnx"
    if hashlib.sha256(path.read_bytes()).hexdigest() != BASE_HASH[name]:
        raise ValueError("Base model differs from the installed v16 model")
    return path


def session(source, threads=1):
    options = ort.SessionOptions()
    options.intra_op_num_threads = threads
    options.inter_op_num_threads = 1
    options.add_session_config_entry("session.intra_op.allow_spinning", "0")
    return ort.InferenceSession(source, options, providers=["CPUExecutionProvider"])


def raster(strokes):
    # Match FormulaInkRaster, including its Bresenham tie-breaking and clipped endpoint.
    points = [p for stroke in strokes for p in stroke]
    left, top = map(min, zip(*points))
    right, bottom = map(max, zip(*points))
    scale = 224 / max(right - left, bottom - top, 1e-9)
    image = np.zeros((224, 224), np.float32)
    for stroke in strokes:
        last = None
        for px, py in stroke:
            ex = min(223, int((px - left) * scale))
            ey = min(223, int((py - top) * scale))
            x, y = last or (ex, ey)
            last = (ex, ey)
            dx, dy = abs(ex - x), abs(ey - y)
            sx, sy = 1 if ex > x else -1, 1 if ey > y else -1
            error = dx - dy
            while True:
                image[y, x] = 1
                if x == ex and y == ey:
                    break
                twice = 2 * error
                if twice >= -dy:
                    error -= dy
                    x += sx
                if twice <= dx:
                    error += dx
                    y += sy
    return np.tile(image, (1, 3, 1, 1))


def features_decoder():
    graph = onnx.load(verified("decoder"))
    outputs = []
    for head in HEADS:
        layer = next(n for n in graph.graph.node if n.op_type == "LayerNormalization"
                     and n.input[1] == f"updater.{head}.0.weight")
        outputs.append(helper.make_tensor_value_info(layer.output[0], onnx.TensorProto.FLOAT, ["batch", 150, 384]))
    del graph.graph.output[:]
    graph.graph.output.extend(outputs)
    return session(graph.SerializeToString())


def features(split, total):
    from concurrent.futures import ThreadPoolExecutor
    rows = read_partition(split, with_ink=True)
    # Interleave subjects so a resumable run never starts with just one category.
    rows.sort(key=lambda r: r["id"])
    encoder = session(str(verified("encoder")))
    decoder = features_decoder()
    directory = OUT / "features" / split
    directory.mkdir(parents=True, exist_ok=True)

    def extract(row):
        path = directory / (row["id"] + ".npz")
        if path.exists():
            return
        labels = tex_to_sym(row["truth"].split())
        n = len(labels["sym"])
        if n >= 150:
            raise ValueError(f"Label too long: {row['id']}")
        target = np.zeros((2, 150), np.int64)
        for i, key in enumerate(HEADS):
            target[i, :n] = [IDS[token] for token in labels[key]]
        rng = np.random.default_rng(int(row["id"], 16))
        mask = rng.random((2, 3, 150)) < np.array([1., .65, .3])[None, :, None]
        inputs = np.where(mask, 1, target[:, None, :])
        k, v = encoder.run(None, {"pixels": raster(row["ink"])})
        vectors = decoder.run(None, {"symbols": inputs[0], "modifiers": inputs[1], "keys": k, "values": v})
        saved = {}
        for j, key in enumerate(HEADS):
            # Include the first two EOS positions, not the long padding tail.
            keep = mask[j] & (np.arange(150) < n + 2)
            saved[key] = vectors[j][keep].astype(np.float16)
            saved[key + "_y"] = np.broadcast_to(target[j], keep.shape)[keep]
        temp = path.with_suffix(".tmp.npz")
        np.savez(temp, **saved)
        temp.replace(path)

    start = time.monotonic()
    with ThreadPoolExecutor(max_workers=total) as pool:
        for number, _ in enumerate(pool.map(extract, rows), 1):
            if number % 32 == 0 or number == 1:
                print(split, number, round(time.monotonic() - start, 1), flush=True)


def parameters(model, key):
    weights = {item.name: item for item in model.graph.initializer}
    node = next(n for n in model.graph.node if n.op_type == "MatMulInteger" and f"/{key}/" in n.name)
    prefix = node.input[1].removesuffix("_quantized")
    return [weights[prefix + suffix] for suffix in ("_quantized", "_scale", "_zero_point")] + [
        weights[f"updater.{key}.1.bias"]]


def read_weights(model, key):
    quant, scale, zero, bias = [numpy_helper.to_array(p).copy() for p in parameters(model, key)]
    return (quant.astype(np.float32) - zero) * scale, bias


def export(model, key, matrix, bias):
    scale = np.maximum(np.abs(matrix).max(axis=0), 1e-8) / 127
    quant = np.rint(matrix / scale).clip(-127, 127).astype(np.int8)
    for param, value in zip(parameters(model, key), (quant, scale, np.zeros_like(scale, dtype=np.int8), bias)):
        assert list(value.shape) == list(param.dims)
        param.CopyFrom(numpy_helper.from_array(value, param.name))


def load_features(split, key):
    import torch
    rows = read_partition(split)
    xs, ys = [], []
    for row in rows:
        with np.load(OUT / "features" / split / (row["id"] + ".npz")) as archive:
            xs.append(archive[key])
            ys.append(archive[key + "_y"])
    return torch.from_numpy(np.concatenate(xs)).float(), torch.from_numpy(np.concatenate(ys))


def fit_head(model, key):
    import torch
    import torch.nn.functional as F
    x, y = load_features("train", key)
    vx, vy = load_features("valid", key)
    base, bias = [torch.from_numpy(v) for v in read_weights(model, key)]
    history = []
    best = None
    for recipe in ("cross_entropy", "focal"):
        torch.manual_seed(1729)
        w = base.clone().requires_grad_()
        b = bias.clone().requires_grad_()
        optimizer = torch.optim.AdamW([w, b], lr=.0004, weight_decay=0.)
        for epoch in range(9):
            if epoch:
                for idx in torch.randperm(len(x)).split(512):
                    errors = F.cross_entropy(x[idx] @ w + b, y[idx], reduction="none")
                    if recipe == "focal":
                        errors = (1 - torch.exp(-errors)) ** 2 * errors
                    loss = errors.mean() + .005 * ((w - base) ** 2).sum()
                    optimizer.zero_grad()
                    loss.backward()
                    optimizer.step()
            elif recipe == "focal":
                continue
            with torch.no_grad():
                scale = w.abs().amax(dim=0).clamp(min=1e-8) / 127
                val = vx @ (torch.round(w / scale) * scale) + b
                ce = F.cross_entropy(val, vy).item()
                correct = int((val.argmax(-1) == vy).sum())
                entry = dict(recipe=recipe, epoch=epoch, loss=ce, correct=correct)
                history.append(entry)
                # Compare trained checkpoints on VALID only. Also retain epoch 0
                # as a separate reference, including when all adaptations lose.
                if epoch and math.isfinite(ce) and (best is None or ce < best["loss"]):
                    best = entry
                    export(model, key, w.numpy(force=True), b.numpy(force=True))
            if epoch in (0, 4, 8):
                print(key, entry, flush=True)
    if best is None:
        raise ValueError("No finite validation result")
    return dict(training_targets=len(y), validation_targets=len(vy), chosen=best, history=history)


def verify_export(path):
    # Reload from disk. Check that no graph nodes or unrelated parameters changed.
    original = onnx.load(verified("decoder"))
    adapted = onnx.load(path)
    if original.graph.node != adapted.graph.node:
        raise ValueError("Unexpected change to decoder graph")
    for key in HEADS:
        old = parameters(original, key)
        new = parameters(adapted, key)
        if old[0] == new[0]:
            raise ValueError(f"Unchanged {key} matrix")
        for src, dst in zip(old, new, strict=True):
            if src.name != dst.name or src.dims != dst.dims or src.data_type != dst.data_type:
                raise ValueError(f"Incompatible tensor {dst.name}")
            dst.CopyFrom(src)
    if original != adapted:
        raise ValueError("A frozen weight or graph property has changed")
    session(str(path))


def train():
    import torch
    torch.set_num_threads(3)
    model = onnx.load(verified("decoder"))
    report = {key: fit_head(model, key) for key in HEADS}
    onnx.checker.check_model(model)
    path = OUT / "decoder-adapted-q8.onnx"
    onnx.save(model, path)
    verify_export(path)
    report["model_sha256"] = hashlib.sha256(path.read_bytes()).hexdigest()
    report["size"] = path.stat().st_size
    (OUT / "training.json").write_text(json.dumps(report, indent=2), encoding="utf8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=["cache", "train"])
    parser.add_argument("--workers", type=int, default=3)
    args = parser.parse_args()
    if args.stage == "cache":
        for partition in ("valid", "train"):
            features(partition, args.workers)
    else:
        train()
