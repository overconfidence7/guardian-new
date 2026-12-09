#!/usr/bin/env python3
"""
GM-BASE-007: after `./gradlew assembleDebug` in qa/antigravity/stub-apps, one APK per stand-in
app (eleven), each with the package name its flavor declares in app/build.gradle.kts, read
back from the APK with `aapt2 dump badging`.

  python3 qa/daily/stand_in_apks.py [--stubs qa/antigravity/stub-apps] [--aapt2 PATH]

Exits 1 and says what's wrong on any mismatch. The nightly runs it through junit_step.py.
"""
import argparse
import glob
import os
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def find_aapt2() -> str:
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or ""
    found = sorted(glob.glob(os.path.join(sdk, "build-tools", "*", "aapt2"))) if sdk else []
    if not found:
        sys.exit("aapt2 not found: set ANDROID_HOME or pass --aapt2")
    return found[-1]


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--stubs", default=str(ROOT / "qa/antigravity/stub-apps"))
    ap.add_argument("--aapt2", default="")
    args = ap.parse_args()
    stubs = Path(args.stubs)

    gradle = (stubs / "app/build.gradle.kts").read_text(encoding="utf-8")
    expected = dict(re.findall(r'^\s*"([a-z0-9]+)" to \("([\w.]+)" to "[^"]*"\)', gradle, re.M))
    if len(expected) != 11:
        sys.exit(f"expected eleven stand-in flavors in app/build.gradle.kts, found {len(expected)}: {sorted(expected)}")

    aapt2 = args.aapt2 or find_aapt2()
    apks = sorted((stubs / "app/build/outputs/apk").glob("*/debug/*.apk"))
    problems = []
    if len(apks) != len(expected):
        problems.append(f"{len(apks)} APKs under app/build/outputs/apk, expected {len(expected)}")
    seen = {}
    for apk in apks:
        flavor = apk.parent.parent.name
        out = subprocess.run([aapt2, "dump", "badging", str(apk)], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        m = re.search(r"package: name='([^']+)'", out.stdout)
        package = m.group(1) if m else None
        seen[flavor] = package
        print(f"{flavor}: {apk.name} -> {package}")
        if flavor not in expected:
            problems.append(f"{apk.name}: flavor {flavor} isn't in app/build.gradle.kts")
        elif package != expected[flavor]:
            problems.append(f"{apk.name}: package {package}, expected {expected[flavor]}"
                            + ("" if m else f" (aapt2: {out.stdout.strip()[:200]})"))
    for flavor in sorted(set(expected) - set(seen)):
        problems.append(f"no APK for {flavor} ({expected[flavor]})")
    if problems:
        print("\n".join(problems))
        sys.exit(1)
    print(f"{len(apks)} stand-in APKs, each with its package name")


if __name__ == "__main__":
    main()
