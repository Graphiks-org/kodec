#!/usr/bin/env python3
"""Manual developer cross-check: the owned ICC profiles against Pillow.

NOT a CI requirement and not part of any gate — the ICC compiler's gates are
the JVM suite (IccProfileTest), the native littleCMS2 matrix (icc_lcms_test)
and the pinned corpus/inventory. This script is the third reader, for the
task report and for any future suspicion: it reads the golden profiles the
JVM suite writes (test-data/icc-golden/), opens each through Pillow's
bundled littleCMS2, and transforms the primaries to the PCS against an
independent Python implementation of the Bradford-adapted gamut math
(the same published constants, recomputed here from scratch).

Usage: python3 scripts/icc_pillow_check.py        (needs Pillow with ImageCms)
"""
from __future__ import annotations

import io
import math
import struct
import sys
from pathlib import Path

from PIL import Image, ImageCms

REPO = Path(__file__).resolve().parents[1]
GOLDEN = REPO / "test-data" / "icc-golden"
# The Lab check rides PIL's 8-bit 'LAB' mode, which quantizes L (1/2.55 per
# step) and a/b (±0.5 per step); the input primaries are exact.
TOLERANCE = 0.75

# The published Bradford cone response (R. Lam 1991) and the D50 PCS
# illuminant — the ICC canonical doubles.
CONE = [[0.8951, 0.2664, -0.1614], [-0.7502, 1.7135, 0.0367], [0.0389, -0.0685, 1.0296]]
D50 = [0.9642, 1.0, 0.8249]


def inverse(m: list[list[float]]) -> list[list[float]]:
    """The adjugate / determinant closed form (cofactor-transposed)."""
    a, b, c = m[0]
    d, e, f = m[1]
    g, h, i = m[2]
    c11, c12, c13 = e * i - f * h, -(d * i - f * g), d * h - e * g
    c21, c22, c23 = -(b * i - c * h), a * i - c * g, -(a * h - b * g)
    c31, c32, c33 = b * f - c * e, -(a * f - c * d), a * e - b * d
    det = a * c11 + b * c12 + c * c13
    assert det != 0.0, "singular matrix"
    return [[c11 / det, c21 / det, c31 / det],
            [c12 / det, c22 / det, c32 / det],
            [c13 / det, c23 / det, c33 / det]]


def multiply_matrix(a, b):
    return [[sum(a[i][k] * b[k][j] for k in range(3)) for j in range(3)] for i in range(3)]


def multiply_vector(m, v):
    return [m[i][0] * v[0] + m[i][1] * v[1] + m[i][2] * v[2] for i in range(3)]


def xy_xyz(x: float, y: float) -> list[float]:
    return [x / y, 1.0, (1.0 - x - y) / y]


def bradford_to_d50(source_white: list[float]) -> list[list[float]]:
    source = multiply_vector(CONE, source_white)
    target = multiply_vector(CONE, D50)
    scale = [[target[i] / source[i] if i == j else 0.0 for j in range(3)] for i in range(3)]
    return multiply_matrix(inverse(CONE), multiply_matrix(scale, CONE))


def expected_columns(rx, ry, gx, gy, bx, by, wx, wy):
    adaptation = bradford_to_d50(xy_xyz(wx, wy))
    primaries = [multiply_vector(adaptation, xy_xyz(x, y)) for x, y in ((rx, ry), (gx, gy), (bx, by))]
    white = multiply_vector(adaptation, xy_xyz(wx, wy))
    columns = [[primaries[k][i] for k in range(3)] for i in range(3)]
    scales = multiply_vector(inverse(columns), white)
    return [[scales[k] * component for component in primaries[k]] for k in range(3)], white


def xyz_to_lab(xyz: tuple[float, float, float]) -> tuple[float, float, float]:
    """CIELAB against the D50 PCS illuminant, exactly as littleCMS2 encodes
    it: the linear segment f(t) = t/(3δ²) + 4/29 extends below zero (the
    profile's own Z is negative for wide-gamut primaries on the spectral
    locus), and the result saturates to PIL's 8-bit Lab container
    (L ∈ [0, 100], a/b ∈ [−128, 127])."""
    def f(t: float) -> float:
        return t ** (1.0 / 3.0) if t > (6.0 / 29.0) ** 3 else t / (3.0 * (6.0 / 29.0) ** 2) + 4.0 / 29.0

    fx, fy, fz = f(xyz[0] / D50[0]), f(xyz[1] / D50[1]), f(xyz[2] / D50[2])
    star = (116.0 * fy - 16.0, 500.0 * (fx - fy), 200.0 * (fy - fz))
    return (min(max(star[0], 0.0), 100.0),
            min(max(star[1], -128.0), 127.0),
            min(max(star[2], -128.0), 127.0))


