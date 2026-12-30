#!/usr/bin/env python3
"""
Host-side checks for the daily device run: the cases that need adb from outside the
emulator (reboots, reinstalls, killing the app, Doze) and the manifest audit, which
reads the built APK. Writes JUnit XML so qa/daily/report.py can fold the results in
with every other suite.

  python3 qa/daily/device_checks.py --apk app-debug.apk --shrunk-apk app-benchmark.apk --out results/

Runs against whatever emulator `adb` sees. Each check is independent: a failure is
recorded and the next check starts from a fresh install of the app. Every check installs
the debug APK except the memory budget (GM-PERF-007), which measures the shrunk
`benchmark` build (release's R8 and resource shrinking under debug's package name).
"""
from __future__ import annotations

import argparse
import contextlib
import hashlib
import json
import os
import re
import shutil
import signal
import struct
import subprocess
import sys
import time
import traceback
import urllib.request
import xml.etree.ElementTree as ET
import zlib
from pathlib import Path

PKG = "app.guardianmode.debug"
SERVICE = f"{PKG}/app.guardianmode.protection.GuardianService"
UNKNOWN = "5559998888"
CHASE = "com.chase.sig.android"
NOTES = "org.guardianqa.notes"
REPO = Path(__file__).resolve().parents[2]

measurements: dict[str, str] = {}


class CheckFailed(AssertionError):
    pass


class CheckSkipped(Exception):
    """The check can't apply on this Android level (recorded as skipped, with the reason)."""


def check(cond: bool, message: str) -> None:
    if not cond:
        raise CheckFailed(message)


# ---------------------------------------------------------------- adb helpers

def adb(*args: str, timeout: int = 120, ok: bool = True) -> str:
    # errors="replace": a dumpsys or logcat can carry a stray non-UTF-8 byte (API 36,
    # 2026-12-07: "can't decode byte 0xc0" failed two checks that only read text from it).
    res = subprocess.run(["adb", *args], capture_output=True, text=True, errors="replace", timeout=timeout)
    if ok and res.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {res.stderr.strip() or res.stdout.strip()}")
    return res.stdout


def sh(command: str, timeout: int = 60) -> str:
    return adb("shell", command, timeout=timeout, ok=False)


def wait_for_boot(timeout: int = 300) -> float:
    """Waits for the boot to finish, then 5 s more. Returns the host time at which
    sys.boot_completed was first seen, so timings can start from the boot itself."""
    adb("wait-for-device", timeout=timeout)
    end = time.time() + timeout
    while time.time() < end:
        if sh("getprop sys.boot_completed").strip() == "1":
            completed = time.time()
            time.sleep(5)
            return completed
        time.sleep(2)
    raise CheckFailed("emulator didn't finish booting")


def boot_id() -> str:
    """Changes on every boot of the phone."""
    return sh("cat /proc/sys/kernel/random/boot_id").strip()


def reboot(trigger=None) -> float:
    """Reboots the phone and waits for the boot to finish. Fails if the phone didn't really
    reboot: `adb reboot` can return without rebooting, and a check that then finds Guardian
    running would pass without testing anything. Returns when boot_completed was seen.
    [trigger], when given, starts the reboot instead of `adb reboot` (the power menu)."""
    before = boot_id()
    if sdk() < 30:
        # Android 10 writes package state (an app's stopped flag, the preferred home app)
        # about 10 s after it changes and drops a pending write on shutdown; Android 11 added
        # the flush. Rebooting sooner after fresh_app boots into a Guardian that is stopped
        # again (so it never gets BOOT_COMPLETED) behind the home chooser: BOOT-API29 on
        # 2026-10-27. A phone isn't set up and restarted inside 10 s, so wait it out.
        time.sleep(15)
    # The phone's log across the reboot, so an emulator that dies on it shows how far the
    # shutdown got (and whether it began at all).
    global reboot_log
    reboot_log = Path("reboot-logcat.txt")
    capture = subprocess.Popen(["adb", "logcat", "-v", "time", "-T", "1"], stdout=reboot_log.open("w"), stderr=subprocess.STDOUT)
    if trigger is None:
        adb("reboot", ok=False)
    else:
        trigger()
    time.sleep(10)
    try:
        completed = wait_for_boot(240)
    except subprocess.TimeoutExpired:
        # The phone never came back to adb. On the CI emulator that is the emulator process
        # dying on the reboot (gone from `adb devices`: the 10-30 and both 10-31 API 36 branch
        # runs, and 11-01's daily run), not Guardian, so start it again: a cold boot is still a
        # boot of the phone.
        relaunch_emulator("didn't come back from a reboot")
        completed = wait_for_boot(600)
    finally:
        capture.kill()
    after = boot_id()
    check(after != "" and after != before, f"the phone didn't reboot (boot id {before!r} before, {after!r} after)")
    return completed


# The emulator's AVD name, read before any check so a lost emulator can be started again.
avd_name = ""
# Set once the emulator couldn't be started again: every later check is skipped with this reason.
emulator_gone = ""
reboot_log: Path | None = None
EMULATOR_OPTIONS = ["-no-window", "-gpu", "swiftshader_indirect", "-noaudio", "-no-boot-anim", "-camera-back", "none"]  # as android-emulator.yml


def emulator_binary() -> str:
    sdk_root = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or ""
    return str(Path(sdk_root) / "emulator" / "emulator") if sdk_root else (shutil.which("emulator") or "emulator")


def run_quietly(cmd: list[str] | str, timeout: int = 30) -> str:
    """A command's output, or "" when it fails or doesn't finish in time."""
    try:
        res = subprocess.run(cmd, shell=isinstance(cmd, str), capture_output=True, text=True, errors="replace", timeout=timeout)
        return res.stdout.strip()
    except (subprocess.TimeoutExpired, OSError):
        return ""


def find_avd_name() -> str:
    """The running emulator's AVD name. android-emulator.yml names the AVD and passes the name
    in GUARDIAN_AVD; failing that, the emulator console (`adb emu avd name`, which printed
    nothing on 11-01's API 36 run, so the emulator lost on a reboot couldn't be started
    again), then the only AVD `emulator -list-avds` knows."""
    name = os.environ.get("GUARDIAN_AVD", "").strip()
    if name:
        print(f"emulator AVD: {name} (from the workflow)")
        return name
    said = run_quietly(["adb", "emu", "avd", "name"])
    name = next((line.strip() for line in said.splitlines() if line.strip() and line.strip() not in ("OK",) and not line.startswith("KO")), "")
    if name:
        print(f"emulator AVD: {name} (from the emulator console)")
        return name
    avds = [line.strip() for line in run_quietly([emulator_binary(), "-list-avds"]).splitlines() if line.strip() and " " not in line.strip()]
    if len(avds) == 1:
        print(f"emulator AVD: {avds[0]} (the only one emulator -list-avds knows)")
        return avds[0]
    print(f"emulator AVD: unknown (console said {said[:120]!r}; -list-avds said {avds})")
    return ""


def host_diagnostics() -> str:
    """What the CI machine and the emulator looked like: memory, disk, the kernel's messages
    about killed or crashed processes (and whether its log could be read at all), emulator
    processes and crash reports, the emulator's version, and the phone's last log lines
    before a reboot."""
    def run(cmd: str) -> str:
        try:
            return subprocess.run(cmd, shell=True, capture_output=True, text=True, errors="replace", timeout=20).stdout.strip()
        except subprocess.TimeoutExpired:
            return "timed out"
    kernel_lines = run("sudo -n dmesg 2>/dev/null | wc -l")
    kernel = run('sudo -n dmesg 2>/dev/null | grep -iE "out of memory|killed process|segfault|traps:|general protection|qemu|emulator" | tail -3')
    crashes = run("find /tmp ~/.android -maxdepth 4 \\( -name '*.dmp' -o -name 'emu-crash*' \\) -mmin -240 2>/dev/null | head -4 | tr '\\n' ' '")
    phone_log = ""
    if reboot_log is not None and reboot_log.exists():
        lines = [line for line in reboot_log.read_text(errors="replace").splitlines() if line.strip()]
        phone_log = " / ".join(line[:160] for line in lines[-5:])
    return (f"mem: {run('free -m | sed -n 2p')}; disk: {run('df -h . | tail -1')}; "
            f"kernel ({kernel_lines or '?'} lines readable): {kernel or 'nothing about it'}; "
            f"emulator processes: {run('ps -eo pid,rss,args | grep [q]emu-system | cut -c1-120') or 'none'}; "
            f"crash reports: {crashes or 'none'}; emulator: {run(f'{emulator_binary()} -version 2>/dev/null | head -1') or '?'}; "
            f"adb: {run('adb devices | tail -n +2 | tr -s \"\\n\" \" \"')}; "
            f"phone's last log lines before the reboot: {phone_log or 'none'}")


def relaunch_emulator(why: str) -> None:
    """Starts the emulator again after it died or stopped answering, cold (no snapshot),
    with the options the workflow starts it with. Says so in an annotation and the
    measurements, with what the machine looked like, so a lost emulator is never silent."""
    diag = host_diagnostics()
    print(f"::warning title=device-host emulator::the emulator {why}; starting it again. {diag[:3000]}")
    measurements[f"Emulator {why}, started again"] = diag[:900]
    check(avd_name != "", f"the emulator {why} and its AVD name wasn't known, so it can't be started again ({diag})")
    subprocess.run(["pkill", "-9", "-f", "qemu-system"], capture_output=True)
    time.sleep(3)
    subprocess.run(["adb", "kill-server"], capture_output=True, timeout=20)
    log = open("emulator-relaunch.log", "w")  # noqa: SIM115 - the emulator outlives this function
    subprocess.Popen([emulator_binary(), "-avd", avd_name, "-port", "5554", *EMULATOR_OPTIONS, "-no-snapshot-load", "-no-snapshot-save"],
                     stdout=log, stderr=subprocess.STDOUT, start_new_session=True)


def emulator_answers() -> bool:
    """The emulator answers adb and Android's package service answers too. On 11-04 (API 29,
    twice) the package service died during a stand-in's `pm install` while `adb shell true`
    still worked, and every later pm command hung or failed with "Broken pipe"."""
    try:
        res = subprocess.run(["adb", "shell", "pm path android"], capture_output=True, text=True, errors="replace", timeout=30)
        return res.returncode == 0 and "package:" in res.stdout
    except subprocess.TimeoutExpired:
        return False


def ensure_emulator() -> None:
    """Before each check: the emulator answers adb, or is started again cold. After the
    11-01 API 29 suite hung, the emulator answered nothing and all 13 checks failed one by
    one on a 60 s adb timeout; on the API 36 run, the check after a lost reboot failed on
    "device not found". Now such a run restarts the emulator once, or reports one failure."""
    global emulator_gone
    if emulator_answers():
        return
    try:
        relaunch_emulator("wasn't answering adb before a check")
        wait_for_boot(600)
    except (subprocess.TimeoutExpired, CheckFailed, RuntimeError, OSError) as e:
        emulator_gone = f"the emulator stopped answering adb and couldn't be brought back with a cold restart ({e})"
        raise CheckFailed(emulator_gone) from e
    if not emulator_answers():
        emulator_gone = "the emulator stopped answering adb and didn't answer after a cold restart either"
        raise CheckFailed(emulator_gone)
    sh("input keyevent 82")


def sdk() -> int:
    """The Android level. Fails when the phone doesn't answer, rather than reading as level 0:
    on the 10-31 branch run the emulator was gone after a reboot and a check that skips below
    API 33 was skipped instead of failing."""
    out = sh("getprop ro.build.version.sdk").strip()
    check(out.isdigit(), f"the phone didn't say its Android level (is the emulator still there? {out[:120]!r})")
    return int(out)


def app_stopped() -> bool:
    """Android's stopped flag for Guardian: set by install and force-stop, cleared by the
    first launch. A stopped app gets no broadcasts, BOOT_COMPLETED included."""
    return "stopped=true" in sh(f"dumpsys package {PKG}")


def keyguard_showing(timeout: int = 60) -> bool:
    """True while the lock screen is up, as the window policy (API 29) or the keyguard controller (API 30+) reports it."""
    out = sh("dumpsys window policy", timeout=timeout) + sh("dumpsys activity activities", timeout=timeout)
    return bool(re.search(r"(mKeyguardShowing|isKeyguardShowing|mShowingLockscreen)=true|KeyguardServiceDelegate\s+showing=true", out))


def wake() -> None:
    """Screen on and past the lock screen. Right after a boot one dismiss can be dropped (the
    same thing DeviceRule.wake retries for), and an app opened then stays behind the lock
    screen, so this tries until the lock screen is gone."""
    def tap(command: str) -> None:
        # On API 29 `wm dismiss-keyguard` has hung for a full minute right after the screen
        # came back on (GM-PERF-011, 12-03). A hung try is just a dropped try: the loop asks again.
        try:
            sh(command, timeout=20)
        except subprocess.TimeoutExpired:
            print(f"  wake: `{command}` didn't return in 20 s; trying again")

    tap("input keyevent KEYCODE_WAKEUP")
    for _ in range(10):
        tap("wm dismiss-keyguard")
        tap("input keyevent 82")
        time.sleep(1)
        # `dumpsys window policy` can hang the same way right after the screen comes back on
        # (GM-PERF-011 on API 29, 12-15: timed out after 60 s). A hung look counts as "still
        # showing", so the loop asks again.
        try:
            if not keyguard_showing(timeout=20):
                return
        except subprocess.TimeoutExpired:
            print("  wake: reading the lock screen state didn't return in 20 s; trying again")
    print("  wake: the lock screen is still showing after 10 tries")


def home_holders() -> str:
    """Who holds the home role. Android 10's `cmd role` has no get-role-holders, so there the
    phone's resolved home activity (what the Home button opens) is reported instead."""
    out = sh("cmd role get-role-holders android.app.role.HOME").strip()
    if "Unknown command" not in out:
        return out
    resolved = sh("cmd package resolve-activity -c android.intent.category.HOME -a android.intent.action.MAIN")
    m = re.search(r"packageName=(\S+)", resolved)
    return m.group(1) if m else f"? ({resolved.strip()[:120]})"


def top_activity() -> str:
    """The resumed activity's component, as the activity manager reports it."""
    out = sh("dumpsys activity activities")
    m = re.search(r"(?:topResumedActivity|mResumedActivity|ResumedActivity)[:=]\s*ActivityRecord\{\S+ \S+ (\S+)", out)
    return m.group(1) if m else "?"


def saved_call_end() -> str:
    """When the saved state says the last unknown call ended, or why that can't be told."""
    out = adb("exec-out", "run-as", PKG, "cat", "files/datastore/guardian_state.json", ok=False)
    try:
        state = json.loads(out)
    except json.JSONDecodeError:
        # run-as can fail for a while after boot; that is not the same as nothing saved.
        return f"state unreadable ({out.strip()[:80]!r})"
    ended = state.get("lastUnknownCallEndedAt")
    now_ms = int(sh("date +%s").strip() or "0") * 1000
    if not isinstance(ended, int):
        return f"not saved ({len(state)} keys)"
    return f"{(now_ms - ended) // 1000}s ago" + (" paused" if state.get("pausedUntil", 0) > now_ms else "")


def guardian_pid() -> str:
    return sh(f"pidof {PKG}").strip()


def card_activity_up() -> bool:
    """A card activity exists, whether or not a UI dump could read it (cards are FLAG_SECURE)."""
    return "GuardianCardActivity" in sh("dumpsys activity activities")


def last_exit() -> str:
    """Why Guardian's last process ended, as Android recorded it (API 30+)."""
    out = sh(f"dumpsys activity exit-info {PKG}")
    first = out.split("ApplicationExitInfo #1")[0]
    fields = []
    for key in ("timestamp", "pid", "reason", "description"):
        m = re.search(rf"\b{key}=(.*?)(?= \w+=|$)", first, re.M)
        if m:
            fields.append(f"{key}={m.group(1).strip()[:120]}")
    return " ".join(fields) or "none recorded"


def guardian_log(limit: int = 8) -> str:
    """The system's lines about Guardian's process and its activity starts since boot: deaths,
    crashes, ANRs and blocked background starts."""
    out = sh("logcat -d -v time -b main,system,crash", timeout=60)
    death = re.compile(rf"{re.escape(PKG)}.*(Kill|has died|ANR|FATAL|[Bb]ackground activity|Abort background|Scheduling restart)|FATAL EXCEPTION")
    card = re.compile(r"ActivityTaskManager.*(START u0 .*GuardianCardActivity|Displayed .*GuardianCardActivity)")
    lines = [line.strip()[:200] for line in out.splitlines() if death.search(line) or card.search(line)]
    return " | ".join(lines[-limit:]) or "nothing"


def diagnosis() -> str:
    """What the phone and Guardian look like right now, for a failure message (kept short:
    an annotation holds 4 KB)."""
    return (
        f"top={top_activity().split('/')[-1]} keyguard={keyguard_showing()} service={service_running()} "
        f"callEnded={saved_call_end()}"
    )


def grant_everything() -> None:
    for c in [
        f"pm grant {PKG} android.permission.READ_PHONE_STATE",
        f"pm grant {PKG} android.permission.CALL_PHONE",
        f"pm grant {PKG} android.permission.READ_CONTACTS",
        f"pm grant {PKG} android.permission.POST_NOTIFICATIONS",
        f"appops set {PKG} GET_USAGE_STATS allow",
        f"appops set {PKG} SYSTEM_ALERT_WINDOW allow",
        f"appops set {PKG} SCHEDULE_EXACT_ALARM allow",
        f"appops set {PKG} USE_FULL_SCREEN_INTENT allow",
        f"cmd role add-role-holder android.app.role.HOME {PKG}",
        f"cmd role add-role-holder android.app.role.CALL_SCREENING {PKG}",
        f"dumpsys deviceidle whitelist +{PKG}",
    ]:
        sh(c)


def write_state(state: dict) -> None:
    """The runbook's state injection: force-stop, write the DataStore file with run-as."""
    sh(f"am force-stop {PKG}")
    tmp = Path("gm-state.json")
    tmp.write_text(json.dumps(state), encoding="utf-8")
    adb("push", str(tmp), "/data/local/tmp/gm-state.json")
    tmp.unlink()
    sh(f"run-as {PKG} mkdir -p files/datastore")
    sh(f"run-as {PKG} sh -c 'cat /data/local/tmp/gm-state.json > files/datastore/guardian_state.json'")
    sh("rm /data/local/tmp/gm-state.json")


def read_state() -> dict:
    out = adb("exec-out", "run-as", PKG, "cat", "files/datastore/guardian_state.json", ok=False)
    try:
        return json.loads(out)
    except json.JSONDecodeError:
        return {}


def fresh_app(apk: str) -> None:
    """Clean install, every permission, setup finished, Guardian on the home screen."""
    sh(f"pm uninstall {PKG}")
    try:
        adb("install", "-r", "-g", apk, timeout=300)
    except RuntimeError as e:
        # The API 29 emulator's package service sometimes dies mid-install ("Failure calling
        # service package: Broken pipe", gm_svc_006 on the 11-29 daily run). That is the
        # emulator, not Guardian: restart Android once, say so, and install again.
        if not re.search(r"Failure calling service package|Can't find service: package|Broken pipe", str(e)):
            raise
        print(f"::warning title=device-host emulator::Android's package service died while installing Guardian; restarting Android and installing again ({str(e)[:300]})")
        measurements["Package service died during an install, Android restarted"] = str(e)[:300]
        reboot()
        sh(f"pm uninstall {PKG}")
        adb("install", "-r", "-g", apk, timeout=300)
    grant_everything()
    write_state({"onboardingDone": True})
    wake()
    sh("input keyevent KEYCODE_HOME")
    time.sleep(3)


def installed(package: str) -> bool:
    """Whether exactly [package] is installed. `pm list packages <name>` lists every package
    whose name contains it, and the test APK (app.guardianmode.debug.test) stays installed
    when the instrumented suite ends early: on 11-04's API 29 run the emulator stopped
    answering during the suite, Gradle couldn't uninstall it ("Broken pipe"), and ROB-011 read
    the test APK as Guardian still being there."""
    return f"package:{package}" in sh(f"pm list packages {package}").split()


def service_running() -> bool:
    """The service exists and has a process. A sticky service whose process was killed keeps
    its ServiceRecord while Android waits to restart it, listed with app=null (and under
    "Restarting services"), so a record alone doesn't mean it runs."""
    out = sh(f"dumpsys activity services {SERVICE}")
    return "ServiceRecord" in out and "app=null" not in out and "Restarting ServiceRecord" not in out


def wait_for(predicate, timeout: float, interval: float = 1.0) -> float | None:
    """Seconds until predicate() is true, or None."""
    start = time.time()
    while time.time() - start < timeout:
        if predicate():
            return time.time() - start
        time.sleep(interval)
    return None


