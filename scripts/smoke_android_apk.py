#!/usr/bin/env python3
"""Cold-start an already installed, optimized APK in an owned, disposable emulator.

Never installs, signs, clears data, or selects a default adb device. Caller owns the
emulator and must install the desired package into its fresh data directory first.
"""
import argparse
import re
import subprocess
import time
import uuid


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--adb', default='adb')
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.leejlredstar.redefinencm.kmp',
                        choices=('com.leejlredstar.redefinencm.kmp', 'com.leejlredstar.redefinencm.kmp.debug'))
    parser.add_argument('--disposable-emulator', action='store_true', required=True)
    args = parser.parse_args()
    if not re.fullmatch(r'emulator-[0-9]+', args.serial):
        parser.error('A dedicated emulator serial is required')

    def adb(*command, timeout=15):
        return subprocess.check_output([args.adb, '-s', args.serial, *command], text=True,
                                       timeout=timeout, stderr=subprocess.STDOUT).strip()

    if adb('shell', 'getprop', 'ro.kernel.qemu') != '1':
        raise SystemExit('Target is not an emulator')
    pkg = args.package
    launcher = f'{pkg}/com.leejlredstar.redefinencm.kmp.MainActivity'
    if not adb('shell', 'pm', 'path', pkg).startswith('package:'):
        raise SystemExit('The smoke APK is not installed on the selected emulator')
    adb('shell', 'am', 'force-stop', pkg)
    # Tag the observation boundary with a fresh ASCII token; no device time-zone parsing,
    # shell-quoting ambiguity, or request to clear the emulator's logs.
    boundary = uuid.uuid4().hex
    adb('shell', 'log', '-t', 'RedefineSmoke', boundary)
    started = adb('shell', 'am', 'start', '-W', '-n', launcher, timeout=35)
    if not re.search(r'^Status: ok$', started, re.M):
        raise SystemExit(started)

    def logs():
        log = adb('logcat', '-b', 'main', '-b', 'system', '-b', 'crash', '-d', '-s',
                  'RedefineSmoke:I', 'ActivityTaskManager:I', 'AndroidRuntime:E')
        _, found, after = log.partition(boundary)
        if not found:
            raise SystemExit('Disposable emulator log boundary is missing')
        return after

    def check_log(log):
        if re.search(r'^.*Process: ' + re.escape(pkg) + r', PID: ', log, re.M):
            raise SystemExit('Android runtime crash in smoke APK:\n' + log)

    deadline = time.monotonic() + 35
    while time.monotonic() < deadline:
        log = logs()
        check_log(log)
        if re.search(r'Fully drawn ' + re.escape(pkg) + r'/[^: ]+', log):
            break
        time.sleep(1)
    else:
        raise SystemExit('The successful startup content never reported fully drawn:\n' + log)

    # Account/permission prompts are not exercised. Confirm the process survives the first frames.
    time.sleep(3)
    check_log(logs())
    pid = adb('shell', 'pidof', pkg)
    if not pid.isdigit():
        raise SystemExit('APK did not leave exactly one live application process')
    print(f'Cold-start smoke: {pkg} fully drawn, process {pid} alive')


if __name__ == '__main__':
    main()
