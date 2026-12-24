"""Verify the actual published 1.0.0 app through real Android UI and public HTTPS."""
import os,pathlib,re,subprocess,time,xml.etree.ElementTree as E
assert os.environ.get("GITHUB_ACTIONS")=="true" and os.environ.get("RUNNER_ENVIRONMENT")=="github-hosted"
root=pathlib.Path(os.environ["RUNNER_TEMP"])/"castflow-public"
proof=root/"proof";proof.mkdir()
pkg="dev.mishakov.awesomecast"
raw=subprocess.check_output(["adb","devices"],text=True)
serials=[line.split()[0] for line in raw.splitlines() if line.endswith("\tdevice")]
assert len(serials)==1 and serials[0].startswith("emulator-"),serials
adb=["adb","-s",serials[0]]
def a(*xs):return subprocess.run(adb+list(xs),check=True,capture_output=True,timeout=75).stdout
assert a("shell","getprop","ro.kernel.qemu").strip()==b"1"
assert a("shell","getprop","ro.build.version.sdk").strip()==b"35"
assert b"uid=2000(shell)" in a("shell","id")
assert b"Enforcing" in a("shell","getenforce")
# AOSP launcher initialization can briefly produce a system Quickstep ANR after boot.
# Wait before starting the signed app; do not stop/disable launcher or change protection.
time.sleep(40)
a("install",str(root/"old.apk"))
package=a("shell","dumpsys","package",pkg)
assert b"versionName=1.0.0" in package and b"versionCode=19 " in package
a("shell","input","keyevent","KEYCODE_WAKEUP")
a("shell","wm","dismiss-keyguard")
a("shell","am","start","-W","-n",pkg+"/dev.mishakov.podcastprototype.MainActivity")
remote="/data/local/tmp/castflow-ac017-public.xml"
def dump(name):
    a("shell","uiautomator","dump",remote)
    data=a("exec-out","cat",remote)
    (proof/(name+".xml")).write_bytes(data)
    return E.fromstring(data)
def click(tree,label):
    matches=[n for n in tree.iter("node") if n.attrib.get("text")==label or n.attrib.get("content-desc")==label]
    assert matches,"Missing UI label: "+label
    n=next((x for x in matches if x.attrib.get("clickable")=="true"),matches[0])
    assert n.attrib.get("package")==pkg, n.attrib.get("package")
    x1,y1,x2,y2=map(int,re.findall("[0-9]+",n.attrib["bounds"]))
    assert x1<x2 and y1<y2
    a("shell","input","tap",str((x1+x2)//2),str((y1+y2)//2))
def wait(name,message,seconds=90,description=False):
    end=time.monotonic()+seconds;last=[]
    while time.monotonic()<end:
        tree=dump(name)
        last=[n.attrib.get("content-desc" if description else "text","") for n in tree.iter("node") if n.attrib.get("package")==pkg]
        if any(message in text for text in last):return tree
        time.sleep(2)
    raise AssertionError(name+" expected "+message+" actual: "+repr(last))
def shot(name):
    data=a("exec-out","screencap","-p")
    assert data.startswith(b"\x89PNG")
    (proof/(name+".png")).write_bytes(data)
home=None
for attempt in range(4):
    tree=dump("home")
    if any(n.attrib.get("package")==pkg and n.attrib.get("content-desc")=="Настройки" for n in tree.iter("node")):
        home=tree
        break
    is_system_anr=any(n.attrib.get("package")=="android" and n.attrib.get("text") in ("Quickstep isn't responding","Process system isn't responding") for n in tree.iter("node"))
    if is_system_anr:
        waits=[n for n in tree.iter("node") if n.attrib.get("package")=="android" and n.attrib.get("text")=="Wait"]
        assert len(waits)==1, "Unexpected system launcher ANR UI"
        x1,y1,x2,y2=map(int,re.findall("[0-9]+",waits[0].attrib["bounds"]))
        a("shell","input","tap",str((x1+x2)//2),str((y1+y2)//2))
        print("System Quickstep ANR during emulator boot; waiting for stock Android recovery",flush=True)
        time.sleep(25)
    a("shell","am","start","-W","-n",pkg+"/dev.mishakov.podcastprototype.MainActivity")
    time.sleep(10)
if home is None:
    home=wait("home","Настройки",description=True)
click(home,"Настройки")
settings=wait("settings","Проверить обновления")
click(settings,"Проверить обновления")
stable=wait("stable","Установлена последняя версия",130)
assert any("Castflow 1.0.0 · Стабильный канал" in n.attrib.get("text","") for n in stable.iter("node"))
shot("stable")
print("PASS published 1.0.0 stable channel keeps 1.0.0",flush=True)
click(stable,"Закрыть")
settings=wait("stable-settings","Получать бета-версии")
click(settings,"Получать бета-версии")
beta=wait("beta","Доступно обновление 1.1.0-beta.1",130)
assert any("Castflow 1.0.0 · Бета-канал" in n.attrib.get("text","") for n in beta.iter("node"))
assert any(n.attrib.get("text")=="Скачать APK" for n in beta.iter("node"))
shot("beta")
print("PASS published 1.0.0 opt-in beta discovers 1.1.0-beta.1 via HTTPS",flush=True)
click(beta,"Скачать APK")
verified=wait("verified","Версия 1.1.0-beta.1 проверена.",180)
shot("verified")
assert b"versionName=1.0.0" in a("shell","dumpsys","package",pkg)
print("PASS existing app fetched public signed APK and validated bytes, package, signer and version before Android installation",flush=True)