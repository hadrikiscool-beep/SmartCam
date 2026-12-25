import hashlib, io, json, random
import numpy as np, torch
from PIL import Image

SCALES = [0.5, 0.6, 0.7, 0.85, 0.88, 1.0]  # the crop sizes engine/Planner.kt asks about


def split(k):
    """A stable 10% of photos is never trained on."""
    return "test" if int(hashlib.md5(k.encode()).hexdigest(), 16) % 10 == 0 else "train"


def load(part):
    lab = json.load(open("data/labels.json"))
    keys = [k for k in sorted(lab) if split(k) == part]
    return keys, torch.tensor([lab[k] for k in keys], dtype=torch.float32)


def window(im, cx, cy, s, size, mirror=False):
    """Crop with side fractions s centred at (cx, cy), squashed to a square, as the engine samples it."""
    w, h = im.size
    box = [(cx - s / 2) * w, (cy - s / 2) * h, (cx + s / 2) * w, (cy + s / 2) * h]
    box = [max(0, box[0]), max(0, box[1]), min(w, box[2]), min(h, box[3])]
    out = im.resize((size, size), Image.BILINEAR, box=box)
    a = np.asarray(out)
    return a[:, ::-1] if mirror else a


def open_photo(k):
    return Image.open(f"data/photos/{k}.jpg").convert("RGB")


def to_tensor(a):
    return torch.from_numpy(np.ascontiguousarray(a)).permute(2, 0, 1)


class Groups(torch.utils.data.Dataset):
    """The photographer's framing followed by worse ones: random crops of the same photo, and a crop of a crop."""
    def __init__(s, keys, labels, size, crops=3):
        s.keys, s.labels, s.size, s.crops = keys, labels, size, crops

    def __len__(s):
        return len(s.keys)

    def __getitem__(s, i):
        r = random.Random()
        im = open_photo(s.keys[i])
        flip = r.random() < 0.5
        # Trim a sliver at random so that the photo's own border is no giveaway.
        z = r.uniform(0.94, 1)
        views = [(0.5, 0.5, z)]
        for _ in range(s.crops - 1):
            c = r.uniform(0.45, 0.88)
            views.append((r.uniform(c / 2, 1 - c / 2), r.uniform(c / 2, 1 - c / 2), c))
        x, y, c = views[-1]
        d = c * r.uniform(0.5, 0.85)
        views.append((x + r.uniform(-1, 1) * (c - d) / 2, y + r.uniform(-1, 1) * (c - d) / 2, d))
        return torch.stack([to_tensor(window(im, *v, s.size, flip)) for v in views]), s.labels[i]
