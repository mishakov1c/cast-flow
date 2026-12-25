#!/usr/bin/env python3
"""Production-signed install-r proof on disposable CI AOSP only. No test key."""
import argparse, hashlib, json, os, pathlib, re, sqlite3, subprocess, time, wave
import xml.etree.ElementTree as ET
from tempfile import TemporaryDirectory
PKG = 'dev.mishakov.awesomecast'
ACT = PKG+'/dev.mishakov.podcastprototype.MainActivity'
DATA = '/data/user/0/'+PKG
SRC = 'https://example.invalid/castflow-stock-verification.xml'
OLD = 'https://example.invalid/old.wav'
COMP = 'https://example.invalid/completed.wav'
ROOT = pathlib.Path(os.environ['RUNNER_TEMP'])/'castflow-stock-proof'
ROOT.mkdir(exist_ok=True)
SERIAL = os.environ.get('ANDROID_SERIAL','emulator-5554')
assert SERIAL == 'emulator-5554', SERIAL

def command(*args, check=True, binary=False, timeout=90):
    p=subprocess.run(['adb','-s',SERIAL,*map(str,args)],capture_output=True,timeout=timeout)
    if check and p.returncode: raise RuntimeError(f'adb {args}: {p.stderr.decode(errors="replace")} {p.stdout.decode(errors="replace")}')
    return p.stdout if binary else p.stdout.decode('utf-8',errors='replace').replace('\r','')

def guard():
    assert os.environ.get('GITHUB_ACTIONS')=='true'
    assert command('shell','getprop','ro.kernel.qemu').strip()=='1'
    assert command('shell','getprop','ro.build.version.sdk').strip()=='35'

def switch_root(enable):
    desired='0' if enable else '2000'
    for attempt in range(5):
        command('wait-for-device'); guard()
        if command('shell','id','-u',check=False).strip()==desired: return
        # adbd can close the command channel while restarting. Reconnect and check the
        # actual UID; never assume root/unroot succeeded solely from an acknowledgement.
        command('root' if enable else 'unroot',check=False)
        time.sleep(1)
        command('wait-for-device'); guard()
        if command('shell','id','-u',check=False).strip()==desired:return
    raise RuntimeError('adbd did not switch to required UID '+desired)

def sha(p): return hashlib.sha256(pathlib.Path(p).read_bytes()).hexdigest()
def key(url): return hashlib.sha256((SRC+'\x00'+url).encode()).hexdigest()

def assert_version(name,code):
    t=command('shell','dumpsys','package',PKG)
    assert re.search(r'(?m)^\s*versionName='+re.escape(name)+r'\s*$',t),name
    assert re.search(r'(?m)^\s*versionCode='+str(code)+r'\s',t),code
    u=re.search(r'(?m)^\s*(?:userId|appId)=(\d+)',t); assert u
    return u.group(1)

