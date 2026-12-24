"""Hosted, guarded test orchestrator; no release signer, root or profile storage."""
import os,pathlib,subprocess
assert os.environ.get("GITHUB_ACTIONS")=="true" and os.environ.get("RUNNER_ENVIRONMENT")=="github-hosted"
root=pathlib.Path(os.environ["RUNNER_TEMP"])/"castflow-public"
proof=root/"proof";proof.mkdir()
raw=subprocess.check_output(["adb","devices"],text=True)
serials=[line.split()[0] for line in raw.splitlines() if line.endswith("\tdevice")]
assert len(serials)==1 and serials[0].startswith("emulator-"),serials
adb=["adb","-s",serials[0]]
def a(*xs):return subprocess.run(adb+list(xs),check=True,capture_output=True,timeout=90).stdout
assert a("shell","getprop","ro.kernel.qemu").strip()==b"1"
assert a("shell","getprop","ro.build.version.sdk").strip()==b"35"
assert b"uid=2000(shell)" in a("shell","id")
assert b"Enforcing" in a("shell","getenforce")
a("install",str(root/"old.apk"))
a("install","app/build/outputs/apk/debug/app-debug.apk")
a("install","-t","app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk")
a("shell","input","keyevent","KEYCODE_WAKEUP")
a("shell","wm","dismiss-keyguard")
p=subprocess.run(adb+["shell","am","instrument","-w","-e","publicUpdaterProbe","true","-e","class","dev.mishakov.podcastprototype.PublicCastflowUpdaterProbe","dev.mishakov.podcastprototype.test/androidx.test.runner.AndroidJUnitRunner"],capture_output=True,text=True,timeout=480)
(proof/"instrumentation.txt").write_text(p.stdout+"\n"+p.stderr,encoding="utf-8")
print(p.stdout,flush=True)
pull=subprocess.run(adb+["pull","/sdcard/Android/data/dev.mishakov.podcastprototype/files/public-updater-proof",str(proof)],capture_output=True,text=True)
assert p.returncode==0 and "OK (1 test)" in p.stdout
for message in ["PASS published 1.0.0 stable channel keeps 1.0.0","PASS published 1.0.0 opt-in beta discovers 1.1.0-beta.1 via HTTPS","PASS existing app fetched public signed APK and validated bytes, package, signer and version before Android installation"]:
    assert message in p.stdout,message
assert pull.returncode==0 and len(list(proof.rglob("*.png")))==3