"""The colour arithmetic of engine/Look.kt, batched. Keep the two in step."""
import torch

# (ev, contrast, saturation, warmth): how far a phone photo is assumed to stray from a finished one.
SPREAD = torch.tensor([0.9, 0.25, 0.35, 0.10])
LUM = torch.tensor([0.299, 0.587, 0.114])


def matrix(p):
    """(N,4) corrections -> (N,3,3) and (N,3) offsets acting on 0..1 RGB."""
    ev, contrast, saturation, warmth = p.unbind(1)
    gain, c, s = 2 ** (ev / 2.2), 2 ** contrast, 2 ** saturation
    channel = torch.stack([gain * 2 ** warmth, gain, gain * 2 ** -warmth], 1)
    eye = torch.eye(3, device=p.device)
    mix = (1 - s)[:, None, None] * LUM.to(p.device)[None, None, :] + s[:, None, None] * eye
    m = c[:, None, None] * mix * channel[:, None, :]
    return m, (0.5 * (1 - c))[:, None].expand(-1, 3)


def degrade(x, p):
    """Applies the inverse of correction p, so that p is what restores x."""
    m, o = matrix(p)
    y = torch.einsum("nij,njhw->nihw", torch.linalg.inv(m), x - o[:, :, None, None])
    return y.clamp(0, 1)
