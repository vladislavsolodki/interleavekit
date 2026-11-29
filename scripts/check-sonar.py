"""Verify the submitted local SonarQube analysis and project-wide release metrics."""

import json
import os
import sys
from pathlib import Path
from urllib import error, parse, request


PROJECT = "interleavekit"
SERVER = "http://localhost:9002"
REPORT_SERVERS = {SERVER, "http://127.0.0.1:9002"}
METRICS = "violations,security_hotspots,security_hotspots_reviewed,coverage,duplicated_lines_density"


def read_api(path, **parameters):
    """Send authenticated requests to the fixed local server from the environment token."""
    url = f"{SERVER}/api/{path}?{parse.urlencode(parameters)}"
    authenticated = request.Request(url)
    authenticated.add_unredirected_header("Authorization", f"Bearer {os.environ['SONAR_TOKEN']}")
    try:
        with request.urlopen(authenticated, timeout=15) as response:
            return json.load(response)
    except error.HTTPError as failure:
        raise ValueError(f"SonarQube endpoint {path} returned HTTP {failure.code}") from None


def check(report):
    """Bind the result to the submitted task and require the exact passed analysis."""
    report_values = {
        key: value
        for key, separator, value in (line.partition("=") for line in report.read_text().splitlines())
        if separator
    }
    if (
        report_values["projectKey"] != PROJECT
        or report_values["serverUrl"].rstrip("/") not in REPORT_SERVERS
    ):
        raise ValueError("Scanner report belongs to a different SonarQube project or server")
    task = read_api("ce/task", id=report_values["ceTaskId"])["task"]
    if task["status"] != "SUCCESS" or task["componentKey"] != PROJECT:
        raise ValueError("SonarQube did not complete this submission")
    analysis = task["analysisId"]

    def latest():
        return read_api("project_analyses/search", project=PROJECT, ps=1)["analyses"][0]["key"]

    if latest() != analysis:
        raise ValueError("Another SonarQube analysis replaced this submission")
    gate = read_api("qualitygates/project_status", analysisId=analysis)["projectStatus"]
    assigned = read_api("qualitygates/get_by_project", project=PROJECT)["qualityGate"]["name"]
    conditions = read_api("qualitygates/show", name=assigned)["conditions"]
    configured = {
        (condition["metric"], condition["op"], float(condition["error"]))
        for condition in conditions
    }
    required = {
        ("violations", "GT", 0),
        ("security_hotspots_reviewed", "LT", 100),
        ("coverage", "LT", 90),
        ("duplicated_lines_density", "GT", 3),
    }
    component = read_api("measures/component", component=PROJECT, metricKeys=METRICS)["component"]
    if latest() != analysis:
        raise ValueError("SonarQube measures changed during verification")
    values = {measure["metric"]: float(measure["value"]) for measure in component["measures"]}
    print(f"SonarQube analysis {analysis} gate {assigned} {gate['status']} overall {values}")
    if not required.issubset(configured):
        raise ValueError(f"The assigned SonarQube gate {assigned} lacks the required overall-code conditions")
    if (
        gate["status"] != "OK"
        or values["violations"] != 0
        or values["coverage"] < 90
        or values["duplicated_lines_density"] > 3
        or (values["security_hotspots"] != 0 and values["security_hotspots_reviewed"] != 100)
    ):
        raise ValueError("SonarQube did not meet the required overall-code thresholds")


if __name__ == "__main__":
    try:
        check(Path(sys.argv[1]))
    except (IndexError, KeyError, OSError, ValueError) as failure:
        sys.exit(f"SonarQube verification failed: {failure}")
