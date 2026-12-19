#!/usr/bin/env bash
set +x
set -Eeuo pipefail
umask 077
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
export LC_ALL=C
unset DOCKER_HOST DOCKER_CONTEXT DOCKER_TLS_VERIFY DOCKER_CERT_PATH
fail(){ printf 'ERROR: %s\n' "$*" >&2; exit 1; }
STAGE=$(mktemp -d)
trap 'rm -rf -- "$STAGE"' EXIT
cat >"$STAGE/service.py" <<'PY_SERVICE'
#!/usr/bin/env python3
"""Single logical development service. Host controller never evaluates user shell."""
import base64, datetime as dt, hashlib, hmac, http.server, json, os, re, secrets, subprocess, threading, time, uuid, xml.etree.ElementTree as ET
from pathlib import Path
from collections import deque

LIMIT=1048576
LABEL='io.agent.python.dev'
class Error(Exception):
    def __init__(self,status,code): self.status=status; self.code=code; super().__init__(code)
def need(v,code='INVALID_REQUEST',status=422):
    if not v: raise Error(status,code)
def sha(b): return hashlib.sha256(b).hexdigest()
def unique(pairs):
    d={}
    for k,v in pairs:
        if k in d: raise ValueError('duplicate')
        d[k]=v
    return d
def decode(b):
    need(len(b)<=LIMIT,'BODY_LIMIT',413)
    try: d=json.loads(b,object_pairs_hook=unique,parse_constant=lambda x: (_ for _ in ()).throw(ValueError(x)))
    except (ValueError,RecursionError): raise Error(400,'INVALID_JSON')
    need(isinstance(d,dict)); return d
def uid(s):
    try: u=str(uuid.UUID(s)); need(u==s); return u
    except (ValueError,TypeError,AttributeError): raise Error(422,'INVALID_ID')
def path(s):
    need(isinstance(s,str) and len(s)<=240 and re.fullmatch(r'[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*',s) and all(not p.startswith('.') and not p.endswith('.') for p in s.split('/')),'INVALID_PATH'); return s
def text(d,k,n=262144):
    v=d.get(k); need(isinstance(v,str) and '\0' not in v and len(v.encode('utf-8'))<=n,'INVALID_'+k.upper()); return v
def jsonbytes(d): return json.dumps(d,ensure_ascii=False,separators=(',',':'),allow_nan=False).encode('utf-8')
def atomic(p,d):
    t=p.with_suffix('.tmp'); t.write_bytes(jsonbytes(d)); os.chmod(t,0o600); os.replace(t,p)
# Read bounded output from real child process, including both stdout and stderr.
import selectors, signal
def bounded(argv, data=b'', timeout=20):
    # No shell on the controller. Binary input/output are bounded independently of guest code.
    p=subprocess.Popen(argv,stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE,start_new_session=True,env=os.environ.copy())
    sel=selectors.DefaultSelector(); out=bytearray(); err=bytearray(); pos=0; end=time.monotonic()+timeout
    for f,k in [(p.stdout,'out'),(p.stderr,'err')]:
        os.set_blocking(f.fileno(),False); sel.register(f,selectors.EVENT_READ,k)
    if data:
        os.set_blocking(p.stdin.fileno(),False); sel.register(p.stdin,selectors.EVENT_WRITE,'in')
    else: p.stdin.close()
    try:
        while sel.get_map():
            left=end-time.monotonic()
            if left<=0: raise Error(504,'COMMAND_TIMEOUT')
            for key,_ in sel.select(min(left,.25)):
                f=key.fileobj
                if key.data=='in':
                    try: pos+=os.write(f.fileno(),data[pos:pos+16384])
                    except BrokenPipeError: pos=len(data)
                    except BlockingIOError: continue
                    if pos==len(data): sel.unregister(f); f.close()
                else:
                    try: b=os.read(f.fileno(),16384)
                    except BlockingIOError: continue
                    if not b: sel.unregister(f); f.close(); continue
                    (out if key.data=='out' else err).extend(b)
                    if len(out)+len(err)>LIMIT//2: raise Error(413,'OUTPUT_LIMIT')
        try: rc=p.wait(timeout=max(.01,end-time.monotonic()))
        except subprocess.TimeoutExpired: raise Error(504,'COMMAND_TIMEOUT')
        return {'exitCode':rc,'stdout':out.decode('utf-8','replace'),'stderr':err.decode('utf-8','replace'),'stdoutBase64':base64.b64encode(out).decode()}
    finally:
        if p.poll() is None:
            try: os.killpg(p.pid,signal.SIGKILL)
            except ProcessLookupError: pass
            p.wait()
        sel.close()
        for f in [p.stdin,p.stdout,p.stderr]: f.close()


class Auth:
    def __init__(self,cfg):
        self.user=cfg['username']; self.salt=bytes.fromhex(cfg['salt']); self.digest=bytes.fromhex(cfg['digest']); self.tokens={}; self.failures=deque(); self.lock=threading.Lock()
    def login(self,d):
        with self.lock:
            now=time.monotonic()
            while self.failures and self.failures[0]<now-60: self.failures.popleft()
            need(len(self.failures)<8,'AUTH_RATE_LIMIT',429)
            u=text(d,'username',64); p=text(d,'password',128); need(u.isascii() and p.isascii(),'AUTH_DENIED',401)
            check=hashlib.scrypt(p.encode(),salt=self.salt,n=16384,r=8,p=1,dklen=32)
            if not (hmac.compare_digest(u,self.user) & hmac.compare_digest(check,self.digest)):
                self.failures.append(now); raise Error(401,'AUTH_DENIED')
            self.tokens={k:v for k,v in self.tokens.items() if v>now}; need(len(self.tokens)<128,'AUTH_CAPACITY',429)
            token=secrets.token_urlsafe(32); self.tokens[token]=now+300; return {'role':'DEV','accessToken':token,'expiresIn':300}
    def check(self,token):
        with self.lock: need(self.tokens.get(token,0)>time.monotonic(),'AUTH_DENIED',401)

