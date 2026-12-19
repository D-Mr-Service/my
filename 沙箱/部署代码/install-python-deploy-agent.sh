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
"""Single-port IPv4 deployment assistant (HTTP Basic authentication). Only signed TEST jobs; no remote host shell."""
import base64, hashlib, hmac, http.server, ipaddress, json, os, re, secrets, shutil, subprocess, sys, tempfile, threading, time, urllib.request, urllib.error, uuid
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
from cryptography.exceptions import InvalidSignature
from pathlib import Path

MAX=1048576
LABEL='io.agent.python.deployment'
NAME=re.compile(r'[a-z][a-z0-9_-]{0,62}\Z')
LOCK=re.compile(r'[A-Za-z0-9][A-Za-z0-9_.-]{0,127}==[A-Za-z0-9][A-Za-z0-9_.+-]{0,63}(?: --hash=sha256:[0-9a-f]{64})+\Z')
class Denied(Exception): pass
class Waiting(Exception): pass
class Unknown(Exception): pass
def require(v,code):
    if not v: raise Denied(code)
def unique(pairs):
    d={}
    for k,v in pairs:
        require(k not in d,'DUPLICATE_KEY'); d[k]=v
    return d
def decode(b):
    require(len(b)<=MAX,'BODY_LIMIT'); d=json.loads(b,object_pairs_hook=unique,parse_constant=lambda _: (_ for _ in ()).throw(Denied('INVALID_NUMBER'))); require(isinstance(d,dict),'OBJECT_REQUIRED'); return d
def encoded(d): return json.dumps(d,ensure_ascii=False,separators=(',',':'),allow_nan=False).encode()
def sha(b): return hashlib.sha256(b).hexdigest()
def uid(s):
    try:return isinstance(s,str) and str(uuid.UUID(s))==s
    except (ValueError,TypeError,AttributeError):return False
def path(s):
    return isinstance(s,str) and len(s)<=240 and re.fullmatch(r'[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*\.(?:py|json|lock|toml|md|in|txt)',s) and all(not p.startswith('.') and not p.endswith('.') and not re.fullmatch(r'(?i:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\..*)?',p) for p in s.split('/'))
def validate_job(d):
    require(d.keys()=={'operationId','scriptId','regionId','scriptName','mode','version','environment','action','files','requirementsLock','testEvidenceHash','resetEvidenceHash'},'JOB_SCHEMA')
    require(all(uid(d[k]) for k in ('operationId','scriptId','regionId')) and NAME.fullmatch(d['scriptName']) and not d['scriptName'].startswith(('agent-candidate-','agent-retired-')) and d['mode'] in ('WORKFLOW','AI_TRADING') and type(d['version']) is int and 0<d['version']<2**63 and d['environment']=='TEST' and d['action'] in ('CREATE','UPDATE','DELETE','INSPECT'),'JOB_INVALID')
    require(all(isinstance(d[k],str) and re.fullmatch(r'[0-9a-f]{64}',d[k]) for k in ('testEvidenceHash','resetEvidenceHash')),'EVIDENCE_INVALID')
    f=d['files']; lock=d['requirementsLock']; require(isinstance(f,dict) and 'requirements.lock' not in f and len(f)<=(63 if lock else 64) and isinstance(lock,str) and len(lock)<=32768,'JOB_LIMIT')
    seen=set()
    for p,v in f.items():
        require(path(p) and p.lower() not in seen and isinstance(v,str) and len(v.encode())<=262144 and '\0' not in v,'SOURCE_INVALID'); seen.add(p.lower())
    for p in seen: require(not any(p[:i] in seen for i,c in enumerate(p) if c=='/'),'SOURCE_CONFLICT')
    for line in lock.splitlines(): require(not line.strip() or LOCK.fullmatch(line),'LOCK_INVALID')
    if d['action'] in ('CREATE','UPDATE'): require('strategy.py' in f,'ENTRYPOINT_REQUIRED')
    else: require(not f and not lock,'UNEXPECTED_ARTIFACT')
    return d

def signature(payload,sig,key):
    require(0<len(payload)<=600000 and len(sig)==64,'SIGNATURE_INVALID')
    try:
        public=serialization.load_pem_public_key(Path(key).read_bytes(), backend=__import__("cryptography.hazmat.backends", fromlist=["default_backend"]).default_backend());require(isinstance(public,Ed25519PublicKey),'SIGNATURE_INVALID');public.verify(sig,payload)
    except (InvalidSignature,ValueError,TypeError):raise Denied('SIGNATURE_INVALID')
    return validate_job(decode(payload))

def save(path,d):
    t=path.with_suffix('.tmp'); fd=os.open(t,os.O_WRONLY|os.O_CREAT|os.O_TRUNC|os.O_NOFOLLOW,0o600)
    with os.fdopen(fd,'wb') as f: f.write(encoded(d)); f.flush(); os.fsync(f.fileno())
    os.replace(t,path)
    fd=os.open(path.parent,os.O_DIRECTORY); os.fsync(fd); os.close(fd)

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*a,**kw): return None

# Fixed runtime entrypoint. User source is imported only in the non-root container.
RUNNER='''import os,sys,json,hmac,datetime,threading
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
sys.path.insert(0,"/app/src")
from strategy import execute
TOKEN=os.environ["STRATEGY_TOKEN"]
IDENTITY=json.loads(os.environ["STRATEGY_IDENTITY"])
lock=threading.Lock()
class H(BaseHTTPRequestHandler):
 def log_message(self,*a): pass
 def reply(self,n,d):
  b=json.dumps(d,allow_nan=False,separators=(",",":")).encode()
  if len(b)>524288: n=500;b=b'{"error":"OUTPUT_LIMIT"}'
  self.send_response(n);self.send_header("Content-Type","application/json");self.send_header("Content-Length",str(len(b)));self.end_headers();self.wfile.write(b)
 def do_GET(self):
  if self.path=="/health": self.reply(200,{"ready":True,"identity":IDENTITY})
  else: self.reply(404,{"error":"UNKNOWN_OPERATION"})
 def do_POST(self):
  if self.path!="/v1/invoke" or not hmac.compare_digest(self.headers.get("Authorization", ""),"Bearer "+TOKEN): self.reply(403,{"error":"DENIED"});return
  try:
   if self.headers.get("Transfer-Encoding") or len(self.headers.get_all("Content-Length",[]))!=1: raise ValueError()
   n=int(self.headers["Content-Length"])
   if not 0<n<=262144: raise ValueError()
   d=json.loads(self.rfile.read(n));
   if not all(d.get(k)==v for k,v in IDENTITY.items()): raise ValueError()
   until=datetime.datetime.fromisoformat(d["deadline"].replace("Z","+00:00"))
   if until<=datetime.datetime.now(datetime.timezone.utc): raise ValueError()
   with lock: output=execute(d["input"],{k:d[k] for k in ("runId","traceId","regionId","scriptId","mode","version","paramRevision")})
   self.reply(200,{**{k:d[k] for k in ("runId","traceId","regionId","scriptId","mode","version","paramRevision")},"output":output})
  except Exception: self.reply(422,{"error":"INVOCATION_FAILED"})
ThreadingHTTPServer(("0.0.0.0",8080),H).serve_forever()
'''

def cpu_capacity(root=Path('/sys/fs/cgroup'), membership=None, cpu_count=None, uid=None):
    # The v2 root normally has no cpu.max; quotas are inherited from ancestors.
    if 'cpu' not in (root/'cgroup.controllers').read_text().split():
        raise ValueError('CPU controller unavailable')
    if membership is None: membership=Path('/proc/self/cgroup').read_text()
    if cpu_count is None: cpu_count=len(os.sched_getaffinity(0))
    if uid is None: uid=os.getuid()
    if cpu_count<1: raise ValueError('CPU count unavailable')
    total=cpu_count*1000000000
    paths=[line[3:] for line in membership.splitlines() if line.startswith('0::')]
    if len(paths)!=1 or not paths[0].startswith('/') or '..' in Path(paths[0]).parts:
        raise ValueError('Invalid cgroup membership')
    current=root/paths[0].lstrip('/')
    if not current.is_dir(): raise ValueError('Missing current cgroup')
    # Rootless engine workloads share the dedicated systemd user slice.
    engine=root/'user.slice'/('user-%d.slice'%uid)/('user@%d.service'%uid)
    for leaf in (current,engine):
        if not leaf.is_dir(): continue
        for node in (leaf,*leaf.parents):
            if node!=root and root not in node.parents: break
            try: q,p=(node/'cpu.max').read_text().split()
            except FileNotFoundError: continue
            period=int(p)
            if period<=0: raise ValueError('Invalid CPU period')
            if q!='max':
                quota=int(q)
                if quota<=0: raise ValueError('Invalid CPU quota')
                total=min(total,quota*1000000000//period)
    return total

RELAY_CODE = """import sys,json,urllib.request,urllib.error
x=json.load(sys.stdin);h={"Content-Type":"application/json"}
if x.get("authorization"):h["Authorization"]=x["authorization"]
req=urllib.request.Request("http://127.0.0.1:8080"+x["path"],data=None if x["path"]=="/health" else json.dumps(x["body"]).encode(),headers=h)
try:
 with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req,timeout=20) as r: print(json.dumps({"status":r.status,"body":json.loads(r.read(524289))}))
except urllib.error.HTTPError as e: print(json.dumps({"status":e.code,"body":{"error":"RUNNER_REJECTED"}}))
"""
class RuntimeRelay(http.server.ThreadingHTTPServer):
    daemon_threads=True; request_queue_size=8
    def __init__(self,engine,cid):
        self.engine=engine;self.cid=cid;self.slots=threading.BoundedSemaphore(4);super().__init__(("127.0.0.1",0),RuntimeHandler)
    def get_request(self):
        s,a=super().get_request();s.settimeout(5);return s,a
    def process_request(self,r,a):
        if not self.slots.acquire(False):self.shutdown_request(r);return
        try:super().process_request(r,a)
        except Exception:self.slots.release();raise
    def process_request_thread(self,*a):
        try:super().process_request_thread(*a)
        finally:self.slots.release()
class RuntimeHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self,*a):pass
    def route(self):
        try:
            require((self.command,self.path) in (("GET","/health"),("POST","/v1/invoke")),"RELAY_ROUTE")
            body={};auth=""
            if self.command=="POST":
                require(len(self.headers.get_all("Authorization",[]))==1 and len(self.headers.get_all("Content-Length",[]))==1 and not self.headers.get("Transfer-Encoding"),"RELAY_REQUEST")
                auth=self.headers["Authorization"];require(re.fullmatch(r"Bearer [A-Za-z0-9_-]{43}",auth),"RELAY_AUTH")
                n=int(self.headers["Content-Length"]);require(0<n<=262144,"RELAY_LIMIT");raw=self.rfile.read(n);require(len(raw)==n,"RELAY_REQUEST");body=decode(raw)
            result=self.server.engine.relay_call(self.server.cid,self.path,body,auth);status=result["status"];raw=encoded(result["body"]);require(type(status) is int and 200<=status<=599 and len(raw)<=524288,"RELAY_RESPONSE")
        except Exception:status=503;raw=b'{"error":"RELAY_UNAVAILABLE"}'
        try:
            self.send_response(status);self.send_header("Content-Type","application/json");self.send_header("Content-Length",str(len(raw)));self.end_headers();self.wfile.write(raw)
        except OSError:pass
    do_GET=route;do_POST=route
class LocalLease:
    def __init__(self):self.until=0
    def request(self,op,body):return {"accepted":op=="renew" and time.monotonic()<self.until}

def normalize_image_sources(context):
    # The enclosing temporary context remains private (0700). Only files copied into
    # the image get readable modes; configuration, credentials and host state do not.
    for p in (context/'src', *(context/'src').rglob('*')):
        p.chmod(0o755 if p.is_dir() else 0o644)
    (context/'runner.py').chmod(0o644)

def require_running_without_bindings(x):
    require(not x['HostConfig'].get('PortBindings'), 'PORT_MAPPING_INVALID')
    state=x['State']
    if not state.get('Running'):
        status=state.get('Status','unknown')
        status=status if status in ('created','exited','dead','paused','restarting','removing') else 'unknown'
        code=state.get('ExitCode',-1)
        code=code if type(code) is int else -1
        raise Denied('CONTAINER_NOT_RUNNING status=%s exit=%d oom=%s'%(status,code,bool(state.get('OOMKilled'))))

def required_memory_mib(requirements_lock):
    # MemAvailable is measured after current running workloads. Allow a lightweight
    # build with no external dependencies on smaller hosts, without changing the
    # actual per-container cgroup limits. Keep the larger reserve for wheel builds.
    return 1536 if requirements_lock.strip() else 1280

