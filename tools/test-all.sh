#!/usr/bin/env bash
#
# Run the full unit test suite and print one summary line per test task.
#
#   tools/test-all.sh
#   tools/test-all.sh --offline
#
# Full Gradle output goes to build/test-logs/all.log; tool-script tests go to
# build/test-logs/tools.log. Test-result XML is read for pass/fail counts and
# failing test names, so normal runs stay short.
set -euo pipefail

cd "$(dirname "$0")/.."
ROOT=$(pwd)

GRADLE_ARGS=(--console=plain --continue)
while [ "$#" -gt 0 ]; do
  case "$1" in
    --offline) GRADLE_ARGS+=(--offline) ;;
    -h|--help) sed -n '2,/^set -/p' "$0" | sed '$d;s/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown argument: $1 (try --help)" >&2; exit 2 ;;
  esac
  shift
done

say() { printf '\n== %s\n' "$*"; }
die() { printf '\033[31mfatal:\033[0m %s\n' "$*" >&2; exit 1; }

jdk_major() {
  "$1/bin/java" -version 2>&1 | awk -F'"' '/version/ {print $2; exit}' | cut -d. -f1
}

JDK=
CANDIDATES=()
[ -z "${TWIG_JAVA_HOME:-}" ] || CANDIDATES+=("$TWIG_JAVA_HOME")
[ -z "${JAVA_HOME:-}" ] || CANDIDATES+=("$JAVA_HOME")
while IFS= read -r candidate; do
  [ -n "$candidate" ] && CANDIDATES+=("$candidate")
done < <(ls -d /usr/lib/jvm/*21* 2>/dev/null || true)
if command -v java >/dev/null 2>&1; then
  java_real=$(readlink -f "$(command -v java)")
  CANDIDATES+=("$(dirname "$(dirname "$java_real")")")
fi
for candidate in "${CANDIDATES[@]}"; do
  if [ -x "$candidate/bin/java" ] && [ "$(jdk_major "$candidate")" = 21 ]; then
    JDK=$candidate
    break
  fi
done
[ -n "$JDK" ] || die 'no JDK 21 found; set TWIG_JAVA_HOME'

mapfile -t MODULES < <(sed -n 's/^include(":\(.*\)")$/\1/p' settings.gradle.kts)
[ "${#MODULES[@]}" -gt 0 ] || die 'could not read modules from settings.gradle.kts'
TASKS=()
for module in "${MODULES[@]}"; do
  [[ "$module" =~ ^[A-Za-z0-9_-]+$ ]] || die "unsupported module name: $module"
  [ "$module" = app ] && continue
  TASKS+=(":$module:test")
done
TASKS+=(:app:testFullReleaseUnitTest)

LOG_DIR="$ROOT/build/test-logs"
mkdir -p "$LOG_DIR"
GRADLE_LOG="$LOG_DIR/all.log"
TOOLS_LOG="$LOG_DIR/tools.log"

# Drop previous result XML so every test task actually runs; compiled classes
# stay up to date.
for module in "${MODULES[@]}"; do
  if [ "$module" = app ]; then
    rm -rf "$ROOT/app/build/test-results/testFullReleaseUnitTest"
  else
    rm -rf "$ROOT/$module/build/test-results"
  fi
done

say "Running unit tests"
GRADLE_EXIT=0
JAVA_HOME="$JDK" ./gradlew "${GRADLE_ARGS[@]}" "${TASKS[@]}" > "$GRADLE_LOG" 2>&1 || GRADLE_EXIT=$?

TOOLS_EXIT=0
( cd "$ROOT/tools" && PYTHONDONTWRITEBYTECODE=1 python3 -m unittest test_release test_preview ) > "$TOOLS_LOG" 2>&1 || TOOLS_EXIT=$?

set +e
python3 - "$ROOT" "$GRADLE_EXIT" "$TOOLS_EXIT" "${MODULES[@]}" <<'PY'
import glob
import os
import sys
import xml.etree.ElementTree as ET

root, gradle_exit, tools_exit = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
modules = sys.argv[4:]
failed_any = False


def summarize(label, directories):
    global failed_any
    tests = failures = errors = skipped = 0
    failing = []
    seen = False
    for directory in directories:
        for path in sorted(glob.glob(os.path.join(directory, "*.xml"))):
            seen = True
            try:
                suite = ET.parse(path).getroot()
            except ET.ParseError:
                continue
            tests += int(suite.attrib.get("tests", 0))
            failures += int(suite.attrib.get("failures", 0))
            errors += int(suite.attrib.get("errors", 0))
            skipped += int(suite.attrib.get("skipped", 0))
            for case in suite.iter("testcase"):
                for child in case:
                    if child.tag in ("failure", "error"):
                        detail = (child.text or "").strip().splitlines()
                        first = detail[0] if detail else ""
                        failing.append(f"{case.attrib.get('name', '?')} — {first}")
    if not seen:
        print(f"  skip {label} (no test results)")
        return
    status = "ok  " if not failures and not errors else "FAIL"
    if failures or errors:
        failed_any = True
    extra = []
    if failures:
        extra.append(f"{failures} failed")
    if errors:
        extra.append(f"{errors} errors")
    if skipped:
        extra.append(f"{skipped} skipped")
    suffix = f", {', '.join(extra)}" if extra else ""
    print(f"  {status} {label} ({tests} tests{suffix})")
    for item in failing:
        print(f"       {item}")


for module in modules:
    if module == "app":
        summarize(
            "app:testFullReleaseUnitTest",
            [os.path.join(root, "app/build/test-results/testFullReleaseUnitTest")],
        )
        continue
    directories = sorted(
        d for d in glob.glob(os.path.join(root, module, "build/test-results/*")) if os.path.isdir(d)
    )
    if directories:
        summarize(f"{module}:test", directories)
    else:
        print(f"  skip {module}:test (no test results)")

if os.path.exists(os.path.join(root, "build/test-logs/tools.log")):
    text = open(
        os.path.join(root, "build/test-logs/tools.log"), encoding="utf-8", errors="replace"
    ).read()
    ran = ""
    for line in text.splitlines():
        if line.startswith("Ran ") and " test" in line:
            ran = line
    if tools_exit == 0:
        print(f"  ok   tools:test_release+test_preview ({ran or 'passed'})")
    else:
        failed_any = True
        print(f"  FAIL tools:test_release+test_preview ({ran or 'failed'})")
        for line in text.splitlines():
            if line.startswith("FAIL:") or line.startswith("ERROR:"):
                print(f"       {line}")

if gradle_exit:
    failed_any = True
    print(f"  gradle exited {gradle_exit}; see build/test-logs/all.log")
sys.exit(1 if failed_any else 0)
PY
SUMMARY_EXIT=$?
set -e
if [ "$GRADLE_EXIT" -ne 0 ] || [ "$TOOLS_EXIT" -ne 0 ] || [ "$SUMMARY_EXIT" -ne 0 ]; then
  echo "  logs: build/test-logs/all.log, build/test-logs/tools.log"
  exit 1
fi
echo "  all tests passed"