class Dev:
    def __init__(self,cfg,state):
        self.cfg=cfg; self.state=Path(state); self.state.mkdir(mode=0o700,parents=True,exist_ok=True); self.image=cfg['baselineDigest']; self.auth=Auth(cfg); self.guard=threading.Lock(); self.session=None
        self.quarantine=self.state/'quarantined'; need(not self.quarantine.exists(),'RESET_FAILED',503)
        self.engine()
        # Every prior container is stale after a controller restart. Verify removal, do not silently resume.
        for n in self.names(): self.destroy(n)
        threading.Thread(target=self.watch,daemon=True).start()
    def cli(self,*a,timeout=30,data=b'',check=True):
        r=bounded(['docker','-H','unix://'+self.cfg['socket'],*a],data,timeout)
        if check: need(r['exitCode']==0,'ENGINE_COMMAND_FAILED',503)
        return r
    def engine(self):
        r=self.cli('info','--format','{{json .SecurityOptions}}|{{.CgroupVersion}}|{{.CgroupDriver}}')['stdout'].strip()
        need('rootless' in r and r.endswith('|2|systemd'),'ISOLATION_UNAVAILABLE',503)
        x=json.loads(self.cli('image','inspect',self.image)['stdout'])[0]; need(x['Id']==self.image and not x['Config'].get('Volumes'),'BASELINE_INVALID',503)
    def names(self): return self.cli('ps','-a','--filter','label='+LABEL+'=true','--format','{{.Names}}')['stdout'].splitlines()
    def create(self,n):
        self.cli('create','--name',n,'--label',LABEL+'=true','--network','none','--user','65534:65534','--cap-drop','ALL','--security-opt','no-new-privileges=true','--memory','768m','--memory-swap','768m','--cpus','1','--pids-limit','96','--init','--log-driver','none','--workdir','/workspace','--entrypoint','/bin/sh',self.image,'-c','exec sleep infinity')
        x=json.loads(self.cli('inspect',n)['stdout'])[0]; h=x['HostConfig']; need(not x['Mounts'] and not h.get('Binds') and not h.get('Tmpfs') and h['NetworkMode']=='none' and not h['Privileged'] and h['Memory']==805306368 and h['PidsLimit']==96 and h['NanoCpus']==1000000000,'ISOLATION_UNAVAILABLE',503)
        self.cli('start',n)
        r=self.cli('exec',n,'/bin/sh','-ec','test "$(id -u)" = 65534; test ! -S /var/run/docker.sock; grep -q "^NoNewPrivs:[[:space:]]*1" /proc/self/status; grep -q "^Seccomp:[[:space:]]*2" /proc/self/status; test "$(cat /sys/fs/cgroup/memory.max)" = 805306368; test "$(cat /sys/fs/cgroup/pids.max)" = 96; test "$(wc -l </proc/net/route)" = 1; test ! -e /workspace/.previous-task; touch /workspace/.previous-task')
    def destroy(self,n):
        try:
            need(re.fullmatch(r'agent-py-dev-[0-9a-f-]{36}',n),'OWNERSHIP_INVALID',503)
            if n in self.names(): self.cli('rm','-f','-v',n)
            need(n not in self.names(),'RESET_FAILED',503)
        except Exception:
            self.quarantine.touch(mode=0o600); raise Error(503,'RESET_FAILED')
    def reset(self,sid):
        need(self.session is None or self.session['id']==sid,'SESSION_CONFLICT',409)
        p=self.state/(sid+'.json'); n='agent-py-dev-'+sid
        if p.exists(): return decode(p.read_bytes())
        self.destroy(n)
        if self.session is not None and self.session['id']==sid: self.session=None
        # Fresh container proves the baseline has no marker; remove the probe as well.
        probe='agent-py-dev-'+str(uuid.uuid4())
        try:
            self.engine(); self.create(probe)
        except Exception:
            self.quarantine.touch(mode=0o600); raise Error(503,'RESET_FAILED')
        finally: self.destroy(probe)
        d={'sessionId':sid,'resetId':str(uuid.uuid4()),'baselineDigest':self.image,'destroyed':True,'baselineVerified':True,'canaryAbsent':True}; d['evidenceHash']=sha(jsonbytes(d)); atomic(p,d); return d
    def watch(self):
        while True:
            time.sleep(2)
            with self.guard:
                if self.session and time.time()>=self.session['until']:
                    try: self.reset(self.session['id'])
                    except Exception: self.quarantine.touch(mode=0o600)
    def active(self,sid,token):
        s=self.session; need(s is not None and s['id']==sid and hmac.compare_digest(s['token'],token),'SESSION_DENIED',403); need(time.time()<s['until'],'SESSION_EXPIRED',409); return s
    def run(self,s,args,data=b'',timeout=60):
        timeout=min(timeout,max(1,int(s['until']-time.time())))
        try: return self.cli('exec','-i','--workdir','/workspace','agent-py-dev-'+s['id'],*args,data=data,timeout=timeout,check=False)
        except Error as e:
            if e.code in ('COMMAND_TIMEOUT','OUTPUT_LIMIT'): self.reset(s['id'])
            raise
    def handle(self,method,url,token,d):
        if url=='/v1/auth/login' and method=='POST': return self.auth.login(d)
        with self.guard:
            need(not self.quarantine.exists(),'RESET_FAILED',503)
            if url=='/health' and method=='GET': self.auth.check(token); self.engine(); return {'ready':True,'baselineDigest':self.image,'activeSession':self.session is not None}
            if url=='/v1/sessions' and method=='POST':
                self.auth.check(token); sid=uid(d.get('sessionId')); uid(d.get('regionId')); uid(d.get('scriptId')); need(type(d.get('revision')) is int and d['revision']>0 and d.get('baselineDigest')==self.image)
                need(self.session is None,'DEV_SLOT_UNAVAILABLE',409); need(not (self.state/(sid+'.json')).exists(),'SESSION_REUSED',409)
                try: until=dt.datetime.fromisoformat(text(d,'deadline',64).replace('Z','+00:00')).timestamp()
                except ValueError: raise Error(422,'INVALID_DEADLINE')
                need(time.time()<until<=time.time()+3600,'INVALID_DEADLINE')
                n='agent-py-dev-'+sid
                try: self.engine(); self.create(n)
                except Exception: self.destroy(n); raise
                st=secrets.token_urlsafe(32); self.session={'id':sid,'token':st,'until':until}; return {'sessionId':sid,'baselineDigest':self.image,'sessionToken':st}
            m=re.fullmatch(r'/v1/sessions/([0-9a-f-]{36})/([a-z-]+)',url); need(m,'UNKNOWN_OPERATION',404); sid=uid(m[1]); op=m[2]
            if op in ('reset','cancel','reset-report'):
                self.auth.check(token)
                if op=='reset-report' and method=='GET':
                    p=self.state/(sid+'.json'); need(p.exists(),'REPORT_NOT_FOUND',404); return decode(p.read_bytes())
                need(method=='POST'); return self.reset(sid)
            need(method=='POST','UNKNOWN_OPERATION',404); s=self.active(sid,token)
            if op=='files':
                p=path(d.get('path')); content=text(d,'content').encode(); need(d.get('sha256')==sha(content),'SOURCE_HASH_MISMATCH')
                # Use argv and stdin, not string interpolation in a host shell.
                r=self.run(s,['python','-I','-c','import pathlib,sys,hashlib; p=pathlib.Path(sys.argv[1]); root=pathlib.Path("/workspace"); assert p.resolve().is_relative_to(root) and not p.is_symlink(); p.parent.mkdir(parents=True,exist_ok=True); assert p.resolve().is_relative_to(root); p.write_bytes(sys.stdin.buffer.read()); print(hashlib.sha256(p.read_bytes()).hexdigest())',p],content,30)
                need(r['exitCode']==0 and r['stdout'].strip()==sha(content),'UPLOAD_FAILED',409); return {'sha256':sha(content)}
            if op=='exec':
                command=text(d,'command',65536); t=d.get('timeoutSeconds',60); need(type(t) is int and 1<=t<=300)
                r=self.run(s,['/bin/bash','-c',command],timeout=t); return {k:r[k] for k in ('exitCode','stdout','stderr')}
            if op=='list':
                r=self.run(s,['python','-I','-c',"import os,json,pathlib; root=pathlib.Path('/workspace'); files=[]; allowed={'.py','.json','.lock','.toml','.md','.in','.txt'}\nfor directory,dirs,names in os.walk(root,followlinks=False):\n dirs[:]=sorted(d for d in dirs if not d.startswith('.') and d!='__pycache__' and not (pathlib.Path(directory)/d).is_symlink())\n for name in sorted(names):\n  p=pathlib.Path(directory)/name\n  if not name.startswith('.') and not p.is_symlink() and p.is_file() and p.suffix in allowed: files.append(p.relative_to(root).as_posix())\n  if len(files)>64: raise ValueError('PROJECT_FILE_LIMIT')\nprint(json.dumps(sorted(files)))"],timeout=30)
                need(r['exitCode']==0,'PROJECT_LIST_FAILED',409)
                files=json.loads(r['stdout']); need(isinstance(files,list) and len(files)<=64 and len(set(files))==len(files),'PROJECT_LIST_INVALID')
                return {'paths':[path(p) for p in files]}
            if op=='export':
                p=path(d.get('path')); r=self.run(s,['python','-I','-c','import pathlib,sys; p=pathlib.Path(sys.argv[1]); assert p.is_file() and not p.is_symlink() and p.resolve().is_relative_to(pathlib.Path("/workspace")); sys.stdout.buffer.write(p.read_bytes())',p],timeout=30); need(r['exitCode']==0,'EXPORT_FAILED',409); raw=base64.b64decode(r['stdoutBase64']); need(len(raw)<=262144,'FILE_LIMIT',413); return {'path':p,'content':raw.decode('utf-8'),'sha256':sha(raw)}
            if op=='tests':
                need(d.get('runner')=='pytest','RUNNER_INVALID'); report='/tmp/'+uuid.uuid4().hex+'.xml'; r=self.run(s,['python','-P','-m','pytest','-q','-p','no:cacheprovider','--junitxml='+report],timeout=300)
                rr=self.run(s,['cat',report],timeout=10); need(rr['exitCode']==0,'TEST_REPORT_UNAVAILABLE',409)
                raw=base64.b64decode(rr['stdoutBase64']); need(b'<!DOCTYPE' not in raw.upper() and b'<!ENTITY' not in raw.upper(),'TEST_REPORT_INVALID'); tree=ET.fromstring(raw); suites=[tree] if tree.tag=='testsuite' else list(tree.findall('testsuite')); need(bool(suites),'TEST_REPORT_INVALID'); counts={k:sum(int(x.get(k,'0')) for x in suites) for k in ('tests','failures','errors','skipped')}; need(all(0<=v<=100000 for v in counts.values()),'TEST_REPORT_INVALID'); executed=counts['tests']; failed=counts['failures']+counts['errors']; need(failed<=executed and counts['skipped']<=executed,'TEST_REPORT_INVALID'); output=(r['stdout']+'\n'+r['stderr'])[:65536]; return {'sessionId':sid,'exitCode':r['exitCode'],'executed':executed,'failed':failed,'skipped':counts['skipped'],'output':output,'evidenceHash':sha(raw+output.encode())}
            raise Error(404,'UNKNOWN_OPERATION')

