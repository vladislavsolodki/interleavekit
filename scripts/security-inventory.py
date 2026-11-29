"""Reconcile dependency inventory and fail closed on incomplete security evidence."""

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import unquote


def coordinates(purl):
    """Parse a Maven package identity for matching inventory and scanner records."""
    match = re.fullmatch(r"pkg:maven/([^/]+)/([^@]+)@([^?#]+)(?:\?.*)?", purl)
    if not match:
        raise ValueError(f"Invalid Maven package identifier {purl}")
    return tuple(unquote(value) for value in match.groups())


def create_inventory(bom_path, inventory_path, output):
    """Cross-check the SBOM and add resolved dependencies from test and build scopes."""
    bom = json.loads(bom_path.read_text())
    if bom.get("bomFormat") != "CycloneDX":
        raise ValueError("The aggregate Gradle SBOM is not CycloneDX")
    raw_inventory = json.loads(inventory_path.read_text())
    if not raw_inventory or not raw_inventory.get("::buildscript-classpath"):
        raise ValueError("Missing build plugin inventory")
    by_coordinate = {}
    for config, package_urls in raw_inventory.items():
        for purl in package_urls:
            by_coordinate.setdefault(coordinates(purl), (purl, set()))[1].add(config)
    direct = {
        coordinates(component["purl"]): component for component in bom["components"]
        if component.get("purl", "").startswith("pkg:maven/")
    }
    scoped = {
        coordinate for coordinate, (_, configs) in by_coordinate.items()
        if any(config.rsplit(":", 1)[-1] in (
            "compileClasspath", "runtimeClasspath", "testCompileClasspath", "testRuntimeClasspath",
            "integrationTestCompileClasspath", "integrationTestRuntimeClasspath") for config in configs)
    }
    if not scoped or not scoped.issubset(direct):
        missing = ", ".join(":".join(item) for item in sorted(scoped - direct))
        raise ValueError(f"Gradle SBOM is missing resolved classpath packages: {missing}")
    components = []
    for coordinate, (purl, configurations) in sorted(by_coordinate.items()):
        group, name, version = coordinate
        components.append({
            "type": "library",
            "group": group,
            "name": name,
            "version": version,
            "purl": purl,
            "properties": [
                {"name": "interleavekit:gradle:configuration", "value": name}
                for name in sorted(configurations)
            ],
        })
    inventory_bom = {
        "bomFormat": "CycloneDX",
        "specVersion": "1.6",
        "version": 1,
        "components": components,
    }
    output.write_text(json.dumps(inventory_bom, indent=2) + "\n")
    print(f"Verified {len(scoped)} Gradle classpath packages and {len(components)} total Maven packages")


def check_osv(sbom, report):
    """Require results for the exact Maven inventory and reject Java advisories."""
    expected = {coordinates(item["purl"]) for item in json.loads(sbom.read_text())["components"]}
    result = json.loads(report.read_text())
    observed = set()
    vulnerabilities = set()
    for source in result["results"] or []:
        for entry in source["packages"]:
            package = entry["package"]
            group, artifact = package["name"].split(":", 1)
            observed.add((group, artifact, package["version"]))
            vulnerabilities.update(
                (f"{group}:{artifact}@{package['version']}", vulnerability["id"])
                for vulnerability in entry.get("vulnerabilities", [])
            )
    if expected != observed:
        raise ValueError(f"OSV-Scanner package coverage mismatch: expected {len(expected)}, observed {len(observed)}")
    for component, advisory in sorted(vulnerabilities):
        print(f"{component} {advisory}")
    print(f"OSV-Scanner {len(observed)} packages, {len(vulnerabilities)} findings")
    return not vulnerabilities


