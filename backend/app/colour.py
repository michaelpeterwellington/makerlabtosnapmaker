"""Colour helpers: hex parsing and CIEDE2000 colour difference."""
from __future__ import annotations

import math
import re

_HEX = re.compile(r"^#?([0-9a-fA-F]{6})([0-9a-fA-F]{2})?$")


def norm_hex(value: str | None, default: str = "#FFFFFF") -> str:
    """'#a1b2c3ff', 'A1B2C3', 'a1b2c3FF' -> '#A1B2C3'. Anything unparseable -> default."""
    if not value:
        return default
    m = _HEX.match(value.strip())
    return f"#{m.group(1).upper()}" if m else default


def _lab(hex_colour: str) -> tuple[float, float, float]:
    h = norm_hex(hex_colour)
    r, g, b = (int(h[i:i + 2], 16) / 255 for i in (1, 3, 5))

    def lin(c: float) -> float:
        return c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4

    r, g, b = lin(r), lin(g), lin(b)
    x = (r * 0.4124 + g * 0.3576 + b * 0.1805) / 0.95047
    y = r * 0.2126 + g * 0.7152 + b * 0.0722
    z = (r * 0.0193 + g * 0.1192 + b * 0.9505) / 1.08883

    def f(t: float) -> float:
        return t ** (1 / 3) if t > 0.008856 else 7.787 * t + 16 / 116

    x, y, z = f(x), f(y), f(z)
    return 116 * y - 16, 500 * (x - y), 200 * (y - z)


def delta_e(a: str, b: str) -> float:
    """CIEDE2000 difference between two hex colours (alpha ignored)."""
    L1, a1, b1 = _lab(a)
    L2, a2, b2 = _lab(b)
    rad = math.pi / 180
    C1, C2 = math.hypot(a1, b1), math.hypot(a2, b2)
    Cb = (C1 + C2) / 2
    G = 0.5 * (1 - math.sqrt(Cb ** 7 / (Cb ** 7 + 25 ** 7)))
    a1p, a2p = a1 * (1 + G), a2 * (1 + G)
    C1p, C2p = math.hypot(a1p, b1), math.hypot(a2p, b2)

    def hp(x: float, y: float) -> float:
        if x == 0 and y == 0:
            return 0.0
        h = math.degrees(math.atan2(y, x))
        return h + 360 if h < 0 else h

    h1p, h2p = hp(a1p, b1), hp(a2p, b2)
    dL, dC = L2 - L1, C2p - C1p
    dh = 0.0
    if C1p * C2p != 0:
        dh = h2p - h1p
        if dh > 180:
            dh -= 360
        elif dh < -180:
            dh += 360
    dH = 2 * math.sqrt(C1p * C2p) * math.sin(dh * rad / 2)
    Lb, Cbp = (L1 + L2) / 2, (C1p + C2p) / 2
    hb = h1p + h2p
    if C1p * C2p != 0:
        if abs(h1p - h2p) > 180:
            hb += 360 if (h1p + h2p) < 360 else -360
        hb /= 2
    T = (1 - 0.17 * math.cos((hb - 30) * rad) + 0.24 * math.cos(2 * hb * rad)
         + 0.32 * math.cos((3 * hb + 6) * rad) - 0.20 * math.cos((4 * hb - 63) * rad))
    SL = 1 + 0.015 * (Lb - 50) ** 2 / math.sqrt(20 + (Lb - 50) ** 2)
    SC = 1 + 0.045 * Cbp
    SH = 1 + 0.015 * Cbp * T
    RT = -2 * math.sqrt(Cbp ** 7 / (Cbp ** 7 + 25 ** 7)) * math.sin(60 * math.exp(-(((hb - 275) / 25) ** 2)) * rad)
    return math.sqrt((dL / SL) ** 2 + (dC / SC) ** 2 + (dH / SH) ** 2 + RT * (dC / SC) * (dH / SH))


# Filament-style colour names (shared with the app: android/.../local/Colour.kt).
_NAMES = [
    ("#FFFFFF", "White"), ("#F2F2EE", "Off-white"), ("#C8C8C8", "Light grey"), ("#B8BCC0", "Silver"),
    ("#808080", "Grey"), ("#404040", "Dark grey"), ("#111111", "Black"), ("#C8302A", "Red"),
    ("#7A1A16", "Dark red"), ("#F08CB4", "Pink"), ("#C2307E", "Magenta"), ("#F4852A", "Orange"),
    ("#F2C230", "Yellow"), ("#C9A23A", "Gold"), ("#D9C7A0", "Beige"), ("#6B4423", "Brown"),
    ("#A8D88A", "Light green"), ("#9ACD32", "Lime"), ("#3F8E43", "Green"), ("#2E5F35", "Dark green"),
    ("#6B7F3A", "Olive"), ("#1F8A86", "Teal"), ("#40E0D0", "Turquoise"), ("#00B7EB", "Cyan"),
    ("#7DB7E8", "Light blue"), ("#2557B5", "Blue"), ("#1B2A5A", "Navy"), ("#6E3FA3", "Purple"),
]


def colour_name(hex_colour: str) -> str:
    """A rough human name for a colour, for messages ('Green', 'Dark green')."""
    return min(_NAMES, key=lambda n: delta_e(hex_colour, n[0]))[1]
