"""Validate the build evidence required to accept a candidate."""

import hashlib
import json
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from zipfile import ZipFile


PUBLICATION_GROUP = "io.github.vladislavsolodki"
POM_NAMESPACE = {"m": "http://maven.apache.org/POM/4.0.0"}
JAR_LICENSE = "META-INF/LICENSE"


def require(condition, reason):
    """Reject missing or inconsistent evidence with its diagnostic context."""
    if not condition:
        raise ValueError(reason)


def test_reports(directories):
    """Require a populated and fully passing test report for every requested suite."""
    for directory in directories:
        suites = [ET.parse(path).getroot() for path in sorted(directory.glob("TEST-*.xml"))]
        cases = [case for suite in suites for case in suite.findall("testcase")]
        require(cases, f"No tests reported in {directory}")
        require(
            any(not case.attrib["classname"].endswith(".RuntimeCompatibilityTest") for case in cases),
            f"No library tests reported in {directory}",
        )
        require(
            all(case.find(tag) is None for case in cases for tag in ("failure", "error", "skipped")),
            f"Failed or skipped tests in {directory}",
        )
        print(f"{directory} {len(cases)} passed")


def execution_data(files):
    """Reject missing or empty JaCoCo inputs before generating coverage."""
    require(files, "No execution data supplied")
    for file in files:
        require(file.is_file() and file.stat().st_size > 5, f"Missing execution data {file}")
        with file.open("rb") as stream:
            require(stream.read(3) == b"\x01\xc0\xc0", f"Invalid JaCoCo header in {file}")


def coverage_reports(files):
    """Enforce line and branch thresholds for each module and the aggregate."""
    failed = []
    for file in files:
        root = ET.parse(file).getroot()
        counters = {entry.attrib["type"]: entry.attrib for entry in root.findall("counter")}
        require(root.tag == "report" and root.findall("package"), f"No code reported in {file}")
        require("LINE" in counters, f"Missing line coverage in {file}")
        for metric in ("LINE", "BRANCH"):
            values = counters.get(metric)
            if values is None:
                require(
                    not root.findall(f".//counter[@type='{metric}']"),
                    f"Missing aggregate {metric} counter in {file}",
                )
                print(f"{file} {metric.lower()} does not apply")
                continue
            covered, missed = int(values["covered"]), int(values["missed"])
            total = covered + missed
            require(covered >= 0 and missed >= 0 and total > 0, f"Invalid {metric} counter in {file}")
            print(f"{file} {metric.lower()} {100 * covered / total:.2f}% ({covered}/{total})")
            if covered * 100 < total * 90:
                failed.append(f"{file} {metric.lower()}")
    require(not failed, "Coverage below 90% for " + ", ".join(failed))


def verify_checksums(path):
    """Check publication sidecars against the actual artifact bytes."""
    payload = path.read_bytes()
    for algorithm in ("md5", "sha1", "sha256", "sha512"):
        checksum = path.with_name(f"{path.name}.{algorithm}")
        if algorithm in ("md5", "sha1") or checksum.exists():
            actual = hashlib.new(algorithm, payload, usedforsecurity=False).hexdigest()
            require(checksum.read_text(encoding="ascii").strip() == actual,
                    f"Invalid {algorithm} checksum for {path}")


def verify_pom(path, artifact, version, api, runtime):
    """Check Maven coordinates, release metadata, and dependency scopes."""
    pom = ET.parse(path)
    project_url = "https://github.com/vladislavsolodki/interleavekit"
    fields = {
        "m:groupId": PUBLICATION_GROUP,
        "m:artifactId": artifact,
        "m:version": version,
        "m:name": artifact,
        "m:url": project_url,
        "m:licenses/m:license/m:name": "Apache License, Version 2.0",
        "m:licenses/m:license/m:url": "https://www.apache.org/licenses/LICENSE-2.0.txt",
        "m:scm/m:url": project_url,
        "m:scm/m:connection": f"scm:git:{project_url}.git",
        "m:scm/m:developerConnection": "scm:git:ssh://git@github.com/vladislavsolodki/interleavekit.git",
        "m:developers/m:developer/m:id": "vladislavsolodki",
        "m:developers/m:developer/m:name": "Vladislav Solodki",
        "m:developers/m:developer/m:url": "https://github.com/vladislavsolodki",
    }
    if not version.endswith("-SNAPSHOT"):
        fields["m:scm/m:tag"] = f"v{version}"
    for field, value in fields.items():
        require(pom.findtext(field, namespaces=POM_NAMESPACE) == value,
                f"Invalid POM {field} for {artifact}")
    require(pom.findtext("m:description", "", POM_NAMESPACE).strip(),
            f"Missing POM description for {artifact}")
    dependencies = {}
    for entry in pom.findall("m:dependencies/m:dependency", POM_NAMESPACE):
        key = (entry.findtext("m:groupId", namespaces=POM_NAMESPACE),
               entry.findtext("m:artifactId", namespaces=POM_NAMESPACE))
        dependencies[key] = entry.findtext("m:scope", "compile", POM_NAMESPACE)
        if key[0] == PUBLICATION_GROUP:
            require(entry.findtext("m:version", namespaces=POM_NAMESPACE) == version,
                    f"Wrong InterleaveKit dependency version in {artifact}")
    require(dependencies == {key: "compile" if key in api else "runtime" for key in runtime},
            f"Unexpected POM dependencies or scopes for {artifact}")


