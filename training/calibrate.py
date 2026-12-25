"""Measures what the network says about ordinary views, and stores it in the model for the engine.

The network rates tighter crops lower, always. The planner therefore compares each crop with typical
crops of its size, taken as the phone takes them: windows inside an arbitrary, unfinished view.
"""
import sys
import numpy as np, onnx, onnxruntime
from data import SCALES, load, open_photo, window

PER_SCALE = 5


def calibrate(path, photos=400):
    m = onnx.load(path)
    old = {p.key: p.value for p in m.metadata_props}
    size = int(old["input_size"])
    run = onnxruntime.InferenceSession(path, providers=["CPUExecutionProvider"])
    rng = np.random.default_rng(0)
    q, heads = [], []
    for k in load("test")[0][:photos]:
        im = open_photo(k)
        v = rng.uniform(0.6, 0.85)  # the phone's view is part of the scene
        vx, vy = rng.uniform(v / 2, 1 - v / 2, 2)
        xs = []
        for s in SCALES:
            for _ in range(PER_SCALE):
                dx, dy = rng.uniform(-1, 1, 2) * (1 - s) / 2 * v
                xs.append(window(im, vx + dx, vy + dy, s * v, size))
        out = run.run(None, {"image": np.stack(xs).transpose(0, 3, 1, 2).astype(np.float32) / 127.5 - 1})[0]
        q.append(out[:, 0].reshape(len(SCALES), PER_SCALE)); heads.append(out[:, 1:])
    q, heads = np.stack(q), np.concatenate(heads)
    # Spread between framings of one scene, which is the comparison the planner makes. The full
    # view has only one framing, so it borrows the largest crop's spread.
    std = np.sqrt(q.var(2, ddof=1).mean(0))
    std[-1] = std[-2]
    std = np.maximum(std, 0.5 * std.max())
    new = {"scales": SCALES, "quality_mean": q.mean((0, 2)), "quality_std": std, "head_mean": heads.mean(0), "head_std": heads.std(0)}
    del m.metadata_props[:]
    for k, v in {**old, **{k: ",".join(f"{t:.5f}" for t in v) for k, v in new.items()}}.items():
        p = m.metadata_props.add()
        p.key, p.value = k, v
    onnx.save(m, path)
    for k, v in new.items():
        print(k, np.round(v, 2))


if __name__ == "__main__":
    calibrate(sys.argv[1] if len(sys.argv) > 1 else "../app/src/main/assets/composition.onnx")
