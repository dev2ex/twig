#!/usr/bin/env bash
#
# Verify that a clean rebuild matches the F-Droid reproducible-build recipe.
#
#   tools/check-reproducibility.sh
#   tools/check-reproducibility.sh --ref v1.19.1 --offline
#   tools/check-reproducibility.sh --keep
#
# Builds the libre release twice from fresh git checkouts:
#   reference  full tree, signed with keystore.properties, release.sh flags
#   fdroid     fs-archive-rar removed and references stripped (the recipe),
#              no keystore, built as unsigned from app/
# Then compares the unsigned APK content with apksigcopier and runs
# tools/verify-apk.py on the reference. Full logs go to build/repro-logs/.
set -euo pipefail

cd "$(dirname "$0")/.."
ROOT=$(pwd)
REF=
OFFLINE=0
KEEP=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    --ref)
      [ "$#" -ge 2 ] || { echo '--ref needs a commit or tag' >&2; exit 2; }
      REF=$2; shift ;;
    --offline) OFFLINE=1 ;;
    --keep) KEEP=1 ;;
    -h|--help) sed -n '2,/^set -/p' "$0" | sed '$d;s/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown argument: $1 (try --help)" >&2; exit 2 ;;
  esac
  shift
done

say() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
die() {
  printf '\033[31mfatal:\033[0m %s\n' "$*" >&2
  KEEP=1
  exit 1
}

SOURCE=${REF:-HEAD}
if [ -z "$REF" ] && [ -n "$(git status --porcelain)" ]; then
  die 'working tree is dirty; commit first or pass --ref'
fi
COMMIT=$(git rev-parse --verify "${SOURCE}^{commit}") || die "cannot resolve $SOURCE"
[ -f "$ROOT/keystore.properties" ] || die 'keystore.properties is required for the signed reference APK'

