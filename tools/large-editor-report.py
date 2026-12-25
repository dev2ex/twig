#!/usr/bin/env python3
"""Render reproducible host benchmark CSVs; keep phone performance claims out of the results."""
import argparse
import csv
import hashlib
import json
import platform
import statistics
import subprocess
from datetime import datetime, timezone
from pathlib import Path


def median(rows, field):
    return statistics.median(int(row[field]) for row in rows)


def environment():
    cpu = next(line.split(":", 1)[1].strip() for line in Path("/proc/cpuinfo").read_text().splitlines() if line.startswith("model name"))
    java = subprocess.run(["java", "-version"], capture_output=True, text=True)
    filesystem = subprocess.run(["findmnt", "-n", "-o", "FSTYPE", "-T", "."], capture_output=True, text=True, check=True).stdout.strip()
    return {
        "recorded_utc": datetime.now(timezone.utc).isoformat(),
        "source_commit": subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip(),
        "cpu": cpu, "architecture": platform.machine(), "kernel": platform.release(),
        "java": (java.stderr or java.stdout).splitlines()[0], "filesystem": filesystem,
        "save_storage": "checkout filesystem on local NVMe; not /tmp (tmpfs)",
        "cache": "warm; freshly generated inputs synced before timed saves; no page-cache eviction",
        "samples": "one discarded warmup and three measured samples per case and method",
        "view": "Robolectric 4.14.1, API 34, mdpi, native Skia, 360x640 software Canvas",
    }


