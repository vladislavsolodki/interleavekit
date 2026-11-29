"""Extract the digest-verified Ryuk executable for inspection without running it."""

import hashlib
import io
import json
import re
import sys
import tarfile
from pathlib import Path
from urllib import parse, request


REGISTRY = "https://registry-1.docker.io"
REPOSITORY = "testcontainers/ryuk"
MEDIA_TYPES = ", ".join((
    "application/vnd.oci.image.index.v1+json",
    "application/vnd.docker.distribution.manifest.list.v2+json",
    "application/vnd.oci.image.manifest.v1+json",
    "application/vnd.docker.distribution.manifest.v2+json",
))
MAX_BYTES = 32 * 1024 * 1024


def read(url, headers=None):
    """Bound registry responses before parsing remote manifests or layers."""
    query = request.Request(url)
    for key, value in (headers or {}).items():
        query.add_unredirected_header(key, value)
    with request.urlopen(query, timeout=30) as response:
        body = response.read(MAX_BYTES + 1)
    if len(body) > MAX_BYTES:
        raise ValueError("Ryuk registry object exceeds maximum expected size")
    return body


def extract(image, platform, output):
    """Verify the platform manifest and layers, then write only the expected binary."""
    match = re.fullmatch(r"docker\.io/testcontainers/ryuk:[^@]+@(sha256:[0-9a-f]{64})", image)
    if not match:
        raise ValueError("Expected a pinned official Ryuk reference")
    query = parse.urlencode({"service": "registry.docker.io", "scope": f"repository:{REPOSITORY}:pull"})
    registry_token = json.loads(read(f"https://auth.docker.io/token?{query}"))["token"]
    headers = {"Authorization": f"Bearer {registry_token}", "Accept": MEDIA_TYPES}

    def object_bytes(kind, digest):
        if not re.fullmatch(r"sha256:[0-9a-f]{64}", digest):
            raise ValueError("Unsupported Ryuk registry digest")
        data = read(f"{REGISTRY}/v2/{REPOSITORY}/{kind}/{digest}", headers)
        if "sha256:" + hashlib.sha256(data).hexdigest() != digest:
            raise ValueError("Ryuk registry object did not match its digest")
        return data

    manifest = json.loads(object_bytes("manifests", match[1]))
    if "manifests" in manifest:
        system, architecture = platform.split("/")
        candidates = [
            descriptor["digest"] for descriptor in manifest["manifests"]
            if descriptor.get("platform", {}).get("os") == system
            and descriptor["platform"].get("architecture") == architecture
        ]
        if len(candidates) != 1:
            raise ValueError(f"Expected one Ryuk manifest for {platform}")
        manifest = json.loads(object_bytes("manifests", candidates[0]))
    matches = [
        executable
        for layer in manifest["layers"]
        for executable in binary_members(object_bytes("blobs", layer["digest"]))
    ]
    if len(matches) != 1:
        raise ValueError("Expected one Ryuk executable in the pinned image")
    Path(output).write_bytes(matches[0])


def binary_members(layer):
    """Yield only regular, size-bounded Ryuk binaries from a verified image layer."""
    with tarfile.open(fileobj=io.BytesIO(layer)) as filesystem:
        for member in filesystem:
            if not member.isfile() or member.name.removeprefix("./") != "bin/ryuk":
                continue
            if member.size > MAX_BYTES:
                raise ValueError("Ryuk binary exceeds maximum expected size")
            yield filesystem.extractfile(member).read()


if __name__ == "__main__":
    try:
        extract(*sys.argv[1:])
    except (OSError, ValueError, KeyError, tarfile.TarError) as failure:
        sys.exit(f"Ryuk verification failed: {failure}")
