#!/usr/bin/env bash
# GitHub-hosted Linux runner only. A fresh AVD and ephemeral smoke key are not publication inputs.
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_OS:-} == Linux ]] || exit 2
apk=${1:?unsigned optimized x86_64 APK required}
[[ -s $apk ]]
image='system-images;android-36;default;x86_64'
# The hosted runner exports ANDROID_HOME, but not necessarily the command-line tools on PATH.
export PATH="${ANDROID_HOME:?Android SDK root required}/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
sdkmanager --sdk_root="$ANDROID_HOME" 'emulator' "$image" 'build-tools;35.0.0'
sudo chmod a+rw /dev/kvm
scratch=$(mktemp -d)
export ANDROID_AVD_HOME="$scratch/avd"
export ANDROID_USER_HOME="$scratch/android"
mkdir -p "$ANDROID_AVD_HOME" "$ANDROID_USER_HOME"
avdmanager create avd -n release-smoke -k "$image" <<< no
serial=emulator-5554
existing=$(adb devices)
if grep -q "^$serial[[:space:]]" <<<"$existing"; then
  echo 'The smoke emulator serial is already in use' >&2
  exit 1
fi
"$ANDROID_HOME/emulator/emulator" -avd release-smoke -port 5554 \
  -no-window -no-snapshot -no-audio -no-boot-anim -gpu swiftshader_indirect \
  >"$scratch/emulator.log" 2>&1 &
emulator_pid=$!
cleanup() {
  rc=$?
  if (( rc != 0 )); then tail -n 100 "$scratch/emulator.log" >&2 || true; fi
  kill "$emulator_pid" 2>/dev/null || true
  wait "$emulator_pid" 2>/dev/null || true
  # The runner cleans the fresh AVD directory; remove only this run's disposable key/APK.
  rm -f -- "$scratch/once.p12" "$scratch/smoke.apk"
}
trap cleanup EXIT
timeout 180 adb -s "$serial" wait-for-device
timeout 120 bash -c 'until [ "$(adb -s "$1" shell getprop sys.boot_completed | tr -d "\r")" = 1 ]; do sleep 2; done' _ "$serial"
adb -s "$serial" shell cmd connectivity airplane-mode enable
adb -s "$serial" shell svc wifi disable
adb -s "$serial" shell svc data disable
adb -s "$serial" shell wm dismiss-keyguard
keytool -genkeypair -keystore "$scratch/once.p12" -storepass disposable -alias smoke \
  -keyalg RSA -keysize 2048 -validity 1 -dname 'CN=Disposable emulator smoke' -noprompt
"$ANDROID_HOME/build-tools/35.0.0/apksigner" sign --ks "$scratch/once.p12" \
  --ks-pass pass:disposable --out "$scratch/smoke.apk" "$apk"
timeout 60 adb -s "$serial" install "$scratch/smoke.apk"
python3 scripts/smoke_android_apk.py --serial "$serial" --disposable-emulator
