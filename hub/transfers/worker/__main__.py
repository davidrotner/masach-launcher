"""Manual diagnostic entrypoint: ``python3 -m hub.transfers.worker probe``."""

from __future__ import annotations

import json
import sys

from .sandbox import run_probe


def main(argv: list[str]) -> int:
    if argv != ["probe"]:
        return 2
    try:
        proof = run_probe()
    except RuntimeError:
        return 1
    sys.stdout.write(json.dumps(proof, sort_keys=True, separators=(",", ":")) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