def verify_gradle_metadata(path, artifact, version, api, runtime):
    """Check the Gradle API and runtime variants and their Java target."""
    metadata = json.loads(path.read_text())
    component = metadata["component"]
    require((component["group"], component["module"], component["version"])
            == (PUBLICATION_GROUP, artifact, version), f"Wrong Gradle module coordinates for {artifact}")
    for name, expected in (("apiElements", api), ("runtimeElements", runtime)):
        variant = next(item for item in metadata["variants"] if item["name"] == name)
        dependencies = variant.get("dependencies", [])
        actual = {(entry["group"], entry["module"]) for entry in dependencies}
        require(actual == expected, f"Unexpected {name} dependencies for {artifact}")
        require(variant["attributes"]["org.gradle.jvm.version"] == 21,
                f"Wrong JVM target for {artifact}")
        for entry in dependencies:
            if entry["group"] == PUBLICATION_GROUP:
                require(entry["version"]["requires"] == version,
                        f"Wrong Gradle {name} dependency version in {artifact}")


def verify_jars(published_file, artifact):
    """Check sources, generated Javadoc, licenses, and Java 21 class files."""
    with ZipFile(published_file("jar", "sources")) as sources:
        require(any(name.endswith(".java") for name in sources.namelist()),
                f"Missing sources for {artifact}")
        require(JAR_LICENSE in sources.namelist(), f"Missing source license for {artifact}")
    with ZipFile(published_file("jar", "javadoc")) as docs:
        api_pages = {"core": "Scenario", "jdbc": "JdbcAssertions", "kafka": "KafkaOperations"}
        package = artifact.removeprefix("interleavekit-")
        api = f"io/github/vladislavsolodki/interleavekit/{package}"
        pages = {"index.html", f"{api}/package-summary.html", f"{api}/{api_pages[package]}.html"}
        require(pages.issubset(docs.namelist()), f"Missing generated API pages for {artifact}")
        require("guides/core.md" in docs.namelist(), f"Missing API contract for {artifact}")
        require(JAR_LICENSE in docs.namelist(), f"Missing Javadoc license for {artifact}")
    with ZipFile(published_file("jar")) as jar:
        classes = [name for name in jar.namelist() if name.endswith(".class")]
        require(classes, f"Missing bytecode for {artifact}")
        require(all(int.from_bytes(jar.read(name)[6:8], "big") == 65 for name in classes),
                f"Unexpected class version for {artifact}")
        require(JAR_LICENSE in jar.namelist(), f"Missing license for {artifact}")


def publication(repository, version):
    """Check artifact contents, dependency scope, Java level, and release metadata."""
    version = str(version)
    core = (PUBLICATION_GROUP, "interleavekit-core")
    modules = {
        "interleavekit-core": set(),
        "interleavekit-jdbc": {core},
        "interleavekit-kafka": {core, ("org.apache.kafka", "kafka-clients")},
    }
    for artifact, api in modules.items():
        base = repository / Path(*PUBLICATION_GROUP.split(".")) / artifact / version
        versions = {}
        if version.endswith("-SNAPSHOT"):
            snapshots = ET.parse(base / "maven-metadata.xml")
            versions = {
                (entry.findtext("extension"), entry.findtext("classifier", "")): entry.findtext("value")
                for entry in snapshots.findall(".//snapshotVersion")
            }

        def published_file(extension, classifier=""):
            """Resolve a release or timestamped snapshot file and check its checksums."""
            suffix = f"-{classifier}" if classifier else ""
            artifact_version = versions.get((extension, classifier), version)
            path = base / f"{artifact}-{artifact_version}{suffix}.{extension}"
            require(path.is_file(), f"Missing published artifact {path}")
            verify_checksums(path)
            return path

        runtime = api | (
            {("at.yawk.lz4", "lz4-java"), ("org.xerial.snappy", "snappy-java")}
            if artifact == "interleavekit-kafka" else set()
        )
        verify_pom(published_file("pom"), artifact, version, api, runtime)
        verify_gradle_metadata(published_file("module"), artifact, version, api, runtime)
        verify_jars(published_file, artifact)
        print(f"{artifact} publication and Java 21 bytecode verified")


if __name__ == "__main__":
    checks = {
        "tests": test_reports,
        "execution": execution_data,
        "coverage": coverage_reports,
        "publication": lambda args: publication(*args),
    }
    try:
        checks[sys.argv[1]]([Path(value) for value in sys.argv[2:]])
    except (OSError, ValueError, IndexError, KeyError, ET.ParseError) as failure:
        sys.exit(str(failure))
