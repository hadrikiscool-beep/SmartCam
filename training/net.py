"""MobileNetV2 with the ImageNet weights Keras publishes, plus a small head."""
import os, urllib.request
import h5py, numpy as np, torch
from torch import nn
import torch.nn.functional as F

URL = "https://storage.googleapis.com/tensorflow/keras-applications/mobilenet_v2/mobilenet_v2_weights_tf_dim_ordering_tf_kernels_{}_{}_no_top.h5"
CFG = [(1, 16, 1, 1), (6, 24, 2, 2), (6, 32, 3, 2), (6, 64, 4, 2), (6, 96, 3, 1), (6, 160, 3, 2), (6, 320, 1, 1)]


def div8(v):
    n = max(8, int(v + 4) // 8 * 8)
    return n + 8 if n < 0.9 * v else n


class Conv(nn.Module):
    """Conv + BN, with TensorFlow's bottom-right padding on strided layers."""
    def __init__(s, i, o, k, stride=1, groups=1, act=True):
        super().__init__()
        s.pad = k == 3 and stride == 2
        s.conv = nn.Conv2d(i, o, k, stride, 0 if s.pad else k // 2, groups=groups, bias=False)
        s.bn = nn.BatchNorm2d(o, eps=1e-3, momentum=0.01)
        s.act = act

    def forward(s, x):
        x = s.bn(s.conv(F.pad(x, (0, 1, 0, 1)) if s.pad else x))
        return F.relu6(x) if s.act else x


class Block(nn.Module):
    def __init__(s, i, o, stride, t):
        super().__init__()
        h = i * t
        s.expand = Conv(i, h, 1) if t != 1 else None
        s.dw = Conv(h, h, 3, stride, h)
        s.project = Conv(h, o, 1, act=False)
        s.res = stride == 1 and i == o

    def forward(s, x):
        y = s.project(s.dw(s.expand(x) if s.expand else x))
        return x + y if s.res else y


class Net(nn.Module):
    def __init__(s, outputs, alpha, size):
        super().__init__()
        c = div8(32 * alpha)
        s.stem = Conv(3, c, 3, 2)
        blocks = []
        for t, ch, n, st in CFG:
            o = div8(ch * alpha)
            for j in range(n):
                blocks.append(Block(c, o, st if j == 0 else 1, t))
                c = o
        s.blocks = nn.ModuleList(blocks)
        s.top = Conv(c, 1280, 1)
        # Average pooling forgets where things are, and composition is about where things are:
        # a second branch keeps the spatial grid at low channel count.
        grid = -(-size // 32)
        s.where = nn.Sequential(nn.Conv2d(1280, 32, 1), nn.ReLU(), nn.Flatten())
        s.head = nn.Sequential(nn.Dropout(0.2), nn.Linear(1280 + 32 * grid * grid, 128), nn.ReLU(), nn.Linear(128, outputs))
        s.load(size, alpha)

    def features(s, x):
        x = s.stem(x)
        for b in s.blocks:
            x = b(x)
        return s.top(x)

    def forward(s, x):
        f = s.features(x)
        return s.head(torch.cat([f.mean((2, 3)), s.where(f)], 1))

    def load(s, size, alpha):
        os.makedirs("data", exist_ok=True)
        path = f"data/mnv2_{alpha}_{size}.h5"
        if not os.path.exists(path):
            urllib.request.urlretrieve(URL.format(alpha, size), path + ".part")
            os.replace(path + ".part", path)
        # The file's layer names vary between releases, so walk the layers in order instead.
        convs, norms = [], []
        with h5py.File(path) as f:
            for layer in f.attrs["layer_names"]:
                g = f[layer]
                w = {str(n, "utf8").split("/")[-1]: np.array(g[n]) for n in g.attrs["weight_names"]}
                if "gamma:0" in w:
                    norms.append([w[k + ":0"] for k in ("gamma", "beta", "moving_mean", "moving_variance")])
                elif w:
                    (k,) = w.values()
                    convs.append(k)
        mine = [m for m in s.modules() if isinstance(m, Conv)]
        assert len(mine) == len(convs) == len(norms)
        for m, k, n in zip(mine, convs, norms):
            k = torch.from_numpy(k.transpose(2, 3, 0, 1) if m.conv.groups > 1 else k.transpose(3, 2, 0, 1)).contiguous()
            for p, v in zip((m.conv.weight, m.bn.weight, m.bn.bias, m.bn.running_mean, m.bn.running_var), (k, *map(torch.from_numpy, n))):
                assert p.shape == v.shape, (p.shape, v.shape)
                p.data = v
