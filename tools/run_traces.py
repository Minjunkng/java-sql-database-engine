#!/usr/bin/env python3
"""Measure exactly the supplied trace files; never fill in missing traces.

Example: python3 tools/run_traces.py public1.txt public2.txt public3.txt \
    --source instructor --output measurements/provided_trace_results.csv
The source is a caller declaration, not an authentication of file provenance.
"""
import argparse
import csv
import hashlib
import json
from pathlib import Path
import tempfile

from project2_benchmark import ROOT, command


def file_hash(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("files", type=Path, nargs="+", help="Actual trace files to measure")
    parser.add_argument("--source", choices=["instructor", "synthetic", "custom"], default="custom",
                        help="Declared provenance, recorded in every result row")
    parser.add_argument("--frames", type=int, nargs="+", default=[4, 16, 64, 256])
    parser.add_argument("--output", type=Path, default=Path("measurements/provided_trace_results.csv"))
    args = parser.parse_args()
    for path in args.files:
        if not path.is_file():
            parser.error(f"trace file not found: {path}")
    if any(frames < 1 for frames in args.frames):
        parser.error("frame counts must be positive")
    frames_to_run = list(dict.fromkeys(args.frames))
    rows = []
    try:
        with tempfile.TemporaryDirectory(prefix="trace-runs-", dir=ROOT) as temporary:
            for path in args.files:
                digest = file_hash(path)
                for frames in frames_to_run:
                    for policy in ["lru", "clock"]:
                        stats = command("storage", "trace", "--db", temporary, "--file", path.resolve(),
                                        "--frames", frames, "--policy", policy, "--json")[0]
                        accesses = stats["hits"] + stats["misses"]
                        rows.append(dict(declared_source=args.source, trace=path.name, sha256=digest,
                                         frames=frames, policy=policy, hits=stats["hits"],
                                         misses=stats["misses"], evictions=stats["evictions"],
                                         reads=stats["reads"], writes=stats["writes"],
                                         hit_rate=stats["hits"] / accesses if accesses else 0.0))
        args.output.parent.mkdir(parents=True, exist_ok=True)
        with args.output.open("w", newline="", encoding="utf-8") as destination:
            writer = csv.DictWriter(destination, fieldnames=list(rows[0]))
            writer.writeheader()
            writer.writerows(rows)
    except (OSError, RuntimeError, ValueError) as ex:
        parser.exit(1, f"error: {ex}\n")
    print(json.dumps(dict(trace_files=len(args.files), runs=len(rows), declared_source=args.source,
                          output=str(args.output))))


if __name__ == "__main__":
    main()
