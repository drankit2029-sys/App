#!/usr/bin/env bash
set -euo pipefail

APK_PATH="${APK_PATH:-outputs/debug/app-debug.apk}"
TEST_APK_PATH="${TEST_APK_PATH:-outputs/androidTest/debug/app-debug-androidTest.apk}"
DEVICE_ID="${DEVICE_ID:-default}"
UI_WIDTH="${UI_WIDTH:-0}"
UI_HEIGHT="${UI_HEIGHT:-0}"
UI_DENSITY="${UI_DENSITY:-0}"
UI_ORIENTATION="${UI_ORIENTATION:-portrait}"
UI_CLASS="${UI_CLASS:-com.takeone.studio.PlayStoreScreenshotTest}"
UI_ARG="${UI_ARG:-storeScreensDevice}"
APP_PACKAGE="${APP_PACKAGE:-com.takeone.studio.debug}"
TEST_PACKAGE="${TEST_PACKAGE:-${APP_PACKAGE}.test}"
TEST_RUNNER="${TEST_RUNNER:-androidx.test.runner.AndroidJUnitRunner}"

OUT_DIR="store-screens/${DEVICE_ID}"
REMOTE_DIR="/sdcard/Android/data/${APP_PACKAGE}/files/store-screens/${DEVICE_ID}"

if [ ! -f "${APK_PATH}" ]; then
  echo "Error: App APK not found at '${APK_PATH}'" >&2
  exit 1
fi
if [ ! -f "${TEST_APK_PATH}" ]; then
  echo "Error: Test APK not found at '${TEST_APK_PATH}'" >&2
  exit 1
fi

mkdir -p "${OUT_DIR}"

PULL_TMP="$(mktemp -d)"
cleanup() {
  rm -rf "${PULL_TMP}"
}
trap cleanup EXIT

adb wait-for-device
for _ in $(seq 1 60); do
  if [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
    break
  fi
  sleep 1
done

adb shell settings put global stay_on_while_plugged_in 3 || true
adb shell wm dismiss-keyguard || true
adb shell input keyevent 82 || true

if [[ "${UI_WIDTH}" =~ ^[0-9]+$ ]] && [[ "${UI_HEIGHT}" =~ ^[0-9]+$ ]] \
   && [ "${UI_WIDTH}" -gt 0 ] && [ "${UI_HEIGHT}" -gt 0 ]; then
  adb shell wm size "${UI_WIDTH}x${UI_HEIGHT}"
else
  adb shell wm size reset || true
fi

if [[ "${UI_DENSITY}" =~ ^[0-9]+$ ]] && [ "${UI_DENSITY}" -gt 0 ]; then
  adb shell wm density "${UI_DENSITY}"
else
  adb shell wm density reset || true
fi

adb shell settings put system accelerometer_rotation 0 || true
if [ "${UI_ORIENTATION}" = "landscape" ]; then
  adb shell settings put system user_rotation 1 || true
else
  adb shell settings put system user_rotation 0 || true
fi
sleep 2

{
  echo "device_id=${DEVICE_ID}"
  echo "api_level=$(adb shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r')"
  echo "manufacturer=$(adb shell getprop ro.product.manufacturer 2>/dev/null | tr -d '\r')"
  echo "model=$(adb shell getprop ro.product.model 2>/dev/null | tr -d '\r')"
  echo "orientation=${UI_ORIENTATION}"
  echo "wm_size=$(adb shell wm size 2>/dev/null | tr -d '\r' | tr '\n' ' ')"
  echo "wm_density=$(adb shell wm density 2>/dev/null | tr -d '\r' | tr '\n' ' ')"
} > "${OUT_DIR}/device-info.txt"

adb install -r -t -g "${APK_PATH}" || adb install -r -t "${APK_PATH}"
adb install -r -t "${TEST_APK_PATH}"
adb shell pm grant "${APP_PACKAGE}" android.permission.RECORD_AUDIO || true

adb shell rm -rf "${REMOTE_DIR}" || true

set +e
adb shell am instrument -w -r \
  -e class "${UI_CLASS}" \
  -e "${UI_ARG}" "${DEVICE_ID}" \
  "${TEST_PACKAGE}/${TEST_RUNNER}" \
  2>&1 | tee "${OUT_DIR}/instrumentation.txt"
INSTR_EXIT="${PIPESTATUS[0]}"
set -e

if [ "${INSTR_EXIT}" -eq 0 ]; then
  if grep -Eq '(FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed|shortMsg=)' "${OUT_DIR}/instrumentation.txt" \
     || ! grep -Eq 'OK \([0-9]+ tests?\)' "${OUT_DIR}/instrumentation.txt"; then
    INSTR_EXIT=1
  fi
fi

if adb shell "ls -A '${REMOTE_DIR}'" >/dev/null 2>&1; then
  adb pull "${REMOTE_DIR}" "${PULL_TMP}/" || true
  if [ -d "${PULL_TMP}/${DEVICE_ID}" ]; then
    cp -a "${PULL_TMP}/${DEVICE_ID}/." "${OUT_DIR}/"
  fi
fi

PNG_COUNT="$(find "${OUT_DIR}" -type f -name '*.png' | wc -l | tr -d ' ')"
echo "Pulled ${PNG_COUNT} PNG screenshot(s) into ${OUT_DIR}"

if [ "${INSTR_EXIT}" -ne 0 ]; then
  echo "Instrumentation failed (exit=${INSTR_EXIT}); see ${OUT_DIR}/instrumentation.txt" >&2
  exit "${INSTR_EXIT}"
fi

if [ "${PNG_COUNT}" -eq 0 ]; then
  echo "Error: No PNG screenshots were pulled from '${REMOTE_DIR}'" >&2
  exit 1
fi