def check_capacity(total,reserved,mem,free,inodes,requirements_lock):
    minimum=required_memory_mib(requirements_lock)
    reasons=[]
    if reserved+500000000+1000000000>total:reasons.append('cpu')
    if mem<minimum:reasons.append('memory')
    if free<2*1024**3:reasons.append('disk')
    if inodes<10000:reasons.append('inodes')
    if reasons:raise Waiting('WAITING_RESOURCE reason=%s cpu=%.2f reserved=%.2f memoryMiB=%d requiredMemoryMiB=%d diskMiB=%d inodes=%d'%(','.join(reasons),total/1e9,reserved/1e9,mem,minimum,free//1048576,inodes))

class Engine:
    def __init__(self,cfg,client): self.cfg=cfg;self.client=client;self.sock=cfg['socket'];self.base=cfg['baseImage'];self.network='agent-python-strategy-internal';self.state=Path(cfg['state']);self.state.mkdir(mode=0o700,parents=True,exist_ok=True);self.journal=self.state/'operation.json'; self.guard=threading.Lock(); self.relays={}; self.check_engine()
    def cli(self,*a,timeout=60,check=True):
        # stdout is capped on disk and only used for trusted inspect/control commands; build output not returned.
        with tempfile.TemporaryFile() as f:
            p=subprocess.run(['docker','-H','unix://'+self.sock,*a],stdout=f,stderr=subprocess.DEVNULL,timeout=timeout)
            f.seek(0);b=f.read(MAX+1);require(len(b)<=MAX,'DOCKER_OUTPUT_LIMIT')
        if check and p.returncode: raise Denied('DOCKER_COMMAND_FAILED')
        return p.returncode,b.decode('utf-8','replace')
    def obj(self,*a): return json.loads(self.cli(*a)[1])[0]
    def check_engine(self):
        s=self.cli('info','--format','{{json .SecurityOptions}}|{{.CgroupVersion}}|{{.CgroupDriver}}')[1].strip();require('rootless' in s and s.endswith('|2|systemd'),'ISOLATION_UNAVAILABLE'); require(re.fullmatch(r'[A-Za-z0-9./:_-]+@sha256:[0-9a-f]{64}',self.base),'BASE_NOT_PINNED'); im=self.obj('image','inspect',self.base);require(not im['Config'].get('Volumes') and not im['Config'].get('OnBuild'),'BASE_INVALID')
        network=self.obj('network','inspect',self.network);require(network['Internal'] and network.get('Labels',{}).get(LABEL)=='true','NETWORK_INVALID')
    def lookup(self,name):
        found=self.cli('ps','-a','--filter','name=^/'+name+'$','--format','{{.Names}}')[1].splitlines()
        if not found:return None
        require(found==[name],'NAME_CONFLICT'); return self.obj('inspect',name)
    def owned(self,x,j):
        require(x is not None and x.get('Config',{}).get('Labels',{}).get(LABEL)==j['scriptId'] and x['Config']['Labels'].get(LABEL+'.region')==j['regionId'],'CONTAINER_OWNERSHIP_INVALID')
    def renew(self,j,fence):
        try: require(self.client.request('renew',{'operationId':j['operationId'],'fence':fence}).get('accepted') is True,'LEASE_LOST')
        except Exception as e: raise Unknown('LEASE_LOST') from e
    def capacity(self,requirements_lock):
        mem=int(next(line.split()[1] for line in Path('/proc/meminfo').read_text().splitlines() if line.startswith('MemAvailable:')))//1024
        names=self.cli('ps','--filter','label='+LABEL,'--format','{{.Names}}')[1].splitlines(); reserved=0
        for n in names: reserved+=self.obj('inspect',n)['HostConfig']['NanoCpus']
        try:
            total=cpu_capacity()
        except (OSError,ValueError): raise Waiting('CPU_CAPACITY_UNKNOWN')
        free=shutil.disk_usage(self.state).free;inodes=os.statvfs(self.state).f_favail
        check_capacity(total,reserved,mem,free,inodes,requirements_lock)
    def build(self,j):
        self.capacity(j['requirementsLock'])
        name='agent-python/'+j['scriptName']+':v'+str(j['version'])+'-'+j['operationId'][:8]
        with tempfile.TemporaryDirectory(dir=self.state) as t:
            p=Path(t); (p/'src').mkdir(); (p/'wheels').mkdir()
            for k,v in j['files'].items():
                f=p/'src'/k; f.parent.mkdir(parents=True,exist_ok=True); f.write_text(v,encoding='utf-8')
            lock=j['requirementsLock']; (p/'requirements.lock').write_text(lock,encoding='utf-8'); (p/'src'/'requirements.lock').write_text(lock,encoding='utf-8') if lock else None; wanted=set(re.findall(r'--hash=sha256:([0-9a-f]{64})',lock))
            if wanted:
                for f in Path(self.cfg['wheelhouse']).glob('*.whl'):
                    if f.is_symlink() or not f.is_file() or f.stat().st_size>256*1024*1024: continue
                    with f.open('rb') as stream:
                        digest=hashlib.sha256()
                        for chunk in iter(lambda:stream.read(65536),b''):digest.update(chunk)
                    h=digest.hexdigest()
                    if h in wanted: shutil.copyfile(f,p/'wheels'/f.name)
                require(any((p/'wheels').iterdir()),'APPROVED_WHEELS_MISSING')
            (p/'runner.py').write_text(RUNNER,encoding='utf-8')
            normalize_image_sources(p)
            (p/'Dockerfile').write_text('FROM '+self.base+'\nUSER 0\nWORKDIR /app\nCOPY requirements.lock /app/requirements.lock\nCOPY wheels /wheels\nRUN python -m pip install --disable-pip-version-check --no-index --only-binary=:all: --require-hashes --find-links /wheels -r /app/requirements.lock && rm -rf /wheels\nCOPY src /app/src\nCOPY runner.py /app/runner.py\nRUN chmod 0755 /app && chown -R 65534:65534 /app/src && mkdir -p /home/strategy && chown 65534:65534 /home/strategy && chmod 0644 /app/runner.py\nENV HOME=/home/strategy PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1\nUSER 65534:65534\nEXPOSE 8080\nENTRYPOINT ["python", "-P", "/app/runner.py"]\n',encoding='utf-8')
            self.cli('build','--network','none','--pull=false','--tag',name,str(p),timeout=600)
        image=self.obj('image','inspect',name); require(not image['Config'].get('Volumes') and re.fullmatch(r'sha256:[0-9a-f]{64}',image['Id']),'IMAGE_INVALID');return name,image['Id']
    def relay_call(self,cid,path,body,auth):
        require(re.fullmatch('[0-9a-f]{64}',cid),'RELAY_ID');require(path in ('/health','/v1/invoke'),'RELAY_ROUTE')
        with tempfile.TemporaryFile() as f:
            result=subprocess.run(['docker','-H','unix://'+self.sock,'exec','-i',cid,'python','-I','-c',RELAY_CODE],input=encoded({'path':path,'body':body,'authorization':auth}),stdout=f,stderr=subprocess.DEVNULL,timeout=25)
            f.seek(0);raw=f.read(MAX+1);require(result.returncode==0 and len(raw)<=MAX,'RELAY_UNAVAILABLE');return decode(raw)
    def relay(self,cid):
        if cid not in self.relays:
            srv=RuntimeRelay(self,cid);threading.Thread(target=srv.serve_forever,daemon=True).start();self.relays[cid]=srv
        return self.relays[cid].server_port
    def close_relay(self,cid):
        srv=self.relays.pop(cid,None)
        if srv:srv.shutdown();srv.server_close()
    def observe(self,name,j,attempts=20):
        x=self.lookup(name);self.owned(x,j);h=x['HostConfig'];require(not x['Mounts'] and not h.get('Binds') and not h.get('Tmpfs') and not h.get('VolumesFrom') and not h['Privileged'] and h['NetworkMode']==self.network and h['Memory']==268435456 and h['NanoCpus']==500000000,'CONTAINER_ISOLATION_INVALID')
        require_running_without_bindings(x);port=self.relay(x['Id']);url='http://127.0.0.1:'+str(port)
        opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),NoRedirect()); ready=False
        for _ in range(attempts):
            try:
                with opener.open(url+'/health',timeout=2) as r:
                    d=decode(r.read(MAX+1)); ready=r.status==200 and d.get('ready') is True and d.get('identity')=={k:j[k] for k in ('scriptId','regionId','mode','version')};
                if ready:break
            except (OSError,urllib.error.URLError,Denied):pass
            time.sleep(.5)
        current=self.lookup(name);self.owned(current,j);require_running_without_bindings(current);require(ready,'HEALTH_FAILED')
        local=[];public=[]
        for nic in json.loads(subprocess.check_output(['ip','-j','-4','addr','show'],timeout=5)):
            for item in nic.get('addr_info',[]):
                addr=item['local'];ip=ipaddress.ip_address(addr);(public if ip.is_global else local).append(addr)
        ips=[v['IPAddress'] for v in x['NetworkSettings']['Networks'].values() if v.get('IPAddress')]
        return {'scriptId':j['scriptId'],'regionId':j['regionId'],'version':j['version'],'containerName':j['scriptName'],'containerId':x['Id'],'imageId':x['Image'],'imageName':x['Config']['Image'],'portMappings':[{'protocol':'tcp','containerPort':8080,'hostIp':'127.0.0.1','hostPort':port}],'containerIps':ips,'publicIps':sorted(set(public)),'localIps':sorted(set(local+public)),'accessIp':'127.0.0.1','localUrl':url,'mounts':[],'ready':True,'observedAt':time.time_ns()//1000000}
    def create(self,name,tag,image,j):
        token=secrets.token_urlsafe(32);ident=json.dumps({k:j[k] for k in ('scriptId','regionId','mode','version')},separators=(',',':'))
        for attempt in range(3):
            require(self.lookup(name) is None,'CONTAINER_STATE_CONFLICT')
            try:
                self.cli('create','--name',name,'--label',LABEL+'='+j['scriptId'],'--label',LABEL+'.region='+j['regionId'],'--label',LABEL+'.operation='+j['operationId'],'--label',LABEL+'.version='+str(j['version']),'--label',LABEL+'.mode='+j['mode'],'--label',LABEL+'.source='+project_hash({**j['files'],**({'requirements.lock':j['requirementsLock']} if j['requirementsLock'] else {})}),'--network',self.network,'--restart','unless-stopped','--user','65534:65534','--cap-drop','ALL','--security-opt','no-new-privileges=true','--memory','256m','--memory-swap','256m','--cpus','0.5','--pids-limit','64','--init','--log-driver','json-file','--log-opt','max-size=2m','--log-opt','max-file=2','--env','STRATEGY_TOKEN='+token,'--env','STRATEGY_IDENTITY='+ident,tag)
                require(self.lookup(name)['Image']==image,'IMAGE_ID_MISMATCH')
                self.cli('start',name)
                return
            except Denied:
                self.remove(name,j)
                if attempt==2:raise
    def remove(self,name,j):
        x=self.lookup(name)
        if x is not None:
            self.owned(x,j);self.cli('rm','-f','-v',name);self.close_relay(x.get('Id'))
        require(self.lookup(name) is None,'CLEANUP_UNCONFIRMED')
    def print_fixture_failure(self,name,j):
        try:
            x=self.lookup(name)
            if x is None:return
            self.owned(x,j)
            require(re.fullmatch(r'deployment-test-[0-9a-f]{16}',j['scriptName']),'TEST_PROTOCOL')
            state=x['State'];print('LIVE fixture state: status=%s exit=%s oom=%s bindings=%s'%(state.get('Status'),state.get('ExitCode'),state.get('OOMKilled'),x['HostConfig'].get('PortBindings')),file=sys.stderr,flush=True)
            with tempfile.TemporaryFile() as out:
                subprocess.run(['docker','-H','unix://'+self.sock,'logs','--tail','30',x['Id']],stdout=out,stderr=subprocess.STDOUT,timeout=10)
                end=out.tell();out.seek(max(0,end-4096));print('LIVE fixture logs (last 4096 bytes):\n'+out.read(4096).decode('utf-8','replace'),file=sys.stderr,flush=True)
        except Exception as e:print('LIVE fixture diagnostic unavailable: '+type(e).__name__,file=sys.stderr,flush=True)
    def run_job(self,j,fence):
        name=j['scriptName'];action=j['action']
        if action=='DELETE':
            try:
                names=self.cli('ps','-a','--filter','label='+LABEL+'='+j['scriptId'],'--format','{{.Names}}')[1].splitlines()
                # Preflight all matches before touching any. Docker removes its own published mappings.
                for owned_name in names:self.owned(self.lookup(owned_name),j)
                self.renew(j,fence)
                for owned_name in names:
                    self.renew(j,fence);self.remove(owned_name,j)
                require(not self.cli('ps','-a','--filter','label='+LABEL+'='+j['scriptId'],'--format','{{.Names}}')[1].strip(),'DELETE_UNCONFIRMED')
            except Exception as e:raise Unknown('DELETE_UNCONFIRMED') from e
            return {'deleted':True}
        old=self.lookup(name)
        if old:self.owned(old,j)
        if action=='INSPECT': return self.observe(name,j)
        require((action=='CREATE' and old is None) or (action=='UPDATE' and old is not None),'CONTAINER_STATE_CONFLICT')
        tag,image=self.build(j); self.renew(j,fence)
        candidate='agent-candidate-'+j['operationId'];backup='agent-retired-'+j['operationId']; promoted=False; retired=False
        # Check candidate on a different loopback port; never point Java at it.
        try:
            self.create(candidate,tag,image,j); self.observe(candidate,j)
        except Exception:
            if getattr(self,'fixture_diagnostics',False):
                self.print_fixture_failure(candidate,j)
            raise
        finally:
            try:self.remove(candidate,j)
            except Exception as e:raise Unknown('CANDIDATE_CLEANUP_UNCONFIRMED') from e
        self.renew(j,fence)
        try:
            if old:
                self.cli('stop','-t','10',name);self.close_relay(old['Id']);self.cli('rename',name,backup);retired=True
            self.create(name,tag,image,j);promoted=True;obs=self.observe(name,j)
            if retired:
                try:self.remove(backup,j)
                except Exception as e:raise Unknown('RETIRED_CLEANUP_UNCONFIRMED') from e
            return obs
        except Unknown:raise
        except Exception as e:
            if getattr(self,'fixture_diagnostics',False):self.print_fixture_failure(name,j)
            try:
                self.renew(j,fence)
                if promoted or self.lookup(name) is not None:
                    current=self.lookup(name)
                    if current and current['Config']['Labels'].get(LABEL+'.operation')==j['operationId']: self.remove(name,j)
                if retired:
                    require(self.lookup(name) is None,'ROLLBACK_NAME_CONFLICT');self.cli('rename',backup,name)
                if old and old['State']['Running'] and not self.lookup(name)['State']['Running']: self.cli('start',name)
            except Exception as rollback: raise Unknown('ROLLBACK_UNCONFIRMED') from rollback
            raise Unknown('DEPLOY_FAILED_REOBSERVATION_REQUIRED') from e
    def identity(self,x):
        labels=x.get('Config',{}).get('Labels') or {};name=x['Name'].lstrip('/')
        require(NAME.fullmatch(name) and not name.startswith(('agent-candidate-','agent-retired-')),'CONTAINER_NOT_MANAGED')
        j={'scriptName':name,'scriptId':labels.get(LABEL),'regionId':labels.get(LABEL+'.region'),'version':int(labels.get(LABEL+'.version','0'))}
        require(uid(j['scriptId']) and uid(j['regionId']) and j['version']>0,'CONTAINER_NOT_MANAGED');return j
    def inventory(self):
        rows=[]
        names=self.cli('ps','--filter','label='+LABEL,'--format','{{.Names}}')[1].splitlines()
        for name in names:
            try:
                x=self.lookup(name);j=self.identity(x);j['mode']=x['Config']['Labels'].get(LABEL+'.mode')
                if j['mode'] not in ('WORKFLOW','AI_TRADING'):continue
                rows.append(self.observe(name,j,attempts=1))
            except (Denied,ValueError,TypeError,KeyError,OSError):continue
        active=set()
        for name in names:
            x=self.lookup(name)
            if x:active.add(x['Id'])
        for cid in list(self.relays):
            if cid not in active:self.close_relay(cid)
        return rows
    def read(self,op,d):
        require(d.keys()==({'scriptId','regionId','scriptName','tail'} if op=='logs' else {'scriptId','regionId','scriptName'}),'READ_SCHEMA')
        require(uid(d['scriptId']) and uid(d['regionId']) and NAME.fullmatch(d['scriptName']),'READ_SCHEMA')
        require(self.guard.acquire(timeout=10),'DEPLOY_BUSY')
        try:
            x=self.lookup(d['scriptName']);self.owned(x,d);j=self.identity(x)
            if op=='inspect':
                meta={**j,'containerId':x['Id'],'imageId':x['Image'],'running':x['State']['Running'],'status':x['State']['Status'],'ready':False}
                if x['State']['Running']:
                    j['mode']=x['Config']['Labels'].get(LABEL+'.mode')
                    try:meta.update(self.observe(d['scriptName'],j,attempts=1))
                    except (Denied,ValueError,KeyError,OSError):pass
                return meta
            tail=d['tail'];require(type(tail) is int and 1<=tail<=200,'LOG_LIMIT')
            # Only the immutable inspected container ID, never caller-supplied command or path.
            require(re.fullmatch('[0-9a-f]{64}',x['Id']),'CONTAINER_NOT_MANAGED')
            with tempfile.TemporaryFile() as f:
                result=subprocess.run(['docker','-H','unix://'+self.sock,'logs','--timestamps','--tail',str(tail),x['Id']],stdout=f,stderr=subprocess.STDOUT,timeout=10)
                require(result.returncode==0,'LOG_UNAVAILABLE');size=f.tell();f.seek(max(0,size-32768));raw=f.read(32768)
            return {**j,'containerId':x['Id'],'logs':raw.decode('utf-8','replace'),'truncated':size>32768}
        finally:self.guard.release()
    def direct(self,d):
        require(set(d) in ({'operationId','fence','payload','signature'},{'operationId','fence','payload'}),'JOB_SCHEMA');op=d['operationId'];fence=d['fence'];require(uid(op) and type(fence) is int and fence>0,'JOB_SCHEMA')
        payload=base64.b64decode(d['payload'],validate=True);require(0<len(payload)<=600000,'JOB_LIMIT');sig=base64.b64decode(d.get('signature',''),validate=True);j=validate_job(decode(payload)) if self.cfg.get('adminMode') else signature(payload,sig,self.cfg['signer']);require(j['operationId']==op,'JOB_CONFLICT')
        require(self.guard.acquire(timeout=15),'DEPLOY_BUSY')
        try:
            folder=self.state/'receipts';folder.mkdir(mode=0o700,exist_ok=True);p=folder/(op+'.json');fingerprint=sha(payload if self.cfg.get('adminMode') else payload+sig)
            if p.exists():
                old=decode(p.read_bytes());require(old['fingerprint']==fingerprint and fence>=old['fence'],'JOB_CONFLICT')
                if old['state']=='IN_PROGRESS':old.update(state='UNKNOWN',observation={'error':'INTERRUPTED_OPERATION'});save(p,old)
                if old['state']!='WAITING_RESOURCE' or fence==old['fence']:
                    require(fence==old['fence'],'JOB_FENCE_CONFLICT');return {k:old[k] for k in ('operationId','fence','state','observation')}
            pending={'operationId':op,'fence':fence,'fingerprint':fingerprint,'state':'IN_PROGRESS','observation':{}};save(p,pending)
            self.client.until=time.monotonic()+12*60
            try:pending.update(state='OBSERVED',observation=self.run_job(j,fence))
            except Waiting as e:pending.update(state='WAITING_RESOURCE',observation={'error':'WAITING_RESOURCE','detail':str(e)[:300]})
            except Denied as e:pending.update(state='FAILED',observation={'error':str(e)[:100]})
            except Exception:pending.update(state='UNKNOWN',observation={'error':'OUTCOME_UNCONFIRMED'})
            finally:self.client.until=0
            save(p,pending);return {k:pending[k] for k in ('operationId','fence','state','observation')}
        finally:self.guard.release()
    def direct_inventory(self):
        require(self.guard.acquire(timeout=10),'DEPLOY_BUSY')
        try:
            return {'containers':self.inventory()}
        finally:self.guard.release()

def management_network(cfg):
    bind=cfg.get('bind','0.0.0.0');port=cfg.get('port',19455)
    require(bind in ('0.0.0.0','127.0.0.1') and type(port) is int and 1<=port<=65535,'HTTP_NETWORK_INVALID')
    return bind,port

class ReadServer(http.server.ThreadingHTTPServer):
    daemon_threads=True;request_queue_size=16
    def __init__(self,cfg,engine,port=None):
        self.engine=engine;self.user=cfg['username'];self.salt=secrets.token_bytes(16);self.digest=hashlib.scrypt(cfg['password'].encode(),salt=self.salt,n=16384,r=8,p=1);self.failures=[];self.auth_lock=threading.Lock();self.slots=threading.BoundedSemaphore(8);bind,configured_port=management_network(cfg);super().__init__((bind,configured_port if port is None else port),ReadHandler)
    def get_request(self):
        s,a=super().get_request();s.settimeout(10);return s,a
    def process_request(self,r,a):
        if not self.slots.acquire(False):self.shutdown_request(r);return
        try:super().process_request(r,a)
        except Exception:self.slots.release();raise
    def process_request_thread(self,*a):
        try:super().process_request_thread(*a)
        finally:self.slots.release()
    def auth(self,header):
        with self.auth_lock:
            now=time.monotonic();self.failures=[t for t in self.failures if now-t<60];require(len(self.failures)<8,'AUTH_RATE_LIMIT')
            try:
                require(header.startswith('Basic ') and len(header)<512,'AUTH_DENIED');u,p=base64.b64decode(header[6:],validate=True).decode().split(':',1)
                ok=hmac.compare_digest(u.encode(),self.user.encode()) & hmac.compare_digest(hashlib.scrypt(p.encode(),salt=self.salt,n=16384,r=8,p=1),self.digest)
                require(ok,'AUTH_DENIED')
            except Exception:self.failures.append(now);raise Denied('AUTH_DENIED')
class ReadHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self,*a):pass
    def reply(self,status,d):
        raw=encoded(d)
        if len(raw)>MAX:status=413;raw=b'{"error":"OUTPUT_LIMIT"}'
        self.send_response(status);self.send_header('Content-Type','application/json');self.send_header('Cache-Control','no-store');self.send_header('Content-Length',str(len(raw)));self.end_headers();self.wfile.write(raw)
    def do_POST(self):
        try:
            require(len(self.headers.get_all('Authorization',[]))==1,'AUTH_DENIED');self.server.auth(self.headers['Authorization'])
            require(self.path in ('/v1/containers/inspect','/v1/containers/logs','/v1/containers/health','/v1/containers/inventory','/v1/deployment/jobs','/v1/deployment/verification-key'),'READ_SCHEMA');require(not self.headers.get('Transfer-Encoding') and len(self.headers.get_all('Content-Length',[]))==1 and self.headers.get_content_type()=='application/json','READ_SCHEMA');n=int(self.headers['Content-Length']);require(0<n<=(MAX if self.path=='/v1/deployment/jobs' else 8192),'READ_SCHEMA');raw=self.rfile.read(n);require(len(raw)==n,'READ_SCHEMA');body=decode(raw)
            if self.path=='/v1/containers/health':require(not body,'READ_SCHEMA');self.reply(200,{'role':'DEPLOY_READ','ready':True})
            elif self.path=='/v1/deployment/verification-key':
                require(not body and not self.server.engine.cfg.get('adminMode'),'READ_SCHEMA');public=serialization.load_pem_public_key(Path(self.server.engine.cfg['signer']).read_bytes(),backend=__import__('cryptography.hazmat.backends',fromlist=['default_backend']).default_backend());require(isinstance(public,Ed25519PublicKey),'SIGNATURE_INVALID');self.reply(200,{'algorithm':'Ed25519','publicKey':base64.b64encode(public.public_bytes(serialization.Encoding.DER,serialization.PublicFormat.SubjectPublicKeyInfo)).decode('ascii')})
            elif self.path=='/v1/deployment/jobs':self.reply(200,self.server.engine.direct(body))
            elif self.path=='/v1/containers/inventory':require(not body,'READ_SCHEMA');self.reply(200,self.server.engine.direct_inventory())
            else:self.reply(200,self.server.engine.read(self.path.rsplit('/',1)[1],body))
        except Denied as e:self.reply(401 if str(e)=='AUTH_DENIED' else 429 if str(e) in ('AUTH_RATE_LIMIT','DEPLOY_BUSY') else 422,{'error':str(e)})
        except Exception:self.reply(503,{'error':'READ_UNAVAILABLE'})