def configured_port(value):
    if type(value) is not int or not 1<=value<=65535: raise ValueError('HTTP_PORT_INVALID')
    return value

class Server(http.server.ThreadingHTTPServer):
    daemon_threads=True; request_queue_size=16
    def __init__(self,cfg,dev,port=None):
        self.dev=dev; self.slots=threading.BoundedSemaphore(12)
        super().__init__(('0.0.0.0',configured_port(cfg['port']) if port is None else port),Handler)
    def get_request(self): s,a=super().get_request(); s.settimeout(10); return s,a
    def process_request(self,r,a):
        if not self.slots.acquire(False): self.shutdown_request(r); return
        try: super().process_request(r,a)
        except Exception: self.slots.release(); raise
    def process_request_thread(self,*a):
        try: super().process_request_thread(*a)
        finally: self.slots.release()
class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version='HTTP/1.0'
    def log_message(self,*args): pass
    def reply(self,status,d):
        b=jsonbytes(d); self.send_response(status); self.send_header('Content-Type','application/json'); self.send_header('Cache-Control','no-store'); self.send_header('Content-Length',str(len(b))); self.end_headers(); self.wfile.write(b)
    def route(self):
        try:
            need(len(self.headers.get_all('Authorization',[]))<=1,'INVALID_AUTH',400); a=self.headers.get('Authorization',''); token=a[7:] if a.startswith('Bearer ') else ''; need(len(token)<=128,'INVALID_AUTH',400)
            d={}
            if self.command=='POST':
                need(not self.headers.get('Transfer-Encoding') and len(self.headers.get_all('Content-Length',[]))==1,'INVALID_LENGTH',400); n=int(self.headers['Content-Length']); need(0<n<=LIMIT,'BODY_LIMIT',413); need(self.headers.get('Content-Type','').split(';')[0]=='application/json','JSON_REQUIRED',415); b=self.rfile.read(n); need(len(b)==n,'INCOMPLETE_BODY',400); d=decode(b)
            self.reply(200,self.server.dev.handle(self.command,self.path,token,d))
        except Error as e: self.reply(e.status,{'error':e.code})
        except (ValueError,TypeError,RecursionError): self.reply(400,{'error':'INVALID_REQUEST'})
        except (BrokenPipeError,ConnectionResetError): pass
        except Exception: self.reply(503,{'error':'DEV_SERVICE_FAILURE'})
    do_GET=route; do_POST=route