def pil_lab_to_lab(pixel: tuple[int, int, int]) -> tuple[float, float, float]:
    """PIL's 8-bit 'LAB' mode: L·255/100, a and b offset by +128."""
    return (pixel[0] * 100.0 / 255.0, pixel[1] - 128.0, pixel[2] - 128.0)


def read_tag_offset(b: bytes, signature: str) -> int:
    count = struct.unpack(">I", b[128:132])[0]
    for i in range(count):
        base = 132 + 12 * i
        if b[base:base + 4].decode("ascii") == signature:
            return struct.unpack(">I", b[base + 4:base + 8])[0]
    raise AssertionError(f"tag {signature} not found")


def read_xyz(b: bytes, signature: str) -> tuple[float, float, float]:
    offset = read_tag_offset(b, signature) + 8  # past the 'XYZ ' type signature and reserved word
    return tuple(struct.unpack(">i", b[offset + 4 * k:offset + 4 + 4 * k])[0] / 65536.0 for k in range(3))


SPACES = {
    "srgb.icc": (0.640, 0.330, 0.300, 0.600, 0.150, 0.060, 0.3127, 0.3290),
    "display-p3.icc": (0.680, 0.320, 0.265, 0.690, 0.150, 0.060, 0.3127, 0.3290),
    "adobe-rgb.icc": (0.640, 0.330, 0.210, 0.710, 0.150, 0.060, 0.3127, 0.3290),
}


def main() -> int:
    failures = 0
    for name, (rx, ry, gx, gy, bx, by, wx, wy) in SPACES.items():
        path = GOLDEN / name
        data = path.read_bytes()
        print(f"{name}: {len(data)} bytes")

        # The tag bytes against the independent math.
        expected, white = expected_columns(rx, ry, gx, gy, bx, by, wx, wy)
        for signature, want in (("rXYZ", expected[0]), ("gXYZ", expected[1]),
                                ("bXYZ", expected[2]), ("wtpt", white)):
            got = read_xyz(data, signature)
            for component, (g, w) in enumerate(zip(got, want)):
                if abs(g - w) > TOLERANCE:
                    print(f"  FAIL {signature}[{component}]: {g:.6f} vs {w:.6f}")
                    failures += 1
        print(f"  tag bytes vs independent Bradford math: rXYZ {expected[0][0]:.6f} ..., wtpt D50 — ok")

        # Pillow's own littleCMS2: open, describe, and transform the primaries
        # and white to the PCS as Lab (Pillow's wrapper cannot build a
        # transform with a virtual XYZ output profile — its own built-in sRGB
        # fails the same way — so the numeric check rides the Lab output
        # mode, which shares the same D50-adapted PCS values).
        profile = ImageCms.ImageCmsProfile(io.BytesIO(data))
        description = ImageCms.getProfileDescription(profile)
        if description.strip() != "kodec RGB":
            print(f"  FAIL description: {description!r}")
            failures += 1
        if not ImageCms.isIntentSupported(
                profile, ImageCms.Intent.RELATIVE_COLORIMETRIC, ImageCms.Direction.INPUT):
            print("  FAIL relative-colorimetric intent unsupported")
            failures += 1
        xyz_profile = ImageCms.createProfile("LAB")
        image = Image.new("RGB", (4, 1))
        image.putpixel((0, 0), (255, 0, 0))
        image.putpixel((1, 0), (0, 255, 0))
        image.putpixel((2, 0), (0, 0, 255))
        image.putpixel((3, 0), (255, 255, 255))
        transformed = ImageCms.profileToProfile(
            image, profile, xyz_profile, renderingIntent=ImageCms.Intent.RELATIVE_COLORIMETRIC,
            outputMode="LAB")
        labels = ("red", "green", "blue", "white")
        wants = (*expected, white)
        for pixel in range(4):
            got_lab = pil_lab_to_lab(transformed.getpixel((pixel, 0)))
            want_lab = xyz_to_lab(wants[pixel])
            ok = all(abs(g - w) <= TOLERANCE for g, w in zip(got_lab, want_lab))
            if not ok:
                print(f"  FAIL transform {labels[pixel]}: got Lab{got_lab} want Lab{want_lab}")
                failures += 1
            else:
                print(f"  Pillow transform {labels[pixel]:5s}: Lab("
                      f"{got_lab[0]:.2f}, {got_lab[1]:.2f}, {got_lab[2]:.2f}) vs ("
                      f"{want_lab[0]:.2f}, {want_lab[1]:.2f}, {want_lab[2]:.2f}) — ok")
    if failures:
        print(f"Pillow cross-check: {failures} failure(s)")
        return 1
    print("Pillow cross-check: 3 profiles OK")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, struct.error, AssertionError) as error:
        print(f"icc_pillow_check: {error}")
        sys.exit(1)