def live_test(cfg):
    class FixtureLease:
        def request(self,op,body):
            require(op=='renew','TEST_PROTOCOL');return {'accepted':True}
    with tempfile.TemporaryDirectory(dir=cfg['state']) as tmp:
        e=Engine({**cfg,'state':tmp},FixtureLease());e.fixture_diagnostics=True;name='deployment-test-'+uuid.uuid4().hex[:16];script=str(uuid.uuid4());region=str(uuid.uuid4())
        j={'operationId':str(uuid.uuid4()),'scriptId':script,'regionId':region,'scriptName':name,'mode':'WORKFLOW','version':1,'environment':'TEST','action':'CREATE','files':{'helper.py':'def value(): return 42\n','strategy.py':'from helper import value\nprint("deployment-live-fixture",flush=True)\ndef execute(x,c): return {"value":value()}\n'},'requirementsLock':'','testEvidenceHash':'a'*64,'resetEvidenceHash':'b'*64}
        validate_job(j)
        def invoke(obs,version,value):
            x=e.lookup(name);env=dict(v.split('=',1) for v in x['Config']['Env'] if '=' in v);token=env['STRATEGY_TOKEN']
            body={'runId':str(uuid.uuid4()),'traceId':'deployment-live-fixture','scriptId':script,'regionId':region,'mode':'WORKFLOW','version':version,'paramRevision':1,'deadline':time.strftime('%Y-%m-%dT%H:%M:%SZ',time.gmtime(time.time()+60)),'input':{}}
            req=urllib.request.Request(obs['localUrl']+'/v1/invoke',data=encoded(body),headers={'Authorization':'Bearer '+token,'Content-Type':'application/json'})
            with urllib.request.build_opener(urllib.request.ProxyHandler({}),NoRedirect()).open(req,timeout=25) as r:
                result=decode(r.read(MAX+1));require(result.get('output')=={'value':value} and result.get('runId')==body['runId'],'LIVE_INVOKE_FAILED')
        try:
            a=e.run_job(j,1);require(a['ready'] and a['mounts']==[],'LIVE_CREATE_FAILED');require(e.read('inspect',{'scriptId':script,'regionId':region,'scriptName':name})['running'],'LIVE_INSPECT_FAILED');require('deployment-live-fixture' in e.read('logs',{'scriptId':script,'regionId':region,'scriptName':name,'tail':30})['logs'],'LIVE_LOG_FAILED');invoke(a,1,42)
            update={**j,'operationId':str(uuid.uuid4()),'version':2,'action':'UPDATE','files':{**j['files'],'helper.py':'def value(): return 43\n'}};b=e.run_job(update,1);require(a['containerId']!=b['containerId'] and b['ready'],'LIVE_UPDATE_FAILED');require(e.run_job({**update,'action':'INSPECT','files':{}},1)['containerId']==b['containerId'],'LIVE_INSPECT_FAILED');invoke(b,2,43)
            require(e.run_job({**update,'action':'DELETE','files':{}},1)=={'deleted':True} and e.lookup(name) is None and not e.relays,'LIVE_DELETE_FAILED')
        finally:
            # Only our synthetic strategy and its candidates are eligible for cleanup.
            for n in e.cli('ps','-a','--filter','label='+LABEL+'='+script,'--format','{{.Names}}')[1].splitlines():e.remove(n,j)
    print('PASS: real Docker CREATE/UPDATE/INSPECT/DELETE, random loopback relay, real Python invocation, ownership and logs (fixture lease; no Java/DB)')

# Password-only administrative mode. All operations target the dedicated engine and owned labels.
import socket, selectors, signal, datetime as dt
PORT_MIN,PORT_MAX=20000,60000
SOURCE_SUFFIXES=('.py','.json','.lock','.toml','.md','.in','.txt')
ADMIN_OPS=('list','start','stop','restart','delete','exec','read-file','write-file','delete-file','mkdir','export','firewall','invoke','stats')

def project_hash(files):
    h=hashlib.sha256()
    for p,v in sorted(files.items()):
        for b in (p.encode('utf-8'),v.encode('utf-8')):h.update(len(b).to_bytes(4,'big'));h.update(b)
    return h.hexdigest()
def source_path(p):
    return isinstance(p,str) and len(p)<=240 and re.fullmatch(r'[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*',p) and all(not s.startswith('.') and not s.endswith('.') and not re.fullmatch(r'(?i:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\..*)?',s) for s in p.split('/'))
def ip_list(values):
    require(isinstance(values,list) and len(values)<=128,'FIREWALL_IPS')
    result=set()
    for value in values:
        require(isinstance(value,str),'FIREWALL_IPS');a=ipaddress.IPv4Address(value)
        require(not a.is_unspecified and not a.is_multicast and int(a)!=0xffffffff,'FIREWALL_IPS');result.add(str(a))
    return sorted(result)

def network_addresses(x):
    local=[];public=[]
    for nic in json.loads(subprocess.check_output(['ip','-j','-4','addr','show'],timeout=5)):
        for item in nic.get('addr_info',[]):
            addr=item['local'];a=ipaddress.IPv4Address(addr)
            (public if a.is_global else local).append(addr)
    ips=[v['IPAddress'] for v in x['NetworkSettings']['Networks'].values() if v.get('IPAddress')]
    return ip_list(public),ip_list(ips),ip_list(local+['127.0.0.1'])

GUEST_FILES=r'''import sys,json,pathlib,os
root=pathlib.Path('/app/src');d=json.load(sys.stdin);op=d['op']
def safe(p):
 q=root/p
 # Python 3.8 compatibility: relative_to raises ValueError for paths outside the root.
 try:q.resolve().relative_to(root.resolve())
 except ValueError:raise ValueError('unsafe path') from None
 if any(x.is_symlink() for x in [q,*q.parents] if x!=root and root in x.parents):raise ValueError('unsafe path')
 return q
def read(p):
 if not p.is_file() or p.is_symlink() or p.stat().st_size>262144:raise ValueError('file limit')
 with p.open('rb') as f:raw=f.read(262145)
 if len(raw)>262144 or b'\0' in raw:raise ValueError('file limit')
 return raw.decode('utf-8')
if op=='export':
 files={};total=0;omitted=[];count=0
 def walk_error(e):raise e
 for directory,dirs,names in os.walk(root,followlinks=False,onerror=walk_error):
  for dirname in dirs:
   if dirname not in ('__pycache__','.pytest_cache','.venv','venv') and (dirname.startswith('.') or (pathlib.Path(directory)/dirname).is_symlink()):omitted.append((pathlib.Path(directory)/dirname).relative_to(root).as_posix()+'/')
  dirs[:]=sorted(x for x in dirs if x not in ('__pycache__','.pytest_cache','.venv','venv') and not x.startswith('.') and not (pathlib.Path(directory)/x).is_symlink())
  for name in sorted(names):
   count+=1
   if count>2048:raise ValueError('file count')
   q=pathlib.Path(directory)/name;p=q.relative_to(root).as_posix()
   if name.endswith(('.pyc','.pyo')):continue
   if q.is_symlink() or name.startswith('.') or not name.endswith(('.py','.json','.lock','.toml','.md','.in','.txt')):
    omitted.append(p);continue
   content=read(safe(p));total+=len(content.encode())
   if total>600000 or len(files)>=64:raise ValueError('project limit')
   files[p]=content
 print(json.dumps({'files':files,'omitted':omitted},ensure_ascii=False,separators=(',',':')))
else:
 q=safe(d['path'])
 if op=='read-file':result={'content':read(q)}
 elif op=='write-file':
  q.parent.mkdir(parents=True,exist_ok=True);q=safe(d['path']);tmp=q.with_name('.agent-write-'+__import__('uuid').uuid4().hex)
  try:
   with tmp.open('x',encoding='utf-8') as f:f.write(d['content'])
   os.replace(tmp,q)
  finally:
   if tmp.exists():tmp.unlink()
  result={'written':True}
 elif op=='delete-file':q.unlink();result={'deleted':True}
 elif op=='mkdir':q.mkdir(parents=True,exist_ok=True);result={'created':True}
 else:raise ValueError('unsupported')
 print(json.dumps(result,ensure_ascii=False))
'''

def bounded_guest(argv,data,seconds):
    # No host shell. Output is bounded in RAM; timeout also wrapped inside container.
    with tempfile.TemporaryFile() as inp:
        inp.write(data);inp.seek(0)
        p=subprocess.Popen(argv,stdin=inp,stdout=subprocess.PIPE,stderr=subprocess.PIPE,start_new_session=True)
        sel=selectors.DefaultSelector();buf={};end=time.monotonic()+seconds
        try:
            for f in (p.stdout,p.stderr):os.set_blocking(f.fileno(),False);sel.register(f,selectors.EVENT_READ);buf[f]=bytearray()
            while sel.get_map():
                left=end-time.monotonic();require(left>0,'COMMAND_TIMEOUT')
                for k,_ in sel.select(min(left,.25)):
                    f=k.fileobj;chunk=os.read(f.fileno(),16384)
                    if not chunk:sel.unregister(f);continue
                    buf[f].extend(chunk);require(sum(map(len,buf.values()))<=MAX,'OUTPUT_LIMIT')
            rc=p.wait(timeout=max(.01,end-time.monotonic()))
            return rc,bytes(buf[p.stdout]),bytes(buf[p.stderr])
        finally:
            if p.poll() is None:
                try:os.killpg(p.pid,signal.SIGKILL)
                except ProcessLookupError:pass
                p.wait()
            sel.close();p.stdout.close();p.stderr.close()

class MappedRelay(RuntimeRelay):
    # Bind first without listen, then install firewall, then listen. Real bind detects collisions.
    def __init__(self,engine,cid,port,sources,destinations):
        self.engine=engine;self.cid=cid;self.sources=set(sources);self.destinations=set(destinations);self.slots=threading.BoundedSemaphore(4)
        http.server.ThreadingHTTPServer.__init__(self,('0.0.0.0',port),MappedHandler,bind_and_activate=False)
        try:self.server_bind()
        except BaseException:self.server_close();raise
    def verify_request(self,r,a):return a[0] in self.sources and r.getsockname()[0] in self.destinations

class MappedHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self,*a):pass
    def route(self):
        try:
            engine=self.server.engine;require(len(self.headers.get_all('Authorization',[]))==1,'AUTH_DENIED');engine.authenticator.auth(self.headers['Authorization'])
            require((self.command,self.path) in (('GET','/health'),('POST','/v1/invoke')),'RELAY_ROUTE')
            body={}
            if self.command=='POST':
                require(len(self.headers.get_all('Content-Length',[]))==1 and not self.headers.get('Transfer-Encoding'),'RELAY_REQUEST');n=int(self.headers['Content-Length']);require(0<n<=262144,'RELAY_LIMIT');b=self.rfile.read(n);require(len(b)==n,'RELAY_REQUEST');body=decode(b)
            result=engine.mapped_call(self.server.cid,self.path,body);status=result['status'];raw=encoded(result['body'])
        except Denied as e:status=401 if str(e)=='AUTH_DENIED' else 429 if str(e)=='DEPLOY_BUSY' else 422;raw=encoded({'error':str(e)})
        except Exception:status=503;raw=encoded({'error':'RELAY_UNAVAILABLE'})
        try:self.send_response(status);self.send_header('Content-Type','application/json');self.send_header('Cache-Control','no-store');self.send_header('Content-Length',str(len(raw)));self.end_headers();self.wfile.write(raw)
        except OSError:pass
    do_GET=route;do_POST=route

