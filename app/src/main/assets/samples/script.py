"""Counts lines of code."""

from __future__ import annotations

import sys
from dataclasses import dataclass
from pathlib import Path

SKIP = {".git", "node_modules", "target"}


@dataclass(frozen=True)
class Total:
    files: int = 0
    lines: int = 0

    def add(self, path: Path) -> Total:
        with path.open(encoding="utf-8", errors="replace") as source:
            return Total(self.files + 1, self.lines + sum(1 for _ in source))


def walk(root: Path):
    for path in sorted(root.iterdir()):
        if path.name in SKIP:
            continue
        if path.is_dir():
            yield from walk(path)
        elif path.suffix == ".py":
            yield path


if __name__ == "__main__":
    total = Total()
    for file in walk(Path(sys.argv[1] if len(sys.argv) > 1 else ".")):
        total = total.add(file)
    print(f"{total.files} files, {total.lines:,} lines")