def protection_notification() -> str | None:
    """The title of Guardian's persistent notification if it is posted, else None. Whether it
    is posted comes from `cmd notification list` (one key per active notification,
    "0|pkg|id|tag|uid"); the title from dumpsys, for the message."""
    keys = sh("cmd notification list")
    if "|" not in keys and re.search(r"unknown|usage|not found", keys, re.I):
        keys = sh("dumpsys notification --noredact", timeout=60).replace("key=", "\n")
    if not re.search(rf"^\d+\|{re.escape(PKG)}\|1\|", keys, re.M):
        return None
    out = sh("dumpsys notification --noredact", timeout=60)
    for record in out.split("NotificationRecord(")[1:]:
        if f"pkg={PKG} " in record[:200] and " id=1 " in record[:300]:
            m = re.search(r"android\.title=\S+ \((.*?)\)\s*$", record, re.M)
            return m.group(1) if m else "?"
    return "?"


def protected() -> bool:
    """The service runs and its notification says protection is on."""
    return service_running() and protection_notification() == "Guardian Mode is on"


def ui_dump() -> str:
    # The old dump goes first, so a dump that couldn't be written reads as nothing, not as
    # the screen from before. With the storage nearly full (GM-ROB-004) writing it can fail;
    # then the dump goes to the terminal instead, which needs no space.
    sh("rm -f /sdcard/gm-ui.xml")
    sh("uiautomator dump /sdcard/gm-ui.xml", timeout=30)
    xml = adb("exec-out", "cat", "/sdcard/gm-ui.xml", ok=False)
    if "<hierarchy" not in xml:
        out = adb("exec-out", "uiautomator", "dump", "/dev/tty", ok=False)
        start, end = out.find("<?xml"), out.rfind("</hierarchy>")
        xml = out[start:end + len("</hierarchy>")] if start >= 0 and end > start else xml
    return xml


def dump_nodes(xml: str) -> list[dict[str, str]]:
    """Each node of a UI dump as its attributes, unescaped. An attribute is double-quoted, or
    single-quoted when its value holds a double quote (Android's serializer does that: setup's
    'Turn on "Allow display over other apps". Then press Back.' was invisible to a parser that
    only read double quotes, on 11-25)."""
    nodes = []
    for m in re.finditer(r"<node\b[^>]*>", xml):
        nodes.append({a.group(1): (a.group(2) if a.group(2) is not None else a.group(3) or "")
                      .replace("&apos;", "'").replace("&quot;", '"').replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
                      for a in re.finditer(r'([\w:-]+)=(?:"([^"]*)"|\'([^\']*)\')', m.group(0))})
    return nodes


def node_bounds(node: dict[str, str]) -> tuple[int, int, int, int] | None:
    b = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
    return tuple(map(int, b.groups())) if b else None  # type: ignore[return-value]


def find_text(text: str) -> tuple[int, int] | None:
    for node in dump_nodes(ui_dump()):
        b = node_bounds(node)
        if node.get("text") == text and b:
            return (b[0] + b[2]) // 2, (b[1] + b[3]) // 2
    return None


def wait_text(text: str, timeout: float = 10) -> bool:
    return wait_for(lambda: find_text(text) is not None, timeout, interval=0.5) is not None


def tap_text(text: str) -> bool:
    pos = find_text(text)
    if pos:
        sh(f"input tap {pos[0]} {pos[1]}")
    return pos is not None


def find_desc(prefix: str) -> tuple[int, int, int, int] | None:
    """Bounds of the first node whose content-desc starts with [prefix]."""
    for node in dump_nodes(ui_dump()):
        b = node_bounds(node)
        if node.get("content-desc", "").startswith(prefix) and b:
            return b
    return None


def pixel(x: int, y: int) -> tuple[int, int, int]:
    """The screen's colour at (x, y), from a raw screencap (a short header, then RGBA rows)."""
    raw = subprocess.run(["adb", "exec-out", "screencap"], capture_output=True, timeout=30).stdout
    w, h = struct.unpack_from("<II", raw, 0)
    offset = len(raw) - w * h * 4
    check(12 <= offset <= 64, f"unexpected screencap layout: {len(raw)} bytes for {w}x{h}")
    i = offset + (y * w + x) * 4
    return raw[i], raw[i + 1], raw[i + 2]


def solid_png(path: Path, rgb: tuple[int, int, int], w: int = 400, h: int = 300) -> None:
    """A plain PNG of one colour, so a screenshot can tell whether the picture itself is drawn."""
    def chunk(kind: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)
    row = b"\x00" + bytes(rgb) * w
    path.write_bytes(
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
        + chunk(b"IDAT", zlib.compress(row * h))
        + chunk(b"IEND", b"")
    )


def call_state() -> int:
    m = re.search(r"mCallState=(\d)", sh("dumpsys telephony.registry"))
    return int(m.group(1)) if m else -1


def standard_call(talk_seconds: int = 35) -> None:
    """The runbook's standard unknown call: ring, answer, talk, hang up."""
    adb("emu", "gsm", "call", UNKNOWN)
    check(wait_for(lambda: call_state() == 1, 15) is not None, "the fake call never rang")
    time.sleep(2)
    adb("emu", "gsm", "accept", UNKNOWN, ok=False)
    if wait_for(lambda: call_state() == 2, 3) is None:
        sh("input keyevent KEYCODE_CALL")
    check(wait_for(lambda: call_state() == 2, 10) is not None, "couldn't answer the fake call")
    time.sleep(talk_seconds)
    adb("emu", "gsm", "cancel", UNKNOWN, ok=False)
    wait_for(lambda: call_state() == 0, 10)
    time.sleep(2)


def dismiss_safe_word() -> str:
    """Taps "Everything's fine" on the safe-word card. Returns what happened, for a failure
    message: a card that was never read can still be up behind the next app."""
    if wait_text("Everything's fine", 6):
        tap_text("Everything's fine")
        time.sleep(1)
        return "tapped"
    return f"not read in 6 s (card activity up: {card_activity_up()})"


def open_app(package: str) -> None:
    sh(f"monkey -p {package} -c android.intent.category.LAUNCHER 1")


def pause_card_within(seconds: float = 5, card_before: bool = False) -> bool:
    """The pause card's headline on screen, or, when a UI dump can't read the window, the
    card activity itself in front. The 10-30 API 36 branch run (41079010624) had the card
    displayed 1.7 s after Chase opened (ActivityTaskManager "Displayed ...GuardianCardActivity")
    while 8 s of dumps never read its text. Only a pause card can show in these checks: none
    of them sets a lock level. A card that was already up before the app opened (a safe-word
    card left over) doesn't count."""
    def up() -> bool:
        return find_text("Hold on a minute.") is not None or (not card_before and top_activity().endswith("GuardianCardActivity"))
    return wait_for(up, seconds, interval=0.5) is not None


# What the last pause_card_after_open saw on each try, for a failure message: its prints
# only reach the job log, which can't be read through the API.
open_notes: list[str] = []


def pause_card_after_open(package: str = CHASE) -> bool:
    """Opens the app and waits for the card. An app that never came to the front (the lock
    screen still up, a start dropped while the phone is busy) is opened again after a wake,
    since no card can be expected for an app that wasn't opened."""
    shown = False
    open_notes.clear()
    for attempt in range(2):
        before = card_activity_up()
        open_app(package)
        shown = pause_card_within(8, card_before=before)
        if shown:
            break
        top = top_activity()
        note = f"try {attempt + 1}: top={top.split('/')[-1]} pid={guardian_pid() or 'none'} cardActivity={card_activity_up()}"
        open_notes.append(note)
        if package in top:
            print(f"  {package} is in front and no card came: {diagnosis()}")
            break
        print(f"  {package} didn't come to the front (try {attempt + 1}): {diagnosis()}")
        wake()
    sh("input keyevent KEYCODE_HOME")
    return shown


# ---------------------------------------------------------------- checks

def manifest_audit(apk: str, **_) -> None:
    """GM-BASE-009: no banned permissions or components, only the expected exports."""
    analyzer = shutil.which("apkanalyzer") or next(
        (str(p) for p in Path(os.environ.get("ANDROID_HOME", "/usr/local/lib/android/sdk")).glob("cmdline-tools/*/bin/apkanalyzer")),
        None,
    )
    check(analyzer is not None, "apkanalyzer not found")
    manifest = subprocess.run([analyzer, "manifest", "print", apk], capture_output=True, text=True, errors="replace", check=True).stdout
    root = ET.fromstring(manifest)
    a = "{http://schemas.android.com/apk/res/android}"
    perms = {p.get(f"{a}name") for p in root.iter("uses-permission")}
    banned = {
        "READ_SMS", "RECEIVE_SMS", "SEND_SMS", "READ_CALL_LOG", "WRITE_CALL_LOG", "PROCESS_OUTGOING_CALLS",
        "QUERY_ALL_PACKAGES", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION", "RECORD_AUDIO",
        "BIND_ACCESSIBILITY_SERVICE", "READ_MEDIA_IMAGES", "READ_EXTERNAL_STORAGE", "USE_EXACT_ALARM",
    }
    problems = [f"banned permission {p}" for p in sorted(perms) if p and p.split(".")[-1] in banned]
    app = root.find("application")
    check(app is not None, "no <application> in the manifest")
    if app.get(f"{a}allowBackup") != "false":
        problems.append("allowBackup is not false")
    for md in root.iter("meta-data"):
        if "isMonitoringTool" in (md.get(f"{a}name") or ""):
            problems.append("isMonitoringTool meta-data is declared")
    for svc in app.iter("service"):
        for action in svc.iter("action"):
            if action.get(f"{a}name") == "android.accessibilityservice.AccessibilityService":
                problems.append(f"declares an accessibility service: {svc.get(f'{a}name')}")
    allowed_exports = {
        "app.guardianmode.ui.MainActivity", "app.guardianmode.ui.home.SharePhotosActivity",
        "app.guardianmode.protection.GuardianCallScreeningService",
        "app.guardianmode.protection.PhoneStateReceiver", "app.guardianmode.protection.BootReceiver",
    }
    guard_needed = {
        "app.guardianmode.protection.GuardianCallScreeningService": "android.permission.BIND_SCREENING_SERVICE",
        "app.guardianmode.protection.PhoneStateReceiver": "android.permission.READ_PHONE_STATE",
    }
    library_exports = []
    for kind in ("activity", "activity-alias", "service", "receiver", "provider"):
        for c in app.iter(kind):
            name = c.get(f"{a}name") or ""
            exported = c.get(f"{a}exported") == "true"
            if not exported:
                continue
            if name.startswith("app.guardianmode."):
                if name not in allowed_exports:
                    problems.append(f"unexpected exported {kind} {name}")
                if name in guard_needed and c.get(f"{a}permission") != guard_needed[name]:
                    problems.append(f"{name} isn't guarded by {guard_needed[name]}")
            elif not c.get(f"{a}permission"):
                library_exports.append(f"{kind} {name}")
    policy = (REPO / "docs/POLICY.md").read_text(encoding="utf-8")
    unexplained = sorted(p for p in perms if p and p.startswith("android.permission.") and p.split(".")[-1] not in policy)
    measurements["Permissions not named in docs/POLICY.md"] = ", ".join(unexplained) or "none"
    measurements["Unguarded exported library components"] = ", ".join(library_exports) or "none"
    check(not problems, "; ".join(problems))


def installs_and_opens(apk: str, **_) -> None:
    """GM-INST-001: a plain install (no permissions granted), opened from the launcher entry,
    opens without a crash on the role choice. The first open after install and a later cold
    start (after a force stop) are both timed with `am start -W`; the bar is the case's,
    3 s on API 36 and 5 s on the budget API 29 image, for the later cold start."""
    sh(f"pm uninstall {PKG}")
    adb("install", "-r", apk, timeout=300)
    wake()
    sh("logcat -b crash -c")

    def launch() -> int:
        out = sh(f"am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n {PKG}/app.guardianmode.ui.MainActivity", timeout=60)
        m = re.search(r"TotalTime:\s*(\d+)", out) or re.search(r"WaitTime:\s*(\d+)", out)
        check(m is not None and "Error" not in out, f"am start -W didn't report a launch: {out.strip()[:400]}")
        return int(m.group(1))

    first = launch()
    check(wait_text("How will this phone be used?", 20), f"the first screen isn't the role choice ({top_activity()})")
    sh(f"am force-stop {PKG}")
    sh("input keyevent KEYCODE_HOME")
    time.sleep(3)
    cold = launch()
    check(wait_text("How will this phone be used?", 20), f"the role choice didn't come back after a cold start ({top_activity()})")
    crashes = sh("logcat -b crash -d")
    measurements["Cold start: first open after install"] = f"{first} ms"
    measurements["Cold start: after a force stop"] = f"{cold} ms"
    check(PKG not in crashes, f"Guardian crashed while opening: {crashes.strip()[:600]}")
    check(guardian_pid() != "", "Guardian's process isn't running after it opened")
    bar = 5000 if sdk() < 33 else 3000
    check(cold <= bar, f"cold start took {cold} ms (bar {bar} ms on API {sdk()}; first open after install {first} ms)")


# Location, SMS, call log and Accessibility: Guardian must never ask for them or use them.
BANNED_PERMISSIONS = {
    "READ_SMS", "RECEIVE_SMS", "SEND_SMS", "RECEIVE_MMS", "RECEIVE_WAP_PUSH", "READ_CALL_LOG", "WRITE_CALL_LOG",
    "PROCESS_OUTGOING_CALLS", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION", "ACCESS_BACKGROUND_LOCATION",
    "BIND_ACCESSIBILITY_SERVICE",
}
BANNED_OPS = {
    "COARSE_LOCATION", "FINE_LOCATION", "MONITOR_LOCATION", "MONITOR_HIGH_POWER_LOCATION", "READ_SMS", "WRITE_SMS",
    "RECEIVE_SMS", "SEND_SMS", "RECEIVE_MMS", "RECEIVE_WAP_PUSH", "READ_ICC_SMS", "WRITE_ICC_SMS", "READ_CELL_BROADCASTS",
    "RECEIVE_EMERGECY_SMS", "READ_CALL_LOG", "WRITE_CALL_LOG", "PROCESS_OUTGOING_CALLS", "BIND_ACCESSIBILITY_SERVICE",
    "ACCESS_ACCESSIBILITY",
}


def requested_and_granted() -> tuple[set[str], set[str]]:
    """Guardian's requested permissions, and those granted (install and runtime), from dumpsys package."""
    out = sh(f"dumpsys package {PKG}")
    requested: set[str] = set()
    granted: set[str] = set()
    section = None
    for line in out.splitlines():
        t = line.strip()
        header = re.match(r"^(requested|install|runtime|declared) permissions:$", t)
        if header:
            section = header.group(1)
            continue
        m = re.match(r"^([A-Za-z0-9_.]+\.[A-Z0-9_]+)(:.*)?$", t)
        if not m:
            section = None
            continue
        if section == "requested":
            requested.add(m.group(1))
        elif section in ("install", "runtime") and "granted=true" in (m.group(2) or ""):
            granted.add(m.group(1))
    return requested, granted


def ops_touched() -> dict[str, str]:
    """Each app op `appops get` lists for Guardian, with what it says about it. On API 29 an
    op is one line ("FINE_LOCATION: allow; time=+1m ago"); later levels add indented
    "Access:" / "Reject:" lines under it."""
    out = sh(f"appops get {PKG}")
    ops: dict[str, str] = {}
    current = None
    for line in out.splitlines():
        m = re.match(r"^\s{0,4}([A-Z][A-Z0-9_]+)\b[^:]*:\s*(.*)$", line)
        if m:
            current = m.group(1)
            ops[current] = m.group(2).strip()
        elif current and line.strip():
            ops[current] += " " + line.strip()
    return ops


def no_banned_capabilities(apk: str, **_) -> None:
    """GM-PRIV-023: after setup, an unknown call, the safe-word card and a pause card,
    Guardian has never asked for or used Accessibility, SMS, the call log or location:
    not in its requested or granted permissions, not in any app op it touched, not as an
    enabled accessibility service. The full lists go in the report."""
    fresh_app(apk)
    check(wait_for(service_running, 30) is not None, "service never started")
    broadcasts_idle()
    standard_call()
    dismiss_safe_word()
    shown = pause_card_after_open()
    sh("input keyevent KEYCODE_HOME")
    time.sleep(2)
    requested, granted = requested_and_granted()
    ops = ops_touched()
    measurements["Permissions requested"] = ", ".join(sorted(p.split(".")[-1] for p in requested)) or "none"
    measurements["Permissions granted at the end of the run"] = ", ".join(sorted(p.split(".")[-1] for p in granted)) or "none"
    used = {op: v for op, v in ops.items() if re.search(r"time=|Access:|Reject:|rejectTime=|duration=", v)}
    measurements["App ops Guardian used"] = ", ".join(sorted(used)) or "none"
    check(requested, "couldn't read Guardian's requested permissions from dumpsys package")
    problems = [f"requests {p}" for p in sorted(requested) if p.split(".")[-1] in BANNED_PERMISSIONS]
    problems += [f"holds {p}" for p in sorted(granted) if p.split(".")[-1] in BANNED_PERMISSIONS]
    problems += [f"app op {op}: {v[:160]}" for op, v in sorted(used.items()) if op in BANNED_OPS]
    a11y = sh("settings get secure enabled_accessibility_services")
    if PKG in a11y:
        problems.append(f"enabled as an accessibility service: {a11y.strip()}")
    check(not problems, "; ".join(problems))
    # The run has to have exercised protection for "never used" to mean something.
    check(shown, f"the pause card never showed, so the run didn't exercise protection ({diagnosis()})")


PHOTO_RGB = (220, 30, 150)