class AdminEngine(Engine):
    def __init__(self,cfg,client):
        super().__init__(cfg,client);self.mappings={};self.firewall_rows={};self.policies=self.state/'network-policies';self.policies.mkdir(mode=0o700,exist_ok=True)
        self.authenticator=None
        self.sync_firewall() # old process listeners are gone; remove stale rules before rebuild
    def sync_firewall(self):
        if not self.cfg.get('firewallSocket'):raise Denied('FIREWALL_UNAVAILABLE')
        with socket.socket(socket.AF_UNIX) as s:
            s.settimeout(150);s.connect(self.cfg['firewallSocket']);s.sendall(encoded(list(self.firewall_rows.values()))+b'\n');r=s.makefile('rb').readline(4096)
        require(decode(r).get('applied') is True,'FIREWALL_FAILED')
    def policy(self,script):
        require(uid(script),'JOB_INVALID');p=self.policies/(script+'.json');return decode(p.read_bytes()) if p.exists() else {'extraSources':[],'preferredPort':0}
    def set_policy(self,script,p):save(self.policies/(script+'.json'),p)
    def map_port(self,x,j,public,ips,local):
        cid=x['Id'];policy=self.policy(j['scriptId']);sources=ip_list(list(set(public+ips+local+policy['extraSources'])));dest=ip_list(public+local)
        # Container IP is source/in-container destination, never host bind address.
        if cid in self.mappings:
            srv=self.mappings[cid];port=srv.server_port;old=self.firewall_rows[port];row={'port':port,'sources':sources,'destinations':dest}
            if row!=old:
                srv.sources=set() # deny while switching
                self.firewall_rows[port]=row
                try:self.sync_firewall();srv.destinations=set(dest);srv.sources=set(sources)
                except Exception:self.close_mapping(cid);raise
            return port,sources
        preferred=policy.get('preferredPort',0);start=PORT_MIN+secrets.randbelow(PORT_MAX-PORT_MIN+1)
        candidates=([preferred] if type(preferred) is int and PORT_MIN<=preferred<=PORT_MAX else [])
        candidates.extend(PORT_MIN+(start-PORT_MIN+i)%(PORT_MAX-PORT_MIN+1) for i in range(PORT_MAX-PORT_MIN+1))
        for port in candidates:
            if port==self.cfg.get('port',19455) or port in self.firewall_rows:continue
            try:srv=MappedRelay(self,cid,port,sources,dest)
            except OSError:continue
            self.firewall_rows[port]={'port':port,'sources':sources,'destinations':dest}
            try:
                self.sync_firewall();srv.server_activate();self.mappings[cid]=srv;threading.Thread(target=srv.serve_forever,daemon=True).start()
                policy['preferredPort']=port;self.set_policy(j['scriptId'],policy);return port,sources
            except Exception:
                if cid in self.mappings:self.close_mapping(cid)
                else:
                    srv.server_close();self.firewall_rows.pop(port,None)
                    try:self.sync_firewall()
                    except Exception:pass
                raise
        raise Waiting('WAITING_RESOURCE port range exhausted')
    def close_mapping(self,cid):
        srv=self.mappings.pop(cid,None)
        if srv:
            srv.sources=set();srv.shutdown();srv.server_close();self.firewall_rows.pop(srv.server_port,None);self.sync_firewall()
    def close_relay(self,cid):
        self.close_mapping(cid);super().close_relay(cid)
    def owned_x(self,d):
        require(all(uid(d[k]) for k in ('scriptId','regionId')) and NAME.fullmatch(d['scriptName']),'ADMIN_SCHEMA');x=self.lookup(d['scriptName']);self.owned(x,d);j=self.identity(x);j['mode']=x['Config']['Labels'][LABEL+'.mode'];require(j['mode'] in ('WORKFLOW','AI_TRADING'),'CONTAINER_NOT_MANAGED');return x,j
    def guest(self,cid,args,data=b'',timeout=30):
        require(re.fullmatch('[0-9a-f]{64}',cid),'CONTAINER_NOT_MANAGED')
        return bounded_guest(['docker','-H','unix://'+self.sock,'exec','-i','--workdir','/app/src',cid,'/usr/bin/timeout','-k','2s',str(timeout)+'s',*args],data,timeout+5)
    def files(self,x,op,d):
        rc,out,err=self.guest(x['Id'],['/usr/local/bin/python','-I','-c',GUEST_FILES],encoded({'op':op,**d}),30);require(rc==0,'WORKSPACE_FAILED');r=decode(out)
        if op=='export':
            require(isinstance(r.get('files'),dict) and isinstance(r.get('omitted'),list) and all(source_path(p) and p.endswith(SOURCE_SUFFIXES) and isinstance(v,str) for p,v in r['files'].items()),'SOURCE_INVALID');r['sourceHash']=project_hash(r['files'])
        return r
    def observe(self,name,j,attempts=20):
        x=self.lookup(name);self.owned(x,j);h=x['HostConfig']
        require(not x['Mounts'] and not h.get('Binds') and not h.get('Tmpfs') and not h.get('VolumesFrom') and not h['Privileged'] and h['NetworkMode']==self.network and h['Memory']==268435456 and h['NanoCpus']==500000000,'CONTAINER_ISOLATION_INVALID');require_running_without_bindings(x)
        ready=False
        for _ in range(attempts):
            try:
                result=self.relay_call(x['Id'],'/health',{},'');d=result['body'];ready=result['status']==200 and d.get('ready') is True and d.get('identity')=={k:j[k] for k in ('scriptId','regionId','mode','version')}
                if ready:break
            except (OSError,ValueError,KeyError,Denied,subprocess.TimeoutExpired):pass
            time.sleep(.5)
        current=self.lookup(name);self.owned(current,j);require_running_without_bindings(current);require(current['Id']==x['Id'] and ready,'HEALTH_FAILED')
        if name.startswith(('agent-candidate-','agent-retired-')):return {'ready':True}
        obs={'scriptId':j['scriptId'],'regionId':j['regionId'],'version':j['version'],'containerName':j['scriptName'],'containerId':x['Id'],'imageId':x['Image'],'imageName':x['Config']['Image'],'mounts':[],'ready':True,'observedAt':time.time_ns()//1000000}
        public,ips,local=network_addresses(x);port,sources=self.map_port(x,j,public,ips,local)
        try:export=self.files(x,'export',{});runtime_hash=export['sourceHash'];source_state='UNKNOWN' if export['omitted'] else 'MATCH' if runtime_hash==x['Config']['Labels'].get(LABEL+'.source') else 'MODIFIED'
        except Exception:runtime_hash=None;source_state='UNKNOWN'
        obs['observedAt']=time.time_ns()//1000000
        obs.update(publicIps=public,containerIps=ips,localIps=local,portMappings=[{'protocol':'tcp','containerPort':8080,'hostIp':'0.0.0.0','hostPort':port}],localUrl='http://127.0.0.1:'+str(port),accessIp='127.0.0.1',hostPort=port,containerPort=8080,instanceId=str(uuid.uuid5(uuid.NAMESPACE_OID,x['Id'])),firewall={'enabled':True,'applied':True,'allowedSourceIps':sources,'destinationIps':ip_list(public+local),'defaultAction':'DENY'},accessUrls={'public':['http://%s:%d'%(a,port) for a in public],'local':['http://%s:%d'%(a,port) for a in local],'container':['http://%s:8080'%a for a in ips]},mappingType='HOST_HTTP_RELAY',runtimeSourceHash=runtime_hash,sourceSyncState=source_state)
        return obs
    def run_job(self,j,fence):
        result=super().run_job(j,fence)
        if j['action']=='DELETE':(self.policies/(j['scriptId']+'.json')).unlink(missing_ok=True)
        return result
    def inventory(self):
        # Close absent, stopped, unhealthy mappings. Reapply rules to repair drift before reporting.
        rows=[];names=self.cli('ps','--filter','label='+LABEL,'--format','{{.Names}}')[1].splitlines()
        for name in names:
            try:
                x=self.lookup(name);j=self.identity(x);j['mode']=x['Config']['Labels'][LABEL+'.mode'];require(j['mode'] in ('WORKFLOW','AI_TRADING'),'CONTAINER_NOT_MANAGED');rows.append(self.observe(name,j,attempts=1))
            except (Denied,Waiting,ValueError,TypeError,KeyError,OSError,subprocess.TimeoutExpired):continue
        healthy={r['containerId'] for r in rows}
        for cid in list(self.mappings):
            if cid not in healthy:self.close_mapping(cid)
        try:self.sync_firewall()
        except Exception:
            for cid in list(self.mappings):
                try:self.close_mapping(cid)
                except Exception:pass
            raise
        return rows
    def mapped_call(self,cid,route,body):
        require(self.guard.acquire(False),'DEPLOY_BUSY')
        try:
            x=self.obj('inspect',cid);j=self.identity(x);require(x['Id']==cid and cid in self.mappings and x['State']['Running'],'CONTAINER_NOT_MANAGED')
            if route=='/health':return self.relay_call(cid,route,{},'')
            return self.invoke_x(x,j,body)
        finally:self.guard.release()
    def invoke_x(self,x,j,body):
        require(x['State']['Running'] and isinstance(body,dict),'CONTAINER_NOT_RUNNING');labels=x['Config']['Labels']
        require(all(body.get(k)==v for k,v in {'scriptId':j['scriptId'],'regionId':j['regionId'],'version':j['version'],'mode':labels[LABEL+'.mode']}.items()),'INVOCATION_IDENTITY')
        if 'instanceId' in body:require(body['instanceId']==str(uuid.uuid5(uuid.NAMESPACE_OID,x['Id'])),'INVOCATION_IDENTITY')
        require(uid(body.get('runId')) and isinstance(body.get('input'),dict) and isinstance(body.get('traceId'),str) and type(body.get('paramRevision')) is int and body['paramRevision']>0,'INVOCATION_SCHEMA')
        deadline=dt.datetime.fromisoformat(re.sub(r'(\.\d{6})\d+(?=Z|[+-]\d{2}:\d{2}$)',r'\1',body['deadline']).replace('Z','+00:00'));require(deadline.tzinfo is not None and deadline>dt.datetime.now(dt.timezone.utc),'INVALID_DEADLINE')
        body={**body,'deadline':deadline.isoformat(timespec='microseconds')};env=dict(v.split('=',1) for v in x['Config']['Env'] if '=' in v)
        result=self.relay_call(x['Id'],'/v1/invoke',body,'Bearer '+env['STRATEGY_TOKEN'])
        if result['status']==200 and 'instanceId' in body:result['body']['instanceId']=body['instanceId']
        return result
    def admin(self,op,d):
        require(self.guard.acquire(timeout=10),'DEPLOY_BUSY')
        try:
            if op=='list':
                require(not d,'ADMIN_SCHEMA');rows=[]
                for name in self.cli('ps','-a','--filter','label='+LABEL,'--format','{{.Names}}')[1].splitlines():
                    try:
                        x=self.lookup(name);j=self.identity(x);rows.append({**j,'containerId':x['Id'],'running':x['State']['Running'],'status':x['State']['Status']})
                    except (Denied,ValueError,TypeError,KeyError):continue
                return {'containers':rows}
            x,j=self.owned_x(d);cid=x['Id'];target={'scriptId','regionId','scriptName'}
            extra={'exec':{'command','timeoutSeconds'},'read-file':{'path'},'write-file':{'path','content'},'delete-file':{'path'},'mkdir':{'path'},'firewall':{'allowedSourceIps'},'invoke':{'request'}}.get(op,set());require(set(d)==target|extra,'ADMIN_SCHEMA')
            if op in ('stop','restart','delete'):
                self.close_relay(cid)
                if op=='delete':
                    # Includes only containers carrying both immutable ownership labels.
                    names=self.cli('ps','-a','--filter','label='+LABEL+'='+j['scriptId'],'--format','{{.Names}}')[1].splitlines()
                    for n in names:self.owned(self.lookup(n),j)
                    for n in names:self.remove(n,j)
                    require(self.lookup(j['scriptName']) is None,'CLEANUP_UNCONFIRMED');(self.policies/(j['scriptId']+'.json')).unlink(missing_ok=True);return {'deleted':True}
                self.cli(op,'-t','10',cid)
                if op=='stop':return {'running':False}
            if op=='start':self.cli('start',cid)
            if op in ('start','restart'):return self.observe(j['scriptName'],j)
            if op=='firewall':
                policy=self.policy(j['scriptId']);policy['extraSources']=ip_list(d['allowedSourceIps']);self.set_policy(j['scriptId'],policy)
                return self.observe(j['scriptName'],j) if x['State']['Running'] else {'running':False,'extraSources':policy['extraSources']}
            require(x['State']['Running'],'CONTAINER_NOT_RUNNING')
            if op=='invoke':return self.invoke_x(x,j,d['request'])
            if op=='stats':return {'stats':self.cli('stats','--no-stream','--format','{{json .}}',cid,timeout=15)[1].strip()}
            if op=='exec':
                cmd=d['command'];t=d['timeoutSeconds'];require(isinstance(cmd,str) and 0<len(cmd.encode())<=65536 and '\0' not in cmd and type(t) is int and 1<=t<=120,'ADMIN_SCHEMA')
                rc,out,err=self.guest(cid,['/bin/sh','-c',cmd],timeout=t);return {'exitCode':rc,'stdout':out.decode('utf-8','replace'),'stderr':err.decode('utf-8','replace')}
            if op=='export':return self.files(x,op,{})
            if op in ('read-file','write-file','delete-file','mkdir'):
                p=d['path'];require(source_path(p),'SOURCE_INVALID');params={'path':p}
                if op=='write-file':
                    require(isinstance(d['content'],str) and len(d['content'].encode())<=262144 and '\0' not in d['content'],'SOURCE_INVALID');params['content']=d['content']
                return self.files(x,op,params)
            raise Denied('ADMIN_SCHEMA')
        finally:self.guard.release()

class AdminHandler(ReadHandler):
    def do_POST(self):
        if not self.path.startswith('/v1/admin/'):
            return super().do_POST()
        try:
            require(len(self.headers.get_all('Authorization',[]))==1,'AUTH_DENIED');self.server.auth(self.headers['Authorization']);op=self.path[len('/v1/admin/'):];require(op in ADMIN_OPS,'ADMIN_SCHEMA')
            require(not self.headers.get('Transfer-Encoding') and len(self.headers.get_all('Content-Length',[]))==1 and self.headers.get_content_type()=='application/json','ADMIN_SCHEMA');n=int(self.headers['Content-Length']);require(0<n<=MAX,'ADMIN_SCHEMA');raw=self.rfile.read(n);require(len(raw)==n,'ADMIN_SCHEMA')
            result=self.server.engine.admin(op,decode(raw));self.reply(200,result)
        except Denied as e:self.reply(401 if str(e)=='AUTH_DENIED' else 429 if str(e) in ('AUTH_RATE_LIMIT','DEPLOY_BUSY') else 422,{'error':str(e)})
        except (ValueError,TypeError,KeyError):self.reply(422,{'error':'ADMIN_SCHEMA'})
        except Exception:self.reply(503,{'error':'ADMIN_UNAVAILABLE'})
class AdminServer(ReadServer):
    def __init__(self,cfg,engine,port=None):
        super().__init__(cfg,engine,port);self.RequestHandlerClass=AdminHandler;engine.authenticator=self


def admin_live_test(cfg):
    """Actual HTTP + Docker + kernel firewall test against installed service. Only random fixture IDs."""
    auth='Basic '+base64.b64encode((cfg['username']+':'+cfg['password']).encode()).decode();base='http://127.0.0.1:'+str(cfg['port']);opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),NoRedirect())
    def request(path,body,origin=base,header=auth):
        r=urllib.request.Request(origin+path,data=encoded(body),headers={'Authorization':header,'Content-Type':'application/json'});
        for attempt in range(15):
            try:
                with opener.open(r,timeout=790) as response:return decode(response.read(MAX+1))
            except urllib.error.HTTPError as e:
                if e.code!=429 or decode(e.read()).get('error')!='DEPLOY_BUSY' or attempt==14:raise
                time.sleep(.3)
    target={'scriptId':str(uuid.uuid4()),'regionId':str(uuid.uuid4()),'scriptName':'deployment-test-'+uuid.uuid4().hex[:16]}
    def admin(op,**extra):return request('/v1/admin/'+op,{**target,**extra})
    def job(action,version,value=42):
        j={**target,'operationId':str(uuid.uuid4()),'mode':'WORKFLOW','environment':'TEST','version':version,'action':action,'files':{'strategy.py':'from helper import value\ndef execute(x,c): return {"value":value()}\n','helper.py':'def value(): return %d\n'%value} if action in ('CREATE','UPDATE') else {},'requirementsLock':'','testEvidenceHash':'0'*64,'resetEvidenceHash':'0'*64}
        result=request('/v1/deployment/jobs',{'operationId':j['operationId'],'fence':1,'payload':base64.b64encode(encoded(j)).decode()});require(result['state']=='OBSERVED','LIVE_JOB_FAILED '+str(result.get('observation'))[:200]);return result['observation']
    def invoke(obs,version,value):
        b={k:target[k] for k in ('scriptId','regionId')};b.update(runId=str(uuid.uuid4()),traceId='live',instanceId=obs['instanceId'],mode='WORKFLOW',version=version,paramRevision=1,deadline=dt.datetime.fromtimestamp(time.time()+60,dt.timezone.utc).isoformat(timespec='seconds'),input={})
        result=admin('invoke',request=b);require(result['status']==200 and result['body']['output']=={'value':value},'LIVE_INVOKE_FAILED')
        direct=request('/v1/invoke',{**b,'runId':str(uuid.uuid4())},obs['localUrl']);require(direct['output']=={'value':value},'LIVE_MAPPED_INVOKE_FAILED')
    def probe(port,source,expected):
        import http.client
        for attempt in range(15):
            c=http.client.HTTPConnection('127.0.0.1',port,source_address=(source,0),timeout=2)
            try:
                c.request('GET','/health',headers={'Authorization':auth});r=c.getresponse();ok=r.status==200;raw=r.read()
                if r.status==429 and decode(raw).get('error')=='DEPLOY_BUSY' and attempt<14:time.sleep(.3);continue
            except (OSError,http.client.HTTPException):ok=False
            finally:c.close()
            break
        require(ok==expected,'LIVE_FIREWALL_ACCESS')
    def managed_rules(port):
        import shlex
        raw=subprocess.check_output(['/usr/sbin/iptables-save','-c','-t','filter'],text=True,timeout=15)
        rules=[]
        for line in raw.splitlines():
            m=re.fullmatch(r'\[(\d+):\d+\] (.*)',line)
            if not m:continue
            tokens=shlex.split(m[2]);tags=('agent-py-deploy-allow-'+str(port),'agent-py-deploy-drop-'+str(port))
            if tokens[:2]==['-A','ufw-before-input'] and '--comment' in tokens and tokens[tokens.index('--comment')+1] in tags:rules.append((int(m[1]),tokens))
        return rules
    def drop_count(port):
        for packets,tokens in managed_rules(port):
            if tokens[-2:]==['-j','DROP']:return packets
        raise Denied('LIVE_FIREWALL_RULE_MISSING')
    created=False
    try:
        try:request('/v1/containers/health' ,{},header='Basic '+base64.b64encode(b'bad:bad').decode())
        except urllib.error.HTTPError as ex:require(ex.code==401,'LIVE_AUTH')
        else:raise Denied('LIVE_AUTH')
        created=True;a=job('CREATE',1);require(a['firewall']['applied'] and a['containerIps'] and a['localIps'] and a['mappingType']=='HOST_HTTP_RELAY','LIVE_NETWORK');invoke(a,1,42)
        probe(a['hostPort'],'127.0.0.1',True);before=drop_count(a['hostPort']);probe(a['hostPort'],'127.0.0.2',False);require(drop_count(a['hostPort'])>before,'LIVE_KERNEL_FIREWALL')
        admin('firewall',allowedSourceIps=['127.0.0.2']);probe(a['hostPort'],'127.0.0.2',True);admin('firewall',allowedSourceIps=[]);probe(a['hostPort'],'127.0.0.2',False)
        require(admin('exec',command='pwd && python --version',timeoutSeconds=10)['exitCode']==0,'LIVE_EXEC');admin('mkdir',path='nested');admin('write-file',path='nested/example.py',content='X=1\n');require(admin('read-file',path='nested/example.py')['content']=='X=1\n','LIVE_READ');admin('delete-file',path='nested/example.py');admin('write-file',path='helper.py',content='def value(): return 44\n');require(admin('export')['files']['helper.py']=='def value(): return 44\n','LIVE_EXPORT')
        a=admin('restart');invoke(a,1,44);oldport=a['hostPort'];admin('stop')
        # Bind the old port from an independent process/socket. Starting must choose another port.
        with socket.socket() as conflict:
            conflict.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1);conflict.bind(('0.0.0.0',oldport));conflict.listen(1);b=admin('start');require(b['hostPort']!=oldport,'LIVE_PORT_CONFLICT');invoke(b,1,44)
        c=job('UPDATE',2,43);require(c['containerId']!=a['containerId'],'LIVE_UPDATE');invoke(c,2,43);require(admin('export')['files']['helper.py']=='def value(): return 43\n','LIVE_EXPORT')
        require(job('DELETE',2)=={'deleted':True},'LIVE_DELETE');created=False
        require(not any(row['scriptId']==target['scriptId'] for row in request('/v1/admin/list',{})['containers']),'LIVE_DELETE')
        require(not any(managed_rules(port) for port in {oldport,b['hostPort'],c['hostPort']}),'LIVE_FIREWALL_CLEANUP')
        with socket.socket() as check:check.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1);check.bind(('0.0.0.0',c['hostPort']))
        print('PASS: real HTTP/Docker CREATE, UPDATE, DELETE, exec, write/read/export, restart, stop/start, kernel port collision, firewall source allow/deny, mapped and admin invocation')
    finally:
        # Only random test fixture. Do not remove other scripts on errors.
        if created:
            try:job('DELETE',2)
            except Exception:print('Fixture cleanup failed: '+target['scriptName'],file=sys.stderr)


