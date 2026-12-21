"""Fit SDR 3D LUTs offline. Requires numpy, scipy and Pillow, never run by the APK build.

Usage: python tools/fit_video_filters.py path/to/references.zip
The APK contains only sampled color transforms, no source images.
"""
import argparse
import io
from pathlib import Path
import zipfile

import numpy as np
from PIL import Image
from scipy import sparse
from scipy.sparse.linalg import cg


N = 17
LOOKS = {6707: "crimson", 6719: "silver", 6739: "ember", 6743: "dusk",
         6751: "amber", 6765: "mist"}
DEST = Path(__file__).resolve().parents[1] / "app/src/main/assets/grades"


def samples(archive, name, rows, cols):
    with Image.open(io.BytesIO(archive.read(name))) as image:
        if image.size != (2560, 1578):
            raise ValueError("Expected the original, aligned 2560 x 1578 captures")
        return np.asarray(image.convert("RGB"))[rows, cols].astype(float) / 255


def interpolation(rgb):
    """Map samples to their eight cube corners, red varying fastest (.cube order)."""
    pos = rgb * (N - 1)
    base = np.minimum(pos.astype(int), N - 2)
    frac = pos - base
    index = base @ [1, N, N*N]
    columns, weights = [], []
    for corner in range(8):
        bits = np.array([corner & 1, (corner >> 1) & 1, corner >> 2])
        columns.append(index + bits @ [1, N, N*N])
        weights.append(np.prod(np.where(bits, frac, 1 - frac), axis=1))
    return sparse.csr_matrix((np.stack(weights, 1).ravel(), np.stack(columns, 1).ravel(),
                              np.arange(len(rgb) + 1) * 8), shape=(len(rgb), N**3))


def prior(name, rgb):
    """Conservative extrapolation for colors missing from the single landscape."""
    y = (rgb @ [.26, .64, .10])[:, None]
    if name == "silver":
        return np.repeat(y, 3, axis=1)
    if name == "crimson":
        red = np.maximum(0, rgb[:, :1] - rgb[:, 1:].max(axis=1, keepdims=True))
        return 1.12*y - .08 + red * [.72, -.42, -.25]
    if name == "ember":
        return .76*rgb + .24*y + (1-y)*[-.04, .01, .04] + y*[.07, -.06, -.10]
    if name == "dusk":
        return (.8*rgb + .2*y)*[.84, .85, 1.18] + [.012, .01, .05]
    if name == "amber":
        return (.75*rgb + .25*y)*[1.04, .91, .83] - .10
    return (.7*rgb + .3*y)*[.8, .75, .68] + [.22, .26, .33]


def fit(name, design, target, penalty, cube):
    # Iteratively downweight displaced blades of grass, particles and highlights.
    # Penalize curvature and drift from the prior in sparsely sampled regions.
    baseline = np.clip(prior(name, cube), 0, 1)
    residual = target - design @ baseline
    delta = np.zeros_like(baseline)
    weights = np.ones(len(target))
    for _ in range(4):
        weighted = design.T @ sparse.diags(weights)
        lhs = (weighted @ design + penalty).tocsr()
        rhs = weighted @ residual
        precondition = sparse.diags(1 / lhs.diagonal())
        for channel in range(3):
            solution, status = cg(lhs, rhs[:, channel], x0=delta[:, channel],
                                  M=precondition, rtol=1e-6)
            if status:
                raise RuntimeError(f"Solver did not converge: {status}")
            delta[:, channel] = solution
        error = np.abs(design @ delta - residual).mean(axis=1)
        weights = np.minimum(1, (6/255) / np.maximum(error, 1e-6))
    result = baseline + delta
    if name == "silver":
        result[:] = result.mean(axis=1, keepdims=True)
    return np.rint(np.clip(result, 0, 1)*255).astype(np.uint8)


def main(path):
    # Ignore the white border and share footer. Hold out whole tiles, not random
    # neighbors of training pixels, to check the fit across different objects.
    rows, cols = np.mgrid[16:1416:4, 16:2544:4].reshape(2, -1)
    test = (rows//80 + 3*(cols//80)) % 7 == 0
    cube = np.indices((N, N, N))[::-1].reshape(3, -1).T / (N - 1)
    d = sparse.csr_matrix(np.diff(np.eye(N), n=2, axis=0))
    curvature = sparse.kronsum(sparse.kronsum(d.T @ d, d.T @ d), d.T @ d)
    penalty = 1.5 * curvature + .26 * sparse.eye(N**3)
    DEST.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(path) as archive:
        raw = samples(archive, "raw.png", rows, cols)
        train, check = interpolation(raw[~test]), interpolation(raw[test])
        for number, name in LOOKS.items():
            target = samples(archive, f"ENDFIELD_SHARE_179786{number}.png", rows, cols)
            lut = fit(name, train, target[~test], penalty, cube)
            error = np.abs(check @ lut.astype(float) - target[test]*255)
            original = np.abs(raw[test] - target[test])*255
            print(f"{name}: held-out RGB MAE {original.mean():.2f} -> {error.mean():.2f} / 255")
            (DEST / f"{name}.rgb").write_bytes(lut.tobytes())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    main(parser.parse_args().archive)
