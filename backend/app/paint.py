"""Codec for colour painting in 3MF files (`paint_color` / `slic3rpe:mmu_segmentation`).

The value is a TriangleSelector tree serialised as hex and read from the END of the string.
Each node is one nibble: the low 2 bits are the number of split sides (0 = leaf). A split node
with n sides has n + 1 children, written after it. A leaf's state is nibble >> 2; if that is 3,
the next nibble + 3 is the state. State 0 = unpainted (the object's own filament), state k =
filament k (1-based). Written independently from the format description.
"""
from __future__ import annotations


def _nibbles(s: str) -> list[int]:
    return [int(c, 16) for c in reversed(s.strip())]


def states(s: str) -> set[int]:
    """All leaf states in a paint string."""
    nib, pos, out = _nibbles(s), 0, set()
    n = len(nib)

    while pos < n:
        stack = 1
        while stack and pos < n:
            code = nib[pos]
            pos += 1
            stack -= 1
            sides = code & 0b11
            if sides:
                stack += sides + 1
            else:
                st = code >> 2
                if st == 3:
                    st = nib[pos] + 3 if pos < n else 3
                    pos += 1
                out.add(st)
    return out


def remap(s: str, mapping: dict[int, int]) -> str:
    """Rewrite leaf states with mapping (state -> state). State 0 is never changed."""
    nib, pos, out = _nibbles(s), 0, []
    n = len(nib)

    def emit(st: int) -> None:
        if st < 3:
            out.append(st << 2)
        else:
            out.append(0b1100)
            out.append(st - 3)

    while pos < n:
        stack = 1
        while stack and pos < n:
            code = nib[pos]
            pos += 1
            stack -= 1
            sides = code & 0b11
            if sides:
                out.append(code)
                stack += sides + 1
            else:
                st = code >> 2
                if st == 3:
                    st = nib[pos] + 3 if pos < n else 3
                    pos += 1
                emit(mapping.get(st, st) if st else 0)
    return "".join("%X" % v for v in reversed(out))
