#!/usr/bin/env bash
# RabbitMQ 4.2.9 + Nginx stream; one persistent Docker runtime container.
# One AMQP ingress for publish and consume; native cluster, grow-only 1 -> 3.
# V3: preserve V2 node identity/state; EPMD hostname reachability before starting brokers.
# Repair never resets broker stores; only the owned Docker container is replaced.
set -Eeuo pipefail
shopt -s inherit_errexit
umask 077
ROOT=/opt/ai-rabbitmq-single
NAME=ai-rabbitmq-single
TAG=ai-rabbitmq-single:4.2.9
REV=3.0
STATE=$ROOT/state.env
PORT=15673
CMD=install; RU=; RP=; RB=; RC=; RN=; RQ=; PASS_SET=0
log(){ printf '[%s] %s\n' "$(date '+%F %T')" "$*"; }
die(){ printf 'ERROR: %s\n' "$*" >&2; exit 1; }
usage(){ cat <<'HELP'
Usage (root):
  bash deploy-rabbitmq-single-v3.sh install --username ai --password 'Example@2026'
     [--bind 0.0.0.0] [--allow-cidr 192.168.1.0/24] [--nodes auto|1|3] [--auto-qps 200]
  bash deploy-rabbitmq-single-v3.sh status|test|balance|connection|logs|password|start|stop|restart|repair|backup
  bash deploy-rabbitmq-single-v3.sh scale auto|3
Fixed AMQP port: 15673 for publish and consume. Nginx balances connections, not AMQP commands.
Default vhost: ai. Management HTTP is internal only. No TLS.
Auto: initial 1 or 3 by capacity; grow 1 -> 3 on sustained load, never shrink.
Quorum queues require durable=true and x-queue-type=quorum. No cross-host HA.
Both roles share a listener; RabbitMQ routes to queue leaders and distributes deliveries to consumers.
Backup: offline copy, stops this container briefly; no automatic restore.
HELP
}
[[ ${1:-} != -h && ${1:-} != --help ]] || { usage; exit 0; }
if [[ $# -gt 0 && $1 != --* ]]; then CMD=$1; shift; fi
case $CMD in
 install) while (($#)); do [[ $# -ge 2 ]] || die "Missing value: $1"; case $1 in
 --username) RU=$2;; --password) RP=$2; PASS_SET=1;; --bind) RB=$2;; --allow-cidr) RC=$2;; --nodes) RN=$2;; --auto-qps) RQ=$2;; *) die "Unknown option $1";; esac; shift 2; done;;
 scale) [[ $# == 1 && ( $1 == auto || $1 == 3 ) ]] || die 'Use scale auto|3'; RN=$1;;
 status|test|balance|connection|logs|password|start|stop|restart|repair|backup) [[ $# == 0 ]] || die 'Unexpected arguments';;
 *) usage; die "Unknown command $CMD";;
esac
[[ $EUID == 0 ]] || die 'Run with sudo or root'
install -d -m 700 "$ROOT"
exec 9>"$ROOT/host.lock"; flock -n 9 || die 'Another host operation is running'
trap 'rc=$?; printf "ERROR: operation failed at line %s (exit %s); data retained. Check logs.\n" "$LINENO" "$rc" >&2; exit "$rc"' ERR
valid_ip(){ local a b c d x; [[ $1 =~ ^([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})$ ]] || return 1; IFS=. read -r a b c d <<< "$1"; for x in "$a" "$b" "$c" "$d"; do ((10#$x<=255)) || return 1; [[ $x == 0 || $x != 0* ]] || return 1; done; }
valid_cidr(){ [[ $1 == */* ]] && valid_ip "${1%/*}" && [[ ${1#*/} =~ ^([0-9]|[12][0-9]|3[012])$ ]]; }
valid_user(){ [[ $1 =~ ^[a-zA-Z][a-zA-Z0-9_]{0,30}$ && $1 != guest && $1 != ai_internal_monitor ]] || die 'Invalid/reserved username'; }
valid_pass(){ [[ $1 =~ ^[A-Za-z0-9_@%+=.!-]{8,128}$ ]] || die 'Password: 8-128 ASCII characters from A-Z a-z 0-9 _ @ % + = . ! -'; }
hex(){ od -An -N24 -tx1 /dev/urandom | tr -d ' \n'; }
mem(){ awk '/^MemAvailable:/ {print int($2/1024)}' /proc/meminfo; }
disk(){ df -Pm "$1" | awk 'NR==2 {print $4}'; }
setup_docker(){ if ! command -v docker >/dev/null; then . /etc/os-release; [[ ${ID:-} == ubuntu ]] || die 'Automatic Docker install supports Ubuntu only'; apt-get update; DEBIAN_FRONTEND=noninteractive apt-get install -y docker.io; fi; docker info >/dev/null 2>&1 || { systemctl start docker; docker info >/dev/null; }; DOCKER_ROOT=$(docker info -f '{{.DockerRootDir}}'); [[ -d $DOCKER_ROOT ]] || die 'Local Docker required'; }
exists(){ docker container inspect "$NAME" >/dev/null 2>&1; }
running(){ [[ $(docker inspect -f '{{.State.Running}}' "$NAME" 2>/dev/null || true) == true ]]; }
owned(){ [[ $(docker inspect -f '{{index .Config.Labels "ai.rabbitmq.single"}}' "$NAME" 2>/dev/null || true) == "$NAME" ]] || die 'Foreign container; refusing modification'; }
port_check(){ [[ -z $(ss -H -lnt "sport = :$PORT") ]] || die "Port $PORT occupied; no other services will be stopped"; }
check_disk(){ (( $(disk "$ROOT") >= 3072 && $(disk "$DOCKER_ROOT") >= 3072 )) || die 'Need 3072 MiB free disk for initial build'; }
check_ram(){ local n=$1; (( $(mem) >= 384+n*640 )) || die "Insufficient available RAM for $n brokers; free resources first"; }
budget(){ local m; m=$(awk '/^MemTotal:/ {print int($2/2048)}' /proc/meminfo); ((m>=768)) || die 'Host RAM below minimum'; if ((m>3072)); then m=3072; fi; echo "$m"; }
capacity3(){ (( LIMIT_MB>=2304 && $(nproc) >= 4 && $(mem) >= 2304 && $(disk "$ROOT") >= 4096 )); }
save(){ local k; for k in APP_USER APP_PASSWORD BIND ALLOW_CIDR AUTO_SCALE AUTO_QPS MON_PASSWORD COOKIE LIMIT_MB IMAGE; do printf '%s=%q\n' "$k" "${!k}"; done > "$STATE.tmp"; mv "$STATE.tmp" "$STATE"; }
load(){ [[ -f $STATE && -f $ROOT/data/desired ]] || die 'No complete installation state; data retained'; source "$STATE"; }
make_env(){ printf 'APP_USER=%s\nAPP_PASSWORD=%s\nALLOW_CIDR=%s\nAUTO_SCALE=%s\nAUTO_QPS=%s\nMON_PASSWORD=%s\nCOOKIE=%s\nLIMIT_MB=%s\n' "$APP_USER" "$APP_PASSWORD" "$ALLOW_CIDR" "$AUTO_SCALE" "$AUTO_QPS" "$MON_PASSWORD" "$COOKIE" "$LIMIT_MB" > "$ROOT/container.env"; }
write_build(){
 install -d -m 700 "$ROOT/build"
 cat > "$ROOT/build/Dockerfile" <<'DOCKER'
FROM rabbitmq:4.2.9-management
RUN printf '#!/bin/sh\nexit 101\n' >/usr/sbin/policy-rc.d && chmod 755 /usr/sbin/policy-rc.d \
 && apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends nginx libnginx-mod-stream gosu tini util-linux procps python3 python3-pika ca-certificates \
 && rm -rf /var/lib/apt/lists/* \
 && command -v gosu && command -v nginx && command -v rabbitmq-server && command -v rabbitmq-queues && command -v epmd && command -v getent \
 && test -f /usr/lib/nginx/modules/ngx_stream_module.so && /usr/bin/python3 -c 'import pika'
COPY mqctl mqboot mqprobe.py /usr/local/bin/
RUN chmod 755 /usr/local/bin/mqctl /usr/local/bin/mqboot /usr/local/bin/mqprobe.py \
 && bash -n /usr/local/bin/mqctl && bash -n /usr/local/bin/mqboot && /usr/bin/python3 -m py_compile /usr/local/bin/mqprobe.py
LABEL ai.rabbitmq.single.revision="3.0"
EXPOSE 5672
STOPSIGNAL SIGTERM
HEALTHCHECK --interval=30s --timeout=25s --start-period=180s --retries=3 CMD ["/usr/local/bin/mqctl","health"]
ENTRYPOINT ["/usr/bin/tini","--","/usr/local/bin/mqboot"]
DOCKER
 cat > "$ROOT/build/mqprobe.py" <<'PY'
#!/usr/bin/python3
import os, sys, json, time, uuid, base64, urllib.request, contextlib, socket
import pika

def api(path, node=1):
    auth=base64.b64encode(('ai_internal_monitor:'+os.environ['MON_PASSWORD']).encode()).decode()
    req=urllib.request.Request(f'http://127.0.0.1:{15700+node}{path}',headers={'Authorization':'Basic '+auth})
    with urllib.request.urlopen(req, timeout=8) as r: return json.load(r)

def conn(port, password=None, label=None):
    return pika.BlockingConnection(pika.ConnectionParameters(host='127.0.0.1',port=port,virtual_host='ai',credentials=pika.PlainCredentials(os.environ['APP_USER'],os.environ['APP_PASSWORD'] if password is None else password),socket_timeout=5,stack_timeout=12,blocked_connection_timeout=12,heartbeat=30,connection_attempts=1,client_properties={'connection_name':label} if label else None))

def probe():
    q='ai-it-'+uuid.uuid4().hex
    ex=q+'.exchange'; dead=q+'.dead'; token='智能体 RabbitMQ '+q
    with conn(5672,label='ai-probe-publisher-'+q) as pub, conn(5672,label='ai-probe-consumer-'+q) as sub:
        p=pub.channel(); s=sub.channel()
        try:
            p.exchange_declare(ex, 'direct', durable=True)
            p.queue_declare(dead,durable=True,arguments={'x-queue-type':'quorum'})
            p.queue_declare(q,durable=True,arguments={'x-queue-type':'quorum','x-dead-letter-exchange':'','x-dead-letter-routing-key':dead})
            p.queue_bind(q,ex,'task'); p.confirm_delivery(); s.basic_qos(prefetch_count=1)
            props=pika.BasicProperties(delivery_mode=2,content_type='text/plain',message_id=q)
            p.basic_publish(ex,'task',token.encode(),props,mandatory=True)
            def receive(queue):
                until=time.monotonic()+12
                while time.monotonic()<until:
                    m,pr,b=s.basic_get(queue,auto_ack=False)
                    if m: return m,pr,b
                    time.sleep(.2)
                raise RuntimeError('message not delivered: '+queue)
            # First delivery via basic.consume (push), then verify nack/requeue with basic.get.
            received=[]
            def on_message(ch, method, properties, body):
                received.append((method,properties,body))
            consumer_tag=s.basic_consume(q,on_message,auto_ack=False)
            until=time.monotonic()+12
            while not received and time.monotonic()<until:
                sub.process_data_events(time_limit=.5)
            if not received: raise RuntimeError('push consumer received no message')
            m,pr,b=received[0]; assert b.decode()==token and pr.message_id==q
            s.basic_cancel(consumer_tag)
            # Cancelling a manual-ack consumer does not ack already dispatched deliveries.
            s.basic_nack(m.delivery_tag,requeue=True)
            m,pr,b=receive(q); assert m.redelivered and b.decode()==token
            s.basic_ack(m.delivery_tag)
            p.basic_publish(ex,'task',b'dead-letter',props,mandatory=True)
            m,_,b=receive(q); assert b==b'dead-letter'; s.basic_reject(m.delivery_tag,requeue=False)
            m,_,b=receive(dead); assert b==b'dead-letter'; s.basic_ack(m.delivery_tag)
            print('PASS: AMQP single ingress (independent publisher/consumer connections), auth, durable quorum queues, direct routing, publisher confirms, prefetch, ACK, NACK/requeue, DLX')
        finally:
            for name in (q,dead):
                if p.is_open: p.queue_delete(name)
            if p.is_open: p.exchange_delete(ex)
    try:
        with conn(5672,password='invalid-'+uuid.uuid4().hex): pass
    except pika.exceptions.ProbableAuthenticationError: print('PASS: invalid password rejected')
    else: raise RuntimeError('invalid password accepted')

if __name__=='__main__':
    cmd=sys.argv[1]
    if cmd=='test': probe()
    elif cmd=='balance':
        n=int(sys.argv[2]); token='ai-balance-'+uuid.uuid4().hex; want={f'rabbit{i}@ai-rabbitmq' for i in range(1,n+1)}
        with contextlib.ExitStack() as stack:
            # Hold both sets of connections open: least_conn is connection-level, not per-message.
            roles=('publisher','consumer')
            for role in roles:
                for i in range(n*4): stack.enter_context(conn(5672,label=f'{token}-{role}-{i}'))
            until=time.monotonic()+20
            while time.monotonic()<until:
                seen={role:{} for role in roles}
                for c in api('/api/connections'):
                    name=c.get('client_properties',{}).get('connection_name','') or ''
                    for role in roles:
                        if name.startswith(f'{token}-{role}-'):
                            node=c.get('node'); seen[role][node]=seen[role].get(node,0)+1
                if all(set(v)==want for v in seen.values()):
                    print('PASS: single ingress connection distribution:',json.dumps(seen,sort_keys=True)); break
                time.sleep(1)
            else: raise RuntimeError('Load distribution not observed: '+str(seen))
    elif cmd=='epmd':
        # Test the actual name used by Erlang, not just the loopback endpoint.
        address=socket.gethostbyname('ai-rabbitmq')
        for host in ('127.0.0.1', address):
            with socket.create_connection((host,4369),timeout=3): pass
        print('PASS: EPMD TCP 4369 reachable via loopback and ai-rabbitmq ('+address+')')
    elif cmd=='node-ready':
        i=int(sys.argv[2]); want=f'rabbit{i}@ai-rabbitmq'
        assert any(n['name']==want and n.get('running') for n in api('/api/nodes',i))
    elif cmd=='nodes':
        for n in api('/api/nodes',int(sys.argv[2])): print(n['name'],str(n.get('running',False)).lower())
    elif cmd=='metrics':
        x=api('/api/overview'); s=x.get('message_stats',{}); q=x.get('queue_totals',{})
        print(int(s.get('publish',0)),int(s.get('deliver_get',0)),int(q.get('messages_ready',0)))
    elif cmd=='health':
        nodes=api('/api/nodes'); assert {n['name'] for n in nodes if n.get('running')}=={f'rabbit{i}@ai-rabbitmq' for i in range(1,int(sys.argv[2])+1)}
        with conn(5672) as c: pass
    elif cmd=='replicas':
        want={f'rabbit{i}@ai-rabbitmq' for i in (1,2,3)}
        for q in api('/api/queues/ai'):
            if q.get('type')=='quorum' and not want.issubset(set(q.get('members',[]))):
                raise RuntimeError('Quorum membership incomplete: '+q['name'])
    elif cmd=='status':
        for n in api('/api/nodes'):
            print(json.dumps({k:n.get(k) for k in ('name','running','mem_used','mem_limit','mem_alarm','disk_free','disk_free_alarm','fd_used')},ensure_ascii=False))
        print('queues:',json.dumps(api('/api/queues'),ensure_ascii=False) if '--verbose' in sys.argv else json.dumps(api('/api/overview').get('queue_totals',{})))
    else: raise SystemExit('unknown probe command')
PY
 cat > "$ROOT/build/mqctl" <<'CTL'
#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
D=/data; C=/run/ai-mq; export HOME=/var/lib/rabbitmq; unset ERL_EPMD_ADDRESS; export RABBITMQ_CTL_ERL_ARGS='+S 1:1 +A 4'
log(){ printf '[%s] %s\n' "$(date '+%F %T')" "$*" >&2; }
die(){ log "ERROR: $*"; exit 1; }
node(){ printf 'rabbit%s@ai-rabbitmq\n' "$1"; }
ctl(){ local i=$1; shift; timeout 90 gosu rabbitmq rabbitmqctl -n "$(node "$i")" "$@"; }
diag(){ local i=$1; shift; timeout 20 gosu rabbitmq rabbitmq-diagnostics -q -n "$(node "$i")" "$@"; }
count(){ local n; n=$(cat "$D/desired"); [[ $n == 1 || $n == 3 ]] || die 'Invalid desired topology'; echo "$n"; }
active(){ local n; n=$(cat "$D/active" 2>/dev/null || echo 0); [[ $n == 0 || $n == 1 || $n == 3 ]] || die 'Invalid active topology'; echo "$n"; }
write_count(){ printf '%s\n' "$2" > "$D/$1.tmp"; mv "$D/$1.tmp" "$D/$1"; }
probe(){ /usr/bin/python3 /usr/local/bin/mqprobe.py "$@"; }
mem(){ awk '/^MemAvailable:/ {print int($2/1024)}' /proc/meminfo; }
disk(){ df -Pm "$D" | awk 'NR==2{print $4}'; }
capacity(){ local z used=0; z=$(du -sm "$D/n1" | awk '{print $1}'); if [[ -r /sys/fs/cgroup/memory.current ]]; then used=$(($(cat /sys/fs/cgroup/memory.current)/1048576)); elif [[ -r /sys/fs/cgroup/memory/memory.usage_in_bytes ]]; then used=$(($(cat /sys/fs/cgroup/memory/memory.usage_in_bytes)/1048576)); else used=768; fi; (( LIMIT_MB>=2304 && LIMIT_MB-used>=1536 && $(nproc)>=4 && $(mem)>=1920 && $(disk)>=3072+2*z )); }
config(){ local i=$1; install -d -o rabbitmq -g rabbitmq -m 700 "$D/n$i" "$D/log$i" "$C/n$i"; cat > "$C/n$i.conf" <<EOF
listeners.tcp.1 = 127.0.0.1:$((5679+i))
management.tcp.ip = 127.0.0.1
management.tcp.port = $((15700+i))
cluster_name = ai-rabbitmq
vm_memory_high_watermark.absolute = 320MiB
disk_free_limit.absolute = 1GiB
heartbeat = 30
queue_leader_locator = balanced
log.console = false
log.file = $D/log$i/broker.log
log.file.rotation.size = 10485760
log.file.rotation.count = 3
default_user = ai_internal_monitor
default_pass = $MON_PASSWORD
default_user_tags.administrator = true
default_vhost = ai
EOF
 chmod 640 "$C/n$i.conf"; chown root:rabbitmq "$C/n$i.conf";
}
# Track the foreground launch process separately from RabbitMQ's own PID file.
launch_alive(){ local i=$1 p; p=$(cat "$C/n$i/launcher.pid" 2>/dev/null || true); [[ $p =~ ^[0-9]+$ ]] && kill -0 "$p" 2>/dev/null && [[ $(ps -o stat= -p "$p" 2>/dev/null | awk '{print $1}') != Z* ]]; }
start_node(){ local i=$1; if probe node-ready "$i" >/dev/null 2>&1 || launch_alive "$i"; then return 0; fi
 config "$i"; log "Launching $(node "$i")";
 # Keep the durable node identity and directories unchanged for V2 repair.
 # Every node uses a separate port, data directory, log and plugin expansion path.
 gosu rabbitmq env -u ERL_EPMD_ADDRESS -u RABBITMQ_LOGS -u RABBITMQ_CONFIG_FILES HOME=/var/lib/rabbitmq RABBITMQ_NODENAME="$(node "$i")" RABBITMQ_NODE_PORT="$((5679+i))" RABBITMQ_DIST_PORT="$((25700+i))" RABBITMQ_MNESIA_DIR="$D/n$i" RABBITMQ_LOG_BASE="$D/log$i" RABBITMQ_CONFIG_FILE="$C/n$i.conf" RABBITMQ_PID_FILE="$C/n$i/rabbit.pid" RABBITMQ_PLUGINS_EXPAND_DIR="$C/n$i/plugins" RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS='+S 2:2 +A 8' rabbitmq-server >"$D/log$i/boot.log" 2>&1 9>&- &
 printf '%s\n' "$!" > "$C/n$i/launcher.pid"
}
node_failure(){ local i=$1 f; log "Broker $i startup failed; recent logs:"; for f in "$D/log$i/boot.log" "$D/log$i/broker.log"; do if [[ -f $f ]]; then log "=== $f ==="; tail -n 60 "$f" >&2 || true; fi; done; die "Broker $i failed to start; data retained"; }
wait_node(){ local i=$1 deadline now last=0; deadline=$(($(date +%s)+240)); while :; do
  if probe node-ready "$i" >/dev/null 2>&1; then log "Broker $i management API ready"; diag "$i" check_running || node_failure "$i"; return 0; fi
  if grep -Eq 'BOOT FAILED|Kernel pid terminated' "$D/log$i/boot.log" 2>/dev/null || ! launch_alive "$i"; then node_failure "$i"; fi
  now=$(date +%s); ((now<deadline)) || node_failure "$i"; if ((now-last>=10)); then log "Waiting for broker $i (management API)"; last=$now; fi; sleep 2
 done; }
member(){ local i=$1 target=$2; probe nodes "$i" | awk -v n="$(node "$target")" '$1==n{yes=1} END{exit !yes}'; }
join_new(){ local i=$1; if member 1 "$i"; then member "$i" 1 || die 'Asymmetric cluster membership'; touch "$D/joined$i"; return; fi
 [[ ! -e $D/joined$i && -f $D/new$i ]] || die "Previously joined node $i missing from cluster; no reset performed";
 [[ $(probe nodes "$i") == "$(node "$i") true" ]] || die 'New node is not an isolated singleton';
 log "Joining new broker $i to cluster"; ctl "$i" join_cluster "$(node 1)"; wait_node "$i"; member 1 "$i" && member "$i" 1 || die 'Join not verified'; touch "$D/joined$i";
}
prepare_new(){ local i=$1; if [[ ! -e $D/n$i ]]; then touch "$D/new$i"; elif [[ ! -e $D/new$i && ! -e $D/joined$i ]]; then die "Unrecognized broker directory n$i"; fi; }
provision(){
 if [[ ! -e $D/provisioned ]]; then
  local users; users=$(ctl 1 -q list_users); if ! awk '{print $1}' <<< "$users" | grep -Fxq "$APP_USER"; then ctl 1 add_user "$APP_USER" "$APP_PASSWORD"; fi
  ctl 1 authenticate_user "$APP_USER" "$APP_PASSWORD"; ctl 1 set_permissions -p ai "$APP_USER" '.*' '.*' '.*'; ctl 1 set_user_tags "$APP_USER"; ctl 1 set_permissions -p ai ai_internal_monitor '^$' '^$' '^$'; ctl 1 set_user_tags ai_internal_monitor monitoring;
  touch "$D/provisioned";
 fi
 ctl 1 authenticate_user "$APP_USER" "$APP_PASSWORD" >/dev/null
}
nginx_config(){ local n=$1 i; cat > "$C/nginx.next" <<EOF
load_module /usr/lib/nginx/modules/ngx_stream_module.so;
user www-data;
worker_processes 2;
pid $C/nginx.pid;
error_log /dev/stderr warn;
events { worker_connections 2048; }
stream {
    proxy_connect_timeout 3s;
    proxy_timeout 10m;
    proxy_next_upstream on;
    proxy_next_upstream_tries 3;
EOF
 printf '    upstream amqp_brokers {\n        zone amqp_brokers 64k;\n        least_conn;\n' >> "$C/nginx.next"
 for ((i=1;i<=n;i++)); do printf '        server 127.0.0.1:%s max_fails=2 fail_timeout=10s;\n' "$((5679+i))" >> "$C/nginx.next"; done
 printf '    }\n' >> "$C/nginx.next"
 # local probes always permitted, other sources subject to allow-cidr. Docker NAT can obscure source IP.
 cat >> "$C/nginx.next" <<EOF
    server { listen 0.0.0.0:5672; allow 127.0.0.1; allow $ALLOW_CIDR; deny all; proxy_pass amqp_brokers; }
}
EOF
 nginx -t -c "$C/nginx.next"; mv "$C/nginx.next" "$C/nginx.conf";
 if [[ -s $C/nginx.pid ]] && kill -0 "$(cat "$C/nginx.pid")" 2>/dev/null; then nginx -s reload -c "$C/nginx.conf" 9>&-; else nginx -c "$C/nginx.conf" 9>&-; fi
}
grow_queues(){ local i; for i in 2 3; do log "Adding quorum queue replicas on broker $i"; timeout 600 gosu rabbitmq rabbitmq-queues -n "$(node 1)" grow "$(node "$i")" all; done; local j; for ((j=0;j<30;j++)); do if probe replicas; then return 0; fi; sleep 2; done; die 'Quorum queue membership not verified'; }
boot(){ local n i; n=$(count); if ((n==3)); then for i in 2 3; do prepare_new "$i"; done; fi
 # Start all persisted members concurrently so metadata quorum can recover after a cold restart.
 for ((i=1;i<=n;i++)); do start_node "$i"; done
 for ((i=1;i<=n;i++)); do wait_node "$i"; done
 if ((n==3)); then for i in 2 3; do join_new "$i"; done; fi
 provision
 if ((n==3)) && [[ ! -f $D/grown3 ]]; then grow_queues; touch "$D/grown3"; fi
 nginx_config "$n"; probe health "$n"; probe test; write_count active "$n"; touch "$C/ready"; log "Ready: $n brokers, one AMQP ingress port (publish and consume)";
}
scale(){ local n i; n=$(count); if [[ $n == 3 && $(active) == 3 ]]; then log 'Already at 3 brokers'; return; fi
 if [[ $n == 1 ]]; then
  if ! capacity; then if [[ ${1:-auto} == auto ]]; then log 'Expansion deferred: need >=4 CPUs, 1920 MiB available RAM, container memory headroom and adequate disk'; return; else die 'Insufficient capacity for 3 brokers'; fi; fi
  for i in 2 3; do prepare_new "$i"; done
  # Intent persisted first: a failed expansion is resumed on boot, never reset/shrink.
  write_count desired 3;
 fi
 for i in 2 3; do start_node "$i"; done; for i in 2 3; do wait_node "$i"; join_new "$i"; done
 if [[ ! -f $D/grown3 ]]; then grow_queues; touch "$D/grown3"; fi
 nginx_config 3; probe health 3; probe test; write_count active 3; log 'Expanded to 3 brokers; existing connections may remain on old upstream until reconnect';
}
health(){ [[ -f $C/ready ]] || return 1; local n i; n=$(active); ((n>0)) || return 1; [[ -s $C/nginx.pid ]] && kill -0 "$(cat "$C/nginx.pid")" && probe health "$n"; }
shutdown(){ rm -f "$C/ready"; if [[ -s $C/nginx.pid ]]; then nginx -s quit -c "$C/nginx.conf" || true; fi; local i p; for i in 3 2 1; do
 if probe node-ready "$i" >/dev/null 2>&1; then ctl "$i" stop || true;
 elif launch_alive "$i"; then p=$(cat "$C/n$i/launcher.pid"); kill -TERM "$p" 2>/dev/null || true; fi
 done; }
case ${1:-} in
 health) health;; metrics) probe metrics;; balance) probe balance "$(active)";; status) echo "Desired: $(count); active: $(active)"; probe status; ctl 1 cluster_status;;
 boot|scale|test|shutdown) exec 9>"$C/operation.lock"; flock -w 180 9 || die 'Another internal operation is running'; case $1 in boot) boot;; scale) scale "${2:-auto}";; test) probe test;; shutdown) shutdown;; esac;;
 *) die 'Unknown internal command';;
esac
CTL
 cat > "$ROOT/build/mqboot" <<'BOOT'
#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
install -d -m 755 /run/ai-mq
chown root:rabbitmq /data; chmod 750 /data
install -d -o rabbitmq -g rabbitmq -m 700 /var/lib/rabbitmq
printf '%s' "$COOKIE" >/var/lib/rabbitmq/.erlang.cookie
chown rabbitmq:rabbitmq /var/lib/rabbitmq/.erlang.cookie; chmod 400 /var/lib/rabbitmq/.erlang.cookie
unset ERL_EPMD_ADDRESS
# EPMD must accept the container hostname's address as well as localhost.
# Do not rename existing rabbitN@ai-rabbitmq nodes or reset their stores.
export HOME=/var/lib/rabbitmq
getent hosts ai-rabbitmq || { echo 'ERROR: container hostname cannot resolve' >&2; exit 1; }
gosu rabbitmq epmd -daemon
for ((attempt=1;attempt<=10;attempt++)); do
 if /usr/bin/python3 /usr/local/bin/mqprobe.py epmd; then break; fi
 if ((attempt==10)); then echo 'ERROR: EPMD hostname preflight failed' >&2; exit 1; fi
 sleep 1
done
# Stop gracefully; supervisor does not delete or reset broker data.
stop(){ trap - TERM INT; mqctl shutdown || true; exit 0; }
trap stop TERM INT
mqctl boot
last=0; prevp=0; prevd=0; prevt=0; hot=0; bad=0
while :; do
 sleep 30 & wait $! || true
 if mqctl health; then bad=0; else bad=$((bad+1)); if ((bad>=3)); then echo 'Unhealthy cluster; restarting container without reset' >&2; mqctl shutdown || true; exit 1; fi; fi
 now=$(date +%s)
 if [[ $AUTO_SCALE == 1 && $(cat /data/desired) == 1 ]] && ((now-last>=60)); then
  last=$now
  if sample=$(mqctl metrics 2>/dev/null); then
   read -r p d backlog <<< "$sample"
   if [[ $p =~ ^[0-9]+$ && $d =~ ^[0-9]+$ && $backlog =~ ^[0-9]+$ ]]; then
    if ((prevt>0 && p>=prevp && d>=prevd && now>prevt)); then
     qps=$(((p-prevp+d-prevd)/(now-prevt)))
     if ((qps>=AUTO_QPS || backlog>=1000)); then hot=$((hot+1)); else hot=0; fi
     echo "Auto-scale sample: $qps operations/s, ready=$backlog, sustained=$hot/3" >&2
     if ((hot>=3)); then
      if ! mqctl scale auto; then echo 'Expansion incomplete; inspect logs, intent and all data retained. Restart to resume.' >&2; fi
      hot=0
     fi
    fi
    prevp=$p; prevd=$d; prevt=$now
   fi
  else hot=0; prevt=0; fi
 fi
 # A partially completed expansion is not silently rolled back. Existing ingress remains if possible.
done
BOOT
 chmod 755 "$ROOT/build/mqctl" "$ROOT/build/mqboot" "$ROOT/build/mqprobe.py"
 bash -n "$ROOT/build/mqctl"; bash -n "$ROOT/build/mqboot"
}
build_image(){ write_build; log 'Building RabbitMQ + Nginx image' >&2; docker build -t "$TAG" "$ROOT/build" >&2; [[ $(docker image inspect -f '{{index .Config.Labels "ai.rabbitmq.single.revision"}}' "$TAG") == "$REV" ]] || die 'Image revision mismatch'; docker image inspect -f '{{.Id}}' "$TAG"; }
run_container(){ port_check; make_env; log 'Creating one RabbitMQ container'; docker run -d --name "$NAME" --hostname ai-rabbitmq --restart unless-stopped --label "ai.rabbitmq.single=$NAME" --label "ai.rabbitmq.single.revision=$REV" --stop-timeout 180 --memory "${LIMIT_MB}m" --memory-swap "${LIMIT_MB}m" --ulimit nofile=65536:65536 --log-opt max-size=10m --log-opt max-file=3 --env-file "$ROOT/container.env" -v "$ROOT/data:/data" -p "$BIND:$PORT:5672" "$IMAGE" >/dev/null; }
ctl(){ docker exec "$NAME" mqctl "$@"; }
wait_ready(){ local j state; for ((j=0;j<360;j++)); do state=$(docker inspect -f '{{.State.Status}} {{.RestartCount}} {{if .State.Health}}{{.State.Health.Status}}{{end}}' "$NAME" 2>/dev/null || true); if [[ $state == running*healthy && $state != *unhealthy ]]; then log 'RabbitMQ and Nginx healthy'; return; fi; if ((j%5==0)); then log "Startup $((j*2))s: $state"; docker logs --tail 8 "$NAME" >&2 || true; fi; if [[ $state == exited* || $state == dead* || $state =~ ^(running|restarting)\ ([3-9]|[0-9]{2,})\  ]]; then break; fi; sleep 2; done; docker logs --tail 60 "$NAME" >&2 || true; die 'Startup not verified; inspect logs; data retained'; }
stop_single(){ if exists; then owned; docker stop -t 180 "$NAME" >/dev/null; fi; }
image_current(){ [[ $(docker image inspect -f '{{index .Config.Labels "ai.rabbitmq.single.revision"}}' "$IMAGE" 2>/dev/null || true) == "$REV" ]]; }
container_current(){ [[ $(docker inspect -f '{{index .Config.Labels "ai.rabbitmq.single.revision"}}' "$NAME" 2>/dev/null || true) == "$REV" ]] && [[ $(docker inspect -f '{{len .HostConfig.PortBindings}} {{range (index .HostConfig.PortBindings "5672/tcp")}}{{.HostIp}}:{{.HostPort}}{{end}}' "$NAME" 2>/dev/null || true) == "1 $BIND:$PORT" ]]; }
start_existing(){ if exists; then owned; fi; if ! image_current || { exists && ! container_current; }; then log 'Previous image or port mapping detected; rebuilding with V3 EPMD checks'; repair; return; fi; if exists; then owned; if ! running; then check_ram "$(cat "$ROOT/data/desired")"; port_check; docker start "$NAME" >/dev/null; fi; else docker image inspect "$IMAGE" >/dev/null 2>&1 || die 'Image missing; use repair'; check_ram "$(cat "$ROOT/data/desired")"; port_check; run_container; fi; wait_ready; }
repair(){ if exists; then owned; fi; check_disk; local next new_limit; new_limit=$(budget); ((new_limit >= $(cat "$ROOT/data/desired")*768)) || die 'Host memory budget insufficient for persisted topology'; next=$(build_image); if exists; then local was_running=0; if running; then was_running=1; fi; stop_single; if ! (( $(mem) >= 384+$(cat "$ROOT/data/desired")*640 )); then if ((was_running)); then docker start "$NAME" >/dev/null || true; fi; die 'Insufficient available RAM after stopping; old container retained'; fi; docker rm "$NAME" >/dev/null; else check_ram "$(cat "$ROOT/data/desired")"; fi; IMAGE=$next; LIMIT_MB=$new_limit; save; run_container; wait_ready; ctl test; log 'Repair verified'; }
connection(){ cat <<EOF
Container: $NAME (one container)
AMQP publish + consume: <server-IP>:$PORT
Username: $APP_USER
Password: supplied password (password command)
Virtual host: ai
TLS: disabled; restrict port $PORT at host/cloud firewall
EPMD / Erlang distribution / management: not published to host
Bind: $BIND; Allowed CIDR: $ALLOW_CIDR
Container memory limit: $LIMIT_MB MiB
Topology desired: $(cat "$ROOT/data/desired"); active: $(cat "$ROOT/data/active" 2>/dev/null || echo pending)
Data: $ROOT/data
EOF
}
backup(){ local target size; size=$(du -sm "$ROOT/data" | awk '{print $1}'); (( $(disk "$ROOT")>=size+512 )) || die 'Insufficient backup space'; install -d -m 700 "$ROOT/backups"; target=$(mktemp -d "$ROOT/backups/cold-$(date +%Y%m%d-%H%M%S).XXXXXX"); local was=0; if running; then was=1; fi; stop_single; log 'Creating offline backup (includes credentials; root-only)'; if tar -C "$ROOT" -czf "$target/data.tar.gz" data state.env && gzip -t "$target/data.tar.gz"; then log "Backup: $target/data.tar.gz"; else log "Backup failed: $target"; if ((was)); then start_existing; fi; die 'Backup failed'; fi; if ((was)); then start_existing; fi; }
setup_docker
case $CMD in
 install)
  if [[ -f $STATE ]]; then load; [[ -z $RU || $RU == "$APP_USER" ]] || die 'Existing username differs'; [[ $PASS_SET == 0 || $RP == "$APP_PASSWORD" ]] || die 'Existing password differs'; [[ -z $RB || $RB == "$BIND" ]] || die 'Existing bind differs'; [[ -z $RC || $RC == "$ALLOW_CIDR" ]] || die 'Existing CIDR differs'; [[ -z $RQ || $RQ == "$AUTO_QPS" ]] || die 'Existing QPS differs'; [[ -z $RN ]] || die 'Use scale to change topology'; start_existing; connection; exit; fi
  ! exists || die 'Existing container without state'; [[ ! -e $ROOT/data ]] || die 'Existing data without state; refusing overwrite'; port_check; check_disk
  APP_USER=${RU:-ai}; valid_user "$APP_USER"; APP_PASSWORD=$RP; if ((PASS_SET==0)); then [[ -t 0 ]] || die 'Supply --password'; read -rsp 'RabbitMQ password: ' APP_PASSWORD; echo; fi; valid_pass "$APP_PASSWORD"
  BIND=${RB:-0.0.0.0}; ALLOW_CIDR=${RC:-0.0.0.0/0}; valid_ip "$BIND" || die 'Invalid bind IPv4'; valid_cidr "$ALLOW_CIDR" || die 'Invalid IPv4 CIDR'; AUTO_QPS=${RQ:-200}; [[ $AUTO_QPS =~ ^[1-9][0-9]{0,4}$ ]] || die 'QPS must be 1..99999'; AUTO_SCALE=0; LIMIT_MB=$(budget); n=${RN:-auto}; case $n in auto) AUTO_SCALE=1; n=1; if capacity3; then n=3; fi;; 1|3);; *) die 'Nodes must be auto|1|3';; esac; ((LIMIT_MB>=n*768)) || die 'Host RAM budget too small for requested topology'; check_ram "$n";
  if [[ $ALLOW_CIDR == 0.0.0.0/0 && $BIND != 127.0.0.1 ]]; then echo 'WARNING: AMQP without TLS; firewall restriction required.' >&2; fi
  MON_PASSWORD=$(hex); COOKIE=$(hex); IMAGE=$(build_image); install -d -m 700 "$ROOT/data"; printf '%s\n' "$n" > "$ROOT/data/desired"; save; log "Initial topology: $n broker(s)"; run_container; wait_ready; ctl test; connection;;
 *) load; case $CMD in
 status) docker ps -a --filter "name=^/${NAME}$"; if running; then owned; ctl status; fi;;
 logs) owned; docker logs --tail 100 "$NAME"; if running; then docker exec "$NAME" sh -c 'for f in /data/log*/boot.log /data/log*/broker.log; do [ -f "$f" ] || continue; echo "=== $f ==="; tail -30 "$f"; done'; fi;;
 test) owned; ctl test;; balance) owned; ctl balance;; connection) connection;; password) printf '%s\n' "$APP_PASSWORD";;
 start) start_existing;; stop) stop_single;; restart) stop_single; start_existing;; repair) repair; connection;; scale) owned; ctl scale "$RN";; backup) backup;;
 esac;;
esac