def main():
    import sys
    cfg=decode(Path(sys.argv[1]).read_bytes()); dev=Dev(cfg,sys.argv[2]); s=Server(cfg,dev); s.serve_forever()
if __name__=='__main__': main()
PY_SERVICE
cp "$STAGE/service.py" "$STAGE/dev_service.py"
cat >"$STAGE/selftest.py" <<'PY_TEST'
import dev_service as d, tempfile, pathlib, subprocess, sys, threading, urllib.request, urllib.error, os, hashlib
from pathlib import Path

def expect(code,fn):
    try:fn()
    except d.Error as e:assert e.code==code,(e.code,code)
    else:raise AssertionError(code)
assert d.path('nested/strategy.py')=='nested/strategy.py'
expect('INVALID_PATH',lambda:d.path('../etc/passwd'))
expect('INVALID_JSON',lambda:d.decode(b'{"x":1,"x":2}'))
assert d.configured_port(19453)==19453 and d.configured_port(32145)==32145
for bad in (0,-1,65536,True,'19453'):
    try:d.configured_port(bad)
    except ValueError:pass
    else:raise AssertionError('invalid port accepted')
assert d.bounded([sys.executable,'-c','print(19+23)'])['stdout'].strip()=='42'
expect('COMMAND_TIMEOUT',lambda:d.bounded([sys.executable,'-c','import time;time.sleep(2)'],timeout=.05))
password='synthetic-test-password-123';salt=os.urandom(16);cfg={'username':'dev-test','salt':salt.hex(),'digest':hashlib.scrypt(password.encode(),salt=salt,n=16384,r=8,p=1,dklen=32).hex(),'port':19453}
a=d.Auth(cfg);expect('AUTH_DENIED',lambda:a.login({'username':'dev-test','password':'wrong'}));token=a.login({'username':'dev-test','password':password})['accessToken'];a.check(token);expect('AUTH_DENIED',lambda:a.check('invalid'))
# Real HTTP and actual authentication server; no simulated Docker result.
class OnlyAuth:
    def handle(self,method,url,token,body):
        if url=='/v1/auth/login' and method=='POST':return a.login(body)
        a.check(token);raise d.Error(503,'DOCKER_NOT_UNDER_TEST')
srv=d.Server(cfg,OnlyAuth(),0);t=threading.Thread(target=srv.serve_forever);t.start()
try:
    url=f'http://127.0.0.1:{srv.server_port}/v1/auth/login';op=urllib.request.build_opener(urllib.request.ProxyHandler({}))
    def login(pw):
        with op.open(urllib.request.Request(url,data=d.jsonbytes({'username':'dev-test','password':pw}),headers={'Content-Type':'application/json'}),timeout=5) as r:return d.decode(r.read())
    assert login(password)['role']=='DEV'
    try:login('wrong-password')
    except urllib.error.HTTPError as e:assert e.code==401
    else:raise AssertionError('wrong password accepted')
    for bearer,expected in [('invalid',401),(token,503)]:
        try:op.open(urllib.request.Request(url.rsplit('/v1',1)[0]+'/health',headers={'Authorization':'Bearer '+bearer}),timeout=5)
        except urllib.error.HTTPError as e:assert e.code==expected
        else:raise AssertionError('unexpected health response')
