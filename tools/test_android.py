"""Run the actual app and JNI bridge with synthetic data on a disposable Android emulator."""
import io
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SDK = Path(os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT") or
           Path(os.environ["LOCALAPPDATA"]) / "Android/Sdk")
BT = SDK / "build-tools/36.1.0"
ANDROID = SDK / "platforms/android-35/android.jar"
SOURCE = ROOT / "app/androidTest"


class Stream(io.BytesIO):
    def seek(self, *args):
        raise io.UnsupportedOperation  # Force ZIP data descriptors.


def fixtures(folder):
    folder.mkdir()
    def config(i):
        return (f"[Interface]\nPrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAE=\n"
                f"Address = 10.0.0.{i}/32\nDNS = 10.0.0.53\n[Peer]\n"
                "PublicKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAI=\n"
                "AllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = 192.0.2.1:51820\nPersistentKeepalive = 25\n").encode()

    invalid = b"[Interface]\nPrivateKey = private-test-text\n"
    (folder / "invalid.conf").write_bytes(invalid)
    (folder / "unknown.conf").write_bytes(config(6) + b"Unknown = private-test-text\n")
    (folder / "same.conf").write_bytes(b"# local edit\n" + config(1))
    with zipfile.ZipFile(folder / "stored.zip", "w") as z:
        z.writestr("one.conf", config(1))
    with zipfile.ZipFile(folder / "partial.zip", "w") as z:
        z.writestr("valid.conf", config(6))
        z.writestr("invalid.conf", invalid)
    with zipfile.ZipFile(folder / "mac.zip", "w") as z:
        z.writestr("__MACOSX/._five.conf", bytes.fromhex("00051607"))
        z.writestr("five.conf", config(5))
    for name in ("descriptor", "mixed"):
        stream = Stream()
        with zipfile.ZipFile(stream, "w") as z:
            if name == "mixed":
                z.writestr("folder/", b"", zipfile.ZIP_DEFLATED)
                z.writestr("folder/three.conf", config(3), zipfile.ZIP_DEFLATED)
            z.writestr("data.conf", config(2 if name == "descriptor" else 4))
        (folder / (name + ".zip")).write_bytes(stream.getvalue())


def run(*args):
    subprocess.run(args, cwd=ROOT, check=True)


def main(serial, temp):
    if not re.fullmatch(r"emulator-\d+", serial):
        sys.exit("Specify an empty, disposable emulator serial.")
    adb = [SDK / "platform-tools/adb.exe", "-s", serial]
    packages = subprocess.check_output([*adb, "shell", "pm", "list", "packages"], text=True).splitlines()
    if any("package:" + p in packages for p in ("com.adguard.vpn", "com.adguard.android", "local.wg.checks")):
        sys.exit("Use a fresh emulator without AdGuard, the VPN or the test package.")
    fixtures(temp / "assets")
    classes = temp / "classes"
    run("javac", "-encoding", "UTF-8", "-cp", os.pathsep.join([str(ANDROID), str(ANDROID.parent / "optional/android.test.mock.jar"), "build/classes"]),
        "-d", classes, SOURCE / "IntegrationChecks.java")
    run("jar", "cf", temp / "checks.jar", "-C", classes, ".")
    run("java", "-cp", BT / "lib/d8.jar", "com.android.tools.r8.D8", "--min-api", "28", "--lib", ANDROID,
        "--classpath", "build/app.jar", "--output", temp, temp / "checks.jar")
    checks = temp / "checks.apk"
    run(BT / "aapt2.exe", "link", "-I", ANDROID, "--manifest", SOURCE / "AndroidManifest.xml",
        "-A", temp / "assets", "-o", checks)
    with zipfile.ZipFile(checks, "a") as z:
        z.write(temp / "classes.dex", "classes.dex")
    key = temp / "checks.p12"
    run("keytool", "-genkeypair", "-keystore", key, "-alias", "local", "-storepass", "android",
        "-keypass", "android", "-keyalg", "RSA", "-validity", "2", "-dname", "CN=Emulator Test")
    for apk in (ROOT / "build/aligned.apk", checks):
        signed = temp / ("signed-" + apk.name)
        run("java", "-jar", BT / "lib/apksigner.jar", "sign", "--ks", key, "--ks-pass", "pass:android",
            "--out", signed, apk)
        run(*adb, "install", signed)
    # Only the freshly installed test build on the disposable emulator gets VPN consent.
    consent = [*adb, "shell", "cmd", "appops", "set", "com.adguard.vpn", "ACTIVATE_VPN"]
    run(*consent, "allow")
    try:
        result = subprocess.check_output([*adb, "shell", "am", "instrument", "-w",
            "local.wg.checks/com.adguard.vpn.wireguard.IntegrationChecks"], timeout=90, text=True)
    finally:
        run(*consent, "default")
    print(result)
    if "INSTRUMENTATION_CODE: -1" not in result or "imports=passed" not in result or "handoff=passed" not in result:
        sys.exit("Android integration checks failed")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("Usage: python tools/test_android.py emulator-5554")
    with tempfile.TemporaryDirectory() as directory:
        main(sys.argv[1], Path(directory))
