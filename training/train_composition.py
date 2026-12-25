"""Learns framing from professional photographs.

Nobody has to rate anything: the photographer chose the framing, so a random crop of the photo is
almost always worse than the photo (Chen et al., "Learning to Compose with Professional Photographs
on the Web", 2017). Output 0 ranks framings; outputs 1..5 recognise the principles in prepare.py.
"""
import argparse, json, time
import torch, torch.nn.functional as F
from data import SCALES, Groups, load, open_photo, to_tensor, window
from export import export
from net import Net
from prepare import HEADS

SIZE = 128
MEAN = lambda x: x.float() / 127.5 - 1


def loss_fn(out, y):
    q = out[:, :, 0]
    # The framing beats every crop, and the last crop's parent beats it.
    rank = F.softplus(q[:, 1:] - q[:, :1]).mean() + F.softplus(q[:, -1] - q[:, -2]).mean() * 0.5
    logits = out[:, 0, 1:]
    known = (y >= 0).float()
    weight = known * torch.where(y == 1, 3.0, 1.0)
    head = (F.binary_cross_entropy_with_logits(logits, y.clamp(0), reduction="none") * weight).sum() / weight.sum()
    # A loose leash on the scale of q, which ranking alone leaves free.
    return rank + head + 1e-3 * q.pow(2).mean(), rank.item(), head.item()


def auc(score, y):
    pos, neg = score[y == 1], score[y == 0]
    return ((pos[:, None] > neg[None]).float().mean() + 0.5 * (pos[:, None] == neg[None]).float().mean()).item()


@torch.no_grad()
def evaluate(net, keys, y, crops_per_scale=4, limit=600):
    """Held-out ranking and recognition, and the per-size calibration the engine needs."""
    net.eval()
    g = torch.Generator().manual_seed(0)
    views, kept = [], keys[:limit]
    grid = [(s, None) for s in SCALES[:-1] for _ in range(crops_per_scale)]
    out = []
    for k in kept:
        im = open_photo(k)
        xs = [to_tensor(window(im, 0.5, 0.5, 1.0, SIZE))]
        for s, _ in grid:
            u = torch.rand(2, generator=g) * (1 - s) + s / 2
            xs.append(to_tensor(window(im, u[0].item(), u[1].item(), s, SIZE)))
        out.append(net(MEAN(torch.stack(xs))))
    out = torch.stack(out)
    q = out[:, 1:, 0].reshape(len(kept), len(SCALES) - 1, crops_per_scale)
    full = out[:, 0, 0]
    res = {f"beats_crop_{s}": round((full[:, None] > q[:, i]).float().mean().item(), 3) for i, s in enumerate(SCALES[:-1])}
    rest = [net(MEAN(torch.stack([to_tensor(window(open_photo(k), 0.5, 0.5, 1.0, SIZE)) for k in keys[i:i + 64]])))[:, 1:]
            for i in range(limit, len(keys), 64)]
    logits = torch.cat([out[:, 0, 1:], *rest])
    res |= {f"auc_{h}": round(auc(logits[:, i], y[:, i]), 3) for i, h in enumerate(HEADS)}
    # "Full view" on a phone is an arbitrary view, not a finished photo, so its size is calibrated by
    # extrapolating from the crops rather than from the photographers' own framings.
    mean = q.mean((0, 2))
    within = q.std().item()
    a = torch.stack([torch.tensor(SCALES[:-1]), torch.ones(len(SCALES) - 1)], 1)
    slope, base = torch.linalg.lstsq(a, mean[:, None]).solution.flatten().tolist()
    calib = {
        "scales": SCALES,
        "quality_mean": [slope * s + base for s in SCALES],
        # Spread between framings of one photo, which is the comparison the planner makes.
        "quality_std": [max(q[:, i].std(1).pow(2).mean().sqrt().item(), 0.2 * within) for i in range(len(SCALES) - 1)],
        "head_mean": logits.mean(0).tolist(), "head_std": logits.std(0).tolist(),
    }
    calib["quality_std"].append(calib["quality_std"][-1])
    return res, calib


if __name__ == "__main__":
    a = argparse.ArgumentParser()
    a.add_argument("--minutes", type=float, default=60)
    a.add_argument("--batch", type=int, default=24)
    a.add_argument("--lr", type=float, default=6e-4)
    a.add_argument("--frozen", type=int, default=6, help="early blocks left at their ImageNet weights")
    a.add_argument("--out", default="../app/src/main/assets/composition.onnx")
    a = a.parse_args()
    torch.manual_seed(0)
    keys, y = load("train")
    tk, ty = load("test")
    net = Net(1 + len(HEADS), 0.5, SIZE).to(memory_format=torch.channels_last)
    net(torch.zeros(2, 3, SIZE, SIZE))
    frozen = [net.stem, *net.blocks[:a.frozen]]
    for m in frozen:
        m.requires_grad_(False)
    # Rare principles are drawn more often, so that each batch shows some.
    w = 1 + ((y == 1).float() * (0.25 / (y == 1).float().mean(0).clamp(min=0.01))).amax(1)
    sampler = torch.utils.data.WeightedRandomSampler(w, 10 ** 7)
    dl = torch.utils.data.DataLoader(Groups(keys, y, SIZE), a.batch, sampler=sampler, num_workers=2, prefetch_factor=4)
    head = [*net.where.parameters(), *net.head.parameters()]
    body = [p for p in [*net.blocks.parameters(), *net.top.parameters()] if p.requires_grad]
    opt = torch.optim.AdamW([{"params": head, "lr": a.lr}, {"params": body, "lr": a.lr * 0.25}], weight_decay=0.02)
    lrs = [g["lr"] for g in opt.param_groups]
    avg = torch.optim.swa_utils.AveragedModel(net, multi_avg_fn=torch.optim.swa_utils.get_ema_multi_avg_fn(0.995), use_buffers=True)
    start, seen, run = time.time(), 0, None
    print(len(keys), "train", len(tk), "test", flush=True)
    for step, (x, t) in enumerate(dl):
        done = (time.time() - start) / 60 / a.minutes
        if done >= 1:
            break
        for g, l in zip(opt.param_groups, lrs):
            g["lr"] = l * min(1, (step + 1) / 50) * (1 - done) ** 0.9
        net.train()
        for m in frozen:
            m.eval()
        out = net(MEAN(x.flatten(0, 1)).contiguous(memory_format=torch.channels_last)).view(x.shape[0], x.shape[1], -1)
        loss, r, h = loss_fn(out, t)
        opt.zero_grad(); loss.backward()
        torch.nn.utils.clip_grad_norm_([*head, *body], 2.0)
        opt.step(); avg.update_parameters(net)
        seen += len(x)
        run = (r, h) if run is None else (0.98 * run[0] + 0.02 * r, 0.98 * run[1] + 0.02 * h)
        if step % 50 == 0:
            print(f"{done:4.0%} step {step} photos {seen} rank {run[0]:.3f} head {run[1]:.3f}", flush=True)
    res, calib = evaluate(avg.module, tk, ty)
    print(json.dumps(res, indent=1)); print(calib)
    export(avg.module, a.out, SIZE, calib)
    json.dump({"photos_seen": seen, "train": len(keys), "test": len(tk), **res}, open("metrics_composition.json", "w"), indent=1)