finally:srv.shutdown();srv.server_close();t.join()
print('PASS: bounded process, JSON/path validation, scrypt/token and real HTTP login (no Docker)')
# Actual wildcard socket, different local source addresses, authentication on each.
import socket,http.client,threading,json
net_srv=d.Server(cfg,OnlyAuth(),0)
request_path='/v1/auth/login';request_headers={'Content-Type':'application/json'}
net_thread=threading.Thread(target=net_srv.serve_forever);net_thread.start()
try:
    assert net_srv.server_address[0]=='0.0.0.0'
    for addr in ('127.0.0.1','127.0.0.2'):
        for pw,expected in ((password,200),('wrong-password',401)):
            c=http.client.HTTPConnection('127.0.0.1',net_srv.server_port,timeout=4,source_address=(addr,0))
            try:
                c.request('POST',request_path,body=json.dumps({'username':'dev-test','password':pw}),headers=request_headers)
                r=c.getresponse();assert r.status==expected,(addr,r.status);r.read()
            finally:c.close()
finally:net_srv.shutdown();net_srv.server_close();net_thread.join()
# Production constructor must use the configured port, not a hard-coded value.
with socket.socket() as sock:
    sock.bind(('0.0.0.0',0)); selected=sock.getsockname()[1]
configured=d.Server({**cfg,'port':selected},OnlyAuth());assert configured.server_port==selected;configured.server_close()
print('PASS: configured HTTP port, wildcard listener, multiple source addresses, valid/invalid credentials (no Docker)')

PY_TEST
cat >"$STAGE/livecheck.py" <<'PY_LIVE'
import urllib.request, urllib.error, json, sys, uuid, datetime, hashlib, time
from pathlib import Path
class NoRedirect(urllib.request.HTTPRedirectHandler):
 def redirect_request(self,*a,**kw): return None
cfg=json.loads(Path(sys.argv[1]).read_text()); user,pw=sys.stdin.read().splitlines(); base='http://127.0.0.1:'+str(cfg['port']);op=urllib.request.build_opener(urllib.request.ProxyHandler({}),NoRedirect())
def call(path,data=None,token=None):
 h={'Content-Type':'application/json'}
 if token:h['Authorization']='Bearer '+token
 req=urllib.request.Request(base+path,data=None if data is None else json.dumps(data).encode(),headers=h)
 with op.open(req,timeout=360) as r:return json.load(r)
for _ in range(30):
 try:auth=call('/v1/auth/login',{'username':user,'password':pw})['accessToken'];break
 except (OSError,urllib.error.URLError):time.sleep(1)
else:raise RuntimeError('DEV service unavailable')
assert call('/health',token=auth)['ready']
try:call('/health',token='invalid-token')
except urllib.error.HTTPError as e:assert e.code==401
else:raise RuntimeError('Unauthenticated health accepted')
region=str(uuid.uuid4());script=str(uuid.uuid4());baseline=cfg['baselineDigest']
def session(rev):
 sid=str(uuid.uuid4());r=call('/v1/sessions',{'sessionId':sid,'regionId':region,'scriptId':script,'revision':rev,'baselineDigest':baseline,'deadline':(datetime.datetime.now(datetime.timezone.utc)+datetime.timedelta(minutes=4)).isoformat()},auth);assert r['sessionId']==sid;return sid,r['sessionToken']
def upload(sid,t,path,content):
 h=hashlib.sha256(content.encode()).hexdigest();assert call('/v1/sessions/'+sid+'/files',{'path':path,'content':content,'sha256':h},t)['sha256']==h
def reset(sid):
 a=call('/v1/auth/login',{'username':user,'password':pw})['accessToken'];r=call('/v1/sessions/'+sid+'/reset',{},a);assert r['destroyed'] and r['baselineVerified'] and r['canaryAbsent']
sid,t=session(1)
try:
 upload(sid,t,'helper.py','def add(x,y): return 0\n');upload(sid,t,'helper.py','def add(x,y): return x+y\n');upload(sid,t,'strategy.py','from helper import add\ndef execute(x,y): return add(x,y)\n');upload(sid,t,'test_strategy.py','from strategy import execute\ndef test_result(): assert execute(19,23)==42\n')
 r=call('/v1/sessions/'+sid+'/exec',{'command':'python -c "from strategy import execute; print(execute(19,23))"; touch residual-marker','timeoutSeconds':20},t);assert r['exitCode']==0 and r['stdout'].strip()=='42'
 assert call('/v1/sessions/'+sid+'/list',{},t)['paths']==['helper.py','strategy.py','test_strategy.py'];assert call('/v1/sessions/'+sid+'/exec',{'command':"printf 'VALUE=42\\n' > extra.py",'timeoutSeconds':15},t)['exitCode']==0;assert call('/v1/sessions/'+sid+'/export',{'path':'extra.py'},t)['content']=='VALUE=42\n';assert 'extra.py' in call('/v1/sessions/'+sid+'/list',{},t)['paths'];assert call('/v1/sessions/'+sid+'/exec',{'command':'rm extra.py','timeoutSeconds':15},t)['exitCode']==0;assert 'extra.py' not in call('/v1/sessions/'+sid+'/list',{},t)['paths'];r=call('/v1/sessions/'+sid+'/export',{'path':'strategy.py'},t);assert 'from helper import add' in r['content'];r=call('/v1/sessions/'+sid+'/tests',{'runner':'pytest'},t);assert r['exitCode']==0 and r['executed']>0 and not r['failed'] and not r['skipped']
