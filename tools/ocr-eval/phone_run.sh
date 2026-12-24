#!/usr/bin/env bash
# Phone run: install the debug + androidTest APKs (in place, app data kept), push the cases, run the
# ML Kit instrumented test, pull the results, import them as a run and print the scoreboard.
#
#   tools/ocr-eval/phone_run.sh            # uses ADB_SERIAL (default ZA222WGJPP)
#
# NEVER use connectedAndroidTest here: it uninstalls the app afterwards and wipes its data. This script
# installs with installDebug / installDebugAndroidTest and never calls adb uninstall / pm clear.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
SERIAL="${ADB_SERIAL:-ZA222WGJPP}"
APP_ID="${APP_ID:-com.gaten}"
DEVDIR="/sdcard/Android/data/$APP_ID/files/ocr_eval"
STAGE="$HERE/.phone-staging"
PY="$HERE/.venv/bin/python"; [ -x "$PY" ] || PY=python3
ADB=(adb -s "$SERIAL")

"${ADB[@]}" get-state >/dev/null || { echo "device $SERIAL not reachable" >&2; exit 1; }
rm -rf "$STAGE"; mkdir -p "$STAGE"
(cd "$HERE" && "$PY" -m ocr_eval stage "$STAGE")

(cd "$REPO" && ./gradlew :app:installDebug :app:installDebugAndroidTest)

"${ADB[@]}" shell "rm -rf $DEVDIR && mkdir -p $DEVDIR"
"${ADB[@]}" push "$STAGE/." "$DEVDIR/" >/dev/null
# The very first ML Kit start after an install can kill the instrumentation process; one retry is enough.
for attempt in 1 2; do
  "${ADB[@]}" shell am instrument -w -e class com.gaten.app.ocr.OcrEvalTest -e evalDir "$DEVDIR" \
    "$APP_ID.test/androidx.test.runner.AndroidJUnitRunner" | tee "$STAGE/instrument.log"
  grep -q "OK (1 test)" "$STAGE/instrument.log" && break
  echo "instrumented run attempt $attempt did not pass" >&2
done
grep -q "OK (1 test)" "$STAGE/instrument.log" || { echo "see $STAGE/instrument.log" >&2; exit 1; }
"${ADB[@]}" pull "$DEVDIR/results.json" "$STAGE/results.json" >/dev/null
(cd "$HERE" && "$PY" -m ocr_eval phone "$STAGE/results.json" && "$PY" -m ocr_eval report)
