"""Quality metrics inside the round-video circle, on 8-bit output vs the clean reference."""
import torch
import torch.nn.functional as F

import capture

_lin = torch.linspace(-1, 1, capture.OUT)
_yy, _xx = torch.meshgrid(_lin, _lin, indexing="ij")
CIRCLE = (_xx ** 2 + _yy ** 2) < 0.98
FACE = ((_xx / 0.42) ** 2 + ((_yy - 0.1) / 0.55) ** 2) < 1


def luma(x):
    return 0.299 * x[0] + 0.587 * x[1] + 0.114 * x[2]


def _gauss(x, s=1.5):
    r = 4
    k = torch.exp(-torch.arange(-r, r + 1, dtype=torch.float32) ** 2 / (2 * s * s))
    k = k / k.sum()
    x = F.conv2d(F.pad(x[None, None], (r, r, 0, 0), mode="reflect"), k.view(1, 1, 1, -1))
    return F.conv2d(F.pad(x, (0, 0, r, r), mode="reflect"), k.view(1, 1, -1, 1))[0, 0]


def ssim_map(a, b):
    c1, c2 = 0.01 ** 2, 0.03 ** 2
    ma, mb = _gauss(a), _gauss(b)
    va = _gauss(a * a) - ma * ma
    vb = _gauss(b * b) - mb * mb
    cov = _gauss(a * b) - ma * mb
    return ((2 * ma * mb + c1) * (2 * cov + c2)) / ((ma * ma + mb * mb + c1) * (va + vb + c2))


class Accumulator:
    def __init__(self, warmup):
        self.warmup = warmup
        self.n = 0
        self.mse = self.mse_face = self.ssim = self.ssim_face = self.flicker = 0.0
        self.p999 = []
        self.prev_err = None

    def add(self, out, clean):
        out = (out.clamp(0, 1) * 255).round() / 255
        err = out - clean
        ly = luma(err)
        if self.n >= self.warmup:
            m = (err ** 2).mean(0)
            self.mse += float(m[CIRCLE].mean())
            self.mse_face += float(m[FACE].mean())
            s = ssim_map(luma(out), luma(clean))
            self.ssim += float(s[CIRCLE].mean())
            self.ssim_face += float(s[FACE].mean())
            self.p999.append(float(ly.abs()[CIRCLE].quantile(0.999)))
            if self.prev_err is not None:
                self.flicker += float((ly - self.prev_err).abs()[CIRCLE].mean())
        self.prev_err = ly
        self.n += 1

    def result(self):
        k = max(1, self.n - self.warmup)
        psnr = lambda mse: 10 * torch.log10(torch.tensor(1.0 / (mse / k))).item()
        return {
            "psnr": psnr(self.mse),
            "psnr_face": psnr(self.mse_face),
            "ssim": self.ssim / k,
            "ssim_face": self.ssim_face / k,
            "flicker": self.flicker / max(1, k - 1) * 255,
            "p999": sum(self.p999) / len(self.p999) * 255,
        }