def check_trivy(report, image, platform, scan_status):
    """Validate the scanned image identity, platform, and expected package inventories."""
    result = json.loads(report.read_text())
    if result.get("ArtifactName") != image or result.get("ArtifactType") != "container_image":
        raise ValueError("Trivy report identity does not match the pinned image")
    metadata = result["Metadata"]
    digest = image.rsplit("@", 1)[1]
    if not any(entry.endswith(f"@{digest}") for entry in metadata["RepoDigests"]):
        raise ValueError(f"Trivy report does not establish the pinned digest for {image}")
    identity = metadata["ImageConfig"]
    if f"{identity['os']}/{identity['architecture']}" != platform:
        raise ValueError(f"Trivy report has the wrong platform for {image}")
    targets = result.get("Results", [])
    if not targets and image.startswith("docker.io/testcontainers/ryuk:") and scan_status == 0:
        print(f"{image} requires the separate unpacked executable report")
        return
    populated = [target for target in targets if target.get("Packages")]
    if image.startswith("docker.io/apache/kafka:") and not any(
        target.get("Type") == "jar" for target in populated
    ):
        raise ValueError("Missing Kafka broker JAR inventory")
    if image.startswith("docker.io/library/postgres:") and not any(
        target.get("Type") == "gobinary" and target.get("Target") == "usr/local/bin/gosu"
        for target in populated
    ):
        raise ValueError("Missing PostgreSQL startup binary inventory")
    if not image.startswith("docker.io/testcontainers/ryuk:") and not any(
        target.get("Class") == "os-pkgs" for target in populated
    ):
        raise ValueError(f"Missing OS inventory for {image}")
    check_trivy_findings(targets, image, scan_status)


def check_ryuk(report, image, scan_status):
    """Require a separate package scan of the unpacked Ryuk executable."""
    result = json.loads(report.read_text())
    targets = [
        target for target in result["Results"]
        if target["Target"] == "bin/ryuk" and target["Type"] == "gobinary"
    ]
    check_trivy_findings(targets, image, scan_status)


def check_trivy_findings(targets, identity, scan_status):
    """Report upstream advisories and require the scanner exit status to match the evidence."""
    if not targets or not any(target.get("Packages") for target in targets):
        raise ValueError(f"Trivy report is missing package inventory for {identity}")
    findings = [
        (item["VulnerabilityID"], item["PkgName"], item["InstalledVersion"],
         item["Severity"], item.get("FixedVersion") or "unpublished")
        for target in targets for item in target.get("Vulnerabilities") or []
    ]
    if scan_status != (10 if findings else 0):
        raise ValueError(f"Trivy status {scan_status} does not match the report for {identity}")
    for advisory, package, version, severity, fix in sorted(set(findings)):
        print(f"{advisory} {package}@{version} {severity} fixed: {fix}")
    unique = len({item[0] for item in findings})
    print(f"{identity}: {len(findings)} upstream finding records, {unique} unique advisories")


def check_material_risks(path):
    """Reject confirmed infrastructure risks in the project's execution context."""
    risk_register = json.loads(path.read_text())
    blockers = risk_register["blockers"]
    if not isinstance(blockers, list):
        raise ValueError("Invalid material infrastructure risk register")
    for blocker in blockers:
        print(f"Material infrastructure blocker {blocker['id']}: {blocker['evidence']}")
    if blockers:
        raise ValueError("Material infrastructure risks block verification")


def check_databases(report):
    """Require current vulnerability databases before accepting any image report."""
    data = json.load(report)
    now = datetime.now(timezone.utc)
    for key in ("VulnerabilityDB", "JavaDB"):
        database = data[key]
        available = datetime.fromisoformat(database["NextUpdate"])
        updated = datetime.fromisoformat(database["UpdatedAt"])
        if not (updated <= now < available):
            raise ValueError(f"Trivy {key} database freshness could not be verified")
        print(f"Trivy {key} updated {updated.isoformat()}")


if __name__ == "__main__":
    mode = sys.argv[1]
    try:
        if mode == "create":
            create_inventory(*map(Path, sys.argv[2:]))
        elif mode == "osv":
            sys.exit(0 if check_osv(*map(Path, sys.argv[2:])) else 1)
        elif mode == "database":
            check_databases(sys.stdin)
        elif mode == "material":
            check_material_risks(Path(sys.argv[2]))
        elif mode == "ryuk":
            check_ryuk(Path(sys.argv[2]), sys.argv[3], int(sys.argv[4]))
        elif mode == "trivy":
            check_trivy(Path(sys.argv[2]), sys.argv[3], sys.argv[4], int(sys.argv[5]))
        else:
            raise ValueError(f"Unknown security report mode {mode}")
    except (KeyError, OSError, TypeError, ValueError) as failure:
        sys.exit(str(failure))