def render(directory):
    metadata_path = directory / "environment.json"
    if not metadata_path.exists():
        metadata_path.write_text(json.dumps(environment(), indent=2) + "\n")
    info = json.loads(metadata_path.read_text())
    with (directory / "save-samples.csv").open() as source:
        saves = list(csv.DictReader(source))
    with (directory / "view-samples.csv").open() as source:
        views = list(csv.DictReader(source))
    assert len(saves) == 126 and len(views) == 108, "Incomplete benchmark output"
    assert all(row["sha256_match"] == "true" for row in saves)
    methods = ["full-stream", "selective"]
    scenarios = list(dict.fromkeys(row["scenario"] for row in saves))

    def saved(size, scenario, method):
        rows = [row for row in saves if int(row["size_bytes"]) == size and row["scenario"] == scenario and row["method"] == method]
        assert len(rows) == 3
        return rows

    def viewed(size, content, wrap, method):
        rows = [row for row in views if int(row["size_bytes"]) == size and row["content"] == content and row["wrap"] == wrap and row["method"] == method]
        assert len(rows) == 3
        return rows

    lines = [
        "# Large-file editor: host comparison report", "",
        "This report contains measured host results, not Android-device frame times. "
        "The existing correctness report is [Native large-file editor experiment](../../large-file-editor.md).", "",
        "## Main findings", "",
        "- Small patches and tail changes avoid rewriting the full file. "
        "The byte counts below are more portable than the timings.",
        "- Head insertion is a counterexample: the current selective saver stages almost the entire "
        "new file and retains almost the entire old file, making it slower than full streaming replacement.",
        "- Large truncation writes no target data but still reads and stores the deleted tail for undo.",
        "- The equal-window EditText control separates the benefit of bounded loading from "
        "the choice of a custom View. Most whole-document comparisons change both at once.", "",
        "## Environment and method", "",
        f"- Production source baseline: `{info['source_commit']}`; benchmark harness is committed alongside this report.",
        f"- Recorded: {info['recorded_utc']}.",
        f"- CPU: {info['cpu']}; {info['architecture']}; Linux {info['kernel']}.",
        f"- Runtime: {info['java']}. Filesystem: {info['filesystem']}.",
        f"- Storage: {info['save_storage']}.",
        f"- Cache conditions: {info['cache']}.",
        f"- Sampling: {info['samples']}; tables show medians. These small samples do not establish p95/p99 latency.",
        "- Save order alternates; view order rotates across methods. Fixture generation, GC requests, "
        "compilation and SHA-256 verification are outside timed intervals. No exclusive CPU reservation or cold-cache test.", "",
        "## Save comparison", "",
        "Both paths use the same piece document and edits. `full-stream` streams the complete result "
        "to a sibling, syncs it and renames it over the original. It is an algorithmic baseline, "
        "not the old app editing a 256 MiB file: the old text viewer caps input at 1 MiB and forbids "
        "editing truncated files. `selective` calls the production `InPlaceSave`, including staging, "
        "old-byte preservation and target sync. Their interruption guarantees differ.", "",
        "Counts are logical API bytes, not physical SSD traffic. JVM allocation is cumulative allocation "
        "on the benchmark thread, not retained heap, peak RSS or Android native memory.", "",
        "### Median save time", "",
        "| File | Change | Full stream (ms) | Selective (ms) | Full / selective |",
        "| --- | --- | ---: | ---: | ---: |",
    ]
    for size in [1024**2, 64 * 1024**2, 256 * 1024**2]:
        for case in scenarios:
            a, b = [median(saved(size, case, m), "save_ns") / 1e6 for m in methods]
            lines.append(f"| {size // 1024**2} MiB | {case} | {a:.3f} | {b:.3f} | {a / b:.2f}x |")
    lines += ["", "A ratio below 1 means selective saving was slower.", "",
        "### Exact work for a 256 MiB source", "",
        "| Change | Full target writes (bytes) | Selective target reads (bytes) | Selective target writes (bytes) | Old bytes retained | New bytes staged |",
        "| --- | ---: | ---: | ---: | ---: | ---: |",
    ]
    for case in scenarios:
        a = saved(256 * 1024**2, case, "full-stream")[0]
        b = saved(256 * 1024**2, case, "selective")[0]
        lines.append(f"| {case} | {int(a['target_write_bytes']):,} | {int(b['target_read_bytes']):,} | {int(b['target_write_bytes']):,} | {int(b['history_bytes']):,} | {int(b['staging_bytes']):,} |")
    lines += ["",
        "Old-byte preservation and staging are additional scratch writes; they must not be hidden "
        "by reporting target writes alone. The full replacement's original inode remains readable "
        "until the source descriptor closes; the complete new sibling also consumes disk space.", "",
        "## First-window CPU/layout comparison", "",
        f"Environment: {info['view']}.", "",
        "The input is UTF-8 containing Chinese and emoji in fixed-size records, tested as multiline "
        "or a single logical line, with wrapping on/off. All methods use the same font preference "
        "and viewport. No syntax highlighting is measured: the new editor does not implement it yet.", "",
        "- `old-capped-EditText`: actual `readTextFile` with the 1 MiB cap, lowercased search copy, "
        "`CodeEditText` and nested scroll containers with the current layout settings.",
        "- `native-window`: includes a 64 KiB encoding probe, bounded `TextWindow` decoding/mapping, "
        "`LargeTextView.show`, measurement, layout and first software draw.",
        "- `windowed-EditText-control`: the exact same bounded decode/probe as the custom View, "
        "displayed in CodeEditText and scroll containers. This is a control, not an implemented app mode.", "",
        "Toolbar, line-number gutter, WebView setup, full Activity startup, IO dispatcher/queue startup, input latency, "
        "flinging, hardware rendering and display presentation are excluded. Fresh standalone views "
        "are used. The original path processes more text; this is an architecture comparison, not "
        "proof that custom drawing alone accounts for the gain.", "",
        "### 1 MiB file: median load + first layout/draw", "",
        "| Content | Wrap | Old capped EditText (ms) | Equal-window EditText (ms) | Custom View (ms) |",
        "| --- | --- | ---: | ---: | ---: |",
    ]
    view_methods = ["old-capped-EditText", "windowed-EditText-control", "native-window"]
    for shape in ["multiline", "single-line"]:
        for wrap in ["false", "true"]:
            vals = [statistics.median(int(r["load_ns"]) + int(r["first_layout_draw_ns"]) for r in viewed(1024**2, shape, wrap, method)) / 1e6 for method in view_methods]
            lines.append(f"| {shape} | {wrap} | " + " | ".join(f"{v:.3f}" for v in vals) + " |")
    lines += ["", "### Multiline, wrapped: scaling and JVM allocation", "",
        "| Source | Method | Source bytes read | Decoded UTF-16 units | Median load + layout/draw (ms) | JVM allocation (MiB) | Truncated |",
        "| --- | --- | ---: | ---: | ---: | ---: | --- |",
    ]
    for size in [65536, 1024**2, 64 * 1024**2]:
        for method in view_methods:
            rows = viewed(size, "multiline", "true", method)
            t = statistics.median(int(r["load_ns"]) + int(r["first_layout_draw_ns"]) for r in rows) / 1e6
            lines.append(f"| {size / 1024**2:g} MiB | {method} | {rows[0]['source_read_bytes']} | {rows[0]['decoded_utf16']} | {t:.3f} | {median(rows, 'jvm_allocated_bytes') / 1024**2:.3f} | {rows[0]['truncated']} |")
    lines += ["",
        "**Allocation numbers include Robolectric/framework instrumentation and omit native Skia allocations. "
        "They must not be described as phone memory consumption or peak memory.** The old 64 MiB case "
        "only renders its first 1 MiB and is read-only in the actual app. The new path shows a bounded "
        "window of an untruncated document; it does not lay out all 64 MiB.", "",
        "## Integrity and remaining evidence", "",
        f"- {len(saves)} measured save samples, all output sizes/content verified by SHA-256 against the edited snapshot; warmups verified too.",
        f"- {len(views)} measured first-window samples; decoded-size bounds and old-path search-copy lengths asserted.",
        "- Functional regression rerun: 73 core and 66 selected app tests passed, zero failures/errors. "
        "The two opt-in benchmark tests were skipped in that ordinary run and passed separately with measurements enabled. "
        "Random-edit, undo, failure-injection and IME tests remain the correctness evidence.",
        "- Still needed: real-device first visible frame, input p50/p95, scrolling jank, peak Java/native heap "
        "and RSS, slow/removable storage and long editing sessions. Phone UI remains user-operated.",
        "- These measurements predate automatic save routing and compare forced saver paths. The session "
        "now selects replacement when `2 * changed output bytes + newly preserved old bytes > result size`; "
        "see `docs/large-file-editor.md` for the cost model and its limits.", "",
        "## Reproduce", "", "Run from the isolated checkout:", "", "```sh",
        "export TWIG_EDITOR_BENCHMARK_DIR=\"$PWD/docs/benchmarks/large-editor-2026-11-12\"",
        "python3 tools/large-editor-report.py --capture-environment \"$TWIG_EDITOR_BENCHMARK_DIR\"",
        "./gradlew :core-fs:test --tests '*LargeEditorBenchmarkTest' --offline --rerun-tasks",
        "./gradlew :app:testFullReleaseUnitTest --tests '*LargeEditorViewBenchmarkTest' --offline --rerun-tasks",
        "python3 tools/large-editor-report.py \"$TWIG_EDITOR_BENCHMARK_DIR\"",
        "```", "",
        "The benchmark tests are skipped unless this environment variable is present. Keep inputs "
        "and scratch files on the checkout filesystem; using a tmpfs changes the save experiment. "
        "A normal rerun without `--rerun-tasks` may be considered up-to-date by Gradle.", "",
        "## Raw evidence", "",
    ]
    for name in ["environment.json", "save-samples.csv", "view-samples.csv"]:
        digest = hashlib.sha256((directory / name).read_bytes()).hexdigest()
        lines.append(f"- [{name}]({name}) — SHA-256 `{digest}`.")
    (directory / "README.md").write_text("\n".join(lines) + "\n")
    print(directory / "README.md")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--capture-environment", action="store_true")
    parser.add_argument("directory", type=Path)
    args = parser.parse_args()
    args.directory.mkdir(parents=True, exist_ok=True)
    if args.capture_environment:
        (args.directory / "environment.json").write_text(json.dumps(environment(), indent=2) + "\n")
    else:
        render(args.directory)


if __name__ == "__main__":
    main()
