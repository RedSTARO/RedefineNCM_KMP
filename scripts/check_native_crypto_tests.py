#!/usr/bin/env python3
"""Fail CI if a green Gradle task did not run the shared provider vectors on this target."""

import sys
from pathlib import Path
from xml.etree import ElementTree as ET


def check(directory: Path) -> None:
    # Lower bounds, so adding vectors needs no corresponding CI edit. Count distinct tests,
    # not copies of a suite or its summary; missing/skipped suites must not pass this gate.
    expected = {"NcmCryptoPrimitiveTest": 9, "NcmProtocolCryptoTest": 8}
    cases = {suite: set() for suite in expected}
    for report in directory.glob("TEST-*.xml"):
        for case in ET.parse(report).iter("testcase"):
            suite = case.get("classname", "").split(".")[-1]
            if suite not in expected:
                continue
            name = case.attrib["name"]
            if any(case.find(tag) is not None for tag in ("skipped", "failure", "error")):
                raise SystemExit(f"{directory.name}: {suite}.{name} did not pass")
            cases[suite].add(name)
    for suite, minimum in expected.items():
        if len(cases[suite]) < minimum:
            raise SystemExit(f"{directory.name}: found {len(cases[suite])} passing {suite} cases, expected at least {minimum}")
        print(f"{directory.name}: {len(cases[suite])} passing {suite} cases")


if __name__ == "__main__":
    check(Path(sys.argv[1]))