def main():
    cfg=decode(Path(sys.argv[1]).read_bytes())
    if len(sys.argv)>2 and sys.argv[2]=='--live-test':admin_live_test(cfg);return
    if len(sys.argv)>2 and sys.argv[2]=='--check':Engine(cfg,LocalLease());print('PASS: rootless engine / isolated network');return
    engine=AdminEngine(cfg,LocalLease())
    if len(sys.argv)>2 and sys.argv[2]=='--check':print('PASS: rootless engine / isolated network');return
    # Recreate loopback relays for canonical, healthy owned containers on service restart.
    engine.inventory()
    server=AdminServer(cfg,engine)
    def monitor():
        while True:
            time.sleep(5)
            if engine.guard.acquire(False):
                try:engine.inventory()
                except Exception:print("Strategy reconciliation unavailable",file=sys.stderr,flush=True)
                finally:engine.guard.release()
    threading.Thread(target=monitor,daemon=True).start()
    print('Deployment HTTP API listening on %s:%d'%server.server_address,flush=True)
    server.serve_forever()
if __name__=='__main__':main()
PY_SERVICE
cp "$STAGE/service.py" "$STAGE/deploy_agent.py"
cat >"$STAGE/firewall.py" <<'PY_FW'
#!/usr/bin/env python3
"""UFW framework broker: only its marked block in /etc/ufw/before.rules.
No caller-supplied commands, no explicit global flush, no nft executable requirement.
UFW reload is used only for changes or verified drift; other rule text is preserved.
"""
import ipaddress,json,os,pwd,socket,struct,subprocess,sys,re,shlex,stat,tempfile
from pathlib import Path
CHAIN='ufw-before-input'
TAG='agent-py-deploy-'
MARK='AGENT_PY_STRATEGY_UFW'
BEGIN='# BEGIN AGENT_PY_STRATEGY_UFW managed block'
END='# END AGENT_PY_STRATEGY_UFW managed block'
SOCK='/run/agent-python-deploy-fw/control.sock'
RULES=Path('/etc/ufw/before.rules')
MAX=1048576

def render(rows):
    if not isinstance(rows,list) or len(rows)>512:raise ValueError('FIREWALL_LIMIT')
    seen=set();lines=[]
    for row in sorted(rows,key=lambda r:r['port'] if isinstance(r,dict) and type(r.get('port')) is int else -1):
        if not isinstance(row,dict) or set(row)!= {'port','sources','destinations'}:raise ValueError('FIREWALL_SCHEMA')
        port=row['port']
        if type(port) is not int or not 20000<=port<=60000 or port in seen:raise ValueError('FIREWALL_PORT')
        seen.add(port)
        def ips(v):
            if not isinstance(v,list) or not 0<len(v)<=256:raise ValueError('FIREWALL_IPS')
            result=[]
            for x in v:
                if not isinstance(x,str):raise ValueError('FIREWALL_IP')
                a=ipaddress.IPv4Address(x)
                if a.is_multicast or a.is_unspecified or int(a)==0xffffffff:raise ValueError('FIREWALL_IP')
                result.append(str(a))
            return sorted(set(result))
        src=ips(row['sources']);dst=ips(row['destinations'])
        # Exact destination and source, first-match before any other UFW user rules or loopback accept.
        for dest in dst:
            for source in src:
                lines.append('-A %s -s %s/32 -d %s/32 -p tcp -m tcp --dport %d -m comment --comment %sallow-%d -j ACCEPT'%(CHAIN,source,dest,port,TAG,port))
                if len(lines)>8192:raise ValueError('FIREWALL_LIMIT')
        lines.append('-A %s -p tcp -m tcp --dport %d -m comment --comment %sdrop-%d -j DROP'%(CHAIN,port,TAG,port))
    if not seen:return ''
    return '\n'.join(lines)+'\n'

def strip_block(text):
    lines=text.splitlines(keepends=True);beg=[i for i,x in enumerate(lines) if x.rstrip('\r\n')==BEGIN];end=[i for i,x in enumerate(lines) if x.rstrip('\r\n')==END]
    if not beg and not end:
        if MARK in text or TAG in text:raise ValueError('FIREWALL_UNOWNED_RULE')
        return text
    if len(beg)!=1 or len(end)!=1 or beg[0]>=end[0]:raise ValueError('FIREWALL_MARKERS')
    block=lines[beg[0]+1:end[0]]
    if any(not (s.startswith('-A '+CHAIN+' ') and re.search(r' --comment '+TAG+r'(allow|drop)-[0-9]{5} -j (ACCEPT|DROP)\s*$',s)) for s in block):raise ValueError('FIREWALL_UNOWNED_BLOCK')
    clean=''.join(lines[:beg[0]]+lines[end[0]+1:])
    if MARK in clean or TAG in clean:raise ValueError('FIREWALL_UNOWNED_RULE')
    return clean

def merge(text,rules):
    clean=strip_block(text)
    if not rules:return clean
    lines=clean.splitlines(keepends=True);filters=[i for i,s in enumerate(lines) if s.strip()=='*filter']
    if len(filters)!=1:raise ValueError('FIREWALL_UFW_FORMAT')
    start=filters[0];end=next((i for i in range(start+1,len(lines)) if lines[i].strip()=='COMMIT'),None)
    if end is None:raise ValueError('FIREWALL_UFW_FORMAT')
    declarations=[i for i in range(start+1,end) if lines[i].lstrip().startswith(':')]
    if not any(re.match(r'^:ufw-before-input\s',lines[i]) for i in declarations):raise ValueError('FIREWALL_UFW_FORMAT')
    # All chain declarations must precede commands. Insert immediately after the last declaration.
    pos=max(declarations)+1
    if any(lines[i].strip() and not lines[i].lstrip().startswith(('#',':')) for i in range(start+1,pos)):raise ValueError('FIREWALL_UFW_FORMAT')
    block=BEGIN+'\n'+rules+END+'\n'
    return ''.join(lines[:pos])+block+''.join(lines[pos:])

def run(*args,check=True):
    return subprocess.run(args,capture_output=True,text=True,timeout=35,check=check,env={**os.environ,'LC_ALL':'C','LANG':'C'})

def require_active():
    defaults=Path('/etc/default/ufw').read_text()
    if re.search(r'''(?im)^\s*MANAGE_BUILTINS\s*=\s*["']?yes(?:["']|\s|$)''',defaults):raise ValueError('FIREWALL_UFW_MANAGE_BUILTINS_MUST_BE_NO')
    p=run('/usr/sbin/ufw','status')
    if not re.search(r'^Status: active\s*$',p.stdout,re.M):raise ValueError('FIREWALL_UFW_INACTIVE')

def read_rules():
    s=RULES.lstat()
    if not stat.S_ISREG(s.st_mode) or s.st_uid!=0 or s.st_size>8*MAX or s.st_mode&0o022:raise ValueError('FIREWALL_UFW_FILE')
    return RULES.read_bytes().decode('utf-8'),s

def write_rules(old,new,st):
    # Keep other UFW text, mode and ownership. Refuse concurrent edits detected before replace.
    fd,name=tempfile.mkstemp(prefix='.agent-py-deploy-',dir=str(RULES.parent))
    try:
        with os.fdopen(fd,'wb') as f:
            os.fchmod(f.fileno(),stat.S_IMODE(st.st_mode));os.fchown(f.fileno(),st.st_uid,st.st_gid)
            f.write(new.encode('utf-8'));f.flush();os.fsync(f.fileno())
        if read_rules()[0]!=old:raise ValueError('FIREWALL_CONCURRENT_EDIT')
        os.replace(name,RULES)
        d=os.open(str(RULES.parent),os.O_DIRECTORY)
        try:os.fsync(d)
        finally:os.close(d)
    finally:
        if os.path.exists(name):os.unlink(name)

def verify(rules):
    before=run('/usr/sbin/iptables','-w','-S',CHAIN,check=False)
    root=run('/usr/sbin/iptables','-w','-S','INPUT',check=False)
    if before.returncode or root.returncode:return False
    expected=[shlex.split(x) for x in rules.splitlines() if x.startswith('-A '+CHAIN+' ')]
    actual=[shlex.split(x) for x in before.stdout.splitlines() if x.startswith('-A '+CHAIN+' ')]
    # iptables -S may normalize host /32 notation; normalize both before comparison.
    def norm(rows):return [[s[:-3] if s.endswith('/32') else s for s in row] for row in rows]
    tagged=[r for r in actual if '--comment' in r and r[r.index('--comment')+1].startswith(TAG)]
    return norm(expected)==norm(tagged)==norm(actual[:len(expected)]) and '-A INPUT -j ufw-before-input' in root.stdout.splitlines()

def apply(rows):
    rules=render(rows);require_active();old,st=read_rules();new=merge(old,rules)
    if new==old and verify(rules):return
    if new!=old:write_rules(old,new,st)
    try:
        run('/usr/sbin/ufw','reload');require_active()
        if not verify(rules):raise ValueError('FIREWALL_UNCONFIRMED')
    except Exception:
        # Restore only our own change; do not overwrite an intervening operator edit.
        if new!=old:
            current,meta=read_rules()
            if current==new:
                write_rules(new,old,meta);run('/usr/sbin/ufw','reload')
        raise

def main():
    account=pwd.getpwnam('agent-py-deploy');os.umask(0o077)
    require_active()
    if os.path.lexists(SOCK):os.unlink(SOCK)
    with socket.socket(socket.AF_UNIX) as srv:
        srv.bind(SOCK);os.chown(SOCK,0,account.pw_gid);os.chmod(SOCK,0o660);srv.listen(8)
        while True:
            conn,_=srv.accept()
            with conn:
                conn.settimeout(12)
                try:
                    _,uid,_=struct.unpack('3i',conn.getsockopt(socket.SOL_SOCKET,socket.SO_PEERCRED,12))
                    if uid!=account.pw_uid:raise ValueError('FIREWALL_PEER')
                    with conn.makefile('rb') as f:raw=f.readline(MAX+1)
                    if len(raw)>MAX or not raw.endswith(b'\n'):raise ValueError('FIREWALL_LIMIT')
                    request=json.loads(raw);apply(request);reply={'applied':True}
                except Exception as e:
                    print('UFW broker: '+type(e).__name__+': '+str(e)[:400],file=sys.stderr,flush=True);reply={'applied':False,'error':'FIREWALL_FAILED'}
                try:conn.sendall(json.dumps(reply).encode()+b'\n')
                except OSError:pass