def photo_showing() -> bool:
    """The photo card is on the home screen and its centre is the test picture's colour."""
    bounds = None
    for prefix in ("Today. ", "Yesterday. "):
        bounds = find_desc(prefix)
        if bounds:
            break
    if not bounds:
        return False
    x1, y1, x2, y2 = bounds
    # Above the caption's gradient, which covers the bottom of the card.
    r, g, b = pixel((x1 + x2) // 2, y1 + (y2 - y1) // 3)
    return all(abs(a - e) <= 40 for a, e in zip((r, g, b), PHOTO_RGB))


def photos_survive(apk: str, **_) -> None:
    """GM-PHOTO-009: a picture added on the phone is still there and drawn on the home
    screen after a force stop, an install over the top and a reboot. (The picture goes in
    the way the importer leaves it, a file in Guardian's files/photos and a localPhotos
    entry; adding it through the share sheet is gm_photo_003 on the device suite.)"""
    fresh_app(apk)
    wait_for(service_running, 30)
    photo_id = "local-gm-photo-009"
    path = f"/data/user/0/{PKG}/files/photos/{photo_id}.jpg"
    png = Path("gm-photo.png")
    solid_png(png, PHOTO_RGB)
    adb("push", str(png), "/data/local/tmp/gm-photo.png")
    png.unlink()
    write_state({
        "onboardingDone": True,
        "localPhotos": [{"id": photo_id, "url": f"file://{path}", "fromName": "", "createdAt": int(time.time() * 1000)}],
    })
    sh(f"run-as {PKG} mkdir -p files/photos")
    sh(f"run-as {PKG} sh -c 'cat /data/local/tmp/gm-photo.png > files/photos/{photo_id}.jpg'")
    sh("rm /data/local/tmp/gm-photo.png")

    def still_there(when: str) -> None:
        # Right after `install -r` (and a reboot) run-as can fail for a few seconds while the
        # package is being updated, and read_state() then returns {}: that read nothing, it
        # didn't find the photo gone (the 12-18 API 29 branch run). Wait for a real read.
        state: dict = {}
        if wait_for(lambda: bool(state.update(read_state()) or state), 20) is None:
            raw = adb("exec-out", "run-as", PKG, "cat", "files/datastore/guardian_state.json", ok=False)
            check(False, f"{when}: couldn't read Guardian's saved state for 20 s ({raw.strip()[:160]!r})")
        ids = [p.get("id") for p in state.get("localPhotos", [])]
        check(photo_id in ids, f"{when}: the photo is gone from Guardian's saved state (localPhotos={ids})")
        size = sh(f"run-as {PKG} stat -c %s files/photos/{photo_id}.jpg").strip()
        check(size.isdigit() and int(size) > 0, f"{when}: the photo's file is gone ({size or 'no output'})")
        wake()
        sh("input keyevent KEYCODE_HOME")
        check(wait_for(photo_showing, 20) is not None, f"{when}: the photo card isn't showing the picture on the home screen ({top_activity()})")

    still_there("after it was added")
    sh(f"am force-stop {PKG}")
    time.sleep(2)
    still_there("after a force stop")
    adb("install", "-r", apk, timeout=300)
    wait_for(service_running, 60)
    still_there("after installing over the top")
    reboot()
    wake()
    wait_for(service_running, 60)
    still_there("after a reboot")


def home_before_setup(apk: str, **_) -> None:
    """GM-INST-011: before setup is finished, Guardian isn't the home app. A plain install
    (nothing granted), opened on the role choice, then Home: the phone's normal launcher
    comes up. Opening Guardian again goes back to setup."""
    sh(f"pm uninstall {PKG}")
    adb("install", "-r", apk, timeout=300)
    wake()
    sh("input keyevent KEYCODE_HOME")
    time.sleep(2)
    launcher = top_activity()
    open_app(PKG)
    check(wait_text("How will this phone be used?", 20), f"Guardian didn't open on the role choice ({top_activity()})")
    sh("input keyevent KEYCODE_HOME")
    left = wait_for(lambda: not top_activity().startswith(PKG), 10)
    top = top_activity()
    measurements["Before setup: Home opens"] = top
    check(left is not None, f"Home during setup stayed in Guardian ({top}; the launcher before was {launcher})")
    holders = home_holders()
    check(PKG not in holders, f"Guardian holds the home role before setup asked for it ({holders})")
    check(read_state().get("onboardingDone") is not True, "setup is marked done though it was never finished")
    if "ResolverActivity" in top:  # a home chooser, not the launcher: leave it before reopening
        sh("input keyevent KEYCODE_BACK")
    open_app(PKG)
    check(wait_text("How will this phone be used?", 20), f"reopening Guardian didn't go back to setup ({top_activity()})")
    sh("input keyevent KEYCODE_HOME")


def ui_nodes() -> list[dict[str, str]]:
    """Every node of a UI dump, with its text (or description), resource id, package and center."""
    nodes = []
    for node in dump_nodes(ui_dump()):
        x1, y1, x2, y2 = node_bounds(node) or (0, 0, 0, 0)
        nodes.append({"text": node.get("text") or node.get("content-desc", ""), "res": node.get("resource-id", ""),
                      "pkg": node.get("package", ""), "x": str((x1 + x2) // 2), "y": str((y1 + y2) // 2),
                      "checkable": node.get("checkable", ""), "checked": node.get("checked", "")})
    return nodes


def screen_words(package_part: str) -> str:
    """What the window of the package whose name contains [package_part] says, for measurements and messages."""
    return " | ".join(dict.fromkeys(n["text"] for n in ui_nodes() if package_part in n["pkg"] and n["text"]))[:600]


def tap_text_scrolling(text: str, swipes: int = 4) -> bool:
    """Taps [text] on Guardian's page, swiping the page up when it is below the fold."""
    for _ in range(swipes + 1):
        if tap_text(text):
            return True
        sh("input swipe 540 1700 540 700 300")
        time.sleep(1)
    return False


def wait_text_scrolling(prefix: str, seconds: float = 10, swipes: int = 3) -> bool:
    """A line starting with [prefix] on Guardian's page ("Paused until 3:45 PM"), swiping the
    page up a little when it may be below the fold (a line under a button that
    tap_text_scrolling found at the bottom edge)."""
    def there() -> bool:
        return any(n.get("text", "").startswith(prefix) for n in dump_nodes(ui_dump()))
    if wait_for(there, seconds, interval=0.5) is not None:
        return True
    for _ in range(swipes):
        sh("input swipe 540 1500 540 1000 300")
        time.sleep(1)
        if there():
            return True
    return False


CONSENT_TITLES = ["A simpler home screen", "Pause before sending money", "Quiet unknown callers",
                  'A daily "I\'m OK"', "Reminders", "Keep Guardian awake"]


def page_marks(page: str) -> list[str]:
    """What tells a screen apart: for a consent page ("Step N of 6") its step line or its
    title, since a UI dump doesn't always carry both (API 36 dropped page 4's title on 11-03)."""
    m = re.fullmatch(r"Step (\d) of 6", page)
    return [page, CONSENT_TITLES[int(m.group(1)) - 1]] if m else [page]


def showing(page: str) -> bool:
    texts = {n["text"] for n in ui_nodes()}
    return any(t in texts for t in page_marks(page))


def tap_until(text: str, then: str, before: str | None = None, tries: int = 3) -> bool:
    """Taps [text] until [then] shows. A tap is repeated only while the screen it was meant
    for ([before]) still shows: a dump that misses [then] must not send a second tap to the
    next page (on 11-03's API 29 run one "Not now" became three and setup skipped to page 5)."""
    for i in range(tries):
        time.sleep(1)
        if i == 0 or before is None or showing(before):
            tap_text_scrolling(text, swipes=2)
        if wait_for(lambda: showing(then), 10, interval=0.5) is not None:
            return True
    return False


def answer_android_screens(page: str, ops: list[str]) -> list[str]:
    """Taps "Turn on" on the consent page whose "Step N of 6" is [page] (UI dumps on API 36
    don't always carry the page title: page 4's was missing on 11-03), then answers Android as a parent saying yes would,
    until Guardian says "All set": Allow on a permission dialog; on a Settings page the switch
    (granted with appops from [ops], in order, since where the switch sits differs per level)
    and Back; Continue on Guardian's checklist for the next item. Returns what Android showed,
    in order: "dialog: <its words>" or "settings: <activity>"."""
    check(wait_for(lambda: showing(page), 15, interval=0.5) is not None, f"setup didn't reach \"{page}\" ({top_activity()}): {screen_words(PKG)}")
    check(tap_text_scrolling("Turn on"), f"no \"Turn on\" on \"{page}\": {screen_words(PKG)}")
    shown: list[str] = []
    unanswered: list[str] = []
    for _ in range(12):
        time.sleep(2)
        top = top_activity()
        if "permissioncontroller" in top:
            nodes = ui_nodes()
            allow = next((n for n in nodes if n["res"].endswith(":id/permission_allow_button")), None)
            if allow is None:
                # Android grants a permission whose group already has one without showing
                # anything, but its activity is briefly on top while it does.
                unanswered.append(f"{top.split('/')[-1]}: {screen_words('permissioncontroller')[:200]}")
                continue
            shown.append("dialog: " + " | ".join(dict.fromkeys(n["text"] for n in nodes if "permissioncontroller" in n["pkg"] and n["text"]))[:600])
            sh(f"input tap {allow['x']} {allow['y']}")
        elif top.startswith("com.android.settings/"):
            shown.append(f"settings: {top.split('/')[-1]} ({screen_words('com.android.settings')[:400]})")
            check(bool(ops), f"Settings opened ({top}) with nothing left to turn on; Android showed {shown}")
            sh(f"appops set {PKG} {ops.pop(0)} allow")
            sh("input keyevent KEYCODE_BACK")
        elif top.startswith(PKG + "/"):
            if find_text("All set"):
                return shown
            if not tap_text("Continue"):
                sh("input swipe 540 1700 540 700 300")  # below the fold
        else:
            shown.append(f"other: {top}")
    check(False, f"\"{page}\" never said \"All set\" ({top_activity()}); Android showed {shown}; "
                 f"dialogs with no Allow: {unanswered[-3:]}; Guardian shows: {screen_words(PKG)}")
    return shown


def install_into_setup(apk: str, before: list[str]) -> None:
    """A plain install (no -g: every runtime permission still to be asked), the shell commands
    in [before] (roles and access granted ahead), then Guardian opened and walked to the first
    consent page ("Step 1 of 6")."""
    sh(f"pm uninstall {PKG}")
    adb("install", "-r", apk, timeout=300)
    for c in before:
        sh(c)
    wake()
    open_app(PKG)
    check(wait_text("How will this phone be used?", 20), f"Guardian didn't open on the role choice ({top_activity()})")
    # A tap right after a cold start can be lost (on 11-03's API 29 run the role choice stayed
    # after one), so each step is tapped again until the next screen shows.
    check(tap_until("Make this phone simpler", "Make your phone easier to use.", "How will this phone be used?"), f"Welcome didn't follow: {screen_words(PKG)}")
    check(tap_until("Set up on my own for now", "Step 1 of 6", "Make your phone easier to use."), f"page 1 didn't follow: {screen_words(PKG)}")


def consent_android_screens(apk: str, **_) -> None:
    """GM-CONS-004, GM-CONS-007 and GM-CONS-009: setup's runtime permission dialogs, walked
    from a plain install (nothing granted) with real taps on Android's Allow. Roles and
    special access are left granted here: ConsentDeviceTest covers those screens on all three
    levels, from inside the app, where runtime permissions can't be taken away (that kills
    the process the tests run in). Exact alarms and full-screen notifications are taken away
    here for the same reason. What Android showed on each page goes to the measurements."""
    level = sdk()
    reminder_ops = (["SCHEDULE_EXACT_ALARM"] if level >= 31 else []) + (["USE_FULL_SCREEN_INTENT"] if level >= 34 else [])
    install_into_setup(apk, [
        f"cmd role add-role-holder android.app.role.HOME {PKG}",
        f"cmd role add-role-holder android.app.role.CALL_SCREENING {PKG}",
        f"appops set {PKG} GET_USAGE_STATS allow",
        f"appops set {PKG} SYSTEM_ALERT_WINDOW allow",
    ] + [f"appops set {PKG} {op} deny" for op in reminder_ops])

    # GM-CONS-004: page 1 asks only for Phone calls (the home role is held).
    shown = answer_android_screens("Step 1 of 6", [])
    measurements["Setup page 1: what Android showed"] = " / ".join(shown) or "nothing"
    check(len(shown) == 1 and shown[0].startswith("dialog:") and "phone calls" in shown[0].lower(),
          f"page 1 should show Android's \"make and manage phone calls\" dialog once; it showed {shown}")
    _, granted = requested_and_granted()
    check("android.permission.CALL_PHONE" in granted, "Phone calls not granted after Allow")
    check(tap_until("Next", "Step 2 of 6", "Step 1 of 6"), f"page 2 didn't follow: {screen_words(PKG)}")
    check(tap_until("Not now", "Step 3 of 6", "Step 2 of 6"), f"page 3 didn't follow: {screen_words(PKG)}")

    # GM-CONS-007: phone state and contacts (the screening role is held). Phone state is in the
    # same group as Phone calls, which page 1 got, so Android may grant it without asking.
    shown = answer_android_screens("Step 3 of 6", [])
    measurements["Setup page 3: what Android showed"] = " / ".join(shown) or "nothing"
    _, granted = requested_and_granted()
    check({"android.permission.READ_PHONE_STATE", "android.permission.READ_CONTACTS"} <= granted,
          f"phone state and contacts not both granted after Allow; Android showed {shown}")
    check(any(s.startswith("dialog:") and "contacts" in s.lower() for s in shown), f"no Contacts dialog on page 3; Android showed {shown}")
    check(all(s.startswith("dialog:") for s in shown), f"page 3 opened something besides permission dialogs: {shown}")
    check(tap_until("Next", "Step 4 of 6", "Step 3 of 6"), f"page 4 didn't follow: {screen_words(PKG)}")
    check(tap_until("Not now", "Step 5 of 6", "Step 4 of 6"), f"page 5 didn't follow: {screen_words(PKG)}")

    # GM-CONS-009: notifications (API 33+), alarms (31+), full screen (34+), each on its own screen.
    ops = list(reminder_ops)
    # On the 11-03 API 36 run notifications were already allowed by page 5 (nothing in setup
    # had asked), so whether Android must ask is read first.
    _, granted = requested_and_granted()
    notifications_before = "android.permission.POST_NOTIFICATIONS" in granted
    measurements["Setup page 5: notifications already allowed"] = str(notifications_before)
    shown = answer_android_screens("Step 5 of 6", ops)
    measurements["Setup page 5: what Android showed"] = " / ".join(shown) or "nothing"
    dialogs = [s for s in shown if s.startswith("dialog:")]
    settings = [s for s in shown if s.startswith("settings:")]
    if level >= 33 and not notifications_before:
        check(len(dialogs) == 1 and "notifications" in dialogs[0].lower(), f"expected one notifications dialog on API {level}; Android showed {shown}")
        _, granted = requested_and_granted()
        check("android.permission.POST_NOTIFICATIONS" in granted, "notifications not granted after Allow")
    else:
        check(not dialogs, f"API {level} needs no notifications dialog (allowed before: {notifications_before}); Android showed {shown}")
    check(len(settings) == len(reminder_ops) and not ops,
          f"expected a Settings screen for each of {reminder_ops} on API {level}; Android showed {shown}")
    check(all("Guardian Mode" in s for s in settings), f"a Settings screen wasn't Guardian's own: {settings}")
    check(len(shown) == len(dialogs) + len(settings), f"page 5 opened something unexpected: {shown}")
    sh("input keyevent KEYCODE_HOME")


# GM-CONS-003, 005 and 006: the home role and the two special-access switches, walked from
# the host. ConsentDeviceTest had them on the device, but there UiAutomator read setup's
# windows as empty after the first test in the class; a host-side UI dump reads them.

SETTINGS = "com.android.settings"
# The one Guardian checklist line each of these screens turns on.
HOME_LINE = "Guardian is the home screen"
USAGE_LINE = "Can tell which app is open"
OVERLAY_LINE = "Can show pause cards over other apps"
# ConsentPages.instruction(HOME_APP). Turn on opens the home role request straight away, so
# the parent only sees it when they come back to page 1 without having picked Guardian.
HOME_INSTRUCTION = 'Choose Guardian Mode, then tap "Set as default".'


def settings_nodes() -> list[dict[str, str]]:
    return [n for n in ui_nodes() if n["pkg"] == SETTINGS]


def node_words(nodes: list[dict[str, str]]) -> str:
    return " | ".join(dict.fromkeys(n["text"] for n in nodes if n["text"]))[:500]


def settled_settings() -> list[dict[str, str]]:
    """Settings' window once it has drawn: two dumps in a row that say the same thing (the
    API 36 pages are Compose and fill in their app list after the first frame)."""
    last: list[dict[str, str]] = []
    for _ in range(10):
        nodes = settings_nodes()
        if nodes and any(n["text"] for n in nodes) and node_words(nodes) == node_words(last):
            return nodes
        last = nodes
        time.sleep(1)
    return last


def own_switch_page(nodes: list[dict[str, str]]) -> bool:
    """Settings shows Guardian's own page: its name and a single switch. A list of apps names
    Guardian in a row with no switch of its own (each row says Allowed or Not allowed)."""
    return any(n["text"] == "Guardian Mode" for n in nodes) and sum(n["checkable"] == "true" for n in nodes) == 1


def op_allowed(op: str) -> bool:
    return re.search(rf"\b{op}: allow", sh(f"appops get {PKG} {op}")) is not None


def checklist_mark(line: str) -> str:
    """The mark beside [line] in a consent page's checklist, as its icon's description says
    ("Done" or "Not yet"); "missing" when the line isn't on the page, even after scrolling."""
    for i in range(3):
        nodes = [n for n in ui_nodes() if n["pkg"] == PKG]
        row = next((n for n in nodes if n["text"] == line), None)
        if row:
            marks = [n for n in nodes if n["text"] in ("Done", "Not yet")]
            near = min(marks, key=lambda n: abs(int(n["y"]) - int(row["y"])), default=None)
            return near["text"] if near and abs(int(near["y"]) - int(row["y"])) < 80 else "no mark"
        if i < 2:
            sh("input swipe 540 1700 540 900 300")
            time.sleep(1)
    return "missing"


def ticked(line: str) -> bool:
    """[line] is ticked: its mark says Done, or every line is done and the page says All set."""
    return find_text("All set") is not None or checklist_mark(line) == "Done"


def next_instruction() -> str:
    """Guardian's "On the next screen" instruction on the current consent page, or "" with
    what the page showed. It sits right above Continue, so the page is scrolled until Continue
    shows and the line before it is read (reading the line after the label came back empty on
    API 29 and 36 on 11-25, with the label the last line on screen)."""
    texts: list[str] = []
    for i in range(4):
        texts = [n["text"] for n in ui_nodes() if n["pkg"] == PKG and n["text"]]
        if "Continue" in texts:
            at = texts.index("Continue")
            if at >= 2 and texts[at - 2] == "On the next screen":
                return texts[at - 1]
            if "On the next screen" in texts[:at]:
                between = " ".join(texts[texts.index("On the next screen") + 1:at])
                if between:
                    return between
        if i < 3:
            sh("input swipe 540 1700 540 900 300")
            time.sleep(1)
    return f"(no instruction found; the page showed: {' | '.join(texts)[-400:]})"


def tap_to_leave_setup(text: str, page: str) -> str:
    """Taps [text] on consent page [page] until Guardian is no longer in front (a tap right
    after a page change can be lost). Returns the activity that came up. Whether setup is still
    in front is read from the activity: the page's step line and title scroll off the top on
    the way down to the button."""
    for _ in range(3):
        if top_activity().startswith(PKG + "/"):
            tap_text_scrolling(text, swipes=2)
        if wait_for(lambda: not top_activity().startswith(PKG + "/"), 10, interval=0.5) is not None:
            time.sleep(1)
            return top_activity()
    check(False, f"\"{text}\" on \"{page}\" didn't open anything ({top_activity()}): {screen_words(PKG)}")
    return ""


def back_to_setup() -> int:
    """Presses Back until Guardian's setup is in front again; returns how many presses it took."""
    for presses in range(1, 4):
        sh("input keyevent KEYCODE_BACK")
        if wait_for(lambda: top_activity().startswith(PKG + "/"), 6, interval=0.5) is not None:
            return presses
    check(False, f"Back three times didn't return to setup ({top_activity()}): {screen_words(SETTINGS)}")
    return 0


def turn_on_in_settings(op: str, what: str) -> dict:
    """A parent on Settings' [what] screen turning Guardian on with real taps: when Settings
    opened on the full app list, Guardian Mode in it (scrolling to find it), then the switch;
    then Back to setup. Returns what Settings showed first, whether that was Guardian's own
    switch, what the switch page said, and how many taps and Back presses it took."""
    seen: dict = {"activity": top_activity().split("/")[-1]}
    nodes = settled_settings()
    seen["first"] = node_words(nodes)
    seen["own"] = own_switch_page(nodes)
    taps = 0
    if not seen["own"]:
        row = None
        for _ in range(6):
            row = next((n for n in nodes if n["text"] == "Guardian Mode"), None)
            if row:
                break
            sh("input swipe 540 1600 540 800 300")
            time.sleep(1)
            nodes = settled_settings()
        check(row is not None, f"{what} opened on a list without Guardian Mode in it ({seen['activity']}): {seen['first']}")
        sh(f"input tap {row['x']} {row['y']}")
        taps += 1
        check(wait_for(lambda: own_switch_page(settings_nodes()), 10, interval=0.5) is not None,
              f"tapping Guardian Mode in the {what} list didn't open its switch ({top_activity()}): {node_words(settings_nodes())}")
        nodes = settled_settings()
    seen["switch page"] = node_words(nodes)
    switch = next(n for n in nodes if n["checkable"] == "true")
    check(switch["checked"] != "true", f"Guardian's {what} switch was already on: {seen['switch page']}")
    sh(f"input tap {switch['x']} {switch['y']}")
    taps += 1
    check(wait_for(lambda: op_allowed(op), 10) is not None,
          f"tapping Guardian's {what} switch didn't allow {op} ({sh(f'appops get {PKG} {op}').strip()[:120]}): {node_words(settings_nodes())}")
    seen["taps"] = taps
    seen["backs"] = back_to_setup()
    return seen


def note(name: str, text: str) -> None:
    """What a check found, as its own annotation (the summary annotation is cut at 3500 characters)."""
    print(f"::notice title=device-host {name}::{text[:3500].replace('%', '%25').replace(chr(10), '%0A')}")


def home_role_in_setup(apk: str, **_) -> None:
    """GM-CONS-003: page 1's Turn on, from a plain install that isn't the home app, shows
    Android's request for the home role (or, where a phone has no role request, Settings'
    default home app screen). A parent's taps as Guardian's instruction words them, "Choose
    Guardian Mode, then tap "Set as default"", make Guardian the home app, and setup comes back
    on page 1 with "Guardian is the home screen" ticked. What Android said, and whether it had
    the instruction's "Set as default", go to the measurements."""
    install_into_setup(apk, [f"cmd role add-role-holder android.app.role.CALL_SCREENING {PKG}"])
    check(PKG not in home_holders(), f"Guardian is already the home app before page 1 asked ({home_holders()})")
    instruction = HOME_INSTRUCTION
    top = tap_to_leave_setup("Turn on", "Step 1 of 6")
    found: list[str] = [f"opened {top.split('/')[-1]}"]
    taps = 0
    if "permissioncontroller" in top or top.startswith("android/"):
        # The role request (Android 10+), or the platform's own home chooser.
        part = "permissioncontroller" if "permissioncontroller" in top else "android"
        wait_for(lambda: any(n["text"] for n in ui_nodes() if part in n["pkg"]), 10, interval=0.5)
        time.sleep(1)
        nodes = [n for n in ui_nodes() if part in n["pkg"]]
        words = node_words(nodes)
        found.append(f"said: {words}")
        check("Guardian Mode" in words, f"Android's home screen request doesn't name Guardian Mode ({top}): {words}")
        choice = next((n for n in nodes if n["text"] == "Guardian Mode"), None)
        if choice:
            sh(f"input tap {choice['x']} {choice['y']}")
            taps += 1
            time.sleep(1)
            nodes = [n for n in ui_nodes() if part in n["pkg"]]
        confirm = next((n for n in nodes if n["text"].strip().lower() in ("set as default", "always")), None)
        found.append(f"Guardian Mode to choose: {'yes' if choice else 'no'}; button: {confirm['text'] if confirm else 'none'}")
        check(confirm is not None and confirm["text"].strip().lower() == "set as default",
              f"Android's home screen request has no \"Set as default\", which Guardian's instruction ({instruction!r}) "
              f"tells the parent to tap ({top}): {words}")
        sh(f"input tap {confirm['x']} {confirm['y']}")
        taps += 1
    elif top.startswith(SETTINGS + "/"):
        # Settings' "Default home app" list (ACTION_HOME_SETTINGS), where no role request exists.
        nodes = settled_settings()
        found.append(f"said: {node_words(nodes)}")
        choice = next((n for n in nodes if n["text"] == "Guardian Mode"), None)
        check(choice is not None, f"Settings' home app screen doesn't list Guardian Mode ({top}): {node_words(nodes)}")
        sh(f"input tap {choice['x']} {choice['y']}")
        taps += 1
        back_to_setup()
    else:
        check(False, f"page 1's Turn on opened neither Android's home role request nor Settings: {top} ({screen_words('')})")
    holder = wait_for(lambda: PKG in home_holders(), 15)
    # Whether the role brought Display over other apps with it (on API 36 page 2 found it allowed).
    found.append(f"after the role, {sh(f'appops get {PKG} SYSTEM_ALERT_WINDOW').strip()[:80] or 'SYSTEM_ALERT_WINDOW: default'}")
    back = wait_for(lambda: showing("Step 1 of 6"), 20, interval=1)
    after = f"back on page 1: {back is not None} ({top_activity().split('/')[-1]})"
    mark = checklist_mark(HOME_LINE) if back is not None else "not on page 1"
    if back is not None and mark != "Done":
        wait_for(lambda: checklist_mark(HOME_LINE) == "Done", 10)
        mark = checklist_mark(HOME_LINE)
    found += [f"{taps} taps", after, f"\"{HOME_LINE}\": {mark}"]
    measurements["GM-CONS-003 home role"] = "; ".join(found)
    note("gm_cons_003", "; ".join(found))
    check(holder is not None, f"Guardian isn't the home app after the parent's taps ({home_holders()}); {'; '.join(found)}")
    check(back is not None, f"setup didn't come back on page 1 after Guardian became the home app; {'; '.join(found)}: {screen_words(PKG)}")
    check(mark == "Done", f"\"{HOME_LINE}\" isn't ticked back on page 1 ({mark}); {'; '.join(found)}")
    sh("input keyevent KEYCODE_HOME")


def to_pause_page(apk: str) -> None:
    """A plain install walked to page 2 ("Pause before sending money"), which asks for Usage
    access and then Display over other apps, as a parent who said "Not now" on page 1. Not
    with the home role: on API 36 holding it already allowed Display over other apps, so page 2
    never opened that screen (11-25 branch run)."""
    install_into_setup(apk, [])
    for op in ("GET_USAGE_STATS", "SYSTEM_ALERT_WINDOW"):
        check(not op_allowed(op), f"{op} is allowed straight after a plain install: {sh(f'appops get {PKG} {op}').strip()[:120]}")
    check(tap_until("Not now", "Step 2 of 6", "Step 1 of 6"), f"page 2 didn't follow: {screen_words(PKG)}")


def usage_access_in_setup(apk: str, **_) -> None:
    """GM-CONS-005: page 2's Turn on opens Settings on Usage access, straight on Guardian's own
    switch (Guardian passes its package with the intent), not the full list of apps. Turning
    it on and pressing Back comes back to page 2 with "Can tell which app is open" ticked. Which
    screen opened and how many taps and Back presses it took go to the measurements."""
    to_pause_page(apk)
    top = tap_to_leave_setup("Turn on", "Step 2 of 6")
    check(top.startswith(SETTINGS + "/"), f"page 2's Turn on didn't open Settings: {top} ({screen_words('')})")
    seen = turn_on_in_settings("GET_USAGE_STATS", "Usage access")
    back = wait_for(lambda: showing("Step 2 of 6"), 15, interval=1) is not None
    mark = "not on page 2"
    if back:
        wait_for(lambda: checklist_mark(USAGE_LINE) == "Done", 10)
        mark = checklist_mark(USAGE_LINE)
    found = (f"opened {'Guardian’s own switch' if seen['own'] else 'the full app list'} ({seen['activity']}); "
             f"{seen['taps']} taps in Settings, {seen['backs']} Back; Settings showed: {seen['first']}; "
             f"switch page: {seen['switch page']}; \"{USAGE_LINE}\": {mark}")
    measurements["GM-CONS-005 Usage access"] = found
    note("gm_cons_005", found)
    # Settings calls it "Usage access" on API 29 and "App usage data" on API 36.
    check(re.search(r"usage access|app usage data", (seen["first"] + seen["switch page"]).lower()) is not None,
          f"Settings didn't open on Usage access: {found}")
    check(back, f"Back from Usage access didn't land on page 2: {screen_words(PKG)}; {found}")
    check(mark == "Done", f"\"{USAGE_LINE}\" isn't ticked after turning Usage access on ({mark}); {found}")
    check(seen["own"], f"Usage access opened on the full app list, not Guardian's own switch: {found}")
    sh("input keyevent KEYCODE_HOME")


def overlay_in_setup(apk: str, **_) -> None:
    """GM-CONS-006: on page 2, after Usage access, Continue opens Settings on Display over other
    apps. On Android 10 that is Guardian's own switch (Guardian passes its package). Android 11
    and later ignore the package and open the full app list for every app, so there Guardian's
    instruction shown before Continue has to tell the parent to find Guardian Mode in the list.
    Either way the switch the instruction names ("Allow display over other apps") must be what
    Settings shows, and turning it on and pressing Back comes back to page 2 ticked, "All set"."""
    level = sdk()
    to_pause_page(apk)
    # Usage access first, as page 2 asks: allowed from the shell, as a parent would on that screen.
    top = tap_to_leave_setup("Turn on", "Step 2 of 6")
    check(top.startswith(SETTINGS + "/"), f"page 2's Turn on didn't open Settings: {top} ({screen_words('')})")
    sh(f"appops set {PKG} GET_USAGE_STATS allow")
    back_to_setup()
    check(wait_for(lambda: showing("Step 2 of 6"), 15, interval=1) is not None, f"Back from Usage access didn't land on page 2: {screen_words(PKG)}")
    wait_for(lambda: checklist_mark(USAGE_LINE) == "Done", 10)
    instruction = next_instruction()
    before = checklist_mark(OVERLAY_LINE)
    check(before == "Not yet", f"\"{OVERLAY_LINE}\" should be Not yet before Settings ({before}): {screen_words(PKG)}")
    top = tap_to_leave_setup("Continue", "Step 2 of 6")
    check(top.startswith(SETTINGS + "/"), f"Continue didn't open Settings: {top} ({screen_words('')})")
    seen = turn_on_in_settings("SYSTEM_ALERT_WINDOW", "Display over other apps")
    all_set = wait_for(lambda: find_text("All set") is not None, 15, interval=1) is not None
    found = (f"API {level}: instruction before: {instruction!r}; opened {'Guardian’s own switch' if seen['own'] else 'the full app list'} "
             f"({seen['activity']}); {seen['taps']} taps in Settings, {seen['backs']} Back; Settings showed: {seen['first']}; "
             f"switch page: {seen['switch page']}; page 2 All set after: {all_set}")
    measurements["GM-CONS-006 Display over other apps"] = found
    note("gm_cons_006", found)
    check("display over other apps" in (seen["first"] + seen["switch page"]).lower(), f"Settings didn't open on Display over other apps: {found}")
    check(all_set, f"page 2 didn't say All set after Display over other apps was turned on: {screen_words(PKG)}; {found}")
    named = re.findall(r'"([^"]+)"', instruction)
    check(not instruction.startswith("(no instruction") and all(n.lower() in seen["switch page"].lower() for n in named),
          f"Guardian's instruction {instruction!r} names something Settings' switch page doesn't show: {found}")
    if level < 30:
        check(seen["own"], f"Android 10 can open Guardian's own Display over other apps switch, but it opened the full list: {found}")
    elif not seen["own"]:
        check("guardian mode" in instruction.lower() and "list" in instruction.lower(),
              f"On API {level} Settings opens Display over other apps on the full app list ({seen['taps']} taps to Guardian's switch), "
              f"but Guardian's instruction {instruction!r} doesn't tell the parent to find Guardian Mode in the list first: {found}")
    sh("input keyevent KEYCODE_HOME")


BATTERY_LINE = "Android won't put Guardian to sleep"


def battery_exempt() -> bool:
    """Guardian is on Android's battery optimization allowlist (what "Allow" on the battery dialog sets)."""
    return re.search(rf"^\s*user,{re.escape(PKG)},", sh("dumpsys deviceidle whitelist"), re.M) is not None


def battery_page_in_setup(apk: str, **_) -> None:
    """GM-CONS-010: page 6 ("Keep Guardian awake") asks Android to let Guardian run in the
    background. A plain install, walked to page 6 with "Not now" on the pages before it, then
    Turn on: Android's own "always run in background?" question must come up, with an Allow
    button, as Guardian's instruction ("Tap "Allow".") says. A real tap on Allow puts Guardian on
    Android's battery allowlist and setup comes back on page 6 with the line ticked. What
    Android said goes to the measurements. An emulator has no OEM battery screens (Samsung's
    "Never sleeping apps", Motorola's own list); those stay a real-phone check."""
    install_into_setup(apk, [])
    sh(f"dumpsys deviceidle whitelist -{PKG}")
    check(not battery_exempt(), f"Guardian is already allowed to run in the background straight after a plain install: {sh('dumpsys deviceidle whitelist').strip()[:300]}")
    for n in range(1, 6):
        check(tap_until("Not now", f"Step {n + 1} of 6", f"Step {n} of 6"), f"page {n + 1} didn't follow: {screen_words(PKG)}")
    check(wait_for(lambda: showing("Step 6 of 6"), 10, interval=0.5) is not None, f"setup didn't reach page 6: {screen_words(PKG)}")
    top = tap_to_leave_setup("Turn on", "Step 6 of 6")
    found = [f"opened {top}"]
    wait_for(lambda: any(n["text"] for n in ui_nodes() if n["pkg"] != PKG and n["pkg"]), 10, interval=0.5)
    time.sleep(1)
    nodes = [n for n in ui_nodes() if n["pkg"] != PKG and n["pkg"]]
    words = node_words(nodes)
    found.append(f"said: {words}")
    allow = next((n for n in nodes if n["text"].strip().lower() == "allow" or n["res"] == "android:id/button1"), None)
    found.append(f"button: {allow['text'] if allow else 'none'}")
    if allow is None:
        measurements["GM-CONS-010 battery"] = "; ".join(found)
        check(False, f"Android's battery question has no Allow button, which Guardian's instruction tells the parent to tap: {'; '.join(found)}")
    check(re.search(r"background|battery", words, re.I) is not None,
          f"page 6's Turn on didn't open Android's question about running in the background: {'; '.join(found)}")
    sh(f"input tap {allow['x']} {allow['y']}")
    exempt = wait_for(battery_exempt, 10) is not None
    back = wait_for(lambda: top_activity().startswith(PKG + "/"), 10, interval=0.5) is not None
    if not back:
        back_to_setup()
    on_page = wait_for(lambda: showing("Step 6 of 6") or find_text("All set") is not None, 15, interval=1) is not None
    if on_page:
        wait_for(lambda: ticked(BATTERY_LINE), 10)
    mark = "All set" if find_text("All set") else checklist_mark(BATTERY_LINE)
    found += [f"allowlisted after Allow: {exempt}", f"back on page 6: {on_page}", f"\"{BATTERY_LINE}\": {mark}",
              "OEM battery screens: none on an emulator (check on the real phone)"]
    measurements["GM-CONS-010 battery"] = "; ".join(found)
    note("gm_cons_010", "; ".join(found))
    check(exempt, f"tapping Allow didn't put Guardian on Android's battery allowlist: {'; '.join(found)}")
    check(on_page, f"setup didn't come back on page 6 after Allow: {screen_words(PKG)}; {'; '.join(found)}")
    check(mark in ("All set", "Done"), f"\"{BATTERY_LINE}\" isn't ticked after Allow ({mark}); {'; '.join(found)}")
    sh("input keyevent KEYCODE_HOME")


def reinstall_starts_fresh(apk: str, **_) -> None:
    """GM-ROB-011: after uninstalling and installing again, setup starts fresh and nothing
    from before survives: no saved state or pictures, no protection running, not the home app."""
    fresh_app(apk)
    check(wait_for(service_running, 30) is not None, "service never started before the uninstall")
    time.sleep(3)
    check(read_state().get("onboardingDone") is True, "setup wasn't saved as done before the uninstall")
    sh(f"run-as {PKG} sh -c 'mkdir -p files/photos && echo x > files/photos/local-gm-rob-011.jpg'")
    said = sh(f"pm uninstall {PKG}").strip()
    check(not installed(PKG), f"Guardian is still installed after pm uninstall (pm said {said[:200]!r}; "
                              f"packages: {sh(f'pm list packages {PKG}').split()})")
    adb("install", "-r", apk, timeout=300)
    wake()
    left = sh(f"run-as {PKG} ls files files/datastore files/photos").strip()
    check(read_state() == {} and "guardian_state.json" not in left and "local-gm-rob-011" not in left,
          f"something from before the uninstall survived: {left[:300]!r} state={read_state()}")
    open_app(PKG)
    check(wait_text("How will this phone be used?", 20), f"Guardian didn't start setup again ({top_activity()})")
    check(read_state().get("onboardingDone") is not True, "setup is marked done after a reinstall")
    check(not service_running(), "protection is running before setup was done again")
    check(PKG not in home_holders(), f"Guardian is still the home app after a reinstall ({home_holders()})")
    sh("input keyevent KEYCODE_HOME")


def stopped_from_active_apps(apk: str, **_) -> None:
    """GM-SVC-003: the parent stops Guardian from Android's "Active apps" list (Quick
    Settings, API 33+). Its Stop button is the system's stop-app (stop the process and its
    services, keep alarms and jobs), which `am stop-app` runs (API 34+). The pass rule, from
    docs/SPEC.md design rule 3 and docs/POLICY.md §1 rule 4 (user-stoppable):
      1. Stop works: within 10 s the service is gone and so is "Guardian Mode is on".
      2. It stays stopped while the parent uses another app: not back within 15 s, and
         never running without its notification (no hidden protection).
      3. The next Home press brings it back, notification included, within 30 s (Guardian is
         the home app; the notification is how the parent sees it is on again).
      4. Nothing keeps it from coming back at the next boot: Android hasn't marked it
         stopped (a stopped app gets no BOOT_COMPLETED, GM-SVC-006's path), or, if it has,
         Guardian is still the home app, which the boot opens (GM-SVC-008's path).
    Point 4 doesn't reboot: GM-SVC-006 does, and each reboot risks the CI emulator not
    coming back (it didn't on the 10-30 and 10-31 API 36 branch runs).
    Stopped from a Notes app in front, as a parent would from any app."""
    if sdk() < 33:
        raise CheckSkipped(f"API {sdk()} has no Active apps list (Android 13 added it)")
    fresh_app(apk)
    check(wait_for(protected, 30) is not None,
          f"protection isn't on before the stop (service={service_running()} notification={protection_notification()!r})")
    open_app(NOTES)
    check(wait_for(lambda: NOTES in top_activity(), 10) is not None, f"Notes didn't open ({top_activity()})")
    pid = guardian_pid()
    out = sh(f"am stop-app {PKG}").strip()
    check(not re.search(r"Unknown command|Error|Exception", out), f"am stop-app isn't available on API {sdk()}: {out[:300]}")
    gone = wait_for(lambda: not service_running() and protection_notification() is None, 10)
    check(gone is not None, f"10 s after Stop the service={service_running()} notification={protection_notification()!r} "
                            f"pid {pid} -> {guardian_pid() or 'none'}")
    hidden: list[str] = []

    def back() -> bool:
        running, title = service_running(), protection_notification()
        if running and title is None:
            hidden.append(f"service running with no notification (pid {guardian_pid()})")
        return running or title is not None
    again = wait_for(back, 15)
    check(not hidden, hidden[0] if hidden else "")
    check(again is None, f"Guardian started again by itself {again or 0:.0f} s after the parent stopped it, with Notes in front "
                         f"(service={service_running()} notification={protection_notification()!r} last exit: {last_exit()} log: {guardian_log(4)})")
    stopped, holders = app_stopped(), home_holders()
    measurements["Stopped from Active apps: Android's stopped flag"] = str(stopped).lower()
    check(not stopped or PKG in holders, f"after Stop Android marks Guardian stopped (no BOOT_COMPLETED) and it isn't the home app ({holders})")

    wake()
    sh("input keyevent KEYCODE_HOME")
    took = wait_for(protected, 30)
    measurements["Stopped from Active apps: Home to protection on"] = f"{took:.0f} s" if took is not None else "never"
    check(took is not None, f"Home didn't bring protection back within 30 s (top={top_activity()} service={service_running()} "
                            f"notification={protection_notification()!r} stopped={app_stopped()})")


def apk_size(apk: str, shrunk_apk: str | None = None, **_) -> None:
    """GM-PERF-008: record the test APK's size; flag it past 150 MB. The shrunk build's size is recorded too."""
    mb = Path(apk).stat().st_size / 1_048_576
    measurements["Debug APK size"] = f"{mb:.1f} MB"
    if shrunk_apk and Path(shrunk_apk).is_file():
        measurements["Shrunk APK size"] = f"{Path(shrunk_apk).stat().st_size / 1_048_576:.1f} MB"
    check(mb < 150, f"debug APK is {mb:.1f} MB")


def service_starts(apk: str, **_) -> None:
    """GM-SVC-001 (host side): the protection service is running after setup."""
    fresh_app(apk)
    check(wait_for(service_running, 30) is not None, "GuardianService isn't running after setup")


def survives_reboot(apk: str, **_) -> None:
    """GM-SVC-006: the service is back after a reboot without opening anything."""
    fresh_app(apk)
    check(wait_for(service_running, 30) is not None, "service never started before the reboot")
    completed = reboot()
    took = wait_for(service_running, 90)
    # Counted from boot_completed, not from after reboot()'s 5 s settle.
    since_boot = time.time() - completed if took is not None else None
    measurements["Reboot: boot to service running"] = f"{since_boot:.0f} s" if since_boot is not None else "never"
    check(took is not None, f"GuardianService didn't come back within 90 s of boot ({diagnosis()} stopped={app_stopped()} home={home_holders()})")
    wake()


def broadcasts_idle(timeout: int = 120) -> None:
    """Waits until Android has delivered every queued broadcast. Right after a boot the queue
    still holds BOOT_COMPLETED for every app, and Guardian hears about calls through a
    PHONE_STATE receiver on that same queue, so a call placed then reaches it many seconds
    late. Android 10 may not have the command; then this returns at once."""
    try:
        sh("am wait-for-broadcast-idle", timeout=timeout)
    except subprocess.TimeoutExpired:
        print(f"  broadcasts still queued after {timeout} s")


def pause_card_after_reboot(apk: str, **_) -> None:
    """GM-PAUSE-043 + GM-SVC-006 second half: card after a call, then reboot, then Chase.

    This runs right after gm_svc_006_survivesReboot's reboot. On the 2026-10-25 and
    2026-10-26 API 36 runs (and 2026-10-24 d7804f3) the call's end was "not saved" when the
    phone was rebooted 2-8 s after hanging up: the PHONE_STATE broadcasts were still behind
    the boot broadcasts, so the reboot came before Guardian heard about the call at all. It
    passed whenever the previous check had spent longer after its boot. So the call waits for
    the broadcast queue, and the reboot waits until the end is saved, as it is within
    moments on a settled phone (gm_pause_042 reads the same saved end)."""
    fresh_app(apk)
    wait_for(service_running, 30)
    broadcasts_idle()
    standard_call()
    dismiss_safe_word()
    broadcasts_idle(60)
    took = wait_for(lambda: saved_call_end().endswith(("ago", "paused")), 30)
    saved = saved_call_end()
    measurements["Reboot check: hang-up to call end saved"] = f"{took:.0f} s" if took is not None else "never"
    check(took is not None, f"Guardian never saved the unknown call's end (30 s after hang-up and the broadcast queue idle): {saved}; {diagnosis()}")
    reboot()
    wake()
    wait_for(service_running, 60)
    before = f"{diagnosis()} pid={guardian_pid() or 'none'}"
    shown = pause_card_after_open()
    if not shown:
        raise CheckFailed(
            f"no pause card for Chase after an unknown call and a reboot inside the 30-minute window (call end before reboot: {saved}; "
            f"after boot: {before}; opening Chase: {'; '.join(open_notes)}; now: {diagnosis()} pid={guardian_pid() or 'none'}; "
            f"last exit: {last_exit()}; log: {guardian_log()})"
        )


def survives_update(apk: str, **_) -> None:
    """GM-SVC-007: reinstalling over the top keeps settings and restarts the service."""
    fresh_app(apk)
    check(wait_for(service_running, 30) is not None, "service never started")
    time.sleep(5)  # let the app finish writing its first-run defaults
    before = read_state()
    home_before = home_holders()
    adb("install", "-r", apk, timeout=300)
    took = wait_for(service_running, 60)
    check(took is not None, "service didn't come back after the update (MY_PACKAGE_REPLACED)")
    after = read_state()
    check(after.get("onboardingDone") is True, "setup has to be redone after the update")
    lost = sorted(k for k in before if k not in after)
    check(not lost, f"settings lost across the update: {lost}")
    check(before.get("config") == after.get("config"), "the helper's settings changed across the update")
    # The role controller re-checks roles after a package changes, on its own time: give it a moment.
    kept = wait_for(lambda: PKG in home_holders(), 30)
    check(kept is not None, f"Guardian lost the home role after the update (home before: {home_before!r}; 30 s after: {home_holders()!r})")


TESTING_APK_URL = (
    f"https://github.com/{os.environ.get('GITHUB_REPOSITORY', 'overconfidence7/guardian-new')}"
    "/releases/download/testing/guardian-mode-test.apk"
)


def package_version() -> str:
    out = sh(f"dumpsys package {PKG}")
    name = re.search(r"versionName=(\S+)", out)
    code = re.search(r"versionCode=(\d+)", out)
    return f"{name.group(1) if name else '?'} (versionCode {code.group(1) if code else '?'})"


def download_testing_apk(dest: Path) -> None:
    """The APK on the rolling "testing" release (test-apk.yml), what a test phone has."""
    last = ""
    for attempt in range(3):
        try:
            with urllib.request.urlopen(TESTING_APK_URL, timeout=120) as res, dest.open("wb") as out:
                shutil.copyfileobj(res, out)
            if dest.stat().st_size > 1_000_000:
                return
            last = f"only {dest.stat().st_size} bytes"
        except Exception as e:  # noqa: BLE001 - retried, then said
            last = str(e)
        # test-apk.yml deletes the release and makes it again on every push to main.
        time.sleep(20 * (attempt + 1))
    raise CheckFailed(f"couldn't download the testing build from {TESTING_APK_URL}: {last}")


def install(*args: str) -> str:
    """`adb install`, with what it printed on both streams (the failure reason goes to stderr)."""
    res = subprocess.run(["adb", "install", *args], capture_output=True, text=True, errors="replace", timeout=300)
    return f"{res.stdout.strip()} {res.stderr.strip()}".strip()


def apk_signer(path: str) -> str:
    """The APK's signing certificate digest, when apksigner is at hand (for the failure message)."""
    sdk_root = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or ""
    tools = sorted(Path(sdk_root, "build-tools").glob("*/apksigner")) if sdk_root else []
    if not tools:
        return "?"
    out = run_quietly([str(tools[-1]), "verify", "--print-certs", path], timeout=120)
    found = re.search(r"SHA-256 digest: ([0-9a-f]+)", out)
    return found.group(1)[:16] if found else "?"


def upgrade_from_testing_build(apk: str, **_) -> None:
    """GM-ROB-012: the testing build a test phone has (the "testing" release), set up in solo
    mode with the parent's settings (Guided, a lock code, a photo, every consent answered),
    then this build installed over it with `adb install -r`, as a phone gets the next testing
    build. CI signs with the same test key (android/testing) and a higher versionCode, so it is
    a real update. Everything must be kept, and the service must come back by itself."""
    previous = Path("guardian-mode-test.apk")
    download_testing_apk(previous)
    try:
        sh(f"pm uninstall {PKG}")
        out = install(str(previous))
        check("Success" in out, f"the testing build didn't install: {out[-400:]}")
        before_version = package_version()
        grant_everything()
        write_state({"onboardingDone": True})
        wake()
        sh("input keyevent KEYCODE_HOME")
        check(wait_for(service_running, 60) is not None, f"the testing build's service never started ({diagnosis()})")
        check(wait_for(lambda: "config" in read_state(), 30) is not None, "the testing build never saved its settings")

        # The parent's settings, on top of what the testing build saved itself.
        state = read_state()
        salt = "gm-rob-012-salt"
        state["config"]["lock"]["level"] = "GUIDED"
        photo_id = "local-gm-rob-012"
        state.update({
            "consent": {k: True for k in ("home", "pause", "calls", "checkIn", "reminders", "battery")},
            "consentAcceptedAt": int(time.time() * 1000) - 86_400_000,
            "lockCodeSalt": salt,
            "lockCodeHash": hashlib.sha256(f"{salt}:2580".encode()).hexdigest(),
            "localPhotos": [{"id": photo_id, "url": f"file:///data/user/0/{PKG}/files/photos/{photo_id}.jpg",
                             "fromName": "", "createdAt": int(time.time() * 1000)}],
        })
        write_state(state)
        png = Path("gm-photo.png")
        solid_png(png, PHOTO_RGB)
        adb("push", str(png), "/data/local/tmp/gm-photo.png")
        png.unlink()
        sh(f"run-as {PKG} mkdir -p files/photos")
        sh(f"run-as {PKG} sh -c 'cat /data/local/tmp/gm-photo.png > files/photos/{photo_id}.jpg'")
        sh("rm /data/local/tmp/gm-photo.png")
        wake()
        sh("input keyevent KEYCODE_HOME")
        check(wait_for(service_running, 60) is not None, "the testing build's service didn't start again with the parent's settings")
        check(wait_for(photo_showing, 20) is not None, f"the testing build doesn't show the photo on its home screen ({top_activity()})")
        time.sleep(3)
        before = read_state()
        check(before.get("config", {}).get("lock", {}).get("level") == "GUIDED", "the testing build didn't keep the Guided level it was given")

        # Leave Guardian in front, as on a phone, and install over it without opening anything after.
        out = install("-r", apk)
        check("Success" in out, f"this build didn't install over the testing build: {out[-400:]} "
                                f"(signers: testing {apk_signer(str(previous))}, this build {apk_signer(apk)}; installed {before_version})")
        after_version = package_version()
        measurements["Upgrade from the testing build: version before"] = before_version
        measurements["Upgrade from the testing build: version after"] = after_version
        took = wait_for(service_running, 60)
        check(took is not None, f"the service didn't come back by itself after the update ({diagnosis()})")
        measurements["Upgrade from the testing build: update to service running"] = f"{took:.0f} s"

        after = read_state()
        for key in ("onboardingDone", "consent", "consentAcceptedAt", "lockCodeHash", "lockCodeSalt", "localPhotos"):
            check(after.get(key) == before.get(key), f"{key} changed across the update: {before.get(key)!r} -> {after.get(key)!r}")
        changed = sorted(k for k, v in before.get("config", {}).items() if after.get("config", {}).get(k) != v)
        check(not changed, f"settings changed across the update: {changed} (lock level after: {after.get('config', {}).get('lock')})")
        size = sh(f"run-as {PKG} stat -c %s files/photos/{photo_id}.jpg").strip()
        check(size.isdigit() and int(size) > 0, f"the photo's file is gone after the update ({size or 'no output'})")
        kept = wait_for(lambda: PKG in home_holders(), 30)
        check(kept is not None, f"Guardian lost the home role after the update ({home_holders()!r})")
        wake()
        sh("input keyevent KEYCODE_HOME")
        check(wait_for(photo_showing, 20) is not None, f"the photo card isn't showing the picture after the update ({top_activity()})")
    finally:
        previous.unlink(missing_ok=True)


def force_stop_then_home(apk: str, **_) -> None:
    """GM-SVC-008: after a force stop, pressing Home brings protection back."""
    fresh_app(apk)
    check(wait_for(service_running, 30) is not None, "service never started")
    pid = sh(f"pidof {PKG}").strip()
    sh(f"am force-stop {PKG}")
    # Guardian is the home app, so Android may relaunch it on its own right away. What
    # matters is that the old process died and protection is back after Home.
    time.sleep(2)
    check(sh(f"pidof {PKG}").strip() != pid, "force-stop didn't stop Guardian")
    sh("input keyevent KEYCODE_HOME")
    took = wait_for(service_running, 60)
    measurements["Force stop: Home to service running"] = f"{took:.0f} s" if took is not None else "never"
    check(took is not None, "pressing Home didn't bring the service back")


def install_while_stopped(apk: str, **_) -> None:
    """GM-RACC-004: AnyDesk installed while Guardian is force-stopped (so it hears no
    package-added broadcast), then Home starts Guardian again. The warning comes once Guardian
    runs: the service's start-up install check finds what was installed while it was away.
    Measured from the Home press."""
    stub = "/data/local/tmp/stubs/anydesk.apk"
    anydesk = "com.anydesk.anydeskandroid"
    check(sh(f"ls {stub}").strip() == stub, f"the AnyDesk stand-in isn't on the phone at {stub} (run-device-suite.sh pushes it)")
    sh(f"pm uninstall {anydesk}")
    fresh_app(apk)
    check(wait_for(service_running, 30) is not None, f"the service never started after setup ({diagnosis()})")
    # The first install check only remembers what's there (apps from before setup never warn),
    # so wait for it before stopping Guardian, or AnyDesk would count as one of those.
    check(wait_for(lambda: read_state().get("packageSequence", 0) > 0, 30) is not None,
          f"Guardian never recorded its first install check ({diagnosis()})")
    try:
        # Notes in front, so Android has no home screen to bring back when Guardian is stopped.
        open_app(NOTES)
        time.sleep(2)
        sh(f"am force-stop {PKG}")
        time.sleep(2)
        check(not service_running(), f"force-stop didn't stop the service ({diagnosis()})")
        out = sh(f"pm install -r {stub}", timeout=120)
        check("Success" in out, f"pm install AnyDesk: {out.strip()[:200]}")
        check(not service_running(), f"Guardian's service came back on its own during the install, so nothing here tests a stopped Guardian ({diagnosis()})")
        pressed = time.time()
        sh("input keyevent KEYCODE_HOME")
        back = wait_for(service_running, 60)
        warned = wait_for(card_activity_up, 30)
        measurements["Install while stopped: Home to warning"] = f"{time.time() - pressed:.0f} s" if warned is not None else "never"
        check(back is not None, f"pressing Home didn't bring the service back ({diagnosis()})")
        check(warned is not None, f"no warning within 30 s of Guardian running again after AnyDesk was installed while it was stopped "
                                  f"(service back {back:.0f} s after Home; {diagnosis()}; Guardian's log: {guardian_log()})")
        events = [e for e in read_state().get("sharedEvents", []) if e.get("type") == "REMOTE_ACCESS_INSTALLED"]
        check(any((e.get("data") or {}).get("app") == "AnyDesk" for e in events),
              f"the warning showed but no REMOTE_ACCESS_INSTALLED event for AnyDesk was saved ({[e.get('data') for e in events]})")
    finally:
        sh(f"pm uninstall {anydesk}")


def cpu_ticks(pid: str) -> int | None:
    """User plus system CPU time of [pid] in clock ticks, from /proc/<pid>/stat (fields 14
    and 15), read as the app itself when the shell can't see other processes."""
    out = sh(f"cat /proc/{pid}/stat").strip()
    if ")" not in out:
        out = sh(f"run-as {PKG} cat /proc/{pid}/stat").strip()
    if ")" not in out:
        return None
    fields = out.rsplit(")", 1)[1].split()
    try:
        return int(fields[11]) + int(fields[12])
    except (IndexError, ValueError):
        return None


def loop_stats() -> dict:
    """What GuardianService's watch loop says about itself in `dumpsys activity service`
    (GuardianService.dump): how many looks it has taken, the wait after the last one, whether
    the screen was on then, and how many waits of each length. Empty when it couldn't be read."""
    out = sh(f"dumpsys activity service {SERVICE}")
    m = re.search(r"watch loop: looks=(\d+) lastWaitMillis=(\d+) screenOn=(true|false)", out)
    if not m:
        return {}
    waits = re.search(r"watch loop waits:(.*)", out)
    return {"looks": int(m.group(1)), "lastWait": int(m.group(2)), "screenOn": m.group(3) == "true",
            "waits": dict((int(k), int(v)) for k, v in re.findall(r"(\d+)ms=(\d+)", waits.group(1) if waits else ""))}


@contextlib.contextmanager
def screen_off_awake():
    """Screen off, with a kernel wake lock held so the emulator's CPU keeps running; on the way
    out the screen comes back on and the lock is let go. The API 29 emulator otherwise suspends
    its CPU with the screen off, and every adb shell command hangs until it wakes, for ten
    minutes at a time (GM-PERF-011 on 12-03, 12-11, 12-15 and 12-17). A phone's CPU runs while
    an app is busy too; the lock changes nothing about Guardian's own CPU time or its loop."""
    adb("root", ok=False)
    adb("wait-for-device", timeout=60)
    held = sh("echo guardian_checks > /sys/power/wake_lock && echo held").strip() == "held"
    print(f"  kernel wake lock for the screen-off sample: {'held' if held else 'not available'}")
    sh("input keyevent KEYCODE_SLEEP")
    try:
        yield
    finally:
        wake()
        if held:
            sh("echo guardian_checks > /sys/power/wake_unlock")
        adb("unroot", ok=False)
        adb("wait-for-device", timeout=60)


def screen_off_idle(apk: str, **_) -> None:
    """GM-PERF-011 (host side) and GM-SVC-013: with the screen off and no call, the service waits
    30 s between checks (core WatchCadenceTest), so Guardian's process should be idle nearly all
    the time. Samples its CPU time over 60 s with the screen off; the bar is 2% of one core, which
    on a phone is far less than the under-2%-a-day battery goal (docs/SPEC.md §2).

    GM-SVC-013 reads the loop itself, as `dumpsys activity service` reports it: over the same
    60 s it takes at most 3 looks and waits 30 s after each. Then, with the screen back on, it
    must look again every few seconds, which shows the count is the loop's and not stuck."""
    fresh_app(apk)
    check(wait_for(service_running, 30) is not None, f"the service never started after setup ({diagnosis()})")
    broadcasts_idle()
    check(wait_for(lambda: loop_stats().get("looks", 0) > 0, 20) is not None,
          f"dumpsys says nothing about Guardian's watch loop: {' '.join(sh(f'dumpsys activity service {SERVICE}').split())[-400:]}")
    hz_out = sh("getconf CLK_TCK").strip()
    hz = int(hz_out) if hz_out.isdigit() else 100
    with screen_off_awake():
        check(wait_for(lambda: "mWakefulness=Awake" not in sh("dumpsys power"), 10) is not None, "the screen didn't go off")
        time.sleep(10)  # let the screen-off broadcast and the loop's last fast check pass
        pid = guardian_pid()
        check(pid != "", "Guardian's process isn't running")
        before = cpu_ticks(pid)
        check(before is not None, f"couldn't read /proc/{pid}/stat")
        loop_before = loop_stats()
        window = 60
        time.sleep(window)
        check(guardian_pid() == pid, f"Guardian's process changed during the sample ({pid} -> {guardian_pid() or 'none'})")
        after = cpu_ticks(pid)
        loop_after = loop_stats()
        check(after is not None, f"couldn't read /proc/{pid}/stat after the sample")
        percent = (after - before) / hz / window * 100
        measurements["Screen off: Guardian CPU"] = f"{percent:.2f}% of one core over {window} s ({after - before} ticks at {hz} Hz)"
        check(percent < 2.0, f"Guardian used {percent:.2f}% of one core with the screen off and no call (bar: 2%; {after - before} ticks in {window} s)")
        check(bool(loop_before) and bool(loop_after), f"couldn't read the watch loop from dumpsys (before: {loop_before}, after: {loop_after})")
        looks_off = loop_after["looks"] - loop_before["looks"]
        measurements["GM-SVC-013 screen off: watch loop"] = f"{looks_off} looks in {window} s, last wait {loop_after['lastWait']} ms; waits so far {loop_after['waits']}"
        note("gm_svc_013", measurements["GM-SVC-013 screen off: watch loop"])
        check(not loop_after["screenOn"] and loop_after["lastWait"] == 30_000,
              f"with the screen off and no call the watch loop should wait 30 s; its last wait was {loop_after['lastWait']} ms (screen on: {loop_after['screenOn']})")
        check(looks_off <= 3, f"the watch loop looked {looks_off} times in {window} s with the screen off and no call (30 s waits allow 3)")
    time.sleep(5)
    on_before = loop_stats()
    time.sleep(30)
    on_after = loop_stats()
    check(bool(on_before) and bool(on_after), f"couldn't read the watch loop from dumpsys with the screen on (before: {on_before}, after: {on_after})")
    looks_on = on_after["looks"] - on_before["looks"]
    measurements["GM-SVC-013 screen on: watch loop"] = f"{looks_on} looks in 30 s, last wait {on_after['lastWait']} ms"
    check(on_after["screenOn"] and on_after["lastWait"] <= 3_000 and looks_on >= 8,
          f"with the screen back on the watch loop should look every 3 s or faster; it looked {looks_on} times in 30 s, "
          f"last wait {on_after['lastWait']} ms (screen on: {on_after['screenOn']}; {diagnosis()})")


def long_call_screen_off(apk: str, **_) -> None:
    """GM-PERF-012: an unknown call answered and left running with the screen off. Guardian ticks
    a call every 5 s with the screen off (WatchCadence.SCREEN_OFF_CALL_MILLIS), so its cost over
    the call should stay small next to the call itself: Guardian's CPU time over 3 minutes of the
    call (the case's 30 minutes scaled down; the cost is per tick, so it's the rate that matters)
    must stay under 2% of one core, the same bar as with the screen off and no call, and the loop
    must be on its 5 s call wait. The phone app's CPU over the same time goes to the measurements
    as the call's own cost. After hanging up, Guardian must save the call's end, so pause cards are armed."""
    fresh_app(apk)
    check(wait_for(service_running, 30) is not None, f"the service never started after setup ({diagnosis()})")
    broadcasts_idle()
    hz_out = sh("getconf CLK_TCK").strip()
    hz = int(hz_out) if hz_out.isdigit() else 100
    adb("emu", "gsm", "call", UNKNOWN)
    try:
        check(wait_for(lambda: call_state() == 1, 15) is not None, "the fake call never rang")
        time.sleep(2)
        adb("emu", "gsm", "accept", UNKNOWN, ok=False)
        if wait_for(lambda: call_state() == 2, 3) is None:
            sh("input keyevent KEYCODE_CALL")
        check(wait_for(lambda: call_state() == 2, 10) is not None, "couldn't answer the fake call")
        time.sleep(5)
        with screen_off_awake():
            check(wait_for(lambda: "mWakefulness=Awake" not in sh("dumpsys power"), 10) is not None, "the screen didn't go off during the call")
            time.sleep(10)
            pid = guardian_pid()
            check(pid != "", "Guardian's process isn't running")
            dialer_pids = [p for p in sh("pidof com.android.dialer com.google.android.dialer com.android.server.telecom").split() if p.isdigit()]
            before = cpu_ticks(pid)
            dialer_before = {p: cpu_ticks(p) for p in dialer_pids}
            loop_before = loop_stats()
            check(before is not None, f"couldn't read /proc/{pid}/stat")
            window = 180
            time.sleep(window)
            check(call_state() == 2, f"the call ended by itself during the sample (call state {call_state()})")
            check(guardian_pid() == pid, f"Guardian's process changed during the call ({pid} -> {guardian_pid() or 'none'})")
            after = cpu_ticks(pid)
            loop_after = loop_stats()
            check(after is not None, f"couldn't read /proc/{pid}/stat after the sample")
            dialer_ticks = sum((cpu_ticks(p) or 0) - (t or 0) for p, t in dialer_before.items() if t is not None)
        percent = (after - before) / hz / window * 100
        phone = f"{dialer_ticks / hz / window * 100:.2f}% of one core" if dialer_pids else "phone app not found"
        looks = loop_after.get("looks", 0) - loop_before.get("looks", 0)
        measurements["GM-PERF-012 call with the screen off: Guardian CPU"] = (
            f"{percent:.2f}% of one core over {window} s ({after - before} ticks at {hz} Hz); "
            f"the phone app: {phone}; watch loop {looks} looks, last wait {loop_after.get('lastWait', '?')} ms")
        note("gm_perf_012", measurements["GM-PERF-012 call with the screen off: Guardian CPU"])
        check(percent < 2.0, f"Guardian used {percent:.2f}% of one core during a call with the screen off (bar: 2%; the phone app: {phone})")
        check(bool(loop_before) and bool(loop_after), f"couldn't read the watch loop from dumpsys (before: {loop_before}, after: {loop_after})")
        check(loop_after["lastWait"] == 5_000 and looks <= window // 5 + 3,
              f"during a call with the screen off the watch loop should wait 5 s; it looked {looks} times in {window} s, "
              f"last wait {loop_after['lastWait']} ms (screen on: {loop_after['screenOn']})")
    finally:
        adb("emu", "gsm", "cancel", UNKNOWN, ok=False)
        wait_for(lambda: call_state() == 0, 10)
    check(wait_for(lambda: (read_state().get("lastUnknownCallEndedAt") or 0) > 0, 15) is not None,
          "after hanging up the long call, Guardian never saved its end (lastUnknownCallEndedAt)")


def notifications_denied(apk: str, **_) -> None:
    """GM-SVC-011: the parent turns off Guardian's notifications (POST_NOTIFICATIONS revoked,
    API 33+; `pm revoke` also ends its process, as Settings does). Guardian must come back when
    Home is pressed and keep protecting without its notification:
      1. the service runs again and is still a foreground service, which is what Android's
         "Active apps" list shows, notification or not;
      2. the home chip says "Check me", since reminders were agreed to and need notifications;
      3. after an unknown call, opening Chase still brings up the pause card (cards open
         directly over the app; only the notification fallback needs the permission).
    What the shade and the chip showed goes to the measurements. The permission is given back
    whatever happens."""
    if sdk() < 33:
        raise CheckSkipped(f"API {sdk()} has no notification permission (Android 13 added it)")
    fresh_app(apk)
    check(wait_for(service_running, 30) is not None, f"the service never started after setup ({diagnosis()})")
    consent = read_state().get("consent") or {}
    seen: list[str] = [f"reminders agreed to: {consent.get('reminders')}"]
    try:
        old_pid = guardian_pid()
        sh(f"pm revoke {PKG} android.permission.POST_NOTIFICATIONS")
        granted = "POST_NOTIFICATIONS: granted=true" in sh(f"dumpsys package {PKG} | grep POST_NOTIFICATIONS")
        check(not granted, "couldn't revoke POST_NOTIFICATIONS")
        # The 12-30 API 36 run saw the service "back in 0 s": that was the old process still
        # dying, and no card came later. So wait for the revoke to really end it first.
        ended = wait_for(lambda: guardian_pid() != old_pid, 15)
        seen.append(f"old process {old_pid or 'none'} ended by the revoke: {'in %.0f s' % ended if ended is not None else 'no'}")
        time.sleep(2)
        wake()
        sh("input keyevent KEYCODE_HOME")
        back = wait_for(service_running, 30)
        services = sh(f"dumpsys activity services {SERVICE}")
        foreground = "isForeground=true" in services
        title = protection_notification()
        seen.append(f"service back after Home: {'in %.0f s' % back if back is not None else 'no'}; foreground (Active apps): {foreground}; "
                    f"notification in the shade: {title!r}")
        check(back is not None, f"Guardian's service didn't come back after Home with notifications off ({diagnosis()})")
        check(foreground, f"with notifications off the service isn't a foreground service, so Active apps won't list it: {' '.join(services.split())[:300]}")

        wait_for(lambda: shield_bounds() is not None, 20)
        chip = next((n.get("content-desc", "") for n in dump_nodes(ui_dump()) if "What my family can see." in n.get("content-desc", "")), "")
        seen.append(f"home chip: {chip!r}")
        if consent.get("reminders"):
            check(chip.startswith("Check me"), f"with notifications off and reminders agreed to, the home chip says {chip!r}, not \"Check me\"")

        broadcasts_idle()
        standard_call()
        dismiss_safe_word()
        saved_in = wait_for(lambda: saved_call_end().endswith(("ago", "paused")), 30)
        check(saved_in is not None, f"with notifications off, Guardian never saved the unknown call's end: {saved_call_end()}; {diagnosis()}")
        card = pause_card_after_open()
        seen.append(f"pause card after an unknown call: {'shown' if card else 'not shown'}")
        check(card, f"with notifications off, opening Chase after an unknown call didn't bring up the pause card "
                    f"({'; '.join(open_notes)}; {'; '.join(seen)}; Guardian's log: {guardian_log()})")
    finally:
        sh(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS")
        measurements["GM-SVC-011 notifications off"] = "; ".join(seen)
        note("gm_svc_011", "; ".join(seen))


def killed_after_call(apk: str, **_) -> None:
    """GM-PAUSE-042: Android kills Guardian in the background after the call.

    What this tests is that the call's end survives the process dying. So, like
    gm_pause_043, it waits for the broadcast queue before the call and for the saved end
    before the kill (it runs right after the Doze check's call, and a PHONE_STATE broadcast
    can still be queued then), makes sure the kill happened, and waits for Android to
    restart the service before opening Chase. Each step that doesn't happen fails saying
    which, with what the phone looked like."""
    fresh_app(apk)
    wait_for(service_running, 30)
    broadcasts_idle()
    standard_call()
    dismiss_safe_word()
    broadcasts_idle(60)
    saved_in = wait_for(lambda: saved_call_end().endswith(("ago", "paused")), 30)
    saved = saved_call_end()
    check(saved_in is not None, f"Guardian never saved the unknown call's end (30 s after hang-up and the broadcast queue idle): {saved}; {diagnosis()}")
    open_app(NOTES)
    time.sleep(2)
    adb("root", ok=False)
    time.sleep(3)
    adb("wait-for-device")
    pid = sh(f"pidof {PKG}").strip()
    check(pid != "", "Guardian's process wasn't running to kill")
    out = sh(f"kill -9 {pid}").strip()
    check(wait_for(lambda: sh(f"pidof {PKG}").strip() != pid, 10) is not None, f"kill -9 {pid} didn't end Guardian's process ({out or 'no output'})")
    back = wait_for(service_running, 60)
    measurements["Process killed: kill to service running"] = f"{back:.0f} s" if back is not None else "never"
    check(back is not None, f"Android didn't restart GuardianService within 60 s of the kill ({diagnosis()})")
    after = diagnosis()
    check(pause_card_after_open(), f"no pause card for Chase after Android killed Guardian's process post-call (call end before kill: {saved}; service back after {back:.0f} s: {after}; now: {diagnosis()})")


def deep_idle_state() -> str:
    """Doze's deep state (IDLE while dozing, ACTIVE when not), or what came back instead."""
    return sh("dumpsys deviceidle get deep").strip() or "no answer"


def doze_call(apk: str, **_) -> None:
    """GM-SVC-009: an unknown call while the phone dozes still arms the tripwires.

    The 11-06 API 29 daily run failed this with only "no pause card", which couldn't tell a
    call Guardian missed in Doze from a card that didn't come afterwards (it said nothing
    else: the call's end had been saved, the service ran, Chase was in front). So each link
    is checked on its own and fails saying which: Guardian running before the screen goes
    off (API 29 takes 3.4-3.7 s to cold start, and fresh_app only waits 3 s), the phone really
    in Doze, the call's end saved while still in Doze (what Doze could break: Guardian hearing
    about the call at all), and then the card, with the safe-word card's fate, each try's
    view of the screen, and Guardian's own log lines (card starts, blocked background starts,
    deaths) in the message, since the job's logcat can't be read through the API."""
    fresh_app(apk)
    check(wait_for(service_running, 30) is not None, f"the service never started after setup ({diagnosis()})")
    broadcasts_idle()
    sh("input keyevent KEYCODE_SLEEP")
    time.sleep(2)
    forced = sh("dumpsys deviceidle force-idle").strip()
    before = deep_idle_state()
    check(before == "IDLE", f"the phone didn't go into Doze, so nothing here tests it (force-idle said {forced!r}; deep state {before})")
    try:
        standard_call()
        saved_in = wait_for(lambda: saved_call_end().endswith(("ago", "paused")), 30)
        saved = saved_call_end()
        during = deep_idle_state()
    finally:
        sh("dumpsys deviceidle unforce")
    check(saved_in is not None, f"Guardian never saved the end of an unknown call taken in Doze (30 s after hang-up, deep state {during}): {saved}; {diagnosis()}")
    measurements["Doze: hang-up to call end saved"] = f"{saved_in:.0f} s (deep state then: {during})"
    wake()
    safe_word = dismiss_safe_word()
    if pause_card_after_open():
        return
    raise CheckFailed(
        f"no pause card after an unknown call taken in Doze (call end saved {saved_in:.0f} s after hang-up, in deep state {during}; "
        f"safe-word card: {safe_word}; {'; '.join(open_notes) or 'no tries noted'}; now: {diagnosis()}; Guardian's log: {guardian_log()})"
    )


def memory(apk: str, shrunk_apk: str | None = None, **_) -> None:
    """GM-PERF-007: PSS on the home screen under 150 MB, measured on the shrunk build.

    The debug APK carries every class of every library; a Play install is R8-shrunk, so the
    budget is measured on the `benchmark` build type (release's shrinking, debug's package
    name and key). Without --shrunk-apk the debug APK is measured and the measurement says so."""
    if shrunk_apk is not None:
        check(Path(shrunk_apk).is_file(), f"shrunk APK not found at {shrunk_apk} (android: ./gradlew assembleBenchmark)")
    measured = shrunk_apk or apk
    fresh_app(measured)
    time.sleep(5)
    # dumpsys meminfo sometimes comes back empty or cut short on the API 29 emulator
    # (2026-11-24), so read it up to three times and, if it never parses, say what it returned.
    out, m = "", None
    # On 12-04 it printed the all-processes summary for the package name although Guardian
    # was running (no process matched), so later tries ask by pid instead.
    for attempt in range(3):
        target = (guardian_pid().split() or [PKG])[0] if attempt else PKG
        out = sh(f"dumpsys meminfo {target}")
        m = re.search(r"TOTAL PSS:\s+(\d+)", out) or re.search(r"^\s*TOTAL\s+(\d+)", out, re.M)
        if m:
            break
        time.sleep(3)
    if m is None:
        pid = sh(f"pidof {PKG}").strip() or "none"
        head = " ".join(out.split())[:300] or "(empty)"
        raise CheckFailed(f"couldn't read PSS from dumpsys meminfo (3 tries; pid: {pid}; output: {head})")
    mb = int(m.group(1)) / 1024
    build = "shrunk build" if shrunk_apk else "debug build"
    measurements["Home screen PSS"] = f"{mb:.0f} MB ({build})"
    check(mb < 150, f"home screen PSS is {mb:.0f} MB on the {build} (bar: 150 MB)")


def gfx_stats(pkg: str = PKG) -> dict:
    """Frame counts from `dumpsys gfxinfo` since its last reset: total, janky, and percentiles."""
    out = sh(f"dumpsys gfxinfo {pkg}")
    stats = {}
    for key, pattern in (
        ("total", r"Total frames rendered:\s*(\d+)"),
        ("janky", r"Janky frames:\s*(\d+)"),
        ("p50", r"50th percentile:\s*(\d+)ms"),
        ("p90", r"90th percentile:\s*(\d+)ms"),
        ("p99", r"99th percentile:\s*(\d+)ms"),
    ):
        m = re.search(pattern, out)
        if m:
            stats[key] = int(m.group(1))
    return stats


def screen_centre() -> tuple[int, int, int]:
    """x, and the y of a long swipe's two ends, for the screen's size."""
    sizes = re.findall(r"(\d+)x(\d+)", sh("wm size"))  # an override size, when there is one, comes last
    m = sizes[-1] if sizes else None
    w, h = (int(m[0]), int(m[1])) if m else (1080, 2400)
    return w // 2, int(h * 0.75), int(h * 0.3)


def jank(apk: str, shrunk_apk: str | None = None, **_) -> None:
    """GM-PERF-006: scroll the home screen and "What my family can see" up and down 20 times each
    and read `dumpsys gfxinfo`: janky frames under 5%. Measured on the shrunk build when there is
    one, as a Play install is (the debug build runs Compose without R8); the numbers go to the
    measurements either way. An emulator draws with a software GPU, where every app misses most
    frames, so Android's own Settings list is scrolled the same way as a reference: on such a
    device Guardian passes when its 90th percentile frame is no worse than twice the reference's
    (plus one 16 ms frame)."""
    measured = shrunk_apk if shrunk_apk and Path(shrunk_apk).is_file() else apk
    build = "shrunk build" if measured != apk else "debug build"
    fresh_app(measured)
    wait_for(lambda: shield_bounds() is not None, 20)
    x, low, high = screen_centre()

    def scroll(page: str, pkg: str = PKG, label: str = build) -> dict:
        sh(f"dumpsys gfxinfo {pkg} reset")
        for _ in range(20):
            sh(f"input swipe {x} {low} {x} {high} 250")
            sh(f"input swipe {x} {high} {x} {low} 250")
        time.sleep(1)
        stats = gfx_stats(pkg)
        check("total" in stats and "janky" in stats, f"couldn't read gfxinfo after scrolling {page}")
        pct = 100.0 * stats["janky"] / max(stats["total"], 1)
        measurements[f"GM-PERF-006 {page} ({label})"] = (
            f"{stats['janky']}/{stats['total']} janky frames ({pct:.1f}%), "
            f"50th/90th/99th percentile {stats.get('p50', '?')}/{stats.get('p90', '?')}/{stats.get('p99', '?')} ms"
        )
        stats["pct"] = pct
        return stats

    home = scroll("home screen")
    shield = shield_bounds()
    check(shield is not None, "the shield chip isn't on the home screen")
    left, top, right, bottom = shield
    sh(f"input tap {(left + right) // 2} {(top + bottom) // 2}")
    check(wait_text("What my family can see", 15), "tapping the shield chip didn't open \"What my family can see\"")
    family = scroll("What my family can see")
    note("gm_perf_006", "; ".join(f"{k}: {v}" for k, v in measurements.items() if k.startswith("GM-PERF-006")))
    sh("input keyevent KEYCODE_HOME")
    check(home["total"] >= 20 and family["total"] >= 20,
          f"too few frames drawn to judge (home {home['total']}, family page {family['total']})")
    if home["pct"] < 5 and family["pct"] < 5:
        return
    # Over the bar: judge against a reference app scrolled on this same device.
    settings = "com.android.settings"
    sh(f"am start -W -n {settings}/.Settings")
    wait_for(lambda: settings in sh("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'"), 15)
    time.sleep(2)
    ref = scroll("Android Settings (reference)", settings, "same swipes")
    sh("input keyevent KEYCODE_HOME")
    check(ref["total"] >= 20 and "p90" in ref, f"couldn't measure the reference scroll (Settings drew {ref['total']} frames)")
    check(ref["pct"] >= 25,
          f"janky frames on the {build}: home {home['pct']:.1f}%, \"What my family can see\" {family['pct']:.1f}% "
          f"(bar: under 5%, and Android Settings only had {ref['pct']:.1f}% here, so this isn't the emulator's GPU)")
    bar = 2 * ref["p90"] + 16
    worst = max(home.get("p90", 10**6), family.get("p90", 10**6))
    note("gm_perf_006", f"software-GPU device: Settings {ref['pct']:.1f}% janky, p90 {ref['p90']} ms; Guardian's bar p90 <= {bar} ms")
    check(worst <= bar,
          f"90th percentile frame on the {build}: home {home.get('p90', '?')} ms, family page {family.get('p90', '?')} ms; "
          f"Android Settings on the same device: {ref['p90']} ms (bar: {bar} ms)")


def free_mb(path: str = "/data") -> int:
    """Space left for apps on the data partition, in MB."""
    lines = sh(f"df -k {path}").strip().splitlines()
    fields = lines[-1].split() if lines else []
    return int(fields[3]) // 1024 if len(fields) > 3 and fields[3].isdigit() else -1


def fill_storage(leave_mb: int) -> int:
    """Fills /data with one file until about [leave_mb] MB are left; returns what's left."""
    sh("rm -f /data/local/tmp/gm-fill")
    size = free_mb() - leave_mb
    check(size > 0, f"couldn't read the free space on /data ({sh('df -k /data').strip()[:200]})")
    out = sh(f"fallocate -l {size}m /data/local/tmp/gm-fill 2>&1")
    if "not found" in out or "inaccessible" in out or free_mb() > leave_mb + 64:
        # No fallocate (or it didn't take): write zeros instead, a few GB at most on an emulator.
        sh("rm -f /data/local/tmp/gm-fill")
        sh(f"dd if=/dev/zero of=/data/local/tmp/gm-fill bs=1048576 count={size} 2>&1", timeout=900)
    return free_mb()


def storage_full(apk: str, **_) -> None:
    """GM-ROB-004: with only a few MB left on the phone, share a picture to the photo card,
    take an unknown call and open Chase (a pause card and its event), then pause everything for
    an hour on "What my family can see" (a settings change). Guardian mustn't crash; what each
    step did is recorded. The filler file is removed whatever happens."""
    fresh_app(apk)
    wait_for(service_running, 30)
    sh("logcat -b crash -c")
    seen: list[str] = []
    try:
        # The picture goes onto the phone first: adb can't push it once the disk is full.
        source = push_picture("gm-full.png")
        left = fill_storage(8)
        seen.append(f"{left} MB left")
        measurements["GM-ROB-004 space left after filling"] = f"{left} MB"
        check(0 <= left < 64, f"couldn't fill the storage (still {left} MB free)")

        # A picture shared to the photo card.
        photos_before = len(read_state().get("localPhotos", []))
        sh(f"am start -a android.intent.action.SEND -t image/png --eu android.intent.extra.STREAM file://{source} "
           f"-n {PKG}/app.guardianmode.ui.home.SharePhotosActivity")
        added = wait_text("Added to your photo card", 20)
        photos_after = len(read_state().get("localPhotos", []))
        seen.append(f"share: {'said added' if added else 'showed: ' + screen_words(PKG)[:160]}; pictures saved {photos_before} -> {photos_after}")
        sh("input keyevent KEYCODE_HOME")
        time.sleep(2)

        # An unknown call, then Chase: the pause card and its event.
        events_before = len(read_state().get("sharedEvents", []))
        standard_call()
        dismiss_safe_word()
        card = pause_card_after_open()
        events_after = len(read_state().get("sharedEvents", []))
        seen.append(f"pause card after the call: {'shown' if card else 'not shown'}; events kept {events_before} -> {events_after}")

        # A settings change: pause everything for an hour.
        sh("input keyevent KEYCODE_HOME")
        wait_for(lambda: shield_bounds() is not None, 20)
        shield = shield_bounds()
        paused = "the shield chip wasn't on the home screen"
        pause_ok = False
        if shield is not None:
            left_x, top, right, bottom = shield
            sh(f"input tap {(left_x + right) // 2} {(top + bottom) // 2}")
            if wait_text("What my family can see", 15) and tap_text_scrolling("Pause everything for 1 hour", swipes=4):
                saved = wait_for(lambda: (read_state().get("pausedUntil") or 0) > 0, 10) is not None
                shown = wait_text_scrolling("Paused until" if saved else "Guardian couldn't pause", 6)
                said = "\"Paused until\"" if saved else "that it couldn't pause"
                paused = f"{'saved' if saved else 'not saved'}, {'says' if shown else 'does not say'} {said}"
                if not shown:
                    paused += f" (screen: {screen_words(PKG)[:240]})"
                pause_ok = shown
            else:
                paused = f"couldn't reach the pause button ({screen_words(PKG)[:160]})"
        seen.append(f"pause for 1 hour: {paused}")
        sh("input keyevent KEYCODE_HOME")
        time.sleep(2)
        crashes = guardian_crashes()
        alive = guardian_pid() != ""
        seen.append(f"crashes: {len(crashes)}; process running: {alive}")
    finally:
        sh("rm -f /data/local/tmp/gm-fill")
        measurements["GM-ROB-004 with storage full"] = "; ".join(seen)
        note("gm_rob_004", "; ".join(seen))
    check(not crashes, f"Guardian crashed with the storage full: {' | '.join(c[:300] for c in crashes[:2])}")
    check(alive, f"Guardian's process wasn't running after the steps with the storage full ({diagnosis()})")
    # A pause that saved shows when it ends; one that couldn't be saved says so (12-18: neither showed).
    check(pause_ok, f"\"Pause everything for 1 hour\" with the storage full: {paused}")
    check(wait_for(service_running, 30) is not None, "GuardianService wasn't running after the storage was freed again")


def kill_guardian() -> str:
    """Ends Guardian's process the way Android does when it needs the memory: kill -9, as root.
    (`am kill` only takes cached processes, and Guardian runs a foreground service.) Returns the
    pid it had."""
    adb("root", ok=False)
    time.sleep(3)
    adb("wait-for-device")
    pid = guardian_pid()
    check(pid != "", f"Guardian's process wasn't running to kill ({diagnosis()})")
    out = sh(f"kill -9 {pid}").strip()
    check(wait_for(lambda: guardian_pid() != pid, 10) is not None, f"kill -9 {pid} didn't end Guardian's process ({out or 'no output'})")
    return pid


def guardian_crashes() -> list[str]:
    """Guardian's crashes in the crash log since it was last cleared, one short line each."""
    out = sh("logcat -d -b crash", timeout=60)
    blocks = re.split(r"(?=FATAL EXCEPTION)", out)
    return [" ".join(b.split())[:300] for b in blocks if re.search(rf"Process: {re.escape(PKG)}\b", b)]


def shield_bounds() -> tuple[int, int, int, int] | None:
    """Bounds of the home screen's shield chip ("<state>. What my family can see.")."""
    return next((node_bounds(n) for n in dump_nodes(ui_dump()) if "What my family can see." in n.get("content-desc", "")), None)


def keyboard_up() -> bool:
    """The soft keyboard is showing."""
    return re.search(r"mInputShown=true|isInputViewShown=true", sh("dumpsys input_method")) is not None


def lock_level(state: dict) -> str:
    """The saved lock level (the state file leaves out the default, Simple)."""
    return ((state.get("config") or {}).get("lock") or {}).get("level", "SIMPLE")


def push_picture(name: str) -> str:
    """A small PNG in Guardian's own files folder; returns its path on the phone."""
    png = Path("gm-picture.png")
    solid_png(png, PHOTO_RGB)
    adb("push", str(png), "/data/local/tmp/gm-picture.png")
    png.unlink()
    sh(f"run-as {PKG} sh -c 'cat /data/local/tmp/gm-picture.png > files/{name}'")
    sh("rm /data/local/tmp/gm-picture.png")
    return f"/data/user/0/{PKG}/files/{name}"


def process_death_everywhere(apk: str, **_) -> None:
    """GM-ROB-001: on each screen in turn (a setup page, setup's lock code page, lock settings, a
    pause card, the Help preview, the share page) the parent leaves Guardian, Android kills its
    process, and the parent comes back by repeating what they did (Recents has none of these:
    the home screen, cards, Help and the share page are all left out of it). Each must come
    back without a crash, on a sensible screen, with nothing half saved: setup not marked done,
    no lock code from nowhere, a lock level that was picked still picked, a shared picture once.
    Every screen is tried and what each came back to goes to the measurements; the check fails
    at the end with everything that went wrong."""
    seen: list[str] = []
    problems: list[str] = []

    def come_back(where: str, expect: list[str], timeout: float = 20) -> str:
        shown = wait_for(lambda: any(find_text(t) for t in expect), timeout, interval=1)
        top = top_activity().split("/")[-1]
        if shown is None:
            problems.append(f"{where}: came back to none of {expect} ({top}: {screen_words('')[:200]})")
            return ""
        return next((t for t in expect if find_text(t)), "")

    # A setup page, then setup's lock code page: a plain install, so the phone's own launcher is home.
    install_into_setup(apk, [])
    sh("logcat -b crash -c")
    check(tap_until("Not now", "Step 2 of 6", "Step 1 of 6"), f"page 2 didn't follow: {screen_words(PKG)}")
    sh("input keyevent KEYCODE_HOME")
    wait_for(lambda: not top_activity().startswith(PKG + "/"), 10)
    kill_guardian()
    open_app(PKG)
    back = come_back("setup page 2", ["Step 2 of 6", CONSENT_TITLES[1], "How will this phone be used?"])
    seen.append(f"setup page 2 -> {back or 'nothing sensible'}")
    if back and back not in ("Step 2 of 6", CONSENT_TITLES[1]):
        problems.append(f"setup page 2: came back to {back!r}, not the page the parent was on")
    if back:
        for n in range(2, 7):
            check(tap_until("Not now", f"Step {n + 1} of 6" if n < 6 else "How locked down should this phone be?", f"Step {n} of 6"),
                  f"setup didn't move on from page {n}: {screen_words(PKG)}")
        check(tap_text("Locked"), f"no \"Locked\" on the lock level page: {screen_words(PKG)}")
        time.sleep(1)
        check(tap_until("Next", "Pick a lock code", "How locked down should this phone be?"), f"the lock code page didn't follow: {screen_words(PKG)}")
        sh("input keyevent KEYCODE_HOME")
        wait_for(lambda: not top_activity().startswith(PKG + "/"), 10)
        kill_guardian()
        open_app(PKG)
        back = come_back("setup's lock code page", ["Pick a lock code", "How locked down should this phone be?"])
        state = read_state()
        seen.append(f"setup lock code page -> {back or 'nothing sensible'} (saved: done={state.get('onboardingDone')}, "
                    f"level={lock_level(state)}, code set={bool(state.get('lockCodeHash'))})")
        if state.get("onboardingDone") is True:
            problems.append("setup's lock code page: setup is marked done though no code was ever set")
        if state.get("lockCodeHash"):
            problems.append("setup's lock code page: a lock code is saved though none was typed")
    sh("input keyevent KEYCODE_HOME")

    # After setup: Guardian is the home screen, so the parent leaves for Notes, not Home.
    fresh_app(apk)
    check(wait_for(service_running, 30) is not None, f"the service never started after setup ({diagnosis()})")
    broadcasts_idle()

    # Lock settings: the shield, then "Set up a lock", then Guided.
    wait_for(lambda: shield_bounds() is not None, 20)
    shield = shield_bounds()
    if shield is None:
        problems.append(f"lock settings: no shield on the home screen ({screen_words(PKG)[:200]})")
    else:
        sh(f"input tap {(shield[0] + shield[2]) // 2} {(shield[1] + shield[3]) // 2}")
        wait_text("Phone lock", 10)
        # The button is at the foot of a long page. A tap while the page is still flinging only
        # stops the fling (the 12-02 branch run, API 29 and 36), so find it, let the page settle, then tap.
        # Lock settings may open scrolled down, past its title, so they are known by the level names.
        def in_lock_settings() -> bool:
            if find_text("Guided") is not None and find_text("Locked") is not None:
                return True
            # Lock settings with no code open on "Pick a code", whose field takes the focus, and on
            # API 36 the keyboard then comes up over them and the UI dump reads only the keyboard
            # (the 12-02 branch runs). Back with the keyboard up only closes it.
            if keyboard_up():
                sh("input keyevent KEYCODE_BACK")
                time.sleep(1)
                return find_text("Guided") is not None and find_text("Locked") is not None
            return False
        for _ in range(3):
            if in_lock_settings():
                break
            for _ in range(7):
                if find_text("Set up a lock"):
                    break
                sh("input swipe 540 1600 540 900 400")
                time.sleep(1)
            time.sleep(2)
            tap_text("Set up a lock")
            if wait_for(in_lock_settings, 8, interval=1) is not None:
                break
        if not in_lock_settings():
            problems.append(f"lock settings: \"Set up a lock\" didn't open them ({screen_words(PKG)[:200]})")
        else:
            tap_text("Guided")
            picked = wait_for(lambda: lock_level(read_state()) == "GUIDED", 10) is not None
            open_app(NOTES)
            time.sleep(2)
            kill_guardian()
            sh("input keyevent KEYCODE_HOME")
            home = wait_for(lambda: shield_bounds() is not None, 20) is not None
            if not home and top_activity().startswith("com.google.android.gms/"):
                # On the 12-06 API 36 branch run Google Play services' own account screen
                # ("Something went wrong") came up over Home here, nothing Guardian opened.
                # Close it the way the parent would and press Home again.
                gms = f"{top_activity()}: {screen_words('')[:120]}"
                measurements["GM-ROB-001 Google Play services screen over Home"] = gms
                note("gm_rob_001", f"closed Google Play services' screen over Home: {gms}")
                sh("input keyevent KEYCODE_BACK")
                time.sleep(1)
                sh("input keyevent KEYCODE_HOME")
                home = wait_for(lambda: shield_bounds() is not None, 20) is not None
            if not home:
                problems.append(f"lock settings: Home after the kill didn't show Guardian's home screen ({top_activity()}: {screen_words('')[:200]})")
            state = read_state()
            seen.append(f"lock settings -> {'home' if home else 'nothing sensible'} (Guided saved before the kill: {picked}; after: "
                        f"level={lock_level(state)}, code set={bool(state.get('lockCodeHash'))})")
            if picked and lock_level(state) != "GUIDED":
                problems.append(f"lock settings: the level picked before the kill was lost ({lock_level(state)})")
            if state.get("lockCodeHash"):
                problems.append("lock settings: a lock code is saved though none was typed")

    # A pause card: a short unknown call, then Chase.
    standard_call(talk_seconds=5)
    wait_for(lambda: saved_call_end().endswith(("ago", "paused")), 30)
    open_app(CHASE)
    if not pause_card_within(8):
        problems.append(f"card: no pause card for Chase after the call, so nothing to test ({diagnosis()})")
    else:
        open_app(NOTES)
        time.sleep(2)
        kill_guardian()
        open_app(CHASE)
        card_again = pause_card_within(8)
        top = top_activity()
        seen.append(f"pause card -> {'the card again' if card_again else top.split('/')[-1]}")
        if not card_again and CHASE not in top:
            problems.append(f"card: opening Chase again showed neither the card nor Chase ({top})")
    sh("input keyevent KEYCODE_HOME")

    # The Help preview, as Guardian opens it after the screen picture is taken.
    path = push_picture("gm-help.png")
    adb("root", ok=False)
    time.sleep(3)
    adb("wait-for-device")
    sh(f"am start -n {PKG}/app.guardianmode.ui.help.HelpActivity --es preview {path}")
    if not wait_text("Send this to your family?", 15):
        problems.append(f"help: the preview didn't open ({top_activity()}: {screen_words(PKG)[:200]})")
    else:
        open_app(NOTES)
        time.sleep(2)
        kill_guardian()
        sh("input keyevent KEYCODE_HOME")
        wait_for(lambda: shield_bounds() is not None, 20)
        tile = find_desc("Help")
        for _ in range(3):
            if tile is not None:
                break
            sh("input swipe 540 1600 540 700 300")  # the Help button is the last one, maybe below the fold
            time.sleep(1)
            tile = find_desc("Help")
        if tile is None:
            problems.append(f"help: no Help button on the home screen after the kill ({screen_words(PKG)[:200]})")
        else:
            sh(f"input tap {(tile[0] + tile[2]) // 2} {(tile[1] + tile[3]) // 2}")
            back = come_back("help preview", ["Send this to your family?", "Ask your family for help"])
            pictured = find_desc("Picture of your screen") is not None
            seen.append(f"help preview -> {back or 'nothing sensible'}" + (f" (picture shown: {pictured})" if back.startswith("Send") else ""))
            if back.startswith("Send") and not pictured:
                problems.append("help: the preview came back without the picture it would send")
    sh("input keyevent KEYCODE_HOME")

    # The share page, shared to again after the kill.
    source = push_picture("gm-share.png")
    share = (f"am start -a android.intent.action.SEND -t image/png --eu android.intent.extra.STREAM file://{source} "
             f"-n {PKG}/app.guardianmode.ui.home.SharePhotosActivity")
    sh(share)
    if not wait_text("Added to your photo card", 20):
        problems.append(f"share: the first share didn't say it was added ({top_activity()}: {screen_words(PKG)[:200]})")
    else:
        open_app(NOTES)
        time.sleep(2)
        kill_guardian()
        sh(share)
        added = wait_text("Added to your photo card", 20)
        wait_for(lambda: len(read_state().get("localPhotos", [])) >= 2, 10)
        photos = read_state().get("localPhotos", [])
        share_pages = sh("dumpsys activity activities").count("SharePhotosActivity")
        files = [p.get("id") for p in photos if sh(f"run-as {PKG} ls files/photos/{p.get('id')}.jpg").strip().endswith(".jpg")]
        seen.append(f"share page -> {'added' if added else screen_words(PKG)[:120]} ({len(photos)} pictures saved, {len(files)} with their file)")
        if not added:
            problems.append(f"share: sharing again after the kill didn't say it was added ({top_activity()})")
        if len(photos) != 2 or len(files) != 2:
            problems.append(f"share: expected the two shared pictures, each with its file; saved {len(photos)}, {len(files)} with files "
                            f"({[(p.get('id', '')[-8:], p.get('createdAt')) for p in photos]}; share page records: {share_pages}; "
                            f"Guardian's log: {guardian_log(4)})")
    sh("input keyevent KEYCODE_HOME")

    crashes = guardian_crashes()
    if crashes:
        problems.append(f"Guardian crashed: {' || '.join(crashes[:3])}")
    measurements["GM-ROB-001 process death"] = "; ".join(seen)
    note("gm_rob_001", "; ".join(seen))
    check(not problems, f"{' | '.join(problems)} (came back: {'; '.join(seen)})")


HEAVY_APPS = [
    "com.android.chrome", "com.google.android.apps.maps", "com.google.android.youtube", "com.google.android.apps.photos",
    "com.google.android.gm", "com.google.android.calendar", "com.google.android.apps.messaging", "com.google.android.contacts",
    "com.android.contacts", "com.google.android.dialer", "com.android.settings", "com.android.camera2", NOTES,
]


def mem_available_mb() -> int:
    m = re.search(r"MemAvailable:\s+(\d+) kB", sh("cat /proc/meminfo"))
    return int(m.group(1)) // 1024 if m else -1


def low_memory_kills() -> int:
    """How many processes Android has killed for memory since boot, as its event log tells."""
    out = sh("logcat -d -b events", timeout=60)
    return len(re.findall(r"am_kill .*(?:lmk|low ?mem|empty|cached)|killinfo", out, re.I))


def low_memory(apk: str, **_) -> None:
    """GM-SVC-010: with the phone short of memory, protection still works. Every heavy app the
    image has is opened, then a shell process takes all but about 250 MB of the memory left
    (held until the end, at the foreground's priority, so Android's low-memory killer clears
    the background first) and Guardian is told memory is critical. Then GM-PAUSE-001: an
    unknown call and Chase, and the pause card must come. Whether Android killed Guardian on
    the way, how many apps it killed and how much memory was left go to the measurements."""
    fresh_app(apk)
    if wait_for(service_running, 30) is None:
        # On the 12-02 API 29 branch run, right after gm_fam_006 turned airplane mode off, Home
        # after setup showed the old launcher and the service never started: press Home again.
        print(f"  service not running 30 s after setup ({diagnosis()}; home: {home_holders()}); pressing Home again")
        sh(f"cmd role add-role-holder android.app.role.HOME {PKG}")
        wake()
        sh("input keyevent KEYCODE_HOME")
    check(wait_for(service_running, 30) is not None, f"the service never started after setup ({diagnosis()}; home: {home_holders()})")
    broadcasts_idle()
    pid = guardian_pid()
    kills_before = low_memory_kills()
    opened = [p for p in HEAVY_APPS if installed(p)]
    for package in opened:
        open_app(package)
        time.sleep(4)
    sh("input keyevent KEYCODE_HOME")
    free_before = mem_available_mb()
    hog_mb = max(0, min(1536, free_before - 250))
    hog = subprocess.Popen(
        ["adb", "shell", f"echo 0 > /proc/self/oom_score_adj; (head -c {hog_mb * 1048576} /dev/zero; sleep 600) | tail -c {hog_mb * 1048576} > /dev/null"],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    try:
        time.sleep(15)
        free_during = mem_available_mb()
        trim = sh(f"am send-trim-memory {PKG} RUNNING_CRITICAL").strip()
        kills = low_memory_kills() - kills_before
        squeezed = f"{len(opened)} apps opened ({', '.join(p.split('.')[-1] for p in opened)}); {hog_mb} MB taken; MemAvailable {free_before} -> {free_during} MB; {kills} processes killed for memory; trim: {trim[:80] or 'sent'}"
        check(free_during < free_before - hog_mb // 3 or kills > 0, f"the phone never got short of memory, so nothing here tests it: {squeezed}")
        wake()
        standard_call(talk_seconds=10)
        saved_in = wait_for(lambda: saved_call_end().endswith(("ago", "paused")), 30)
        saved = saved_call_end()
        shown = pause_card_after_open()
        after_pid = guardian_pid()
        running = wait_for(service_running, 30) is not None
        free_end = mem_available_mb()
    finally:
        sh("pkill -f 'sleep 600'")
        hog.terminate()
        try:
            hog.wait(timeout=20)
        except subprocess.TimeoutExpired:
            hog.kill()
    killed = "yes" if after_pid != pid else "no"
    measurements["GM-SVC-010 low memory"] = f"{squeezed}; MemAvailable at the card {free_end} MB; Guardian killed on the way: {killed} ({pid} -> {after_pid or 'none'}); card: {shown}"
    note("gm_svc_010", measurements["GM-SVC-010 low memory"])
    check(saved_in is not None, f"Guardian never saved the unknown call's end with memory short: {saved}; {diagnosis()}; {squeezed}")
    check(shown, f"no pause card for Chase with memory short ({squeezed}; Guardian killed on the way: {killed}; {'; '.join(open_notes)}; {diagnosis()}; Guardian's log: {guardian_log()})")
    check(running, f"Guardian's service isn't running after the card with memory short ({diagnosis()})")


def set_airplane_mode(on: bool) -> None:
    if sdk() >= 30:
        sh(f"cmd connectivity airplane-mode {'enable' if on else 'disable'}")
    else:
        adb("root", ok=False)
        time.sleep(3)
        adb("wait-for-device")
        sh(f"settings put global airplane_mode_on {1 if on else 0}")
        sh(f"am broadcast -a android.intent.action.AIRPLANE_MODE --ez state {'true' if on else 'false'}")
    for radio in ("wifi", "data"):
        sh(f"svc {radio} {'disable' if on else 'enable'}")


def has_network() -> bool:
    out = sh("dumpsys connectivity")
    m = re.search(r"Active default network:\s*(\S+)", out)
    return bool(m) and m.group(1).lower() != "none"


def offline_pairing(apk: str, **_) -> None:
    """GM-FAM-006: a setup code entered in airplane mode says the phone isn't connected, and
    says it soon (no spinner forever). A plain install walked to "Enter your setup code", the
    network turned off, a well-formed code typed and Continue tapped; the time to the message
    goes to the measurements."""
    sh(f"pm uninstall {PKG}")
    adb("install", "-r", apk, timeout=300)
    wake()
    open_app(PKG)
    check(wait_text("How will this phone be used?", 20), f"Guardian didn't open on the role choice ({top_activity()})")
    check(tap_until("Make this phone simpler", "Make your phone easier to use.", "How will this phone be used?"), f"Welcome didn't follow: {screen_words(PKG)}")
    check(tap_until("Set up with my family", "Enter your setup code", "Make your phone easier to use."), f"the code page didn't follow: {screen_words(PKG)}")
    set_airplane_mode(True)
    try:
        offline = wait_for(lambda: not has_network(), 20) is not None
        check(offline, f"the network didn't go away in airplane mode: {' '.join(re.findall(r'Active default network:.*', sh('dumpsys connectivity')))}")
        field = find_desc("Setup code")
        check(field is not None, f"no setup code field: {screen_words(PKG)}")
        sh(f"input tap {(field[0] + field[2]) // 2} {(field[1] + field[3]) // 2}")
        sh("input text ABCDEF")
        time.sleep(1)
        if not tap_text_scrolling("Continue", swipes=2):
            sh("input keyevent KEYCODE_ENTER")  # the keyboard's Done submits too
        tapped = time.time()
        offline_text = "The phone isn't connected to the internet. Connect to Wi-Fi and try again."
        took = wait_for(lambda: find_text(offline_text) is not None or find_text("That didn't work. Try again in a minute.") is not None
                        or find_text("That code didn't work. Double check it with your family member.") is not None, 60, interval=1)
        words = screen_words(PKG)
        measurements["GM-FAM-006 offline pairing"] = f"{f'{time.time() - tapped:.0f} s' if took is not None else 'nothing in 60 s'} to: {words[:300]}"
        note("gm_fam_006", measurements["GM-FAM-006 offline pairing"])
        check(took is not None, f"no message within 60 s of Continue in airplane mode (a spinner forever?): {words}")
        check(offline_text in words, f"in airplane mode the code page should say {offline_text!r}; it says: {words}")
        check(took < 20, f"the offline message took {took:.0f} s (bar: 20 s)")
    finally:
        set_airplane_mode(False)
        wait_for(has_network, 30)
    sh("input keyevent KEYCODE_HOME")


def first_run_process_death(apk: str, **_) -> None:
    """GM-INST-010: Android ends Guardian's process while the parent is away from the setup code
    page. A plain install walked to "Enter your setup code", a few letters typed, Home, the
    process killed (kill -9, as Android does for memory), then Guardian opened again: no crash,
    a sensible first-run screen (that page, Welcome or the role choice), setup not marked done.
    Where it came back to goes to the measurements."""
    sh(f"pm uninstall {PKG}")
    adb("install", "-r", apk, timeout=300)
    wake()
    sh("logcat -b crash -c")
    open_app(PKG)
    check(wait_text("How will this phone be used?", 20), f"Guardian didn't open on the role choice ({top_activity()})")
    check(tap_until("Make this phone simpler", "Make your phone easier to use.", "How will this phone be used?"), f"Welcome didn't follow: {screen_words(PKG)}")
    check(tap_until("Set up with my family", "Enter your setup code", "Make your phone easier to use."), f"the code page didn't follow: {screen_words(PKG)}")
    field = find_desc("Setup code")
    if field is not None:
        sh(f"input tap {(field[0] + field[2]) // 2} {(field[1] + field[3]) // 2}")
        sh("input text ABC")
        time.sleep(1)
    sh("input keyevent KEYCODE_HOME")
    check(wait_for(lambda: not top_activity().startswith(PKG + "/"), 10) is not None, f"Home stayed in Guardian ({top_activity()})")
    kill_guardian()
    open_app(PKG)
    sensible = ["Enter your setup code", "Make your phone easier to use.", "How will this phone be used?"]
    shown = wait_for(lambda: any(find_text(t) for t in sensible), 20, interval=1)
    back = next((t for t in sensible if find_text(t)), "") if shown is not None else ""
    words = screen_words(PKG)
    measurements["GM-INST-010 after the process died on the setup code page"] = f"{back or 'nothing sensible'}: {words[:200]}"
    note("gm_inst_010", measurements["GM-INST-010 after the process died on the setup code page"])
    crashes = guardian_crashes()
    check(not crashes, f"Guardian crashed coming back: {crashes}")
    check(back != "", f"came back to none of {sensible} ({top_activity()}: {words[:200]})")
    check(read_state().get("onboardingDone") is not True, "setup is marked done though it was never finished")
    sh("input keyevent KEYCODE_HOME")


def set_radios(on: bool) -> None:
    """Wi-Fi and mobile data on or off. Unlike airplane mode, the emulator's modem keeps taking
    calls (adb emu gsm, from the host, not through the phone's network)."""
    for radio in ("wifi", "data"):
        sh(f"svc {radio} {'enable' if on else 'disable'}")


def ringtone_playing() -> bool:
    return any("USAGE_NOTIFICATION_RINGTONE" in line and "state:started" in line for line in sh("dumpsys audio").splitlines())


def offline_calls(apk: str, **_) -> None:
    """GM-ROB-005, the calls: a phone linked to a family with no internet (Wi-Fi and data off)
    still silences an unknown caller (no ringtone while it rings) and shows the pause card for
    Chase after the call, with no Android error dialog; the card waits in the outbox. Calls
    come from the emulator console on the host, which the phone's network doesn't carry; the
    instrumented test (RobustnessDeviceTest.gm_rob_005_...) can't place calls offline, since
    it reaches the console through the phone's network."""
    fresh_app(apk)
    write_state({"onboardingDone": True, "pairing": {"familyId": "fam", "deviceId": "dev", "helperName": "Sarah"}})
    wake()
    sh("input keyevent KEYCODE_HOME")
    check(wait_for(service_running, 30) is not None, f"the service never started on the linked phone ({diagnosis()})")
    broadcasts_idle()
    crashes_before = len(guardian_crashes())
    set_radios(False)
    try:
        offline = wait_for(lambda: not has_network(), 20) is not None
        check(offline, f"the network didn't go away with Wi-Fi and data off: {' '.join(re.findall(r'Active default network:.*', sh('dumpsys connectivity')))}")
        adb("emu", "gsm", "call", UNKNOWN)
        check(wait_for(lambda: call_state() == 1, 15) is not None, "the unknown call never rang offline")
        audible = wait_for(ringtone_playing, 6, interval=0.25) is not None
        adb("emu", "gsm", "accept", UNKNOWN, ok=False)
        if wait_for(lambda: call_state() == 2, 3) is None:
            sh("input keyevent KEYCODE_CALL")
        check(wait_for(lambda: call_state() == 2, 10) is not None, "couldn't answer the unknown call offline")
        time.sleep(5)
        adb("emu", "gsm", "cancel", UNKNOWN, ok=False)
        wait_for(lambda: call_state() == 0, 10)
        time.sleep(2)
        shown = pause_card_after_open(CHASE)
        words = screen_words("")
        errors = re.findall(r"[^.]*(?:keeps stopping|has stopped|isn.t responding)[^.]*", words, re.I)
        outbox = [e.get("type") for e in read_state().get("outbox", [])]
        measurements["GM-ROB-005 offline"] = f"unknown call audible: {audible}; pause card: {shown}; outbox: {outbox}; error dialogs: {errors or 'none'}"
        note("gm_rob_005", measurements["GM-ROB-005 offline"])
        check(not audible, "the unknown caller rang out loud with the phone offline")
        check(shown, f"no pause card for Chase after an unknown call offline ({'; '.join(open_notes)}; {diagnosis()}; Guardian's log: {guardian_log()})")
        check(not errors, f"an error dialog showed offline: {errors}")
        check("PAUSE_SHOWN" in outbox, f"the pause card isn't waiting in the outbox offline: {outbox}")
        check(len(guardian_crashes()) == crashes_before, f"Guardian crashed offline: {guardian_crashes()[crashes_before:]}")
    finally:
        set_radios(True)
        wait_for(has_network, 30)
    sh("input keyevent KEYCODE_HOME")


def in_safe_mode() -> bool:
    """Android sets ro.sys.safemode when it booted in safe mode (and the window policy says so)."""
    return sh("getprop ro.sys.safemode").strip() == "1" or "mSafeMode=true" in sh("dumpsys window policy")


def power_menu_to_safe_mode() -> str:
    """The parent's way into safe mode, up to the last tap: hold the power button, then touch
    and hold "Power off" until Android offers "Reboot to safe mode". Returns "" when that
    question shows, else what was seen on the way, for the measurements."""
    wake()
    sh("input keyevent --longpress KEYCODE_POWER")
    if wait_for(lambda: bool(nodes_matching(r"power off")), 10, interval=1) is None:
        return "no power menu after holding power (" + " | ".join(n.get("text", "") for n in dump_nodes(ui_dump()) if n.get("text"))[:200] + ")"
    found = nodes_matching(r"power off")
    b = node_bounds(found[0]) if found else None
    if not b:
        return "the power menu's Power off went away before it could be held"
    x, y = (b[0] + b[2]) // 2, (b[1] + b[3]) // 2
    sh(f"input swipe {x} {y} {x} {y} 2000")  # touch and hold
    if wait_for(lambda: bool(nodes_matching(r".*safe mode.*")), 10, interval=1) is None:
        seen = " | ".join(n.get("text", "") for n in dump_nodes(ui_dump()) if n.get("text"))[:300]
        sh("input keyevent KEYCODE_BACK")
        return f"holding Power off didn't offer safe mode ({seen})"
    return ""


def reboot_into_safe_mode() -> str:
    """Restarts in safe mode, the parent's way (the power menu) when this image offers it, else
    the way that menu does it underneath: set persist.sys.safemode, then reboot. Android
    clears the property as it boots, so the next restart is a normal one. Returns how."""
    said = power_menu_to_safe_mode()
    if not said:
        def tap_ok() -> None:
            missed = tap_node(r"ok|restart|reboot", timeout=5, scroll=False)
            check(not missed, f"no OK on Android's safe mode question ({missed})")
        reboot(trigger=tap_ok)
        return "power menu"
    measurements["Safe mode: power menu"] = said[:300]
    sh("input keyevent KEYCODE_HOME")
    sh("setprop persist.sys.safemode 1")
    if sh("getprop persist.sys.safemode").strip() != "1":
        adb("root", ok=False)
        adb("wait-for-device", timeout=60)
        sh("setprop persist.sys.safemode 1")
        got = sh("getprop persist.sys.safemode").strip()
        adb("unroot", ok=False)
        adb("wait-for-device", timeout=60)
        check(got == "1", f"couldn't ask for safe mode (persist.sys.safemode reads {got!r} even as root; power menu: {said})")
        reboot()
        return f"persist.sys.safemode as root (power menu: {said[:200]})"
    reboot()
    return f"persist.sys.safemode (power menu: {said[:200]})"


def safe_mode_state() -> str:
    """What says whether this boot is in safe mode, for a failure message."""
    log = sh("logcat -d -b main,system | grep -iE 'safe ?mode' | tail -3", timeout=60).strip().replace("\n", " / ")
    policy = re.findall(r"mSafeMode=\w+", sh("dumpsys window policy"))
    return (f"ro.sys.safemode={sh('getprop ro.sys.safemode').strip()!r} persist.sys.safemode={sh('getprop persist.sys.safemode').strip()!r} "
            f"policy={policy[:1]} log: {log[:400] or 'nothing'}")


def nodes_matching(pattern: str) -> list[dict[str, str]]:
    """Nodes on screen whose text or description matches [pattern], ignoring case (Android 10's
    Settings shows buttons in capitals)."""
    rx = re.compile(pattern, re.I)
    return [n for n in dump_nodes(ui_dump()) if rx.fullmatch(n.get("text", "").strip()) or rx.fullmatch(n.get("content-desc", "").strip())]


def tap_node(pattern: str, timeout: float = 15, scroll: bool = True) -> str:
    """Taps the first enabled node matching [pattern] once one shows, scrolling down while
    looking if [scroll]. Returns "" when tapped, else what was seen, for the failure message."""
    end = time.time() + timeout
    seen = "nothing matching"
    while time.time() < end:
        matches = nodes_matching(pattern)
        for node in matches:
            b = node_bounds(node)
            if b and node.get("enabled", "true") == "true":
                sh(f"input tap {(b[0] + b[2]) // 2} {(b[1] + b[3]) // 2}")
                return ""
        if matches:
            seen = "only disabled: " + ", ".join(f"{n.get('text') or n.get('content-desc')} ({n.get('class', '?').split('.')[-1]})" for n in matches)
        if scroll:
            sh("input swipe 540 1500 540 700 300")
        time.sleep(1)
    return seen


def safe_mode_uninstall(apk: str, **_) -> None:
    """GM-LOCK-063 + GM-TRAN-014 at Locked: a parent who forgot the code can still leave.

    Locked, with a code nobody knows, covers Settings; Android's safe mode (hold "Power off",
    then "Restart in safe mode", docs/TESTING.md) starts no downloaded app, so Guardian isn't
    there to cover anything and Settings > Apps > Guardian Mode > Uninstall removes it with
    no code. A normal restart afterwards is an ordinary phone again. What the parent is told
    about a forgotten code on the phone is the JVM test gm_lock_063_settingTheCode...; at
    Simple and Guided the ways out are the device test gm_tran_014_simpleAndGuided...."""
    fresh_app(apk)
    check(wait_for(service_running, 30) is not None, "service never started")
    check(wait_for(lambda: "config" in read_state(), 30) is not None, "Guardian never saved its settings")
    state = read_state()
    salt = os.urandom(8).hex()
    forgotten = str(int.from_bytes(os.urandom(4), "big") % 10**8).zfill(8)  # nobody knows it
    state["config"]["lock"]["level"] = "LOCKED"
    state.update({"lockCodeSalt": salt, "lockCodeHash": hashlib.sha256(f"{salt}:{forgotten}".encode()).hexdigest(), "unlockedUntil": 0})
    write_state(state)
    wake()
    sh("input keyevent KEYCODE_HOME")
    check(wait_for(service_running, 60) is not None, f"the service didn't come back with the lock set ({diagnosis()})")
    sh("am start -a android.settings.SETTINGS")
    covered = wait_for(card_activity_up, 20)
    check(covered is not None, f"at Locked Settings wasn't covered before safe mode, so this proves nothing ({diagnosis()})")
    sh("input keyevent KEYCODE_HOME")

    try:
        how = reboot_into_safe_mode()
        measurements["Safe mode: restarted by"] = how
        wake()
        check(in_safe_mode(), f"the phone didn't boot in safe mode (restarted by {how}; {safe_mode_state()})")
        time.sleep(5)
        check(not service_running(), "Guardian runs in safe mode")
        measurements["Safe mode: home app"] = home_holders()
        sh(f"am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d package:{PKG}")
        time.sleep(3)
        check(not card_activity_up(), "Guardian's code screen covers Settings in safe mode")
        on_screen = " | ".join(n.get("text", "") for n in dump_nodes(ui_dump()) if n.get("text"))[:600]
        missed = tap_node(r"uninstall")
        check(not missed, f"no Uninstall button to tap on Guardian's app info in safe mode ({missed}; screen: {on_screen})")
        asked = wait_for(lambda: bool(nodes_matching(r"ok|uninstall")) and bool(nodes_matching(r".*uninstall.*\?.*")), 15, interval=1)
        dialog = " | ".join(n.get("text", "") for n in dump_nodes(ui_dump()) if n.get("text"))[:600]
        check(asked is not None, f"Android didn't ask to confirm the uninstall (screen: {dialog})")
        missed = tap_node(r"ok|uninstall", timeout=5, scroll=False)
        check(not missed, f"no OK to tap on the uninstall question ({missed}; screen: {dialog})")
        gone = wait_for(lambda: not installed(PKG), 30)
        measurements["Safe mode: Uninstall to Guardian gone"] = f"{gone:.0f} s" if gone is not None else "never"
        check(gone is not None, f"Guardian is still installed 30 s after confirming the uninstall in safe mode (screen: {dialog})")
    finally:
        if in_safe_mode():
            reboot()
            wake()
    check(not in_safe_mode(), "the phone is still in safe mode after a normal restart")
    check(not installed(PKG), "Guardian came back after the restart")


CHECKS = [
    ("gm_base_009_manifestAudit", manifest_audit, False),
    ("gm_perf_008_apkSize", apk_size, False),
    ("gm_inst_001_installsAndOpensOnTheRoleChoice", installs_and_opens, True),
    ("gm_inst_011_homeBeforeSetupIsTheOldLauncher", home_before_setup, True),
    ("gm_cons_004_gm_cons_007_gm_cons_009_runtimeDialogsInSetup", consent_android_screens, True),
    ("gm_cons_003_homeRoleRequestComesBackTicked", home_role_in_setup, True),
    ("gm_cons_005_usageAccessOpensOnGuardiansSwitch", usage_access_in_setup, True),
    ("gm_cons_006_displayOverOtherAppsInstructionMatchesSettings", overlay_in_setup, True),
    ("gm_cons_010_batteryPageAsksAndroidAndComesBackTicked", battery_page_in_setup, True),
    ("gm_rob_011_reinstallStartsFresh", reinstall_starts_fresh, True),
    ("gm_svc_001_serviceRunsAfterSetup", service_starts, True),
    ("gm_priv_023_noBannedCapabilitiesInPractice", no_banned_capabilities, True),
    ("gm_perf_007_homeScreenMemory", memory, True),
    ("gm_perf_006_jankScrollingHomeAndFamilyPage", jank, True),
    ("gm_svc_007_survivesUpdate", survives_update, True),
    ("gm_rob_012_upgradeFromTheTestingBuild", upgrade_from_testing_build, True),
    ("gm_svc_008_forceStopThenHome", force_stop_then_home, True),
    ("gm_racc_004_installWhileStoppedWarnsOnceGuardianRunsAgain", install_while_stopped, True),
    ("gm_perf_011_gm_svc_013_screenOffServiceIsIdle", screen_off_idle, True),
    ("gm_perf_012_longCallWithTheScreenOff", long_call_screen_off, True),
    ("gm_svc_003_stoppedFromActiveAppsComesBackOnHome", stopped_from_active_apps, True),
    ("gm_svc_011_notificationsOffKeepsProtecting", notifications_denied, True),
    ("gm_svc_009_unknownCallDuringDoze", doze_call, True),
    ("gm_pause_042_processKilledAfterCall", killed_after_call, True),
    ("gm_photo_009_photosSurviveRestartUpdateAndReboot", photos_survive, True),
    ("gm_svc_006_survivesReboot", survives_reboot, True),
    ("gm_pause_043_gm_svc_006_pauseCardAfterReboot", pause_card_after_reboot, True),
    ("gm_fam_006_offlinePairingSaysSo", offline_pairing, True),
    ("gm_inst_010_processDeathOnTheSetupCodePage", first_run_process_death, True),
    ("gm_rob_005_offlineUnknownCallSilencedAndPauseCard", offline_calls, True),
    ("gm_svc_010_pauseCardWithMemoryShort", low_memory, True),
    ("gm_rob_001_processDeathOnEveryScreen", process_death_everywhere, True),
    ("gm_rob_004_storageFull", storage_full, True),
    ("gm_lock_063_gm_tran_014_safeModeUninstallsWithoutTheCode", safe_mode_uninstall, True),
]

# Checks for bugs that aren't fixed yet, by check name: the id of their qa/daily/known-bugs.json
# entry. They assert the right behavior and are skipped unless --include-known-bugs is given
# (the daily run gives it; a hand-started emulator run may not), like the known-bug markers
# on the other suites. Remove the entry here and in known-bugs.json with the fix.
KNOWN_BUGS: dict[str, str] = {}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--apk", help="the debug APK every check installs")
    ap.add_argument("--shrunk-apk", help="the benchmark APK (R8-shrunk) the memory budget GM-PERF-007 measures")
    ap.add_argument("--out")
    ap.add_argument("--suite", default="device-host")
    ap.add_argument("--no-device", action="store_true", help="only the checks that read the APK")
    ap.add_argument("--include-known-bugs", action="store_true", help="also run the checks in KNOWN_BUGS")
    ap.add_argument("--bring-back", action="store_true",
                    help="only make sure the emulator answers adb, cold-starting it if not (run-device-suite.sh, "
                         "after the instrumented suite lost it); exit 1 if it still doesn't")
    args = ap.parse_args()
    if args.bring_back:
        global avd_name
        avd_name = find_avd_name()
        try:
            ensure_emulator()
        except Exception as e:  # noqa: BLE001 - said once, the caller decides
            print(f"the emulator couldn't be brought back: {e}")
            return 1
        return 0
    if not args.apk or not args.out:
        ap.error("--apk and --out are required")
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)

    if not args.no_device:
        avd_name = find_avd_name()
    suite = ET.Element("testsuite", name=args.suite)
    failures = 0
    current = {"name": "", "start": time.time()}

    def stopped_from_outside(signum, _frame) -> None:
        # run-device-suite.sh stops this after 45 minutes; say where it was, since nothing
        # else from a stopped run can be read through the API.
        done = [c.get("name") for c in suite]
        print(f"::error title={args.suite} stopped::device_checks.py was stopped (signal {signum}) during {current['name']} "
              f"after {time.time() - current['start']:.0f} s; checks before it: {', '.join(done[:-1]) or 'none'}", flush=True)
        sys.exit(1)
    signal.signal(signal.SIGTERM, stopped_from_outside)
    began = time.time()
    for name, fn, needs_device in CHECKS:
        if needs_device and args.no_device:
            continue
        current.update(name=name, start=time.time())
        if needs_device and not emulator_gone:
            try:
                ensure_emulator()
            except Exception as e:  # noqa: BLE001 - recorded once, as its own failure
                failures += 1
                lost = ET.SubElement(suite, "testcase", classname="DeviceChecks", name="emulatorAnswersAdb")
                ET.SubElement(lost, "failure", message=str(e)[:1500]).text = traceback.format_exc()
                print(f"FAIL emulatorAnswersAdb: {e}")
                print(f"::error title={args.suite} emulator::{str(e)[:3500].replace('%', '%25').replace(chr(10), '%0A')}; the checks from {name} on are skipped")
        case = ET.SubElement(suite, "testcase", classname="DeviceChecks", name=name)
        known = KNOWN_BUGS.get(name)
        if known and not args.include_known_bugs:
            ET.SubElement(case, "skipped", message=f"known bug {known} (qa/daily/known-bugs.json); run with --include-known-bugs")
            print(f"SKIP {name}: known bug {known}")
            continue
        if needs_device and emulator_gone:
            ET.SubElement(case, "skipped", message=f"not run: {emulator_gone[:300]}")
            print(f"SKIP {name}: the emulator is gone")
            continue
        start = time.time()
        try:
            fn(apk=args.apk, shrunk_apk=args.shrunk_apk)
            print(f"PASS {name}")
        except CheckSkipped as e:
            ET.SubElement(case, "skipped", message=str(e))
            print(f"SKIP {name}: {e}")
        except Exception as e:  # noqa: BLE001 - every check is isolated
            failures += 1
            tag = "failure" if isinstance(e, CheckFailed) else "error"
            el = ET.SubElement(case, tag, message=str(e)[:1500])
            el.text = traceback.format_exc()
            print(f"FAIL {name}: {e}")
            # The report keeps 240 characters of the message and the job log can't be read
            # through the API, so the whole message goes out as an annotation too.
            text = str(e)[:3500].replace("%", "%25").replace("\r", "").replace("\n", "%0A")
            print(f"::error title={args.suite} {name}{f' [known bug {known}]' if known else ''}::{text}")
        case.set("time", f"{time.time() - start:.1f}")
    # Which checks passed and what they measured, readable through the API like the failures.
    passed = [c.get("name") for c in suite if len(c) == 0]
    # How long the checks took, against run-device-suite.sh's 45-minute limit.
    slowest = sorted(((float(c.get("time", "0")), c.get("name")) for c in suite), reverse=True)[:3]
    measurements["Host checks: time"] = f"{(time.time() - began) / 60:.1f} min; slowest: " + ", ".join(f"{n} {t / 60:.1f} min" for t, n in slowest)
    note("time", measurements["Host checks: time"])
    summary = f"passed: {', '.join(passed) or 'none'}; " + "; ".join(f"{k}: {v}" for k, v in measurements.items() if "Permissions not named" not in k and "library" not in k)
    print(f"::notice title={args.suite} summary::{summary[:3500].replace('%', '%25').replace(chr(10), '%0A')}")
    suite.set("tests", str(len(suite)))
    suite.set("failures", str(failures))
    ET.ElementTree(suite).write(out / f"TEST-{args.suite}.xml", encoding="utf-8", xml_declaration=True)
    (out / f"measurements-{args.suite}.json").write_text(json.dumps(measurements, indent=2), encoding="utf-8")
    if not args.no_device and not emulator_gone:
        sh(f"pm uninstall {PKG}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
