#!/usr/bin/env bash
set -euo pipefail

destination=${1:?Provide a destination directory for verified Linux AMD64 tools}
if [[ $(uname -sm) != 'Linux x86_64' ]]; then
    printf '%s\n' 'This installer targets Linux AMD64.' >&2
    exit 2
fi
mkdir -p -- "$destination"
temporary=$(mktemp -d)
trap 'rm -rf -- "$temporary"' EXIT

# Verify each pinned archive or binary before extracting it or making it executable.
fetch() {
    local source=$1 digest=$2 output=$3
    curl --fail --silent --show-error --location --retry 2 --max-time 120 \
        "$source" --output "$temporary/$output"
    printf '%s  %s\n' "$digest" "$temporary/$output" | sha256sum --check
}

fetch https://github.com/google/osv-scanner/releases/download/v2.7.1/osv-scanner_linux_amd64 \
    fb7dab19a8bd9bbe5c3189f09d4b7ee1820c9553a23bac202648a56efd2f6ee8 osv-scanner
fetch https://github.com/aquasecurity/trivy/releases/download/v0.76.2/trivy_0.76.2_Linux-64bit.tar.gz \
    bc0fc726e017b8927a62b2d3531d7a84ee01769daf5c99ed866dced54089fdbf trivy.tar.gz
fetch https://github.com/rhysd/actionlint/releases/download/v1.7.12/actionlint_1.7.12_linux_amd64.tar.gz \
    8aca8db96f1b94770f1b0d72b6dddcb1ebb8123cb3712530b08cc387b349a3d8 actionlint.tar.gz
fetch https://github.com/upx/upx/releases/download/v5.3.1/upx-5.3.1-amd64_linux.tar.xz \
    a559745c9de96101f77cab4a71c396556181b748fcade73e51cc5a6268dcecad upx.tar.xz

tar -xzf "$temporary/trivy.tar.gz" -C "$temporary" trivy
tar -xzf "$temporary/actionlint.tar.gz" -C "$temporary" actionlint
tar -xJf "$temporary/upx.tar.xz" -C "$temporary" upx-5.3.1-amd64_linux/upx
install -m 0755 "$temporary/osv-scanner" "$temporary/trivy" "$temporary/actionlint" \
    "$temporary/upx-5.3.1-amd64_linux/upx" "$destination/"