if __name__=='__main__':
    if sys.argv[1:]==['--precheck']:
        require_active();text,_=read_rules();merge(text,render([{'port':20000,'sources':['127.0.0.1'],'destinations':['127.0.0.1']}]))
        if not verify('') and text==strip_block(text):raise SystemExit('UFW kernel rules not confirmed or unowned managed rule exists')
        print('PASS: active UFW and supported before.rules layout')
    elif sys.argv[1:]==['--clear']:apply([])
    elif sys.argv[1:]==['--status']:
        require_active();text,_=read_rules();clean=strip_block(text);rules='' if text==clean else text.split(BEGIN+'\n',1)[1].split(END+'\n',1)[0]
        if not verify(rules):raise SystemExit('Managed UFW rules not confirmed')
        print('UFW active; managed strategy rules verified');print(rules or '(no active strategy ports)',end='\n' if not rules else '')
    elif not sys.argv[1:]:main()
    else:raise SystemExit('Unknown argument')
PY_FW
cat >"$STAGE/selftest.py" <<'PY_TEST'
import deploy_agent as d, tempfile, uuid, subprocess, pathlib, sys
j={'operationId':str(uuid.uuid4()),'scriptId':str(uuid.uuid4()),'regionId':str(uuid.uuid4()),'scriptName':'multi_file','mode':'WORKFLOW','version':1,'environment':'TEST','action':'CREATE','files':{'strategy.py':'def execute(x,c): return x'},'requirementsLock':'','testEvidenceHash':'a'*64,'resetEvidenceHash':'b'*64}
assert d.validate_job(j)==j
with tempfile.TemporaryDirectory() as t:
 from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
 from cryptography.hazmat.primitives import serialization as ser
 p=pathlib.Path(t);(p/'payload').write_bytes(d.encoded(j));k=Ed25519PrivateKey.generate();(p/'pub').write_bytes(k.public_key().public_bytes(ser.Encoding.PEM,ser.PublicFormat.SubjectPublicKeyInfo));(p/'sig').write_bytes(k.sign((p/'payload').read_bytes()))
 data=(p/'payload').read_bytes();sig=(p/'sig').read_bytes();assert d.signature(data,sig,p/'pub')==j
 try:d.signature(data+b' ',sig,p/'pub')
 except d.Denied:pass
 else:raise AssertionError('tampered signature accepted')
 for bad in [{**j,'files':{'../strategy.py':'x'}},{**j,'environment':'LIVE'},{**j,'requirementsLock':'-e https://example.org/'},{**j,'scriptName':'../../host'}]:
  try:d.validate_job(bad)
  except d.Denied:pass
  else:raise AssertionError('invalid task accepted')
 d.save(p/'journal.json',{'state':'UNKNOWN'});assert d.decode((p/'journal.json').read_bytes())['state']=='UNKNOWN'
import threading,urllib.request,urllib.error,base64
class FakeRead:
 def read(self,op,body):return {'operation':op,'scriptId':body['scriptId']}
srv=d.ReadServer({'username':'ai','password':'Test@1234'},FakeRead(),0);thread=threading.Thread(target=srv.serve_forever);thread.start()
try:
 def request(pw,op):
  req=urllib.request.Request('http://127.0.0.1:'+str(srv.server_port)+'/v1/containers/'+op,data=d.encoded({'scriptId':j['scriptId']}),headers={'Content-Type':'application/json','Authorization':'Basic '+base64.b64encode(('ai:'+pw).encode()).decode()});return d.decode(urllib.request.urlopen(req,timeout=5).read())
 assert request('Test@1234','inspect')['scriptId']==j['scriptId']
 for password,op,status in [('wrong','inspect',401),('Test@1234','exec',422)]:
  try:request(password,op)
  except urllib.error.HTTPError as e:assert e.code==status
  else:raise AssertionError('unexpected acceptance')
finally:srv.shutdown();srv.server_close();thread.join()
# A collision is retried only after removing the exact owned candidate; no Docker calls are faked as live evidence.
class PortFixture(d.Engine):
 def __init__(self):self.x=None;self.starts=0;self.network='fixture';self.removed=0;self.relays={}
 def lookup(self,n):return self.x
 def cli(self,*args,**kwargs):
  if args[0]=='create':self.x={'Image':'sha256:'+'a'*64,'Config':{'Labels':{d.LABEL:j['scriptId'],d.LABEL+'.region':j['regionId']}}}
  elif args[0]=='start':
   self.starts+=1
   if self.starts==1:raise d.Denied('DOCKER_COMMAND_FAILED')
  elif args[0]=='rm':self.x=None;self.removed+=1
  return (0,'')
f=PortFixture();f.create(j['scriptName'],'fixture','sha256:'+'a'*64,j);assert f.starts==2 and f.removed==1
f.x['Config']['Labels'][d.LABEL]=str(uuid.uuid4())
try:f.remove(j['scriptName'],j)
except d.Denied:pass
else:raise AssertionError('foreign container removed')
assert f.removed==1
with tempfile.TemporaryDirectory() as t:
 root=pathlib.Path(t);(root/'cgroup.controllers').write_text('cpu memory pids');leaf=root/'system.slice'/'agent.service';leaf.mkdir(parents=True)
 assert d.cpu_capacity(root,'0::/system.slice/agent.service',4,1001)==4000000000
 (leaf/'cpu.max').write_text('max 100000');(leaf.parent/'cpu.max').write_text('200000 100000')
 assert d.cpu_capacity(root,'0::/system.slice/agent.service',4,1001)==2000000000
 engine=root/'user.slice'/'user-1001.slice'/'user@1001.service';engine.mkdir(parents=True);(engine/'cpu.max').write_text('150000 100000')
 assert d.cpu_capacity(root,'0::/system.slice/agent.service',4,1001)==1500000000
 (leaf/'cpu.max').write_text('bad 100000')
 try:d.cpu_capacity(root,'0::/system.slice/agent.service',4,1001)
 except ValueError:pass
 else:raise AssertionError('invalid CPU quota accepted')
# Direct signed job receipts and no duplicate execution.
with tempfile.TemporaryDirectory() as t:
 from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
 from cryptography.hazmat.primitives import serialization as ser
 p=pathlib.Path(t);k=Ed25519PrivateKey.generate();pub=p/'pub';pub.write_bytes(k.public_key().public_bytes(ser.Encoding.PEM,ser.PublicFormat.SubjectPublicKeyInfo))
 class DirectFixture(d.Engine):
  def __init__(self):self.cfg={'signer':pub};self.state=p;self.guard=threading.Lock();self.client=d.LocalLease();self.count=0
  def run_job(self,j,fence):self.count+=1;return {'fixture':True}
 f=DirectFixture();payload=d.encoded(j);body={'operationId':j['operationId'],'fence':1,'payload':base64.b64encode(payload).decode(),'signature':base64.b64encode(k.sign(payload)).decode()}
 srv=d.ReadServer({'username':'ai','password':'Test@1234'},f,0);thread=threading.Thread(target=srv.serve_forever);thread.start()
 try:
  def send(body):
   req=urllib.request.Request('http://127.0.0.1:%d/v1/deployment/jobs'%srv.server_port,data=d.encoded(body),headers={'Content-Type':'application/json','Authorization':'Basic '+base64.b64encode(b'ai:Test@1234').decode()});return d.decode(urllib.request.urlopen(req,timeout=5).read())
  keyurl='http://127.0.0.1:%d/v1/deployment/verification-key'%srv.server_port
  keyheaders={'Content-Type':'application/json','Authorization':'Basic '+base64.b64encode(b'ai:Test@1234').decode()}
  keyresponse=d.decode(urllib.request.urlopen(urllib.request.Request(keyurl,data=b'{}',headers=keyheaders),timeout=5).read())
  assert keyresponse=={'algorithm':'Ed25519','publicKey':base64.b64encode(k.public_key().public_bytes(ser.Encoding.DER,ser.PublicFormat.SubjectPublicKeyInfo)).decode()}
  try:urllib.request.urlopen(urllib.request.Request(keyurl,data=b'{}',headers={'Content-Type':'application/json'}),timeout=5)
  except urllib.error.HTTPError as ex:assert ex.code==401
  else:raise AssertionError('unauthenticated key route accepted')
  assert send(body)['state']=='OBSERVED' and send(body)['state']=='OBSERVED' and f.count==1
  try:send({**body,'fence':2})
  except urllib.error.HTTPError as e:assert e.code==422
  else:raise AssertionError('duplicate fence accepted')
 finally:srv.shutdown();srv.server_close();thread.join()
class RelayFixture:
 def relay_call(self,cid,path,body,auth):return {'status':200,'body':{'ready':True}}
r=d.RuntimeRelay(RelayFixture(),'a'*64);thread=threading.Thread(target=r.serve_forever);thread.start();port=r.server_port
try:assert d.decode(urllib.request.urlopen('http://127.0.0.1:%d/health'%port,timeout=5).read())['ready']
finally:r.shutdown();r.server_close();thread.join()
with tempfile.TemporaryDirectory() as t:
 import os,stat
 p=pathlib.Path(t);old=os.umask(0o077)
 try:
  (p/'src'/'nested').mkdir(parents=True);(p/'src'/'nested'/'helper.py').write_text('VALUE=42');(p/'runner.py').write_text(d.RUNNER)
  assert stat.S_IMODE((p/'runner.py').stat().st_mode)==0o600
  d.normalize_image_sources(p)
  assert stat.S_IMODE(p.stat().st_mode)==0o700
  assert all(stat.S_IMODE(x.stat().st_mode)==0o755 for x in (p/'src',p/'src'/'nested'))
  assert all(stat.S_IMODE(x.stat().st_mode)==0o644 for x in (p/'runner.py',p/'src'/'nested'/'helper.py'))
  compile((p/'runner.py').read_text(),'runner.py','exec')
 finally:os.umask(old)
for bindings,state,expected in [({}, {'Running':True},None),(None,{'Running':False,'Status':'exited','ExitCode':2,'OOMKilled':False},'CONTAINER_NOT_RUNNING status=exited exit=2 oom=False'),({'8080/tcp':[{'HostIp':'0.0.0.0'}]}, {'Running':True},'PORT_MAPPING_INVALID')]:
 try:d.require_running_without_bindings({'HostConfig':{'PortBindings':bindings},'State':state})
 except d.Denied as e:assert str(e)==expected,(str(e),expected)
 else:assert expected is None
# Reproduce the reported update with 1445 MiB available, one existing 0.5 CPU container.
assert d.required_memory_mib('')==1280 and d.required_memory_mib('  \n')==1280
assert d.required_memory_mib('dependency==1.0')==1536
args=(4000000000,500000000,1445,17887*1048576,3581489)
d.check_capacity(*args,'')
d.check_capacity(4000000000,500000000,1280,2*1024**3,10000,'')
d.check_capacity(4000000000,500000000,1536,2*1024**3,10000,'dependency==1.0')
for vals,lock,reason in [(args,'dependency==1.0','memory'),((4000000000,500000000,1279,2*1024**3,10000),'','memory'),((1000000000,0,2048,2*1024**3,10000),'','cpu'),((4000000000,0,2048,2*1024**3-1,10000),'','disk'),((4000000000,0,2048,2*1024**3,9999),'','inodes')]:
 try:d.check_capacity(*vals,lock)
 except d.Waiting as e:assert 'reason='+reason in str(e),str(e)
 else:raise AssertionError('unsafe admission: '+reason)
print('PASS: reported 1445 MiB lightweight update admitted; wheel build reserve and CPU/disk/inode limits retained')
print('PASS: private build context, non-root readable image source modes, stopped-container vs unexpected port binding')
print('PASS: signed direct HTTP job, durable receipt, duplicate rejection, loopback relay (fake engine)')
print('PASS: cgroup v2 root without cpu.max, inherited quota, engine quota and invalid quota rejection')
print('PASS: HTTP read authentication, unsupported operation rejection, create retry and ownership (fake engine)')
print('PASS: real Ed25519 verification, tamper rejection, path/lock/TEST admission, journal (no Docker)')
# Actual wildcard socket, multiple destination/source addresses, and unauthorized-source rejection.
import socket,http.client,threading,json,base64
try:
    local_ip=socket.gethostbyname(socket.gethostname())
except OSError:
    local_ip='127.0.0.1'
assert d.management_network({'bind':'0.0.0.0','port':19456})==('0.0.0.0',19456)
for port in (0,65536,True,'19455'):
    try:d.management_network({'port':port})
    except d.Denied:pass
    else:raise AssertionError('invalid port accepted')
with socket.socket() as probe:
    probe.bind(('0.0.0.0',0));configured=probe.getsockname()[1]
net_srv=d.ReadServer({'username':'ai','password':'Test@1234','bind':'0.0.0.0','port':configured},None)
request_path='/v1/containers/health';request_body=b'{}';request_headers={'Content-Type':'application/json','Authorization':'Basic '+base64.b64encode(b'ai:Test@1234').decode()}
net_thread=threading.Thread(target=net_srv.serve_forever);net_thread.start()
try:
    assert net_srv.server_address==('0.0.0.0',configured)
    for dest,source in dict.fromkeys([('127.0.0.1','127.0.0.1'),('127.0.0.1','127.0.0.2'),(local_ip,local_ip)]):
        c=http.client.HTTPConnection(dest,configured,timeout=4,source_address=(source,0))
        try:
            c.request('POST',request_path,body=request_body,headers=request_headers);r=c.getresponse();assert r.status==200,(dest,source,r.status);assert json.loads(r.read())['ready']
        finally:c.close()
    c=http.client.HTTPConnection('127.0.0.1',configured,timeout=4,source_address=('127.0.0.2',0))
    try:
        c.request('POST',request_path,body=request_body,headers={**request_headers,'Authorization':'Basic '+base64.b64encode(b'ai:wrong').decode()});r=c.getresponse();assert r.status==401;r.read()
    finally:c.close()
finally:net_srv.shutdown();net_srv.server_close();net_thread.join()
print('PASS: configured port, wildcard listener, multiple IPv4 sources and invalid credentials (no Docker)')

# Password-only protocol exercises the installed handler, not a stub HTTP handler.
import firewall as fw,os,subprocess,sys
with tempfile.TemporaryDirectory() as t:
 class PasswordFixture(d.Engine):
  def __init__(self):self.cfg={'adminMode':True};self.state=pathlib.Path(t);self.guard=threading.Lock();self.client=d.LocalLease();self.count=0;self.authenticator=None
  def run_job(self,j,fence):self.count+=1;return {'fixtureCount':self.count}
  def admin(self,op,body):return {'operation':op,'data':body}
 f=PasswordFixture();srv=d.AdminServer({'username':'ai','password':'Test@1234'},f,0);thr=threading.Thread(target=srv.serve_forever);thr.start()
 try:
  def post(route,body,pw='Test@1234'):
   req=urllib.request.Request('http://127.0.0.1:%d'%srv.server_port+route,data=d.encoded(body),headers={'Authorization':'Basic '+base64.b64encode(('ai:'+pw).encode()).decode(),'Content-Type':'application/json'});return d.decode(urllib.request.urlopen(req,timeout=5).read())
  body={'operationId':j['operationId'],'fence':1,'payload':base64.b64encode(d.encoded(j)).decode()}
  assert post('/v1/deployment/jobs',body)['state']=='OBSERVED' and post('/v1/deployment/jobs',body)['observation']['fixtureCount']==1 and f.count==1
  assert post('/v1/admin/exec',{'command':'fixture'})['operation']=='exec'
  for route,pw,status in [('/v1/admin/exec','wrong',401),('/v1/admin/host-shell','Test@1234',422),('/v1/deployment/verification-key','Test@1234',422)]:
   try:post(route,{},pw)
   except urllib.error.HTTPError as e:assert e.code==status
   else:raise AssertionError('unexpected acceptance')
 finally:srv.shutdown();srv.server_close();thr.join()
