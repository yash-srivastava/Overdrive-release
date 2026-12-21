"""Inventory explicit diagnostic boundaries in any public app checkout.

A reference can be a guard, a source or a consumer. This does not establish
runtime coverage. Modules without a direct reference can use shared boundaries.
"""
import argparse
import json
import re
from pathlib import Path


HOOK = re.compile(r"\b(DebugTrace|DebugSessions|WorkTrace|PipelineStats|VehicleTrace)\.")


def inventory(root):
    package = root / "app/src/main/java/com/overdrive/app"
    if not package.is_dir():
        raise ValueError("Missing application source directory")
    for folder in sorted(package.iterdir()):
        if not folder.is_dir() or folder.name == "diagnostics":
            continue
        sites = {}
        for file in sorted(folder.rglob("*")):
            if file.suffix not in (".kt", ".java"):
                continue
            lines = [i for i, line in enumerate(file.read_text(encoding="utf-8").splitlines(), 1)
                     if HOOK.search(line) and not line.strip().startswith(("//", "*", "import "))]
            if lines:
                sites[file.relative_to(package).as_posix()] = lines
        yield dict(module=folder.name, explicit=bool(sites), sites=sites)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("checkout", type=Path, nargs="?", default=Path(__file__).resolve().parents[1])
    for module in inventory(parser.parse_args().checkout):
        print(json.dumps(module))