def fixture(folder,identity=False):
    no=folder/'no_backup'; no.mkdir(parents=True)
    pref=folder/'shared_prefs'; pref.mkdir()
    db=sqlite3.connect(no/'subscriptions.db')
    db.executescript("""
PRAGMA user_version=6;
PRAGMA foreign_keys=ON;
CREATE TABLE podcasts(url TEXT PRIMARY KEY NOT NULL,name TEXT NOT NULL,artwork TEXT NOT NULL DEFAULT '',description TEXT NOT NULL DEFAULT '');
CREATE TABLE episodes(channel TEXT NOT NULL REFERENCES podcasts(url) ON DELETE CASCADE,audio TEXT NOT NULL,name TEXT NOT NULL,seconds INTEGER NOT NULL,published INTEGER NOT NULL,lastMs INTEGER NOT NULL DEFAULT 0,touched INTEGER NOT NULL DEFAULT 0,description TEXT NOT NULL DEFAULT '',listened INTEGER NOT NULL DEFAULT 0,artwork TEXT NOT NULL DEFAULT '',page TEXT NOT NULL DEFAULT '',PRIMARY KEY(channel,audio));
CREATE TABLE catalog_alias(url TEXT PRIMARY KEY NOT NULL,source TEXT NOT NULL REFERENCES podcasts(url) ON DELETE CASCADE);
CREATE TABLE rss_snapshot(source TEXT PRIMARY KEY NOT NULL REFERENCES podcasts(url) ON DELETE CASCADE,identity TEXT NOT NULL,endpoint TEXT,etag TEXT,modified TEXT);
""")
    db.execute('INSERT INTO podcasts(url,name) VALUES(?,?)',(SRC,'CI Stock Synthetic Feed'))
    db.execute('INSERT INTO episodes(channel,audio,name,seconds,published,lastMs,touched,listened) VALUES(?,?,?,?,?,?,?,?)',(SRC,OLD,'CI Stock Duplicate',12,1700000000000,4100,1700000020000,0))
    db.execute('INSERT INTO episodes(channel,audio,name,seconds,published,lastMs,touched,listened) VALUES(?,?,?,?,?,?,?,?)',(SRC,COMP,'CI Stock Duplicate',12,1700000000000,0,0,1))
    db.execute('INSERT INTO catalog_alias VALUES(?,?)',('https://example.invalid/alias.xml',SRC))
    db.execute('INSERT INTO rss_snapshot VALUES(?,?,?,?,?)',(SRC,'0'*32,SRC,'"ci-synthetic"',None))
    if identity:
        db.execute("CREATE TABLE episode_identity(channel TEXT NOT NULL, anchor TEXT NOT NULL, canonical TEXT NOT NULL, guid TEXT NOT NULL DEFAULT '', latest TEXT NOT NULL, PRIMARY KEY(channel,anchor), FOREIGN KEY(channel,anchor) REFERENCES episodes(channel,audio) ON DELETE CASCADE, FOREIGN KEY(channel,canonical) REFERENCES episodes(channel,audio) ON DELETE CASCADE)")
        db.execute("CREATE INDEX episode_identity_canonical ON episode_identity(channel,canonical)")
        for anchor in (OLD,COMP): db.execute('INSERT INTO episode_identity VALUES(?,?,?,?,?)',(SRC,anchor,OLD,'stable-ci-guid','https://example.invalid/latest.wav'))
    db.commit(); db.close()
    sounds=no/'episode-downloads-v1'; sounds.mkdir()
    for url in (OLD,COMP):
        with wave.open(str(sounds/(key(url)+'.audio')),'wb') as wav:
            wav.setparams((1,2,8000,0,'NONE','not compressed'))
            wav.writeframes(bytes(192000))
    values={'catalog-preferences.xml':{'country':('string','JP')},'download-order.xml':{'ids':('string',json.dumps([key(COMP),key(OLD)])),'mode':('string','NEWEST')},'episodes.xml':{'new-only':('boolean','false')},'feed-refresh.xml':{'hours':('int','0'),'unmetered':('boolean','false')},'playback.xml':{'speed10':('int','21')},'update_preferences.xml':{'include_beta':('boolean','true')}}
    for f, entries in values.items():
        m=ET.Element('map')
        for n,(kind,val) in entries.items():
            e=ET.SubElement(m,kind,{'name':n})
            if kind=='string': e.text=val
            else: e.set('value',val)
        ET.ElementTree(m).write(pref/f,encoding='utf-8',xml_declaration=True)
    return folder

def seed(folder,label):
    guard(); command('shell','am','force-stop',PKG); switch_root(True)
    try:
        uid=command('shell','stat','-c','%u',DATA).strip(); assert uid.isdigit() and int(uid)>=10000
        stage='/data/local/tmp/castflow-stock-'+label
        command('shell','mkdir','-p',stage)
        for x in ('no_backup','shared_prefs'):
            command('push',folder/x,stage+'/'+x)
            command('shell',f'mkdir -p {DATA}/{x} && cp -a {stage}/{x}/. {DATA}/{x}/ && chown -R {uid}:{uid} {DATA}/{x} && restorecon -R {DATA}/{x}')
    finally: switch_root(False)

def snapshot(folder):
    guard(); command('shell','am','force-stop',PKG); folder.mkdir()
    switch_root(True)
    try:
        for x in ('no_backup','shared_prefs'): command('pull',DATA+'/'+x,folder/x)
    finally: switch_root(False)

def state(folder):
    p=folder/'no_backup'/'subscriptions.db'
    with sqlite3.connect(p.as_uri()+'?mode=ro',uri=True) as d:
        assert d.execute('PRAGMA integrity_check').fetchall()==[('ok',)]
        assert d.execute('PRAGMA foreign_key_check').fetchall()==[]
        assert d.execute('PRAGMA user_version').fetchone()==(6,)
        rows={x:sorted(d.execute('SELECT * FROM '+x).fetchall(),key=repr) for x in ('podcasts','episodes','catalog_alias','rss_snapshot')}
    files={p.name:sha(p) for p in (folder/'no_backup'/'episode-downloads-v1').glob('*.audio')}
    prefs={p.name:{n.attrib.get('name'):(n.tag,n.attrib.get('value'),n.text) for n in ET.parse(p).getroot()} for p in (folder/'shared_prefs').glob('*.xml')}
    assert len(files)==2,files
    assert prefs['catalog-preferences.xml']['country'][2]=='JP'
    assert prefs['download-order.xml']['mode'][2]=='NEWEST'
    assert prefs['playback.xml']['speed10'][1]=='21'
    return rows,files,prefs

