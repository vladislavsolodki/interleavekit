"""Compare the published Java surface against the reviewed stable API baseline."""

import difflib
import subprocess
import sys
from pathlib import Path
from zipfile import ZipFile


def signatures(javap, jars):
    """Extract public declarations with descriptors from the built class archives."""
    entries = []
    for jar in jars:
        with ZipFile(jar) as archive:
            names = sorted(name[:-6].replace("/", ".") for name in archive.namelist()
                           if name.endswith(".class") and not name.startswith("META-INF/"))
        output = subprocess.check_output(
            [javap, "-public", "-s", "-classpath", str(jar), *names], text=True)
        for block in output.split('Compiled from "'):
            lines = block.splitlines()[1:]
            if lines and lines[0].startswith("public "):
                entries.extend(lines)
                entries.append("")
    return "\n".join(entries) + "\n"


if __name__ == "__main__":
    mode, baseline, javap, *artifacts = sys.argv[1:]
    path = Path(baseline)
    actual = signatures(javap, map(Path, artifacts))
    if mode == "capture":
        path.write_text(actual, encoding="utf-8")
    elif mode == "verify":
        expected = path.read_text(encoding="utf-8")
        if expected != actual:
            sys.stdout.writelines(difflib.unified_diff(
                expected.splitlines(keepends=True), actual.splitlines(keepends=True),
                fromfile=str(path), tofile="current API"))
            sys.exit("Public API differs from the reviewed baseline")
        print("Public Java signatures and binary descriptors match the 1.0.0 baseline")
    else:
        sys.exit(f"Unknown API baseline mode: {mode}")
