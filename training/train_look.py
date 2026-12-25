"""Learns grading from finished photographs: spoil one by a known amount, then predict the fix."""
import argparse, json, random, time
import torch, torch.nn.functional as F
from data import load, open_photo, to_tensor, window
from export import export
from look import SPREAD, degrade, matrix
from net import Net

SIZE = 96


class Photos(torch.utils.data.Dataset):
    def __init__(s, keys):
        s.keys = keys

    def __len__(s):
        return len(s.keys)

    def __getitem__(s, i):
        c = random.uniform(0.5, 1)
        x, y = (random.uniform(c / 2, 1 - c / 2) for _ in range(2))
        return to_tensor(window(open_photo(s.keys[i]), x, y, c, SIZE, random.random() < 0.5))


def spoil(x, g=None):
    p = torch.randn(len(x), 4, generator=g).clamp(-2, 2) * SPREAD
    p[torch.rand(len(x), generator=g) < 0.15] = 0  # some scenes are already right
    # 8-bit rounding, as the camera would.
    return (degrade(x, p) * 255).round() / 255, p


def fix(x, p):
    m, o = matrix(p)
    return (torch.einsum("nij,njhw->nihw", m, x) + o[:, :, None, None]).clamp(0, 1)


class Graded(torch.nn.Module):
    def __init__(s, net):
        super().__init__()
        s.net = net
        s.register_buffer("spread", SPREAD.clone())

    def forward(s, x):
        return torch.tanh(s.net(x) / 3) * 3 * s.spread


if __name__ == "__main__":
    a = argparse.ArgumentParser()
    a.add_argument("--minutes", type=float, default=30)
    a.add_argument("--batch", type=int, default=64)
    a.add_argument("--out", default="../app/src/main/assets/look.onnx")
    a = a.parse_args()
    torch.manual_seed(0)
    keys, _ = load("train")
    tk, _ = load("test")
    net = Graded(Net(4, 0.35, SIZE)).to(memory_format=torch.channels_last)
    net(torch.zeros(2, 3, SIZE, SIZE))
    dl = torch.utils.data.DataLoader(Photos(keys), a.batch, sampler=torch.utils.data.RandomSampler(keys, True, 10 ** 7), num_workers=2, prefetch_factor=4)
    opt = torch.optim.AdamW(net.parameters(), lr=1e-3, weight_decay=0.01)
    avg = torch.optim.swa_utils.AveragedModel(net, multi_avg_fn=torch.optim.swa_utils.get_ema_multi_avg_fn(0.995), use_buffers=True)
    start, seen, run = time.time(), 0, None
    for step, x in enumerate(dl):
        done = (time.time() - start) / 60 / a.minutes
        if done >= 1:
            break
        opt.param_groups[0]["lr"] = 1e-3 * min(1, (step + 1) / 50) * (1 - done) ** 0.9
        x = x.float() / 255
        bad, p = spoil(x)
        net.train()
        q = net((bad * 2 - 1).contiguous(memory_format=torch.channels_last))
        loss = F.smooth_l1_loss(q / SPREAD, p / SPREAD) + 3 * F.l1_loss(fix(bad, q), x)
        opt.zero_grad(); loss.backward()
        torch.nn.utils.clip_grad_norm_(net.parameters(), 2.0)
        opt.step(); avg.update_parameters(net)
        seen += len(x)
        run = loss.item() if run is None else 0.98 * run + 0.02 * loss.item()
        if step % 50 == 0:
            print(f"{done:4.0%} step {step} photos {seen} loss {run:.4f}", flush=True)
    net = avg.module.eval()
    g = torch.Generator().manual_seed(1)
    P, Q, before, after = [], [], [], []
    with torch.no_grad():
        for i in range(0, len(tk), 64):
            x = torch.stack([to_tensor(window(open_photo(k), 0.5, 0.5, 1.0, SIZE)) for k in tk[i:i + 64]]).float() / 255
            bad, p = spoil(x, g)
            q = net(bad * 2 - 1)
            P.append(p); Q.append(q)
            before.append((bad - x).abs().mean((1, 2, 3))); after.append((fix(bad, q) - x).abs().mean((1, 2, 3)))
    P, Q, before, after = map(torch.cat, (P, Q, before, after))
    res = {"photos_seen": seen, "error_before": round(before.mean().item(), 4), "error_after": round(after.mean().item(), 4)}
    for i, n in enumerate(("ev", "contrast", "saturation", "warmth")):
        res[f"corr_{n}"] = round(torch.corrcoef(torch.stack([P[:, i], Q[:, i]]))[0, 1].item(), 3)
    print(json.dumps(res, indent=1))
    export(net, a.out, SIZE, {})
    json.dump(res, open("metrics_look.json", "w"), indent=1)