_serial=0
def ui(out,stage):
    global _serial
    _serial+=1
    p=f'/data/local/tmp/castflow-stock-ui-{_serial}.xml'
    command('shell','uiautomator','dump',p,check=False,timeout=30)
    data=command('exec-out','cat',p,check=False,binary=True)
    assert data.startswith(b'<?xml')
    (out/(stage+'.xml')).write_bytes(data)
    return ET.fromstring(data)
def label(doc,text):
    return next((n for n in doc.iter('node') if n.get('text')==text or n.get('content-desc')==text),None)
def texts(doc): return '\n'.join(n.get('text','') for n in doc.iter('node'))
def tap(doc,text):
    n=label(doc,text); assert n is not None,text
    x,y,X,Y=map(int,re.findall(r'\d+',n.get('bounds','')))
    command('shell','input','tap',(x+X)//2,(y+Y)//2)
def wait(out,stage,predicate,seconds=150):
    end=time.monotonic()+seconds; err=None
    while time.monotonic()<end:
        try:
            doc=ui(out,stage)
            if any(label(doc,x) is not None for x in ("Pixel Launcher isn't responding","Quickstep isn't responding","Launcher3 isn't responding","Messages isn't responding")):
                tap(doc,'Close app'); command('shell','am','start','-W','-n',ACT); continue
            if label(doc,"System UI isn't responding") is not None:
                tap(doc,'Wait'); time.sleep(4); continue
            if predicate(doc): return doc
        except Exception as e: err=e
        time.sleep(1.5)
    raise RuntimeError(f'UI verification timed out: {stage}: {err}')

def launch(out):
    out.mkdir(exist_ok=True); command('shell','input','keyevent','KEYCODE_WAKEUP'); command('shell','wm','dismiss-keyguard')
    command('shell','am','start','-W','-n',ACT)
    wait(out,'launcher',lambda d: label(d,'CI Stock Synthetic Feed') is not None)
    assert PKG in command('shell','dumpsys','activity','activities')
    media=command('shell','dumpsys','media_session')
    assert not any(PKG in x and re.search(r'state=3\b',x) for x in re.split(r'\n(?=\s*(?:Session #|MediaSessionRecord))',media))

def assert_feed_rows(out,count):
    doc=wait(out,'feed-entry',lambda d:label(d,'Лента') is not None)
    tap(doc,'Лента')
    def matches(d):
        return sum(1 for n in d.iter('node') if n.get('content-desc')=='Действия выпуска: CI Stock Duplicate')==count
    wait(out,'feed-rows-'+str(count),matches)
    print('PASS actual feed row count',count,flush=True)

def upgrade(label_name,base,base_name,base_code,candidate):
    guard(); command('uninstall',PKG,check=False)
    assert 'Success' in command('install','--no-incremental',base)
    uid=assert_version(base_name,base_code)
    f=fixture(ROOT/('fixture-'+label_name),identity=label_name=='beta')
    command('shell','am','start','-W','-n',ACT); time.sleep(2)
    seed(f,label_name); launch(ROOT/('baseline-ui-'+label_name)); assert_feed_rows(ROOT/('baseline-ui-'+label_name),1 if label_name=='beta' else 2)
    before=ROOT/('before-'+label_name); snapshot(before); b=state(before)
    assert 'Success' in command('install','--no-incremental','-r',candidate)
    assert assert_version('1.2.2',27)==uid
    launch(ROOT/('candidate-ui-'+label_name)); assert_feed_rows(ROOT/('candidate-ui-'+label_name),1 if label_name=='beta' else 2)
    after=ROOT/('after-'+label_name); snapshot(after); a=state(after)
    for table in ('podcasts','episodes','catalog_alias'):
        assert b[0][table]==a[0][table],(table,b[0][table],a[0][table])
    assert len(b[0]['rss_snapshot'])==len(a[0]['rss_snapshot'])==1
    assert b[0]['rss_snapshot'][0][:2]==a[0]['rss_snapshot'][0][:2]
    assert b[0]['rss_snapshot'][0][2:] == (SRC, '"ci-synthetic"', None)
    with sqlite3.connect((after/'no_backup'/'subscriptions.db').as_uri()+'?mode=ro',uri=True) as migrated:
        got=migrated.execute('SELECT channel,anchor,canonical,guid,latest FROM episode_identity ORDER BY anchor').fetchall()
    if label_name=='stable':
        assert a[0]['rss_snapshot'][0][2:] == (None,None,None)
        assert got==[(SRC,u,u,'',u) for u in sorted((OLD,COMP))]
        print('PASS legacy additive anchors and one-time HTTP validator invalidation',flush=True)
    else:
        assert a[0]['rss_snapshot']==b[0]['rss_snapshot']
        with sqlite3.connect((before/'no_backup'/'subscriptions.db').as_uri()+'?mode=ro',uri=True) as prior:
            oldrows=prior.execute('SELECT channel,anchor,canonical,guid,latest FROM episode_identity ORDER BY anchor').fetchall()
        assert oldrows==got==[(SRC,u,OLD,'stable-ci-guid','https://example.invalid/latest.wav') for u in sorted((OLD,COMP))]
        print('PASS existing GUID, canonical group, latest network URL, aliases and valid HTTP validator preserved',flush=True)
    assert b[1]==a[1],(b[1],a[1])
    print('PASS both physical duplicate rows and local audio files retained offline',flush=True)
    for f,expected in b[2].items():
        for k,v in expected.items(): assert a[2].get(f,{}).get(k)==v,(f,k,v)
    command('uninstall',PKG)
    print('PASS actual production-signed install-r',base_name,'=> 1.2.2; UID, rows including RSS snapshot, aliases, audio SHA, prefs, launcher, no auto playback',flush=True)

def updater(label_name,base,base_name,code,preview,current,expected):
    guard(); command('uninstall',PKG,check=False)
    assert 'Success' in command('install','--no-incremental',base)
    assert_version(base_name,code)
    out=ROOT/('updater-'+label_name);out.mkdir()
    command('shell','am','start','-W','-n',ACT)
    # Use existing UI; no permission manipulation.
    prior=command('shell','appops','get',PKG,'REQUEST_INSTALL_PACKAGES',check=False)
    doc=wait(out,'launcher',lambda x: label(x,'Настройки') is not None or label(x,'Проверить обновления') is not None or label(x,'Скачать APK') is not None)
    if label(doc,'Скачать APK') is not None:
        tap(doc,'Закрыть'); doc=wait(out,'launcher-dismissed',lambda x:label(x,'Настройки') is not None or label(x,'Проверить обновления') is not None)
    if label(doc,'Проверить обновления') is None:
        tap(doc,'Настройки'); doc=wait(out,'settings',lambda x:label(x,'Проверить обновления') is not None)
    if preview:
        option=label(doc,'Получать бета-версии'); assert option is not None and option.get('checked')=='false'
        tap(doc,'Получать бета-версии')
    else: tap(doc,'Проверить обновления')
    if current:
        doc=wait(out,'current',lambda x:'Установлена последняя версия' in texts(x))
        assert label(doc,'Скачать APK') is None
    else:
        desired='Доступно обновление 1.2.2.'
        doc=wait(out,'available',lambda x:desired in texts(x) and label(x,'Скачать APK') is not None)
        assert ('Бета-канал' if preview else 'Стабильный канал') in texts(doc)
        tap(doc,'Скачать APK'); wait(out,'verified',lambda x:'Версия 1.2.2 проверена.' in texts(x))
        assert_version(base_name,code)
        assert command('shell','appops','get',PKG,'REQUEST_INSTALL_PACKAGES',check=False)==prior
        switch_root(True)
        try:
            command('pull',DATA+'/cache/castflow-updates/verified-'+expected+'.apk',out/'verified.apk')
            assert sha(out/'verified.apk')==expected
        finally: switch_root(False)
    command('uninstall',PKG)
    print('PASS actual updater',label_name,'current stable' if current else 'public exact stable APK verified',flush=True)

if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('mode',choices=['upgrade','updater']); p.add_argument('--stable',required=True);p.add_argument('--beta',required=True);p.add_argument('--candidate',required=True);p.add_argument('--hash',required=True)
    a=p.parse_args();guard()
    assert sha(a.stable)=='6f958cb4d9de3784cac68278491d542b0251213180e54f28e58cbcc013fcbddc'
    assert sha(a.beta)=='a2549caef17766b7cd574bd5d83076689bb78002ec14d1fbb903cc145e02cfe5'
    assert sha(a.candidate)==a.hash
    assert command('shell','id','-u').strip()=='2000'
    if a.mode=='upgrade':
        command('shell','svc','wifi','disable'); command('shell','svc','data','disable')
        upgrade('stable',a.stable,'1.2.1',25,a.candidate)
        upgrade('beta',a.beta,'1.2.2-beta.1',26,a.candidate)
    else:
        command('shell','svc','wifi','enable'); command('shell','svc','data','enable'); time.sleep(5)
        updater('stable-old',a.stable,'1.2.1',25,False,False,a.hash)
        updater('beta-old',a.beta,'1.2.2-beta.1',26,True,False,a.hash)
        updater('stable-current',a.candidate,'1.2.2',27,False,True,a.hash)
    assert command('shell','id','-u').strip()=='2000'
    print('PASS stock CI gate',a.mode,flush=True)