print('PASS: password-only HTTP job without key/signature, durable replay, admin auth and unknown route rejection (fixture engine)')
# Exercise actual kernel TCP bind conflict and app-layer source check with the production allocator.
# Firewall broker is mocked ONLY for this local test; --live-test verifies actual UFW kernel counters.
with tempfile.TemporaryDirectory() as t:
 class MapFixture(d.AdminEngine):
  def __init__(self):self.cfg={'port':19455};self.policies=pathlib.Path(t);self.mappings={};self.firewall_rows={};self.calls=[];self.authenticator=None
  def sync_firewall(self):self.calls.append(fw.render(list(self.firewall_rows.values())))
  def mapped_call(self,cid,path,body):return {'status':200,'body':{'ready':True}}
 m=MapFixture();m.authenticator=d.ReadServer({'username':'ai','password':'Test@1234'},m,0);cid='a'*64
 try:
  conflict=socket.socket();port=0
  for proposed in range(25000,25100):
   try:conflict.bind(('0.0.0.0',proposed));port=proposed;break
   except OSError:continue
  assert port;conflict.listen(1);m.set_policy(j['scriptId'],{'preferredPort':port,'extraSources':[]})
  allocated,src=m.map_port({'Id':cid},j,['203.0.113.1'],['172.20.0.2'],['127.0.0.1']);assert allocated!=port and set(src)=={'203.0.113.1','172.20.0.2','127.0.0.1'}
  assert m.firewall_rows[allocated]['destinations']==['127.0.0.1','203.0.113.1'] and '172.20.0.2' in m.calls[-1]
  def probe(source):
   c=http.client.HTTPConnection('127.0.0.1',allocated,source_address=(source,0),timeout=2)
   try:c.request('GET','/health',headers={'Authorization':'Basic '+base64.b64encode(b'ai:Test@1234').decode()});r=c.getresponse();ok=r.status==200;r.read();return ok
   except (OSError,http.client.HTTPException):return False
   finally:c.close()
  assert probe('127.0.0.1') and not probe('127.0.0.2')
  policy=m.policy(j['scriptId']);policy['extraSources']=['127.0.0.2'];m.set_policy(j['scriptId'],policy);assert m.map_port({'Id':cid},j,['203.0.113.1'],['172.20.0.2'],['127.0.0.1'])[0]==allocated;assert probe('127.0.0.2')
  m.close_mapping(cid);assert not m.mappings and not m.firewall_rows
  with socket.socket() as sock:sock.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1);sock.bind(('0.0.0.0',allocated))
 finally:
  if cid in m.mappings:m.close_mapping(cid)
  m.authenticator.server_close();conflict.close()
for bad in [{'port':19455,'sources':['127.0.0.1'],'destinations':['127.0.0.1']},{'port':21000,'sources':['127.0.0.1; flush ruleset'],'destinations':['127.0.0.1']},{'port':21000,'sources':['0.0.0.0'],'destinations':['127.0.0.1']},{'port':21000,'sources':['127.0.0.1'],'destinations':[]}]:
 try:fw.render([bad])
 except ValueError:pass
 else:raise AssertionError('invalid firewall input')
print('PASS: actual TCP collision, replacement port, source changes and socket release; UFW rule generation/validation (broker stub, not kernel firewall)')
# UFW configuration merge must preserve other rules byte-for-byte; mock only system commands.
from types import SimpleNamespace
original='# operator custom rule\n*filter\n:ufw-before-input - [0:0]\n:ufw-before-output - [0:0]\n# End required lines\n-A ufw-before-input -i lo -j ACCEPT\n-A ufw-before-input -p tcp --dport 22 -j ACCEPT\nCOMMIT\n'
rows=[{'port':21000,'sources':['127.0.0.1','172.20.0.2','203.0.113.1'],'destinations':['127.0.0.1','203.0.113.1']}]
rules=fw.render(rows);merged=fw.merge(original,rules)
assert fw.merge(merged,rules)==merged and fw.merge(merged,'')==original
assert merged.index('agent-py-deploy-drop-21000')<merged.index('-i lo -j ACCEPT')
assert len(rules.splitlines())==7 and rules.count(' -j DROP')==1
assert '-s 172.20.0.2/32 -d 203.0.113.1/32' in rules
for invalid in (original+fw.BEGIN+'\n',merged.replace(fw.END,'-A ufw-before-input -j DROP\n'+fw.END)):
 try:fw.merge(invalid,rules)
 except ValueError:pass
 else:raise AssertionError('unowned UFW rule removed')
# Simulated kernel rendering with iptables -S quoting; reject missing/reordered/extra rules.
old_run=fw.run
try:
 normal=rules.replace('--comment agent-py-deploy-','--comment "agent-py-deploy-').replace(' -j ','" -j ')
 baseline='-A ufw-before-input -i lo -j ACCEPT\n'
 for current,ok in [(normal+baseline,True),(baseline+normal,False),(normal+normal+baseline,False),(baseline,False)]:
  fw.run=lambda *a,**kw:SimpleNamespace(returncode=0,stdout=current if a[-1]=='ufw-before-input' else '-A INPUT -j ufw-before-input\n')
  assert fw.verify(rules)==ok
finally:fw.run=old_run
# Mock UFW reload, read, and write: idempotence, drift repair and rollback on failed reload.
old_read,old_write,old_run,old_verify,old_active=fw.read_rules,fw.write_rules,fw.run,fw.verify,fw.require_active
state={'text':original,'kernel':'','reloads':0,'fail':False}
def fake_write(old,new,st):
 assert state['text']==old;state['text']=new
def fake_run(*a,**kw):
 assert a==('/usr/sbin/ufw','reload');state['reloads']+=1
 if state['fail']:state['fail']=False;raise RuntimeError('simulated reload failure')
 state['kernel']='' if state['text']==original else state['text'].split(fw.BEGIN+'\n')[1].split(fw.END+'\n')[0]
try:
 fw.read_rules=lambda:(state['text'],None);fw.write_rules=fake_write;fw.run=fake_run;fw.verify=lambda r:state['kernel']==r;fw.require_active=lambda:None
 fw.apply(rows);assert state['text']==merged and state['reloads']==1
 fw.apply(rows);assert state['reloads']==1
 state['kernel']='';fw.apply(rows);assert state['reloads']==2 and state['kernel']==rules
 state['fail']=True
 try:fw.apply([])
 except RuntimeError:pass
 else:raise AssertionError('reload failure not propagated')
 assert state['text']==merged and state['kernel']==rules
 fw.apply([]);assert state['text']==original and state['kernel']==''
finally:fw.read_rules,fw.write_rules,fw.run,fw.verify,fw.require_active=old_read,old_write,old_run,old_verify,old_active
print('PASS: UFW managed block, original rule preservation, rule ordering, drift repair, idempotence and failed reload rollback (mock firewall backend)')

# Actual Python workspace helper in a temporary local directory. No host user data accessed.
with tempfile.TemporaryDirectory() as tmp:
 root=pathlib.Path(tmp)/'project';root.mkdir();fixture=d.GUEST_FILES.replace("pathlib.Path('/app/src')",'pathlib.Path('+repr(str(root))+')')
 # Simulate Python 3.8's missing Path.is_relative_to even on newer interpreters.
 fixture='import pathlib\ndef _unavailable(*args,**kwargs):raise AttributeError("Python 3.8 compatibility guard: is_relative_to unavailable")\npathlib.Path.is_relative_to=_unavailable\n'+fixture
 def files(op,expect_success=True,**extra):
  r=subprocess.run([sys.executable,'-I','-c',fixture],input=d.encoded({'op':op,**extra}),stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=5)
  if expect_success and r.returncode!=0:raise AssertionError('Workspace self-test '+op+' failed on '+sys.version.split()[0]+': '+r.stderr.decode('utf-8','replace')[-4096:])
  return r.returncode,d.decode(r.stdout) if r.returncode==0 else {}
 assert files('mkdir',path='nested')[0]==0;assert files('write-file',path='strategy.py',content='def execute(x,c): return x\n')[0]==0;assert files('write-file',path='nested/helper.py',content='VALUE=42\n')[0]==0
 assert files('read-file',path='nested/helper.py')[1]['content']=='VALUE=42\n';assert files('export')[1]['files']['nested/helper.py']=='VALUE=42\n'
 assert files('delete-file',path='nested/helper.py')[0]==0;assert 'nested/helper.py' not in files('export')[1]['files'];assert files('write-file',expect_success=False,path='../outside.py',content='bad')[0]!=0
 outside=pathlib.Path(tmp)/'outside';outside.mkdir();(root/'linked').symlink_to(outside,target_is_directory=True)
 assert files('write-file',expect_success=False,path='linked/escape.py',content='bad')[0]!=0;assert not (outside/'escape.py').exists();(root/'linked').unlink()
 (root/'unsupported.bin').write_bytes(b'\0');assert files('export')[1]['omitted']==['unsupported.bin']
 assert d.project_hash({'strategy.py':'中文\n'})==d.project_hash({'strategy.py':'中文\n'})
print('PASS: real Python workspace helper create/read/write/delete/export, traversal rejection and omission reporting (local temporary project)')
# Only immutable inspected ID is used for Docker exec; verify command remains a guest argument, not host shell.
class GuestFixture(d.AdminEngine):
 def __init__(self):self.sock='/run/user/1001/docker.sock';self.guard=threading.Lock();self.x={'Id':'a'*64,'Name':'/'+j['scriptName'],'State':{'Running':True},'Config':{'Labels':{d.LABEL:j['scriptId'],d.LABEL+'.region':j['regionId'],d.LABEL+'.mode':'WORKFLOW',d.LABEL+'.version':'1'}}}
 def lookup(self,name):return self.x if name==j['scriptName'] else None
 def guest(self,cid,args,data=b'',timeout=30):assert cid=='a'*64 and args[:2]==['/bin/sh','-c'] and args[2]=='printf "hello"';return 0,b'hello',b''
f=GuestFixture();target={k:j[k] for k in ('scriptId','regionId','scriptName')}
assert f.admin('exec',{**target,'command':'printf "hello"','timeoutSeconds':10})['stdout']=='hello'
try:f.admin('exec',{**target,'regionId':str(uuid.uuid4()),'command':'printf "hello"','timeoutSeconds':10})
except d.Denied:pass
else:raise AssertionError('foreign target accepted')
print('PASS: container-only command routing and ownership validation (fixture Docker calls)')

PY_TEST

ACCOUNT=agent-py-deploy
HOME_DIR=/var/lib/$ACCOUNT
CONF=/etc/agent-python-deploy
APP=/opt/agent-python-deploy
UNIT=agent-python-deploy.service
DESC='Password-authenticated Python deployment assistant'
FW_UNIT=agent-python-deploy-firewall.service
FW_SOCK=/run/agent-python-deploy-fw/control.sock
install_broker(){
 install -m 0640 -o root -g root "$STAGE/firewall.py" "$APP/firewall.py"
 cat >"/etc/systemd/system/$FW_UNIT" <<EOF_FW
[Unit]
Description=Managed Python strategy UFW firewall broker
Before=$UNIT
After=ufw.service
[Service]
Type=simple
User=root
Group=$ACCOUNT
RuntimeDirectory=agent-python-deploy-fw
RuntimeDirectoryMode=0750
ExecStart=/usr/bin/python3 -B $APP/firewall.py
Restart=on-failure
RestartSec=2
NoNewPrivileges=true
ProtectSystem=full
ReadWritePaths=/etc/ufw
ProtectHome=true
PrivateTmp=true
[Install]
WantedBy=multi-user.target
EOF_FW
 systemctl daemon-reload
 systemctl enable "$FW_UNIT" >/dev/null
 systemctl restart "$FW_UNIT"
 for ((i=0;i<30;i++)); do if [[ -S $FW_SOCK ]] && systemctl is-active --quiet "$FW_UNIT"; then return; fi; sleep 1; done
 fail 'Firewall broker socket unavailable'
}
EXTRA_ARG=
SIGN_DIR=/etc/agent-python-deploy-signing
SIGN_PUBLIC=/etc/agent-python-deploy-signer.pub
PORT=19455
CHAIN=AGENT_PY_DEP_19455
# Only these management ports and their owned firewall chains are changed.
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
 command -v iptables >/dev/null || fail 'iptables required to remove legacy owned rules'
 if [[ -f $APP/firewall.py ]] && grep -q 'agent_python_strategy_ports' "$APP/firewall.py"; then fail 'Use the previous installer to remove its non-UFW firewall broker and rules first'; fi
 /usr/bin/python3 "$STAGE/firewall.py" --precheck || fail 'UFW not ready for safe cleanup'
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
  systemctl disable --now "$FW_UNIT" 2>/dev/null || true
  /usr/bin/python3 "$STAGE/firewall.py" --clear || fail 'Cannot clear managed UFW rules; installation retained'
  loginctl disable-linger "$ACCOUNT"
  systemctl stop "user@$UID_N.service"
  userdel -r "$ACCOUNT"
  rm -f -- "/etc/systemd/system/user@$UID_N.service.d/90-agent-python.conf"
 else
  systemctl stop "$UNIT" 2>/dev/null || true
  systemctl disable "$UNIT" 2>/dev/null || true
  systemctl disable --now "$FW_UNIT" 2>/dev/null || true
  /usr/bin/python3 "$STAGE/firewall.py" --clear || fail 'Cannot clear managed UFW rules; installation retained'
 fi
 remove_firewall
 rm -f "/etc/systemd/system/$FW_UNIT"
 rm -rf -- "$APP" "$CONF" "$HOME_DIR" "/etc/systemd/system/$UNIT"
 rm -rf -- "$SIGN_DIR" "$SIGN_PUBLIC"
 systemctl daemon-reload
 printf 'Removed %s (dedicated data and keys; unrelated services retained)\n' "$UNIT"
 exit
