"""Extract the public observations from an independent consumer lab report."""

import argparse
import json
from pathlib import Path


def summarize(raw):
    """Keep measurements and provenance while dropping the raw environment and replay payload."""
    observed = raw["observations"]
    reservation = observed["reservation"]
    exploration = observed["exploration"]
    timing = observed["timing"]
    return {
        "scope": raw["scope"],
        "sourceFingerprint": raw["sourceFingerprint"],
        "artifacts": raw["artifacts"],
        "testCounts": raw["testCounts"],
        "environment": {key: raw["environment"][key] for key in (
            "java", "springBoot", "postgresServerVersionNum", "kafkaImage")},
        "reservation": {
            key: reservation[key] for key in (
                "initialAvailable", "defectiveOrders", "correctedOrders", "invariant")
        } | {"checkpoints": [{key: event[key] for key in ("kind", "actor", "checkpoint")}
                             for event in reservation["trace"] if event["checkpoint"]]},
        "orderMatrix": observed["order-matrix"],
        "paymentMatrix": observed["payment-matrix"],
        "redelivery": observed["redelivery"],
        "outboxRelay": observed["outbox-relay"],
        "idempotencyCancellation": observed["idempotency-cancellation"],
        "duplicatePayments": observed["duplicate-payments"],
        "exploration": {key: value for key, value in exploration.items() if key != "plan"},
        "metrics": raw["metrics"],
        "timing": {"warmupPerStyle": timing["warmupPerStyle"]} | {
            style: {key: timing[style][key] for key in ("unit", "trials", "median", "p95")}
            for style in ("manual", "interleavekit")},
    }


def main():
    """Write a reviewable JSON summary to the caller-selected output path."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    data = summarize(json.loads(args.report.read_text(encoding="utf-8")))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(data, indent=2, sort_keys=True) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