finally:reset(sid)
auth=call('/v1/auth/login',{'username':user,'password':pw})['accessToken'];sid,t=session(2)
try:
 r=call('/v1/sessions/'+sid+'/exec',{'command':'test ! -e residual-marker && test ! -e strategy.py && python --version','timeoutSeconds':15},t);assert r['exitCode']==0
finally:reset(sid)
print('PASS: real remote multi-file Python, pytest, export, cleanup and clean next session')
PY_LIVE

ACCOUNT=agent-py-dev
HOME_DIR=/var/lib/$ACCOUNT
CONF=/etc/agent-python-dev
APP=/opt/agent-python-dev
UNIT=agent-python-dev.service
DESC='Python DEV isolated task controller'
EXTRA_ARG=$HOME_DIR/service-state
# Legacy chain is removed only on explicit uninstall.
CHAIN=AGENT_PY_DEV_19453
# New installations do not install firewall rules.
remove_firewall(){
 python3 - "$CHAIN" <<'PY_FIREWALL_REMOVE'
import shlex,subprocess,sys
chain=sys.argv[1]
def ipt(*a):return subprocess.run(['iptables','-w',*a],text=True,stdout=subprocess.PIPE,stderr=subprocess.PIPE)
r=ipt('-S',chain)
if r.returncode:
    if ipt('-S').returncode:raise SystemExit('Cannot inspect firewall')
    sys.exit(0)
for line in ipt('-S','INPUT').stdout.splitlines():
    a=shlex.split(line)
    if len(a)>3 and a[:2]==['-A','INPUT'] and a[-2:]==['-j',chain]:
        z=ipt('-D',*a[1:]);assert z.returncode==0,z.stderr
for a in [('-F',chain),('-X',chain)]:
    z=ipt(*a);assert z.returncode==0,z.stderr
PY_FIREWALL_REMOVE
}
if [[ ${1:-} == --uninstall ]]; then
 [[ $EUID == 0 && $# == 1 ]] || fail 'Run as root: --uninstall'
 exec 9>"/run/$UNIT.install.lock"; flock -n 9 || fail 'Maintenance busy'
 if [[ -e $APP/firewall-check.sh ]]; then command -v iptables >/dev/null || fail 'Legacy firewall cleanup requires iptables'; fi
 if getent passwd "$ACCOUNT" >/dev/null; then
  UID_N=$(id -u "$ACCOUNT"); SOCK=/run/user/$UID_N/docker.sock
  [[ $UID_N != 0 && $(getent passwd "$ACCOUNT" | cut -d: -f6) == "$HOME_DIR" ]] || fail 'Unexpected dedicated account home'
  [[ -S $SOCK ]] || fail 'Docker socket unavailable; cannot verify containers'
  containers=$(runuser -u "$ACCOUNT" -- docker -H "unix://$SOCK" ps -aq) || fail 'Cannot inspect dedicated engine'
  [[ -z $containers ]] || fail 'Containers exist; resolve them before uninstall (service unchanged)'
  was_active=0; if systemctl is-active --quiet "$UNIT"; then was_active=1; systemctl stop "$UNIT"; fi
  trap 'rm -rf -- "$STAGE"; if [[ $was_active == 1 ]]; then systemctl start "$UNIT" || true; fi' EXIT
  containers=$(runuser -u "$ACCOUNT" -- docker -H "unix://$SOCK" ps -aq) || fail 'Cannot inspect dedicated engine after stop'
  [[ -z $containers ]] || fail 'Containers appeared during shutdown; reconcile before uninstall'
  [[ ! -e $HOME_DIR/service-state/operation.json ]] || fail 'Pending operation; reconcile before uninstall'
  python3 - "$HOME_DIR/service-state/receipts" <<'PY_UNINSTALL'
import json,pathlib,sys
for p in pathlib.Path(sys.argv[1]).glob('*.json'):
    if json.loads(p.read_text()).get('state') in ('IN_PROGRESS','UNKNOWN'):raise SystemExit('Unresolved deployment receipt: '+p.name)
PY_UNINSTALL
  trap 'rm -rf -- "$STAGE"' EXIT
  systemctl disable "$UNIT" >/dev/null 2>&1 || true
  loginctl disable-linger "$ACCOUNT"
  systemctl stop "user@$UID_N.service"
  userdel -r "$ACCOUNT"
  rm -f -- "/etc/systemd/system/user@$UID_N.service.d/90-agent-python.conf"
 else
  systemctl stop "$UNIT" 2>/dev/null || true
  systemctl disable "$UNIT" 2>/dev/null || true
 fi
 if [[ -e $APP/firewall-check.sh ]]; then remove_firewall; fi
 rm -rf -- "$APP" "$CONF" "$HOME_DIR" "/etc/systemd/system/$UNIT"
 systemctl daemon-reload
 printf 'Removed %s (dedicated data and keys; unrelated services retained)\n' "$UNIT"
 exit
fi

if [[ ${1:-} == --self-test ]]; then python3 "$STAGE/selftest.py"; exit; fi
if [[ ${1:-} == --status ]]; then systemctl status "$UNIT" --no-pager; exit; fi
if [[ ${1:-} == --check ]]; then
  for c in docker python3 systemctl loginctl runuser useradd passwd getent flock newuidmap newgidmap rootlesskit dockerd-rootless-setuptool.sh; do command -v "$c" >/dev/null || fail "Missing prerequisite: $c"; done
  [[ -d /run/systemd/system && -f /sys/fs/cgroup/cgroup.controllers ]] || fail 'Ubuntu systemd + cgroup v2 required'
  printf 'PASS: prerequisites (no installation performed)\n'; exit
fi
if [[ ${1:-} == --live-test ]]; then
  [[ $EUID == 0 && $# == 3 ]] || fail 'Usage: sudo bash SCRIPT --live-test USER PASSWORD (or --password-stdin)'
  [[ -f $CONF/config.yml ]] || fail 'DEV not installed'
  USERNAME=$2
  if [[ $3 == --password-stdin ]]; then IFS= read -r PASSWORD || [[ -n ${PASSWORD:-} ]] || fail 'Missing password'; else PASSWORD=$3; fi
  printf '%s\n%s\n' "$USERNAME" "$PASSWORD" | python3 "$STAGE/livecheck.py" "$CONF/config.yml"
  unset PASSWORD; exit
fi
if [[ ${1:-} == --help || ${1:-} == -h ]]; then printf '%s\n' 'Install: sudo bash SCRIPT USER PASSWORD PORT (HTTP; no source IP configuration)'  'Uninstall: sudo bash SCRIPT --uninstall (refuses existing containers)'; printf 'Usage: sudo bash %s USER PASSWORD PORT (or USER --password-stdin PORT)\n' "$0"; printf 'Local non-Docker test: bash %s --self-test\n' "$0"; printf 'Preflight: bash %s --check; isolated live test: sudo bash %s --live-test USER PASSWORD\n' "$0" "$0"; exit; fi
[[ $EUID == 0 && $# == 3 ]] || fail 'Run as root with USER PASSWORD PORT'
USERNAME=$1
if [[ $2 == --password-stdin ]]; then IFS= read -r PASSWORD || [[ -n ${PASSWORD:-} ]] || fail 'Missing password'; else PASSWORD=$2; fi
PORT=$3
[[ $PORT =~ ^[1-9][0-9]{0,4}$ ]] && (( PORT <= 65535 )) || fail 'Port must be 1-65535'
shift 3
[[ $USERNAME =~ ^[A-Za-z0-9][A-Za-z0-9_.-]{1,63}$ ]] || fail 'Invalid username'
[[ ${#PASSWORD} -ge 9 && ${#PASSWORD} -le 128 && $PASSWORD =~ ^[!-~]+$ ]] || fail 'Password must contain 9-128 printable non-space ASCII characters'
for c in docker python3 systemctl loginctl runuser useradd passwd getent flock newuidmap newgidmap rootlesskit dockerd-rootless-setuptool.sh; do command -v "$c" >/dev/null || fail "Missing prerequisite: $c"; done
[[ -d /run/systemd/system && -f /sys/fs/cgroup/cgroup.controllers ]] || fail 'Ubuntu systemd + cgroup v2 required'
python3 "$STAGE/selftest.py"
exec 9>"/run/$UNIT.install.lock"
flock -n 9 || fail 'Another install is running'
[[ ! -e $CONF && ! -e $HOME_DIR && ! -e $APP && ! -e /etc/systemd/system/$UNIT ]] || fail 'Existing installation or interrupted setup: inspect before changing anything'
! getent passwd "$ACCOUNT" >/dev/null || fail 'Dedicated account exists'
if command -v iptables >/dev/null && iptables -w -S "$CHAIN" >/dev/null 2>&1; then fail 'Legacy DEV firewall chain exists; uninstall old DEV first'; fi
python3 - "$PORT" <<'PY_PORT'
import socket,sys,pathlib
port=int(sys.argv[1]);p=pathlib.Path('/proc/sys/net/ipv4/ip_unprivileged_port_start')
minimum=int(p.read_text()) if p.exists() else 1024
if port<minimum:raise SystemExit(f'Port {port} requires privileges; choose an unprivileged port >= {minimum}')
with socket.socket() as s:s.bind(('0.0.0.0',port))
PY_PORT
useradd --create-home --home-dir "$HOME_DIR" --shell /bin/bash "$ACCOUNT"
passwd -l "$ACCOUNT" >/dev/null
UID_N=$(id -u "$ACCOUNT"); GID_N=$(id -g "$ACCOUNT")
[[ $UID_N != 0 && $(id -G "$ACCOUNT") == "$GID_N" ]] || fail 'Dedicated engine account must not belong to other groups'
for f in /etc/subuid /etc/subgid; do
    awk -F: -v u="$ACCOUNT" '$1==u && $3>=65536{ok=1} END{exit !ok}' "$f" || fail "No subordinate IDs: $f"
    awk -F: -v u="$ACCOUNT" '$1==u{a[++n]=$2;b[n]=$2+$3}{o[++m]=$1;s[m]=$2;e[m]=$2+$3} END{for(i=1;i<=n;i++)for(j=1;j<=m;j++)if(o[j]!=u&&a[i]<e[j]&&s[j]<b[i])exit 1}' "$f" || fail "Overlapping subordinate IDs: $f"
done
chmod 0700 "$HOME_DIR"
DROP="/etc/systemd/system/user@${UID_N}.service.d/90-agent-python.conf"
install -d -m 0755 "$(dirname "$DROP")"
printf '[Service]\nDelegate=cpu cpuset io memory pids\n' >"$DROP"
systemctl daemon-reload
loginctl enable-linger "$ACCOUNT"
systemctl start "user@${UID_N}.service"
RUNTIME=/run/user/$UID_N; SOCK=$RUNTIME/docker.sock
as_engine(){ runuser -u "$ACCOUNT" -- env -i PATH="$PATH" HOME="$HOME_DIR" USER="$ACCOUNT" LOGNAME="$ACCOUNT" XDG_RUNTIME_DIR="$RUNTIME" DBUS_SESSION_BUS_ADDRESS="unix:path=$RUNTIME/bus" "$@"; }
as_engine dockerd-rootless-setuptool.sh install --force
as_engine systemctl --user enable --now docker.service
R(){ as_engine docker -H "unix://$SOCK" "$@"; }
for ((i=0;i<60;i++)); do if [[ -S $SOCK ]] && R info >/dev/null 2>&1; then break; fi; sleep 1; done
[[ -S $SOCK && $(stat -c %u "$SOCK") == "$UID_N" ]] || fail 'Rootless socket unavailable'
[[ $(R info --format '{{json .SecurityOptions}}') == *rootless* && $(R info --format '{{.CgroupVersion}}/{{.CgroupDriver}}') == 2/systemd ]] || fail 'Rootless cgroup enforcement unavailable'
install -d -m 0750 -o root -g "$GID_N" "$CONF" "$APP"
install -d -m 0700 -o "$UID_N" -g "$GID_N" "$HOME_DIR/service-state"
install -m 0640 -o root -g "$GID_N" "$STAGE/service.py" "$APP/service.py"

BASE_TAG=${PYTHON_BASE_IMAGE:-python:3.12-slim}
[[ $BASE_TAG =~ ^[A-Za-z0-9][A-Za-z0-9./:@_-]{0,250}$ && $BASE_TAG != -* ]] || fail 'Invalid Python base image'
R pull "$BASE_TAG"
BASE=$(R image inspect "$BASE_TAG" -f '{{index .RepoDigests 0}}')
[[ $BASE =~ ^[A-Za-z0-9./:_-]+@sha256:[a-f0-9]{64}$ ]] || fail 'Image digest required'
[[ $(R image inspect "$BASE" -f '{{json .Config.Volumes}}') =~ ^(null|\{\})$ && $(R image inspect "$BASE" -f '{{json .Config.OnBuild}}') =~ ^(null|\[\])$ ]] || fail 'Unexpected base image volumes/build triggers'

BUILD=$HOME_DIR/baseline-build
install -d -m 0700 -o "$UID_N" -g "$GID_N" "$BUILD" "$BUILD/wheels"
if [[ -n ${DEV_WHEELHOUSE:-} ]]; then
  [[ -d $DEV_WHEELHOUSE ]] || fail 'Wheelhouse missing'
  find "$DEV_WHEELHOUSE" -maxdepth 1 -type f -name '*.whl' -exec cp -- {} "$BUILD/wheels/" \;
fi
cat >"$BUILD/Dockerfile" <<EOF
FROM $BASE
RUN python -m pip install --disable-pip-version-check pytest==8.3.5 iniconfig==2.0.0 packaging==24.2 pluggy==1.5.0 && mkdir -p /workspace /home/dev /opt/wheels && chown -R 65534:65534 /workspace /home/dev
COPY wheels /opt/wheels
ENV HOME=/home/dev PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
USER 65534:65534
WORKDIR /workspace
EOF
chown -R "$UID_N:$GID_N" "$BUILD"
R build --pull=false -t agent-python-dev:baseline "$BUILD"
IMG=$(R image inspect agent-python-dev:baseline -f '{{.Id}}')
[[ $IMG =~ ^sha256:[a-f0-9]{64}$ ]] || fail 'Baseline ID missing'
rm -rf -- "$BUILD"
printf '%s\n%s\n' "$USERNAME" "$PASSWORD" | python3 -c '
import sys,json,hashlib,secrets,pathlib
u,p=sys.stdin.read().splitlines();root=pathlib.Path(sys.argv[1]);salt=secrets.token_bytes(16)
(root/"config.yml").write_text(json.dumps(dict(username=u,salt=salt.hex(),digest=hashlib.scrypt(p.encode(),salt=salt,n=16384,r=8,p=1,dklen=32).hex(),port=int(sys.argv[2]),socket=sys.argv[3],baselineDigest=sys.argv[4]),indent=2))
' "$CONF" "$PORT" "$SOCK" "$IMG"
chown root:"$GID_N" "$CONF/config.yml"; chmod 0640 "$CONF/config.yml"

cat >"/etc/systemd/system/$UNIT" <<EOF
[Unit]
Description=$DESC
Requires=user@${UID_N}.service
After=network-online.target user@${UID_N}.service
Wants=network-online.target
[Service]
Type=simple
User=$ACCOUNT
Group=$ACCOUNT
Environment=HOME=$HOME_DIR
Environment=XDG_RUNTIME_DIR=$RUNTIME
UMask=0077
WorkingDirectory=$HOME_DIR
ExecStart=/usr/bin/python3 -B $APP/service.py $CONF/config.yml $EXTRA_ARG
Restart=on-failure
RestartSec=5
NoNewPrivileges=true
PrivateTmp=true
ProtectSystem=strict
ReadWritePaths=$HOME_DIR
ProtectHome=false
[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl start "$UNIT"

if ! printf '%s\n%s\n' "$USERNAME" "$PASSWORD" | python3 "$STAGE/livecheck.py" "$CONF/config.yml"; then systemctl stop "$UNIT"; fail 'DEV real smoke test failed; inspect before retry'; fi
systemctl enable "$UNIT" >/dev/null
unset PASSWORD
printf 'DEV API: http://<server IPv4>:%s (bind 0.0.0.0)\nUsername: %s\nBaseline digest: %s\n' "$PORT" "$USERNAME" "$IMG"
printf 'WARNING: HTTP is plaintext. No application IP allowlist; existing host/cloud firewall is unchanged. Use only a protected network.\n'