fi
if [[ ${1:-} == --self-test ]]; then python3 "$STAGE/selftest.py"; exit; fi
if [[ ${1:-} == --remove-test-fixtures ]]; then
 [[ $EUID == 0 && $# == 1 && -f $CONF/config.yml ]] || fail 'Run as root after installation'
 exec 9>"/run/$UNIT.install.lock"; flock -n 9 || fail 'Another maintenance operation is running'
 [[ ! -e $HOME_DIR/service-state/operation.json ]] || fail 'Pending deployment journal: reconcile first'
 was_active=0; if systemctl is-active --quiet "$UNIT"; then was_active=1; systemctl stop "$UNIT"; fi
 trap 'rm -rf -- "$STAGE"; if [[ $was_active == 1 ]]; then systemctl start "$UNIT"; fi' EXIT
 runuser -u "$ACCOUNT" -- /usr/bin/python3 - "$CONF/config.yml" <<'PY_CLEAN'
import json,sys,re,subprocess,uuid
c=json.load(open(sys.argv[1]));cmd=['docker','-H','unix://'+c['socket']]
ids=subprocess.check_output(cmd+['ps','-aq','--filter','label=io.agent.python.deployment'],text=True).split()
for cid in ids:
 x=json.loads(subprocess.check_output(cmd+['inspect',cid],text=True))[0];name=x['Name'].lstrip('/');label=x['Config'].get('Labels') or {};image=x['Config']['Image'];op=label.get('io.agent.python.deployment.operation','')
 try:
  if not all(str(uuid.UUID(label[k]))==label[k] for k in ('io.agent.python.deployment','io.agent.python.deployment.region','io.agent.python.deployment.operation')):continue
 except (KeyError,ValueError,TypeError):continue
 if not re.fullmatch(r'agent-python/deployment-test-[0-9a-f]{16}:v[12]-[0-9a-f]{8}',image):continue
 if not (re.fullmatch(r'deployment-test-[0-9a-f]{16}',name) or name in ('agent-candidate-'+op,'agent-retired-'+op)):continue
 if not x['Id'].startswith(cid) or not re.fullmatch('[0-9a-f]{64}',x['Id']):raise SystemExit('Unexpected container identity')
 subprocess.run(cmd+['rm','-f','-v',x['Id']],check=True);print('Removed isolated live-test fixture: '+name)
PY_CLEAN
 exit
fi
if [[ ${1:-} == --live-test || ${1:-} == --check ]]; then
 [[ $EUID == 0 && $# == 1 && -f $CONF/config.yml ]] || fail 'Run as root after installation'
 if [[ $1 == --live-test ]]; then
  systemctl is-active --quiet "$UNIT" && systemctl is-active --quiet "$FW_UNIT" || fail 'Assistant and firewall broker must be running'
  /usr/bin/python3 "$APP/firewall.py" --status || fail 'Managed UFW rules unavailable'
  /usr/bin/python3 -B "$APP/service.py" "$CONF/config.yml" --live-test
 else
  runuser -u "$ACCOUNT" -- env -i PATH="$PATH" HOME="$HOME_DIR" USER="$ACCOUNT" LOGNAME="$ACCOUNT" XDG_RUNTIME_DIR="/run/user/$(id -u "$ACCOUNT")" /usr/bin/python3 -B "$APP/service.py" "$CONF/config.yml" --check
  systemctl is-active --quiet "$FW_UNIT" && /usr/bin/python3 "$APP/firewall.py" --status || fail 'UFW firewall broker unavailable'
 fi
 exit
fi
if [[ ${1:-} == --firewall-status ]]; then
 [[ $EUID == 0 ]] || fail 'Run as root: --firewall-status'
 ufw status verbose
 /usr/bin/python3 "$STAGE/firewall.py" --status
 iptables -w -L ufw-before-input -n -v -x | grep 'agent-py-deploy-' || true
 exit
fi
if [[ ${1:-} == --list || ${1:-} == --ports ]]; then
 [[ $EUID == 0 && -f $CONF/config.yml ]] || fail 'Run as root after installation'
 /usr/bin/python3 - "$CONF/config.yml" "$1" <<'PY_LIST'
import json,sys,base64,urllib.request
c=json.load(open(sys.argv[1]));route='/v1/admin/list' if sys.argv[2]=='--list' else '/v1/containers/inventory'
a=base64.b64encode((c['username']+':'+c['password']).encode()).decode();req=urllib.request.Request('http://127.0.0.1:%d'%c['port']+route,data=b'{}',headers={'Authorization':'Basic '+a,'Content-Type':'application/json'})
print(json.dumps(json.load(urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req,timeout=60)),ensure_ascii=False,indent=2))
PY_LIST
 exit
fi
if [[ ${1:-} == --restart ]]; then [[ $EUID == 0 ]] || fail 'Run as root'; systemctl restart "$UNIT"; exit; fi
if [[ ${1:-} == --repair-service ]]; then
 [[ $EUID == 0 && $# == 1 && -f $CONF/config.yml && -f $APP/service.py && -f /etc/systemd/system/$UNIT ]] || fail 'Run as root after installation'
 # Refuse a possibly active or interrupted deployment, and leave existing receipts intact.
 /usr/bin/python3 - "$HOME_DIR/service-state" <<'PY_REPAIR_CHECK'
import json,sys,pathlib
p=pathlib.Path(sys.argv[1]);assert not (p/'operation.json').exists(),'Existing operation journal; reconcile first'
for f in (p/'receipts').glob('*.json'):
 if json.loads(f.read_text()).get('state') in ('IN_PROGRESS','UNKNOWN'):raise SystemExit('Unresolved receipt; reconcile first: '+f.name)
PY_REPAIR_CHECK
 u=$(/usr/bin/python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["username"])' "$CONF/config.yml")
 /usr/bin/python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["password"])' "$CONF/config.yml" | bash "$0" "$u" --password-stdin "$(/usr/bin/python3 -c 'import json,sys;print(json.load(open(sys.argv[1])).get("port",19455))' "$CONF/config.yml")"
 exit
fi
if [[ ${1:-} == --status ]]; then systemctl status "$UNIT" "$FW_UNIT" --no-pager; exit; fi
if [[ ${1:-} == --help || ${1:-} == -h ]]; then printf '%s\n' 'Install: sudo bash SCRIPT USER PASSWORD [PORT] (default 19455; no IP allowlist, no TLS)' 'Uninstall: sudo bash SCRIPT --uninstall (refuses existing containers)'; printf 'Usage: sudo bash %s USER PASSWORD [PORT] (or USER --password-stdin [PORT])\n' "$0"; printf 'Requires active UFW (no nftables command); managed before.rules displayed by --firewall-status. Local non-Docker test: bash %s --self-test\nAfter installation: sudo bash this-script --check, --live-test, --list, --ports, --firewall-status or --restart\n' "$0"; exit; fi
[[ $EUID == 0 && ( $# == 2 || $# == 3 ) ]] || fail 'Run as root with USER PASSWORD [PORT]'
PORT=${3:-19455}
[[ $PORT =~ ^[1-9][0-9]{0,4}$ ]] && (( PORT <= 65535 )) || fail 'Invalid port'
export PORT
USERNAME=$1
if [[ $2 == --password-stdin ]]; then IFS= read -r PASSWORD || [[ -n ${PASSWORD:-} ]] || fail 'Missing password'; else PASSWORD=$2; fi
shift "$#"
[[ $USERNAME =~ ^[A-Za-z0-9][A-Za-z0-9_.-]{1,63}$ ]] || fail 'Invalid username'
[[ ${#PASSWORD} -ge 9 && ${#PASSWORD} -le 128 && $PASSWORD =~ ^[!-~]+$ ]] || fail 'Password must contain 9-128 printable non-space ASCII characters'
for c in docker python3 ip iptables systemctl loginctl runuser useradd passwd getent flock newuidmap newgidmap rootlesskit dockerd-rootless-setuptool.sh; do command -v "$c" >/dev/null || fail "Missing prerequisite: $c"; done
[[ -d /run/systemd/system && -f /sys/fs/cgroup/cgroup.controllers ]] || fail 'Ubuntu systemd + cgroup v2 required'
command -v ufw >/dev/null || fail 'Missing ufw command; install/configure UFW before running this script'
command -v iptables-save >/dev/null || fail 'Missing iptables-save (UFW kernel verification)'
if [[ -f $APP/firewall.py ]] && grep -q 'agent_python_strategy_ports' "$APP/firewall.py"; then fail 'Previous non-UFW firewall broker exists; reconcile and remove its owned rules using the previous installer before migration'; fi
/usr/bin/python3 "$STAGE/firewall.py" --precheck || fail 'UFW must be active and its configuration supported; do not disable/reset existing firewall'
# Ubuntu 20.04 OpenSSL 1.1 lacks pkeyutl -rawin; Python cryptography supports Ed25519.
if ! /usr/bin/python3 -c 'from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey' 2>/dev/null; then
 apt-get update && apt-get install -y python3-cryptography
fi
/usr/bin/python3 "$STAGE/selftest.py"
exec 9>"/run/$UNIT.install.lock"
flock -n 9 || fail 'Another install is running'
printf 'WARNING: plaintext HTTP; no application source IP allowlist; unrelated host/cloud firewall rules unchanged.\n' >&2
if [[ -f $CONF/config.yml && -f $APP/service.py && -f /etc/systemd/system/$UNIT ]] && getent passwd "$ACCOUNT" >/dev/null; then
 UID_N=$(id -u "$ACCOUNT"); SOCK=/run/user/$UID_N/docker.sock
 [[ -S $SOCK && ! -e $HOME_DIR/service-state/operation.json ]] || fail 'Existing journal or engine unavailable; reconcile before migration'
 [[ -z $(runuser -u "$ACCOUNT" -- docker -H "unix://$SOCK" ps -aq) ]] || fail 'Existing containers found; reconcile before migration (no automatic deletion)'
 /usr/bin/python3 - "$HOME_DIR/service-state/receipts" <<'PY_MIGRATE_CHECK'
import pathlib,json,sys
for p in pathlib.Path(sys.argv[1]).glob('*.json'):
 if json.loads(p.read_text()).get('state') in ('IN_PROGRESS','UNKNOWN'):raise SystemExit('Unresolved deployment receipt: '+p.name)
PY_MIGRATE_CHECK
 systemctl stop "$UNIT"
 stamp=$(date +%s); backup=$APP/backup-$stamp; install -d -m 0700 "$backup"
 cp -a "$APP/service.py" "$CONF/config.yml" "/etc/systemd/system/$UNIT" "$backup/"
 if [[ -f $APP/firewall-check.sh ]]; then cp -a "$APP/firewall-check.sh" "$backup/"; fi
 if [[ -f $APP/firewall.py ]]; then cp -a "$APP/firewall.py" "$backup/"; fi
 if [[ -f /etc/systemd/system/$FW_UNIT ]]; then cp -a "/etc/systemd/system/$FW_UNIT" "$backup/"; fi
 rollback(){ systemctl stop "$UNIT" || true; systemctl stop "$FW_UNIT" || true; /usr/bin/python3 "$STAGE/firewall.py" --clear || true; if [[ -f $backup/firewall.py ]]; then cp -a "$backup/firewall.py" "$APP/firewall.py"; else rm -f "$APP/firewall.py"; fi; if [[ -f $backup/$FW_UNIT ]]; then cp -a "$backup/$FW_UNIT" "/etc/systemd/system/$FW_UNIT"; else systemctl disable "$FW_UNIT" || true; rm -f "/etc/systemd/system/$FW_UNIT"; fi; remove_firewall; if [[ -f $backup/firewall-check.sh ]]; then cp -a "$backup/firewall-check.sh" "$APP/firewall-check.sh"; else rm -f "$APP/firewall-check.sh"; fi; cp -a "$backup/service.py" "$APP/service.py"; cp -a "$backup/config.yml" "$CONF/config.yml"; cp -a "$backup/$UNIT" "/etc/systemd/system/$UNIT"; systemctl daemon-reload; if [[ -f /etc/systemd/system/$FW_UNIT ]]; then systemctl start "$FW_UNIT" || true; fi; systemctl start "$UNIT"; }
 trap 'rollback; rm -rf -- "$STAGE"' EXIT
 [[ -z $(runuser -u "$ACCOUNT" -- docker -H "unix://$SOCK" ps -aq) ]] || fail 'Existing containers found; inspect and reconcile before migration (no automatic deletion)'
 /usr/bin/python3 -c 'import socket;s=socket.socket();s.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1);s.bind(("0.0.0.0",int(__import__("os").environ["PORT"])));s.close()' || fail 'Configured port busy; stop conflicting listener first'
 install -m 0640 -o root -g "$(id -g "$ACCOUNT")" "$STAGE/service.py" "$APP/service.py"
 printf '%s\n%s\n' "$USERNAME" "$PASSWORD" | /usr/bin/python3 -c 'import sys,json,pathlib; p=pathlib.Path(sys.argv[1]);d=json.loads(p.read_text());u,pw=sys.stdin.read().splitlines();d.update(username=u,password=pw,bind="0.0.0.0",port=int(__import__("os").environ["PORT"]),adminMode=True,firewallSocket="/run/agent-python-deploy-fw/control.sock");d.pop("javaUrl",None);d.pop("allowedIps",None);d.pop("signer",None);p.write_text(json.dumps(d,indent=2))' "$CONF/config.yml"
 sed -i 's/^Description=.*/Description=Password-authenticated Python deployment assistant/' "/etc/systemd/system/$UNIT"
 if ! grep -q "$FW_UNIT" "/etc/systemd/system/$UNIT"; then sed -i "/^\[Unit\]/a Requires=$FW_UNIT\nAfter=$FW_UNIT" "/etc/systemd/system/$UNIT"; fi
 install_broker
 remove_firewall; rm -f "$APP/firewall-check.sh"
 sed -i '\|^ExecStartPre=+.*firewall-check.sh$|d' "/etc/systemd/system/$UNIT"
 systemctl daemon-reload; systemctl start "$UNIT"
 /usr/bin/python3 - "$CONF/config.yml" <<'PY_UPGRADE'
import base64,json,sys,time,urllib.request
cfg=json.load(open(sys.argv[1]));op=urllib.request.build_opener(urllib.request.ProxyHandler({}));token=base64.b64encode((cfg['username']+':'+cfg['password']).encode()).decode()
for i in range(20):
 try:
  req=urllib.request.Request('http://127.0.0.1:%d/v1/containers/health'%cfg.get('port',19455),data=b'{}',headers={'Content-Type':'application/json','Authorization':'Basic '+token});assert json.load(op.open(req,timeout=2))['ready'];break
 except (OSError,ValueError,AssertionError):time.sleep(1)
else:raise SystemExit('Configured port health failed; restoring previous service')
PY_UPGRADE
 systemctl is-active --quiet "$UNIT"; trap 'rm -rf -- "$STAGE"' EXIT
 echo 'PASS: migrated empty dedicated deployment engine; old keys preserved but unused'; exit
fi
! iptables -w -S "$CHAIN" >/dev/null 2>&1 || fail 'Existing deployment firewall chain; run --uninstall before fresh installation'
[[ ! -e $CONF && ! -e $HOME_DIR && ! -e $APP && ! -e /etc/systemd/system/$UNIT && ! -e $SIGN_DIR && ! -e $SIGN_PUBLIC ]] || fail 'Existing installation or interrupted setup: inspect before changing anything'
/usr/bin/python3 -c 'import socket;s=socket.socket();s.bind(("0.0.0.0",int(__import__("os").environ["PORT"])));s.close()' || fail 'Configured deployment port unavailable'
! getent passwd "$ACCOUNT" >/dev/null || fail 'Dedicated account exists'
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

R network create --internal --label io.agent.python.deployment=true agent-python-strategy-internal >/dev/null
install -d -m 0750 -o root -g "$GID_N" "$CONF/wheels"
if [[ -n ${DEPLOY_WHEELHOUSE:-} ]]; then
 [[ -d $DEPLOY_WHEELHOUSE ]] || fail 'Wheelhouse missing'
 while IFS= read -r -d '' f; do install -m 0640 -o root -g "$GID_N" "$f" "$CONF/wheels/$(basename "$f")"; done < <(find "$DEPLOY_WHEELHOUSE" -maxdepth 1 -type f -name '*.whl' -print0)
fi
printf '%s\n%s\n' "$USERNAME" "$PASSWORD" | python3 -c '
import sys,json,pathlib,os
u,p=sys.stdin.read().splitlines();root=pathlib.Path(sys.argv[1]);(root/"config.yml").write_text(json.dumps(dict(username=u,password=p,bind="0.0.0.0",port=int(os.environ["PORT"]),adminMode=True,firewallSocket="/run/agent-python-deploy-fw/control.sock",socket=sys.argv[2],baseImage=sys.argv[3],wheelhouse=str(root/"wheels"),state=sys.argv[4]),indent=2))
' "$CONF" "$SOCK" "$BASE" "$HOME_DIR/service-state"
chown root:"$GID_N" "$CONF/config.yml"; chmod 0640 "$CONF/config.yml"
as_engine /usr/bin/python3 -B "$APP/service.py" "$CONF/config.yml" --check
install_broker

cat >"/etc/systemd/system/$UNIT" <<EOF
[Unit]
Description=$DESC
Requires=user@${UID_N}.service $FW_UNIT
After=network-online.target user@${UID_N}.service $FW_UNIT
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
/usr/bin/python3 - "$CONF/config.yml" <<'PY_READY'
import base64,json,sys,time,urllib.request
cfg=json.load(open(sys.argv[1]));op=urllib.request.build_opener(urllib.request.ProxyHandler({}));token=base64.b64encode((cfg['username']+':'+cfg['password']).encode()).decode()
for i in range(20):
 try:
  req=urllib.request.Request('http://127.0.0.1:%d/v1/containers/health'%cfg.get('port',19455),data=b'{}',headers={'Content-Type':'application/json','Authorization':'Basic '+token});result=json.load(op.open(req,timeout=2));assert result=={'role':'DEPLOY_READ','ready':True};break
 except (OSError,ValueError,AssertionError):time.sleep(1)
else:raise SystemExit('Deployment read API unavailable')
PY_READY
systemctl is-active --quiet "$UNIT" || fail 'Deployment helper not active' 
systemctl enable "$UNIT" >/dev/null
unset PASSWORD
printf 'Deployment assistant started: %s\nAPI: http://<server IPv4>:%s (bind 0.0.0.0)\nCredentials: %s/config.yml\nStrategy ports: managed HTTP relays 20000-60000, per-strategy UFW firewall\nNo certificate or external signing key required\n' "$UNIT" "$PORT" "$CONF"
