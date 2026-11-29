#!/usr/bin/env bash
set -euo pipefail

# Remove old reports so an interrupted or failed scanner cannot reuse stale evidence.
results=build/reports/security
mkdir -p "$results"
rm -f "$results/resolved.cdx.json" "$results/osv.json" "$results"/trivy-*.json
failure=0
for tool in osv-scanner trivy upx python3; do
    if ! command -v "$tool" >/dev/null; then
        printf 'Missing required security tool %s. See docs/verification.md.\n' "$tool" >&2
        exit 2
    fi
done

osv-scanner --version
trivy --version
if python3 scripts/security-inventory.py create \
        build/reports/cyclonedx/bom.json "$results/dependency-inventory.json" "$results/resolved.cdx.json"; then
    osv_status=0
    osv-scanner scan source --all-packages --format json --output-file "$results/osv.json" \
        -L "$results/resolved.cdx.json" || osv_status=$?
    if ! python3 scripts/security-inventory.py osv "$results/resolved.cdx.json" "$results/osv.json" || (( osv_status != 0 )); then
        failure=1
    fi
else
    failure=1
fi

case "$(uname -m)" in
    x86_64) platform=linux/amd64 ;;
    aarch64) platform=linux/arm64 ;;
    *) printf '%s\n' 'Unsupported container scan platform' >&2; exit 2 ;;
esac

# Unpack the digest-verified binary for Trivy without running it or extracting its filesystem.
scan_ryuk_executable() (
    image=$1
    report="$results/trivy-ryuk-executable.json"
    temporary=$(mktemp -d build/ryuk-scan.XXXXXXXX) || exit 1
    trap 'rm -rf -- "$temporary"' EXIT
    mkdir -p "$temporary/rootfs/bin" &&
        python3 scripts/ryuk-binary.py "$image" "$platform" "$temporary/packed" &&
        upx -d -o "$temporary/rootfs/bin/ryuk" "$temporary/packed" &&
        chmod 0755 "$temporary/rootfs/bin/ryuk" || exit 1
    binary_status=0
    trivy rootfs --scanners vuln --list-all-pkgs --skip-db-update --skip-java-db-update \
        --timeout 2m --exit-code 10 --format json --output "$report" "$temporary/rootfs" ||
        binary_status=$?
    python3 scripts/security-inventory.py ryuk "$report" "$image" "$binary_status"
)

if trivy image --download-db-only && trivy image --download-java-db-only &&
    trivy version --format json | python3 scripts/security-inventory.py database; then
    declare -A scanned=()
    while IFS="=" read -r key image; do
        if [[ ! $key =~ ^(postgres|kafka|ryuk|tiny)$ || -n ${scanned[$key]:-} ]]; then
            printf 'Unexpected or duplicate test image key %s\n' "$key" >&2
            failure=1
            continue
        fi
        scanned[$key]=1
        if [[ ! $image =~ ^docker\.io/.+:.+@sha256:[0-9a-f]{64}$ ]]; then
            printf 'Invalid image identity for %s\n' "$key" >&2
            failure=1
            continue
        fi
        report="$results/trivy-$key.json"
        scan_status=0
        trivy image --image-src remote --platform "$platform" --scanners vuln --list-all-pkgs \
            --skip-db-update --skip-java-db-update --timeout 5m --exit-code 10 \
            --format json --output "$report" "$image" || scan_status=$?
        if ! python3 scripts/security-inventory.py trivy "$report" "$image" "$platform" "$scan_status"; then
            failure=1
        fi
        if [[ $key == ryuk ]] && ! scan_ryuk_executable "$image"; then
            failure=1
        fi
    done < gradle/test-images.properties
    if (( ${#scanned[@]} != 4 )); then
        printf 'Incomplete test image inventory\n' >&2
        failure=1
    fi
else
    failure=1
fi

if ! python3 scripts/security-inventory.py material gradle/infrastructure-risk.json; then
    failure=1
fi

exit "$failure"