JDK=${TWIG_JAVA_HOME:-}
[ -n "$JDK" ] || JDK=$(ls -d /usr/lib/jvm/*21* 2>/dev/null | head -1 || true)
[ -n "$JDK" ] && [ -x "$JDK/bin/java" ] || die 'no JDK 21 found; set TWIG_JAVA_HOME'

SDK_DIR=
if [ -f "$ROOT/local.properties" ]; then
  SDK_DIR=$(sed -n 's/^sdk\.dir=//p' "$ROOT/local.properties" | head -1)
fi
[ -n "$SDK_DIR" ] || SDK_DIR=${ANDROID_HOME:-}
[ -n "$SDK_DIR" ] || die 'could not determine the Android SDK path; set ANDROID_HOME'
export ANDROID_HOME="$SDK_DIR"

BUILD_TOOLS=${TWIG_BUILD_TOOLS:-36.1.0}
TOOLS_DIR="$SDK_DIR/build-tools/$BUILD_TOOLS"
[ -x "$TOOLS_DIR/apksigner" ] || die "apksigner not found at $TOOLS_DIR"
export PATH="$TOOLS_DIR:$PATH"

LOG_DIR="$ROOT/build/repro-logs"
mkdir -p "$LOG_DIR"
GRADLE_ARGS=(--no-build-cache --no-configuration-cache --rerun-tasks -Pkotlin.incremental=false --console=plain)
[ "$OFFLINE" -eq 0 ] || GRADLE_ARGS+=(--offline)

CHECKOUTS="$ROOT/build/repro-checkouts"
mkdir -p "$CHECKOUTS"
REF_DIR=$(mktemp -d "$CHECKOUTS/reference.XXXXXX")
SIM_DIR=$(mktemp -d "$CHECKOUTS/fdroid.XXXXXX")
cleanup() {
  local status=$?
  if [ "$status" -ne 0 ]; then KEEP=1; fi
  if [ "$KEEP" -eq 0 ]; then
    rm -rf "$REF_DIR" "$SIM_DIR"
  else
    echo "  reference checkout: $REF_DIR"
    echo "  fdroid checkout:    $SIM_DIR"
  fi
}
trap cleanup EXIT

for dir in "$REF_DIR" "$SIM_DIR"; do
  git clone --quiet --shared --no-checkout "$ROOT" "$dir"
  git -C "$dir" checkout --quiet --detach "$COMMIT"
done

VERSION_NAME=$(grep -oP '^\s*versionName = "\K[^"]+' "$REF_DIR/app/build.gradle.kts")
VERSION_CODE=$(grep -oP '^\s*versionCode = \K\d+' "$REF_DIR/app/build.gradle.kts")
[ -n "$VERSION_NAME" ] && [ -n "$VERSION_CODE" ] || die 'could not read the version from app/build.gradle.kts'

# Reference: this is what tools/release.sh would publish.
[ ! -f "$ROOT/local.properties" ] || ln -s "$ROOT/local.properties" "$REF_DIR/local.properties"
ln -s "$ROOT/keystore.properties" "$REF_DIR/keystore.properties"

# F-Droid recipe: see docs/lessons/rar-and-fdroid.md.
rm -rf "$SIM_DIR/fs-archive-rar"
sed -i '/fs-archive-rar/d' "$SIM_DIR/app/build.gradle.kts" "$SIM_DIR/settings.gradle.kts"
printf 'sdk.dir=%s\n' "$SDK_DIR" > "$SIM_DIR/local.properties"
cp "$SIM_DIR/local.properties" "$SIM_DIR/app/local.properties"

say "Checking reproducibility"
echo "  commit  $COMMIT"
echo "  version $VERSION_NAME ($VERSION_CODE)"
echo "  jdk     $JDK"

echo "  building signed reference..."
( cd "$REF_DIR" && JAVA_HOME="$JDK" ./gradlew clean :app:assembleLibreRelease "${GRADLE_ARGS[@]}" ) \
  > "$LOG_DIR/reference.log" 2>&1 || die 'reference build failed; see build/repro-logs/reference.log'

echo "  building F-Droid recipe (unsigned)..."
( cd "$SIM_DIR/app" && JAVA_HOME="$JDK" ../gradlew assembleLibreRelease "${GRADLE_ARGS[@]}" ) \
  > "$LOG_DIR/fdroid.log" 2>&1 || die 'F-Droid recipe build failed; see build/repro-logs/fdroid.log'

REF_APK="$REF_DIR/app/build/outputs/apk/libre/release/app-libre-release.apk"
SIM_APK="$SIM_DIR/app/build/outputs/apk/libre/release/app-libre-release-unsigned.apk"
[ -f "$REF_APK" ] || die "reference APK missing: $REF_APK"
[ -f "$SIM_APK" ] || die "F-Droid recipe APK missing: $SIM_APK"

NFS_VERIFY=()
if grep -q '^val nfsEnabled =' "$REF_DIR/app/build.gradle.kts"; then
  NFS_VERIFY+=(--all-nfs)
elif grep -q '^val fullNfs =' "$REF_DIR/app/build.gradle.kts"; then
  NFS_VERIFY+=(--full-nfs)
fi
python3 "$ROOT/tools/verify-apk.py" --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  "${NFS_VERIFY[@]}" "$REF_APK" > "$LOG_DIR/verify-apk.log" 2>&1 \
  || die 'reference APK verification failed; see build/repro-logs/verify-apk.log'

APKSIGCOPIER=${APKSIGCOPIER:-}
if [ -z "$APKSIGCOPIER" ]; then
  if command -v apksigcopier >/dev/null 2>&1; then
    APKSIGCOPIER=$(command -v apksigcopier)
  else
    VENV="$ROOT/build/tools-venv"
    if [ ! -x "$VENV/bin/apksigcopier" ]; then
      python3 -m venv "$VENV" >/dev/null 2>&1 || die 'apksigcopier is not installed and a venv could not be created'
      "$VENV/bin/pip" install --quiet apksigcopier >/dev/null 2>&1 \
        || die 'could not install apksigcopier into build/tools-venv'
    fi
    APKSIGCOPIER="$VENV/bin/apksigcopier"
  fi
fi

"$APKSIGCOPIER" compare --unsigned "$REF_APK" "$SIM_APK" > "$LOG_DIR/compare.log" 2>&1 \
  || die 'APKs differ (unsigned); see build/repro-logs/compare.log'

SIM_SHA=$(sha256sum "$SIM_APK" | cut -d' ' -f1)
echo "  compare OK (unsigned content matches)"
echo "  verify  OK (tools/verify-apk.py)"
echo "  sha256  $SIM_SHA"
echo "  logs    build/repro-logs/"
