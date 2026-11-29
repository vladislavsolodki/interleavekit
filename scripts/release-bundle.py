"""Build, compare, and sign the Maven Central artifacts for a committed revision."""

import argparse
import hashlib
import io
import os
import re
import subprocess
import sys
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile


GROUP_PATH = Path("io/github/vladislavsolodki")
MODULES = ("interleavekit-core", "interleavekit-jdbc", "interleavekit-kafka")
SUFFIXES = (".pom", ".module", ".jar", "-sources.jar", "-javadoc.jar")


def build(source, repository):
    """Stage and verify a release from a fresh source export without task output caches."""
    with ZipFile(io.BytesIO(source)) as archive:
        archive.extractall(repository)
    subprocess.run(
        ["bash", "gradlew", "-PreleaseCandidate", "--dependency-verification=strict",
         "--no-build-cache", "--no-configuration-cache", "verifyPublication"],
        cwd=repository, check=True,
    )
    return repository / "build/verification-repository/release"


def artifacts(repository):
    """Identify the stable version and the artifact paths accepted by Central."""
    group = repository / GROUP_PATH
    versions = {entry.name for entry in (group / MODULES[0]).iterdir() if entry.is_dir()}
    if len(versions) != 1:
        raise ValueError(f"Expected one stable publication version, found {sorted(versions)}")
    version = versions.pop()
    if not re.fullmatch(r"\d+\.\d+\.\d+", version, flags=re.ASCII):
        raise ValueError(f"Expected a stable publication version, got {version}")
    paths = [GROUP_PATH / module / version / f"{module}-{version}{suffix}"
             for module in MODULES for suffix in SUFFIXES]
    return version, paths


def sign(artifact, fingerprint):
    """Create and verify a detached signature from the exact local GnuPG key."""
    signature = artifact.with_name(artifact.name + ".asc")
    subprocess.run(
        ["gpg", "--pinentry-mode", "ask", "--armor", "--local-user", f"{fingerprint}!",
         "--output", signature, "--detach-sign", artifact], check=True,
    )
    status = subprocess.check_output(
        ["gpg", "--batch", "--status-fd", "1", "--verify", signature, artifact], text=True,
    )
    if not any(line.split()[:3] == ["[GNUPG:]", "VALIDSIG", fingerprint]
               for line in status.splitlines()):
        raise ValueError(f"Unexpected signing fingerprint for {artifact.name}")
    return signature


def bundle(root, revision, fingerprint):
    """Export the clean release revision on origin/main and create one verified ZIP."""
    refs = subprocess.check_output(
        ["git", "rev-parse", "HEAD", "refs/remotes/origin/main"], cwd=root, text=True,
    ).splitlines()
    if refs != [revision, revision]:
        raise ValueError("Pass the full commit hash shared by HEAD and the freshly fetched origin/main")
    status = subprocess.check_output(
        ["git", "status", "--porcelain", "--untracked-files=all"], cwd=root, text=True,
    )
    if status:
        raise ValueError("The release worktree must be clean before building the bundle")
    source = subprocess.check_output(["git", "archive", "--format=zip", revision], cwd=root)
    output = root / "build/release"
    output.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(prefix="bundle-", dir=output) as work:
        work = Path(work)
        first = build(source, work / "first")
        second = build(source, work / "second")
        version, paths = artifacts(first)
        if artifacts(second) != (version, paths):
            raise ValueError("The two builds produced different publication coordinates")
        for path in paths:
            if (first / path).read_bytes() != (second / path).read_bytes():
                raise ValueError(f"Publication is not reproducible: {path}")
        print(f"Verified byte-for-byte reproducibility of {len(paths)} artifacts from {revision}", flush=True)

        filename = f"interleavekit-{version}-{revision}.zip"
        destination = output / filename
        if destination.exists():
            raise FileExistsError(f"Bundle already exists: {destination}")
        temporary_zip = work / filename
        with ZipFile(temporary_zip, "x", ZIP_DEFLATED) as archive:
            for path in paths:
                artifact = first / path
                signature = sign(artifact, fingerprint)
                archive.write(artifact, path.as_posix())
                archive.write(signature, path.as_posix() + ".asc")
                data = artifact.read_bytes()
                for algorithm in ("md5", "sha1", "sha256", "sha512"):
                    checksum = hashlib.new(algorithm, data, usedforsecurity=False).hexdigest()
                    archive.writestr(f"{path.as_posix()}.{algorithm}", checksum + "\n")
        os.link(temporary_zip, destination)
        print(f"{hashlib.sha256(destination.read_bytes()).hexdigest()}  {destination}")


def main():
    """Read the full release commit and the public fingerprint of the local signing key."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("revision", help="full commit hash of the checked-out release revision")
    parser.add_argument("signing_key", help="full fingerprint of the local GnuPG signing key")
    args = parser.parse_args()
    fingerprint = args.signing_key.upper()
    if not re.fullmatch(r"[0-9A-F]{40}", fingerprint):
        parser.error("provide the full 40-digit OpenPGP fingerprint")
    try:
        bundle(Path(__file__).resolve().parents[1], args.revision, fingerprint)
    except (OSError, ValueError, subprocess.CalledProcessError) as failure:
        sys.exit(str(failure))


if __name__ == "__main__":
    main()
