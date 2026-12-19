#!/usr/bin/env bash
# PostgreSQL 17 + Pgpool-II, exactly one persistent Docker container.
# Java-compatible maintenance revision. PostgreSQL 17, existing PGDATA, stable port and credentials.
# Repair updates the existing container scripts; never reinitializes or deletes PGDATA.
set -Eeuo pipefail
shopt -s inherit_errexit
umask 077
ROOT=/opt/ai-pg-single
NAME=ai-pg-single
TAG=ai-pg-single:17
PORT=55432
OLD=/opt/ai-pg-cluster
STATE=$ROOT/state.env
CMD=install; REQ_USER=; REQ_PASS=; REQ_BIND=; REQ_CIDR=; REQ_READERS=; REQ_QPS=; PASS_SET=0; VECTOR_REQ=0
log(){ printf '[%s] %s\n' "$(date '+%F %T')" "$*"; }
die(){ printf 'ERROR: %s\n' "$*" >&2; exit 1; }
usage(){ cat <<'EOF'
Usage (root):
  bash deploy-postgresql.sh [install] --username ai [--password 'Example@2026'] [--bind 0.0.0.0] [--allow-cidr 192.168.1.0/24] [--readers auto|1|2|3|4] [--auto-qps 100] [--enable-vector]
  bash deploy-postgresql.sh migrate              # explicit offline cold copy of previous ai-pg-cluster; stop all application writers first
  bash deploy-postgresql.sh status|doctor|test|lag|connection|logs|start|stop|restart
  bash deploy-postgresql.sh repair               # backup, in-place script repair, planned restart, rollback on failure
  bash deploy-postgresql.sh scale auto|1|2|3|4   # hardware capacity; no shrink
  bash deploy-postgresql.sh backup|upgrade       # backup / same-major patch upgrade with downtime
  bash deploy-postgresql.sh enable-auto-upgrade|disable-auto-upgrade # opt-in weekly patch updates
  bash deploy-postgresql.sh retire-old          # removes only stopped old cluster containers, never volumes
  bash deploy-postgresql.sh vector-status      # pgvector extension status (alias --vector-status); enable at install with --enable-vector
Fixed external port 55432, database ai. IPv4 bind defaults to 0.0.0.0; restrict access to trusted networks.
--readers auto: one-time hardware-based allocation. Further scale is explicit maintenance only.
No automatic promotion, deletion of data, major upgrades, or cross-host HA. Strict remote_apply waits for every active standby.
EOF
}
[[ ${1:-} != -h && ${1:-} != --help ]] || { usage; exit 0; }
if [[ ${1:-} == --vector-status ]]; then CMD=vector-status; shift; fi
if [[ $# -gt 0 && $1 != --* ]]; then CMD=$1; shift; fi
case $CMD in
 install) while (($#)); do [[ $1 == --enable-vector ]] && { VECTOR_REQ=1; shift; continue; }; [[ $# -ge 2 ]] || die "Missing value for $1"; case $1 in --username) REQ_USER=$2;; --password) REQ_PASS=$2; PASS_SET=1;; --bind) REQ_BIND=$2;; --allow-cidr) REQ_CIDR=$2;; --readers) REQ_READERS=$2;; --auto-qps) REQ_QPS=$2;; *) die "Unknown argument: $1";; esac; shift 2; done;;
 scale) [[ $# == 1 ]] || die 'Use scale auto|1|2|3|4'; REQ_READERS=$1;;
 migrate|status|doctor|repair|test|lag|connection|logs|start|stop|restart|backup|upgrade|enable-auto-upgrade|disable-auto-upgrade|retire-old|vector-status) [[ $# == 0 ]] || die 'Unexpected arguments';;
 *) usage; die "Unknown command: $CMD";;
esac
[[ $EUID == 0 ]] || die 'Run with sudo or root'
install -d -m 700 "$ROOT"
exec 9>"$ROOT/host.lock"; flock -n 9 || die 'Another host deployment/maintenance operation is running'
trap 'rc=$?; printf "ERROR: operation failed at line %s (exit %s). Data retained. Check status/logs.\n" "$LINENO" "$rc" >&2; exit "$rc"' ERR
valid_ip(){ local a b c d x; [[ $1 =~ ^([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})$ ]] || return 1; IFS=. read -r a b c d <<< "$1"; for x in "$a" "$b" "$c" "$d"; do ((10#$x<=255)) || return 1; done; }
valid_cidr(){ [[ $1 == */* ]] && valid_ip "${1%/*}" && [[ ${1#*/} =~ ^([0-9]|[12][0-9]|3[012])$ ]]; }
valid_user(){ [[ $1 =~ ^[a-z][a-z0-9_]{0,30}$ && $1 != postgres && $1 != pg_* && $1 != ai_cluster_repl && $1 != ai_cluster_monitor ]] || die 'Invalid or reserved username'; }
valid_pass(){ [[ $1 =~ ^[A-Za-z0-9_@%+=.!-]{8,128}$ ]] || die 'Password: 8-128 ASCII characters from A-Z a-z 0-9 _ @ % + = . ! -'; }
valid_readers(){ [[ $1 == auto || $1 =~ ^[1-4]$ ]] || die 'Readers must be auto or 1..4'; }
valid_qps(){ [[ $1 =~ ^[1-9][0-9]{0,4}$ ]] || die 'Auto QPS must be 1..99999'; }
hex(){ od -An -N24 -tx1 /dev/urandom | tr -d ' \n'; }
mem(){ awk '/^MemAvailable:/ {print int($2/1024)}' /proc/meminfo; }
disk(){ df -Pm "$1" | awk 'NR==2 {print $4}'; }
integer(){ [[ $1 =~ ^[0-9]+$ ]] || die "Invalid integer measurement: $1"; }
setup_docker(){ if ! command -v docker >/dev/null; then . /etc/os-release; [[ ${ID:-} == ubuntu ]] || die 'Automatic Docker installation supports Ubuntu only'; apt-get update; DEBIAN_FRONTEND=noninteractive apt-get install -y docker.io; fi; docker info >/dev/null 2>&1 || { systemctl start docker; docker info >/dev/null; }; DOCKER_ROOT=$(docker info -f '{{.DockerRootDir}}'); [[ -d $DOCKER_ROOT ]] || die 'Local Docker required'; }
exists(){ docker container inspect "$1" >/dev/null 2>&1; }
running(){ [[ $(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null || true) == true ]]; }
owned(){ [[ $(docker inspect -f '{{index .Config.Labels "ai.pg.single"}}' "$NAME" 2>/dev/null) == "$NAME" ]] || die "Foreign container $NAME; refusing modification"; }
old_owned(){ [[ $(docker inspect -f '{{index .Config.Labels "ai.pg.cluster"}}' "$1" 2>/dev/null) == ai-pg-cluster ]] || die "Foreign old container: $1"; }
port_check(){ if ss -H -lnt 'sport = :55432' | grep -q .; then die 'Port 55432 is occupied. Use migrate for the previous ai-pg-cluster; no unrelated services will be stopped.'; fi; }
check_resources(){ local n=$1 extra=${2:-0} m d f need; m=$(mem); d=$(disk "$ROOT"); f=$(disk "$DOCKER_ROOT"); for x in "$m" "$d" "$f" "$n" "$extra"; do integer "$x"; done; need=$((3072+n*768+extra)); ((m>=256+(n+1)*384+192)) || die 'Insufficient available RAM; free resources before startup'; ((d>=need && f>=need)) || die "Need ${need} MiB free for image/data/staging"; }
save(){ local k; { for k in APP_USER APP_PASSWORD BIND ALLOW_CIDR AUTO_SCALE AUTO_QPS INITIAL_READERS REPL_PASSWORD MON_PASSWORD IMAGE VECTOR; do printf '%s=%q\n' "$k" "${!k}"; done; } > "$STATE.tmp"; mv "$STATE.tmp" "$STATE"; }
load(){ [[ -f $STATE ]] || die 'No single-container installation state'; source "$STATE"; }
make_env(){ { printf 'APP_USER=%s\nAPP_PASSWORD=%s\nALLOW_CIDR=%s\nREPL_PASSWORD=%s\nMON_PASSWORD=%s\nAUTO_SCALE=%s\nAUTO_QPS=%s\nVECTOR=%s\n' "$APP_USER" "$APP_PASSWORD" "$ALLOW_CIDR" "$REPL_PASSWORD" "$MON_PASSWORD" "$AUTO_SCALE" "$AUTO_QPS" "$VECTOR"; } > "$ROOT/container.env"; }
write_build(){ install -d -m 700 "$ROOT/build"; cat > "$ROOT/build/Dockerfile" <<'EOF'
FROM debian:trixie-slim
RUN printf '#!/bin/sh\nexit 101\n' > /usr/sbin/policy-rc.d && chmod +x /usr/sbin/policy-rc.d && apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends postgresql-common && sed -i 's/^#\?create_main_cluster.*/create_main_cluster = false/' /etc/postgresql-common/createcluster.conf && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends postgresql-17 postgresql-client-17 postgresql-17-pgvector pgpool2 gosu tini util-linux procps ca-certificates && rm -rf /var/lib/apt/lists/* && /usr/lib/postgresql/17/bin/postgres --version | grep -E 'PostgreSQL\) 17\.' && test -f /usr/share/postgresql/17/extension/vector.control
ENV PATH=/usr/lib/postgresql/17/bin:$PATH
COPY clusterctl supervisor /usr/local/bin/
RUN chmod 755 /usr/local/bin/clusterctl /usr/local/bin/supervisor && bash -n /usr/local/bin/clusterctl && bash -n /usr/local/bin/supervisor
EXPOSE 5432
STOPSIGNAL SIGTERM
HEALTHCHECK --interval=30s --timeout=10s --start-period=180s --retries=3 CMD test -f /data/ready && gosu postgres clusterctl health
ENTRYPOINT ["/usr/bin/tini","--","/usr/local/bin/supervisor"]
EOF
cat > "$ROOT/build/clusterctl" <<'AI_CLUSTERCTL_EOF'
#!/usr/bin/env bash
set -Eeuo pipefail
shopt -s inherit_errexit
umask 077
export PATH=/usr/lib/postgresql/17/bin:$PATH PGCONNECT_TIMEOUT=3 LC_ALL=C
D=/data; C=$D/conf; L=$D/logs; S=$D/sock; MAX=4
log(){ printf '[%s] %s\n' "$(date '+%F %T')" "$*" >&2; }
die(){ log "ERROR: $*"; exit 1; }
mkdir -p "$C" "$L" "$S"
[[ $(id -un) == postgres ]] || die 'clusterctl must run as postgres'
count(){ local n; n=$(cat "$D/readers" 2>/dev/null || echo 1); [[ $n =~ ^[1-4]$ ]] || die 'Invalid topology state'; printf '%s\n' "$n"; }
port(){ echo $((5433+$1)); }
dir(){ if [[ $1 == 0 ]]; then echo "$D/primary"; else echo "$D/read-$1"; fi; }
node(){ if [[ $1 == 0 ]]; then echo primary; else echo "reader$1"; fi; }
admin(){ local i=$1; shift; timeout 60 psql -X -h "$S" -p "$(port "$i")" -U postgres -d postgres -v ON_ERROR_STOP=1 "$@"; }
scalar(){ admin "$1" -Atqc "$2"; }
app(){ PGPASSWORD="$APP_PASSWORD" timeout 45 psql -X -h 127.0.0.1 -p 5432 -U "$APP_USER" -d ai -v ON_ERROR_STOP=1 "$@"; }
direct(){ local i=$1; shift; timeout 45 psql -X -h "$S" -p "$(port "$i")" -U postgres -d ai -v ON_ERROR_STOP=1 "$@"; }
wait_role(){ local i=$1 want=$2 j got; for ((j=0;j<120;j++)); do got=$(scalar "$i" 'SELECT pg_is_in_recovery()' 2>/dev/null || true); [[ $got == "$want" ]] && return 0; sleep 1; done; die "Node $(node "$i") did not reach role $want; inspect logs"; }
wait_stream(){ local i=$1 j got lsn; lsn=$(scalar 0 'SELECT pg_current_wal_lsn()'); for ((j=0;j<180;j++)); do got=$(scalar 0 "SELECT count(*) FROM pg_stat_replication WHERE application_name='$(node "$i")' AND state='streaming' AND replay_lsn >= '$lsn'::pg_lsn" 2>/dev/null || true); [[ $got == 1 ]] && return 0; sleep 1; done; die "Node $(node "$i") not caught up; data retained"; }
mem_mb(){ awk '/^MemAvailable:/ {print int($2/1024)}' /proc/meminfo; }
disk_mb(){ df -Pm "$D" | awk 'NR==2 {print $4}'; }
size_mb(){ du -sm "$D/primary" | awk '{print $1}'; }
int(){ [[ $1 =~ ^[0-9]+$ ]] || die "Non-integer capacity measurement: $1"; }
capacity(){ local cur=$1 m f z cpu n=$1; m=$(mem_mb); f=$(disk_mb); z=$(size_mb); cpu=$(nproc); for x in "$m" "$f" "$z" "$cpu"; do int "$x"; done
 while (( n<MAX && cpu>=2*(n+2) && m>=768+(n-cur+1)*512 && f>=2048+(n-cur+1)*(z+768) )); do n=$((n+1)); done; echo "$n"; }
check_extra(){ local num=$1 m f z; m=$(mem_mb); f=$(disk_mb); z=$(size_mb); for x in "$m" "$f" "$z"; do int "$x"; done; ((m>=512+num*512 && f>=1536+num*(z+768))) || die 'Insufficient available RAM or disk for expansion'; }
config(){ local i=$1 p; p=$(port "$i"); cat > "$C/node$i.conf.tmp" <<EOF
listen_addresses = '127.0.0.1'
port = $p
unix_socket_directories = '$S'
hba_file = '$C/pg_hba.conf'
shared_buffers = 64MB
work_mem = 2MB
maintenance_work_mem = 32MB
max_connections = 40
max_wal_senders = 10
max_replication_slots = 10
wal_level = replica
wal_keep_size = 256MB
max_wal_size = 512MB
min_wal_size = 80MB
hot_standby = on
password_encryption = 'scram-sha-256'
synchronous_commit = remote_apply
logging_collector = on
log_directory = '$L'
log_filename = 'node$i-%a.log'
log_rotation_age = 1d
log_rotation_size = 0
log_truncate_on_rotation = on
log_min_messages = warning
EOF
 if ((i==0)); then printf "include = '%s/sync.conf'\n" "$C" >> "$C/node$i.conf.tmp"; else printf "primary_conninfo = 'host=127.0.0.1 port=5433 user=ai_cluster_repl password=%s application_name=%s connect_timeout=5'\n" "$REPL_PASSWORD" "$(node "$i")" >> "$C/node$i.conf.tmp"; fi
 mv "$C/node$i.conf.tmp" "$C/node$i.conf"
}
write_sync(){ local n=$1 i names=; for ((i=1;i<=n;i++)); do names+="${names:+,}reader$i"; done; if ((n)); then printf "synchronous_standby_names = 'ANY %s (%s)'\n" "$n" "$names"; else printf "synchronous_standby_names = ''\n"; fi > "$C/sync.conf.tmp"; mv "$C/sync.conf.tmp" "$C/sync.conf"; }
set_sync(){ local n=$1 j got; write_sync "$n"; [[ $(scalar 0 'SELECT pg_reload_conf()') == t ]] || die 'Primary reload failed';
 for ((j=0;j<60;j++)); do got=$(scalar 0 "SELECT count(*) FROM pg_stat_replication WHERE state='streaming' AND sync_state IN ('sync','quorum')" 2>/dev/null || true); [[ $got == "$n" ]] && return 0; sleep 1; done; die 'Synchronous replica quorum not ready'; }
base_config(){ cat > "$C/pg_hba.conf" <<'EOF'
local all postgres peer
local all all reject
host all all 127.0.0.1/32 scram-sha-256
host replication ai_cluster_repl 127.0.0.1/32 scram-sha-256
EOF
}
start_db(){ local i=$1 path; path=$(dir "$i"); [[ -s $path/PG_VERSION && $(cat "$path/PG_VERSION") == 17 ]] || die "Missing/unsupported PGDATA: $path"; if ((i==0)); then [[ ! -e $path/standby.signal && ! -e $path/recovery.signal ]] || die 'Primary directory is a standby'; else [[ -f $path/standby.signal ]] || die 'Refusing to start a promoted node as reader'; fi
 config "$i"; if ! pg_ctl -D "$path" status >/dev/null 2>&1; then pg_ctl -D "$path" -l "$L/start-$i.log" -o "-c config_file=$C/node$i.conf" -w -t 90 start 9>&- >/dev/null; fi; if ((i==0)); then wait_role 0 f; else wait_role "$i" t; fi; }
stop_db(){ local i=$1 path; path=$(dir "$i"); if [[ -s $path/PG_VERSION ]] && pg_ctl -D "$path" status >/dev/null 2>&1; then pg_ctl -D "$path" -w -t 60 -m fast stop >/dev/null; fi; }
init_primary(){ local p=$D/primary; if [[ ! -s $p/PG_VERSION ]]; then [[ ! -e $p ]] || die 'Partial primary exists; refusing to overwrite'; local tmp; tmp=$(mktemp -d "$D/init-primary.XXXXXX"); initdb -D "$tmp" --username=postgres --auth-local=peer --auth-host=scram-sha-256 --encoding=UTF8 --locale=C.UTF-8 >/dev/null; mv "$tmp" "$p"; fi
 # Never replace an already provisioned database. Imported auto.conf is archived by host migration.
 start_db 0
 admin 0 -v "app=$APP_USER" -v "pw=$APP_PASSWORD" -v "rp=$REPL_PASSWORD" -v "mp=$MON_PASSWORD" <<'SQL'
SELECT format('CREATE ROLE %I LOGIN PASSWORD %L', :'app', :'pw') WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname=:'app') \gexec
SELECT format('CREATE ROLE ai_cluster_repl LOGIN REPLICATION PASSWORD %L', :'rp') WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname='ai_cluster_repl') \gexec
SELECT format('CREATE ROLE ai_cluster_monitor LOGIN PASSWORD %L', :'mp') WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname='ai_cluster_monitor') \gexec
GRANT pg_monitor TO ai_cluster_monitor;
SELECT format('CREATE DATABASE ai OWNER %I', :'app') WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname='ai') \gexec
SQL
 # pgvector ships in the image (postgresql-17-pgvector); the extension is opt-in via --enable-vector so existing clusters stay unchanged.
 if [[ ${VECTOR:-0} == 1 ]]; then direct 0 -c 'CREATE EXTENSION IF NOT EXISTS vector' >/dev/null || die 'pgvector extension creation failed'; fi
 PGPASSWORD="$APP_PASSWORD" timeout 15 psql -X -h 127.0.0.1 -p 5433 -U "$APP_USER" -d ai -Atqc 'SELECT 1' >/dev/null
}
ensure_reader(){ local i=$1 p tmp; p=$(dir "$i"); if [[ ! -s $p/PG_VERSION ]]; then [[ ! -e $p ]] || die "Partial reader directory $p retained"; tmp=$(mktemp -d "$D/clone-$i.XXXXXX"); log "Cloning reader $i into independent PGDATA"; PGPASSWORD="$REPL_PASSWORD" timeout 900 pg_basebackup -h 127.0.0.1 -p 5433 -U ai_cluster_repl -D "$tmp" -X stream -c fast --no-password; touch "$tmp/standby.signal"; mv "$tmp" "$p"; fi; start_db "$i"; wait_stream "$i"; }
pool_config(){ local n=$1 i weight; cat > "$C/pgpool.conf.tmp" <<EOF
listen_addresses = '0.0.0.0'
port = 5432
unix_socket_directories = '$S'
pcp_listen_addresses = ''
pcp_port = 9898
pcp_socket_dir = '$S'
pid_file_name = '$D/pgpool.pid'
logdir = '$L'
backend_clustering_mode = 'streaming_replication'
num_init_children = 16
reserved_connections = 1
max_pool = 1
child_life_time = 300
child_max_connections = 0
connection_life_time = 0
client_idle_limit = 0
authentication_timeout = 30
connect_timeout = 10000
connection_cache = on
load_balance_mode = on
statement_level_load_balance = on
disable_load_balance_on_write = 'transaction'
allow_sql_comments = off
enable_pool_hba = on
pool_passwd = '$C/pool_passwd'
allow_clear_text_frontend_auth = off
ssl = off
health_check_period = 10
health_check_timeout = 10
health_check_max_retries = 2
health_check_retry_delay = 2
health_check_user = 'ai_cluster_monitor'
health_check_password = '$MON_PASSWORD'
health_check_database = 'postgres'
sr_check_period = 5
sr_check_user = 'ai_cluster_monitor'
sr_check_password = '$MON_PASSWORD'
sr_check_database = 'postgres'
delay_threshold = 1048576
failover_on_backend_error = off
auto_failback = on
auto_failback_interval = 30
failover_command = ''
follow_primary_command = ''
use_watchdog = off
search_primary_node_timeout = 30
EOF
 for ((i=0;i<=n;i++)); do weight=1; ((i!=0)) || weight=0; cat >> "$C/pgpool.conf.tmp" <<EOF
backend_hostname$i = '127.0.0.1'
backend_port$i = $(port "$i")
backend_weight$i = $weight
backend_flag$i = 'ALLOW_TO_FAILOVER'
backend_application_name$i = '$(node "$i")'
EOF
 done
 mv "$C/pgpool.conf.tmp" "$C/pgpool.conf"
 printf 'host ai %s 127.0.0.1/32 scram-sha-256\nhost ai %s %s scram-sha-256\n' "$APP_USER" "$APP_USER" "$ALLOW_CIDR" > "$C/pool_hba.conf"
 printf '%s:TEXT%s\n' "$APP_USER" "$APP_PASSWORD" > "$C/pool_passwd"; : > "$C/pcp.conf"
}
pool_running(){ local p comm; p=$(tr -d '\000' 2>/dev/null < "$D/pgpool.pid") || return 1; [[ $p =~ ^[0-9]+$ ]] && kill -0 "$p" 2>/dev/null || return 1; comm=$(tr -d '\000' 2>/dev/null < "/proc/$p/comm") || return 1; [[ $comm == pgpool* ]]; }
pool_stop(){ if pool_running; then timeout 30 pgpool -f "$C/pgpool.conf" -m fast stop >/dev/null 2>&1 || return 1; local j; for ((j=0;j<30;j++)); do pool_running || return 0; sleep 1; done; return 1; fi; }
pool_start(){ local n=$1 j; pool_running && die 'Proxy already running'; pool_config "$n"; rm -f "$D/pgpool.pid"; # PID file verified stale above; topology restored from durable count
 # -D discards only Pgpool's transient backend status, never PostgreSQL data.
 pgpool -n -D -f "$C/pgpool.conf" -a "$C/pool_hba.conf" -F "$C/pcp.conf" 9>&- >> "$L/pgpool.log" 2>&1 &
 for ((j=0;j<60;j++)); do if app -Atqc 'SELECT 1' >/dev/null 2>&1; then return 0; fi; sleep 1; done; tail -30 "$L/pgpool.log" >&2 || true; die 'Pgpool not ready'; }
verify(){ local n=$1 token i got before after a b j; token=$(od -An -N12 -tx1 /dev/urandom | tr -d ' \n'); log 'Testing DDL, DML, all-node replay and proxy read routing';
 app -c 'CREATE TABLE IF NOT EXISTS public.ai_cluster_probe (token text PRIMARY KEY, val integer NOT NULL)' >/dev/null
 app -c "INSERT INTO public.ai_cluster_probe VALUES ('$token',1)" >/dev/null
 app -c "UPDATE public.ai_cluster_probe SET val=2 WHERE token='$token'" >/dev/null
 # Extended transaction with a write followed by a read must see its own write.
 local tx
 tx=$(app -Atq <<SQL
BEGIN;
UPDATE public.ai_cluster_probe SET val=3 WHERE token='$token';
SELECT val FROM public.ai_cluster_probe WHERE token='$token';
UPDATE public.ai_cluster_probe SET val=2 WHERE token='$token';
COMMIT;
SQL
 )
 [[ $tx == 3 ]] || die 'Transaction read-after-write verification failed' 
 for ((i=0;i<=n;i++)); do got=$(direct "$i" -Atqc "SELECT val FROM public.ai_cluster_probe WHERE token='$token'"); [[ $got == 2 ]] || die "Node $i data mismatch"; done
 before=$(app -Atqc 'SHOW POOL_NODES'); for ((j=0;j<60;j++)); do [[ $(app -Atqc "SELECT val FROM public.ai_cluster_probe WHERE token='$token'") == 2 ]] || die 'Read mismatch'; done; after=$(app -Atqc 'SHOW POOL_NODES');
 for ((i=1;i<=n;i++)); do b=$(awk -F'|' -v id="$i" '$1==id {print $9}' <<< "$before"); a=$(awk -F'|' -v id="$i" '$1==id {print $9}' <<< "$after"); int "$a"; int "$b"; ((a>b)) || die "No SELECT observed on reader $i"; log "Reader $i: $((a-b)) SELECTs"; done
 app -c "DELETE FROM public.ai_cluster_probe WHERE token='$token'" >/dev/null; for ((i=0;i<=n;i++)); do [[ $(direct "$i" -Atqc "SELECT count(*) FROM public.ai_cluster_probe WHERE token='$token'") == 0 ]] || die "Delete not replayed on node $i"; done; app -c 'SHOW POOL_NODES'; log 'PASS: read/write routing and replay verified'; }
save_count(){ printf '%s\n' "$1" > "$D/readers.tmp"; mv "$D/readers.tmp" "$D/readers"; }
boot(){ local n i; n=$(count); base_config; write_sync 0; init_primary; for ((i=1;i<=n;i++)); do ensure_reader "$i"; done; set_sync "$n"; pool_start "$n"; verify "$n"; save_count "$n"; }
scale(){
 SCALE_OLD=$(count); SCALE_TARGET=$1; SCALE_COMMITTED=0; SCALE_TOUCHED=0
 [[ $SCALE_TARGET != auto ]] || SCALE_TARGET=$(capacity "$SCALE_OLD")
 [[ $SCALE_TARGET =~ ^[1-4]$ ]] || die 'Scale target must be 1..4 or auto'
 ((SCALE_TARGET>=SCALE_OLD)) || die 'Shrinking disabled'
 if ((SCALE_TARGET==SCALE_OLD)); then log "Reader count unchanged: $SCALE_OLD"; return; fi
 check_extra "$((SCALE_TARGET-SCALE_OLD))"; pool_running || die 'Proxy is not running'
 # Globals are intentional: bash EXIT traps cannot reliably see a function's locals.
 rollback_scale(){ local rc=$? j; trap - EXIT; if ((SCALE_COMMITTED==0 && SCALE_TOUCHED==1)); then
  set +e; log 'Expansion failed; restoring previous topology, retaining all PGDATA'
  if ! pool_stop; then log 'Proxy would not stop; leaving all database processes/data intact; restart to restore committed topology'; exit "$rc"; fi
  # A subshell keeps a failed restoration from suppressing the original exit status.
  if ( set -e; set_sync "$SCALE_OLD" ); then
   for ((j=SCALE_OLD+1;j<=SCALE_TARGET;j++)); do stop_db "$j"; done
   if ! pool_running; then ( set -e; pool_start "$SCALE_OLD" ) || log 'Proxy rollback failed; restart cluster to recover committed topology'; fi
  else log 'Sync rollback failed; proxy stays stopped; inspect logs and restart'; fi
 fi; exit "$rc"; }
 trap rollback_scale EXIT; SCALE_TOUCHED=1
 local i
 for ((i=SCALE_OLD+1;i<=SCALE_TARGET;i++)); do ensure_reader "$i"; done
 pool_stop; for ((i=1;i<=SCALE_TARGET;i++)); do wait_stream "$i"; done
 set_sync "$SCALE_TARGET"; pool_start "$SCALE_TARGET"; verify "$SCALE_TARGET"; save_count "$SCALE_TARGET"
 SCALE_COMMITTED=1; trap - EXIT; log "Expanded from $SCALE_OLD to $SCALE_TARGET readers"
}
shutdown(){ pool_stop || log 'Proxy stop incomplete'; stop_db 0 || log 'Primary stop incomplete'; local i; for ((i=1;i<=MAX;i++)); do stop_db "$i" || log "Reader $i stop incomplete"; done; }
process_health(){ local n i; n=$(count); pool_running || return 1; for ((i=0;i<=n;i++)); do pg_ctl -D "$(dir "$i")" status >/dev/null 2>&1 || return 1; done; }
# Readiness checks real authenticated SQL, never used by supervisor to restart on client saturation.
health(){ process_health || return 1; [[ $(timeout 3 psql -X -h "$S" -p 5433 -U postgres -d ai -Atqc 'SELECT 1' 2>/dev/null) == 1 ]] || return 1; [[ $(PGPASSWORD="$APP_PASSWORD" timeout 5 psql -X -h 127.0.0.1 -p 5432 -U "$APP_USER" -d ai -Atqc 'SELECT 1' 2>/dev/null) == 1 ]]; }
doctor(){ local i n failed=0; n=$(count); printf 'UTC: '; date -u '+%F %T'; printf '=== process health ===\n'; process_health && echo OK || { echo FAIL; failed=1; }; printf '=== direct backend SQL ===\n'; for ((i=0;i<=n;i++)); do printf '%s: ' "$(node "$i")"; timeout 8 psql -X -h "$S" -p "$(port "$i")" -U postgres -d ai -Atqc 'SELECT pg_is_in_recovery(),1' || failed=1; done; printf '=== Pgpool authenticated SQL ===\n'; app -c 'SHOW transaction_isolation; SELECT 1;' || failed=1; printf '=== Pgpool nodes ===\n'; app -c 'SHOW POOL_NODES' || failed=1; printf '=== Pgpool capacity / status (no secrets) ===\n'; app -Atqc 'SHOW POOL_STATUS' | awk -F'|' '$1 ~ /^(num_init_children|max_pool|reserved_connections|process_management_mode|client_idle_limit|connection_life_time|child_life_time|authentication_timeout|connect_timeout|health_check_period|health_check_timeout|load_balance_mode|statement_level_load_balance)$/ {print $1 "=" $2}' || failed=1; app -c 'SHOW POOL_PROCESSES' || failed=1; return "$failed"; }
# Repair validates live effective settings, not just the generated file.
verify_config(){ local n i; n=$(count); app -Atqc 'SHOW POOL_STATUS' | awk -F'|' '$1=="num_init_children" && $2==16 {a=1} $1=="max_pool" && $2==1 {b=1} $1=="reserved_connections" && $2==1 {c=1} END {exit !(a&&b&&c)}' || die 'Effective Pgpool capacity does not match Java profile'; for ((i=0;i<=n;i++)); do [[ $(scalar "$i" 'SHOW max_connections') == 40 ]] || die "Unexpected max_connections on $(node "$i")"; done; log 'Live Pgpool and backend connection capacity verified'; }
# Lock serializes boot, test, scale, shutdown. Lightweight health/metrics calls can run alongside reads.
case ${1:-} in process-health) exec 8>"$D/cluster.lock"; if ! flock -s -n 8; then exit 0; fi; process_health; exit;; health) exec 8>"$D/cluster.lock"; flock -s -n 8 || exit 1; health; exit;; doctor) doctor; exit;; verify-config) verify_config; exit;; metrics) app -Atqc 'SHOW POOL_NODES' | awk -F'|' '$1 ~ /^[1-4]$/ && $9 ~ /^[0-9]+$/ {s+=$9} END {printf "%.0f\n",s+0}'; exit;; esac
exec 9>"$D/cluster.lock"; flock -w 120 9 || die 'Another cluster operation is running'
case ${1:-} in boot) boot;; scale) scale "${2:-auto}";; test) verify "$(count)";; status) app -c 'SHOW POOL_NODES';; lag) admin 0 -c 'SELECT application_name,state,sync_state,pg_wal_lsn_diff(pg_current_wal_lsn(),replay_lsn) AS replay_lag_bytes,replay_lag FROM pg_stat_replication ORDER BY 1';; vector-install) direct 0 -c 'CREATE EXTENSION IF NOT EXISTS vector' >/dev/null || die 'pgvector extension creation failed';; vector-status) v=$(direct 0 -Atqc "SELECT extversion FROM pg_extension WHERE extname='vector'" 2>/dev/null || true); if [[ -n $v ]]; then printf 'pgvector: enabled (extension %s)\n' "$v"; exit 0; else printf 'pgvector: enabled but extension missing in database ai\n' >&2; exit 1; fi;; shutdown) shutdown;; backup) timeout 900 pg_dumpall -h "$S" -p 5433 -U postgres;; *) die 'Unknown internal command';; esac
AI_CLUSTERCTL_EOF
cat > "$ROOT/build/supervisor" <<'AI_SUPERVISOR_EOF'
#!/usr/bin/env bash
set -Eeuo pipefail
shopt -s inherit_errexit
umask 077
export PATH=/usr/lib/postgresql/17/bin:$PATH LC_ALL=C
# root only prepares ownership, never runs PostgreSQL as root.
if [[ $(id -u) == 0 ]]; then
 mkdir -p /data
 if [[ -f /data/.imported ]]; then chown -R postgres:postgres /data; rm -f /data/.imported; else chown postgres:postgres /data; fi
 exec gosu postgres "$0" "$@"
fi
stop(){ trap - TERM INT; clusterctl shutdown || true; exit 0; }
trap stop TERM INT
# On startup old processes cannot exist. Validate cold import before making changes.
if [[ -f /data/.cold-copy ]]; then
 pg_controldata /data/primary | grep -Eq 'Database cluster state:[[:space:]]+shut down$' || { echo 'Imported cluster was not shut down cleanly' >&2; exit 1; }
 rm /data/.cold-copy
fi
rm -f /data/ready
clusterctl boot
# Health file is only advisory; actual Docker HEALTHCHECK queries all PIDs and proxy.
touch /data/ready
bad=0
while :; do
 sleep 10 & wait $! || true
 # Only actual process disappearance can trigger restart. SQL congestion is not a restart condition.
 if ! clusterctl process-health; then
  bad=$((bad+1)); if ((bad>=3)); then echo 'Node process unavailable; restarting whole container (no promotion)' >&2; clusterctl shutdown || true; exit 1; fi
 else bad=0; fi
 # Topology changes require explicit scale maintenance; never interrupt JDBC clients automatically.
done
AI_SUPERVISOR_EOF
chmod 755 "$ROOT/build/clusterctl" "$ROOT/build/supervisor"
bash -n "$ROOT/build/clusterctl"; bash -n "$ROOT/build/supervisor"
}
build_image(){ write_build; docker build --pull "$@" -t "$TAG" "$ROOT/build" >&2 && docker image inspect -f '{{.Id}}' "$TAG"; }
run_container(){ local publish=$1; [[ ! -e $ROOT/data/ready ]] || rm -f "$ROOT/data/ready"; make_env; write_build; local args=(--name "$NAME" --restart unless-stopped --label "ai.pg.single=$NAME" --shm-size 128m --log-opt max-size=10m --log-opt max-file=3 --stop-timeout 120 --env-file "$ROOT/container.env" -v "$ROOT/data:/data"); if [[ $publish == yes ]]; then port_check; args+=(-p "$BIND:$PORT:5432"); fi
 # Avoid recreating from an older base image that lacks an extension enabled in the persistent database.
 if [[ ${VECTOR:-0} == 1 ]]; then docker run --rm --entrypoint /usr/bin/test "$IMAGE" -f /usr/share/postgresql/17/extension/vector.control || die 'Existing image lacks pgvector; use an explicitly prepared compatible image/upgrade before recreation'; fi
 docker create "${args[@]}" "$IMAGE" >/dev/null
 docker cp "$ROOT/build/clusterctl" "$NAME:/usr/local/bin/clusterctl"
 docker cp "$ROOT/build/supervisor" "$NAME:/usr/local/bin/supervisor"
 docker start "$NAME" >/dev/null
}
ctl(){ docker exec -u postgres "$NAME" clusterctl "$@"; }
wait_ready(){ local i; for ((i=0;i<240;i++)); do if ! running "$NAME"; then docker logs --tail 60 "$NAME" >&2 || true; die 'Container stopped during initialization'; fi; if [[ -f $ROOT/data/ready ]] && ctl health >/dev/null 2>&1; then return 0; fi; sleep 2; done; docker logs --tail 80 "$NAME" >&2 || true; die 'Timed out waiting for verified cluster; data retained'; }
stop_single(){ if exists "$NAME"; then owned; if running "$NAME"; then docker stop -t 120 "$NAME" >/dev/null; fi; fi; }
remove_single(){ if exists "$NAME"; then owned; stop_single; docker rm "$NAME" >/dev/null; fi; }
connection(){ cat <<EOF
JDBC local:  jdbc:postgresql://127.0.0.1:$PORT/ai
JDBC remote: jdbc:postgresql://<Ubuntu-IP>:$PORT/ai
Username:    $APP_USER
Password:    your supplied password (root-only state file $STATE)
Bind:        $BIND
Allowed CIDR: $ALLOW_CIDR
Driver:      org.postgresql.Driver
Java Hikari: maximumPoolSize=8, minimumIdle=2, connectionTimeout=30000, validationTimeout=10000
Pgpool:      16 children, 1 reserved (15 normal clients); max_pool=1; backend max_connections=40
Security:    frontend TLS remains off; use a trusted private network or verified SSH tunnel for remote traffic.
Container:   $NAME (one persistent runtime container)
EOF
}
check_request(){ [[ -z $REQ_USER || $REQ_USER == "$APP_USER" ]] || die 'Existing username differs'; [[ $PASS_SET == 0 || $REQ_PASS == "$APP_PASSWORD" ]] || die 'Existing password differs'; [[ -z $REQ_BIND || $REQ_BIND == "$BIND" ]] || die 'Existing bind differs'; [[ -z $REQ_CIDR || $REQ_CIDR == "$ALLOW_CIDR" ]] || die 'Existing CIDR differs'; [[ -z $REQ_QPS || $REQ_QPS == "$AUTO_QPS" ]] || die 'Existing auto-QPS differs'; }
initialize(){ install -d -m 700 "$ROOT/data"; printf '%s\n' "$INITIAL_READERS" > "$ROOT/data/readers"; # first-start chown includes the root-owned topology file
 touch "$ROOT/data/.imported"; }
start_existing(){ if exists "$NAME"; then owned; if ! running "$NAME"; then port_check; rm -f "$ROOT/data/ready"; docker start "$NAME" >/dev/null; fi; else run_container yes; fi; wait_ready; }
backup(){ local file d; d=$(disk "$ROOT"); ((d>=1024)) || die 'Insufficient backup disk space'; install -d -m 700 "$ROOT/backups"; file=$(mktemp "$ROOT/backups/cluster-$(date +%Y%m%d-%H%M%S).XXXXXX.sql.gz"); if ctl backup | gzip -c > "$file" && gzip -t "$file"; then log "Logical backup: $file"; else mv "$file" "$file.partial"; die 'Backup failed; upgrade not started'; fi; }
upgrade(){ local next old=$IMAGE; running "$NAME" || die 'Start the cluster before upgrade'; (( $(disk "$DOCKER_ROOT") >= 2048 )) || die 'Low disk space for update'; next=$(build_image --no-cache); [[ $next == sha256:* ]] || die 'Image build failed'; if [[ $next == "$old" ]]; then log 'Already up to date'; return; fi; backup; log 'Same PostgreSQL major version update; planned downtime'; remove_single; IMAGE=$next; save; run_container yes; wait_ready; ctl test; log 'Upgrade verified'; }
repair(){ (
 owned; running "$NAME" || die 'Start the existing cluster before repair';
 [[ $(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/data"}}{{.Source}}{{end}}{{end}}' "$NAME") == "$ROOT/data" ]] || die 'Existing /data mount mismatch; refusing repair';
 [[ -s $ROOT/data/primary/PG_VERSION && $(cat "$ROOT/data/primary/PG_VERSION") == 17 ]] || die 'Unexpected existing PGDATA';
 local stamp saved oldvector phase=0; stamp=$(date -u +%Y%m%dT%H%M%SZ); install -d -m 700 "$ROOT/repair-backups"; saved=$(mktemp -d "$ROOT/repair-backups/$stamp.XXXXXX");
 # Recover the actual vector state (older installations may have enabled it manually).
 oldvector=$(docker exec -u postgres "$NAME" psql -X -h /data/sock -p 5433 -U postgres -d ai -Atqc "SELECT count(*) FROM pg_extension WHERE extname='vector'"); [[ $oldvector == 0 || $oldvector == 1 ]] || die 'Unable to establish existing vector state';
 cp -p "$STATE" "$saved/state.env"; [[ ! -f $ROOT/container.env ]] || cp -p "$ROOT/container.env" "$saved/container.env"; [[ ! -f $ROOT/maintenance.sh ]] || cp -p "$ROOT/maintenance.sh" "$saved/maintenance.sh";
 docker cp "$NAME:/usr/local/bin/clusterctl" "$saved/clusterctl"; docker cp "$NAME:/usr/local/bin/supervisor" "$saved/supervisor"; chmod 755 "$saved/clusterctl" "$saved/supervisor";
 write_build; log 'Backing up existing database before planned restart. Stop application writers and close clients before repair.'; backup;
 rollback_repair(){ local rc=$?; trap - EXIT; if ((phase==1)); then set +e; log 'Repair failed; restoring previous scripts on the same container and keeping all database data';
  if running "$NAME"; then docker stop -t 120 "$NAME" >/dev/null || { log 'Cannot stop container for rollback; use saved scripts manually'; exit "$rc"; }; fi
  if docker cp "$saved/clusterctl" "$NAME:/usr/local/bin/clusterctl" && docker cp "$saved/supervisor" "$NAME:/usr/local/bin/supervisor" && cp -p "$saved/state.env" "$STATE"; then
   [[ ! -f $saved/container.env ]] || cp -p "$saved/container.env" "$ROOT/container.env"; [[ ! -f $saved/maintenance.sh ]] || cp -p "$saved/maintenance.sh" "$ROOT/maintenance.sh"; rm -f "$ROOT/data/ready"; docker start "$NAME" >/dev/null && (set -e; wait_ready) || log 'Rollback start/readiness failed; inspect logs; PGDATA retained';
  else log 'Rollback script restore failed; backup retained'; fi
 fi; exit "$rc"; }
 trap rollback_repair EXIT; trap 'exit 130' INT; trap 'exit 143' TERM;
 phase=1; docker stop -t 120 "$NAME" >/dev/null; running "$NAME" && die 'Container still running';
 docker cp "$ROOT/build/clusterctl" "$NAME:/usr/local/bin/clusterctl"; docker cp "$ROOT/build/supervisor" "$NAME:/usr/local/bin/supervisor";
 rm -f "$ROOT/data/ready"; docker start "$NAME" >/dev/null; wait_ready;
 ctl verify-config; ctl doctor; ctl test;
 if [[ $oldvector == 1 ]]; then [[ $(docker exec -u postgres "$NAME" psql -X -h /data/sock -p 5433 -U postgres -d ai -Atqc "SELECT count(*) FROM pg_extension WHERE extname='vector'") == 1 ]] || die 'Previously enabled pgvector is not visible'; fi
 AUTO_SCALE=0; if [[ $oldvector == 1 ]]; then VECTOR=1; fi; save; make_env;
 if [[ -f $saved/maintenance.sh ]]; then install -m 700 "$(realpath "$0")" "$ROOT/maintenance.sh.tmp"; mv "$ROOT/maintenance.sh.tmp" "$ROOT/maintenance.sh"; fi;
 phase=2; trap - EXIT INT TERM; log "Repair verified; original scripts and state retained at $saved"; connection;
); }

# Old layout is recognized by exact container names and ownership labels. No volume deletion.
old_names(){ echo ai-pg-cluster-pool; echo ai-pg-cluster-primary; local i; for ((i=1;i<=4;i++)); do printf 'ai-pg-cluster-read-%02d\n' "$i"; done; }
migrate(){
 [[ ! -f $STATE && ! -e $ROOT/data ]] || die 'Single-container state already exists; refusing to overwrite; inspect retained data'
 if exists "$NAME"; then die 'Single-container name already exists; refusing migration'; fi;
 [[ -f $OLD/state.env ]] || die 'Old cluster state not found';
 local n oldvol sourcepath size image_new; MIG_STAGE=0; MIG_TIMER_ENABLED=0; MIG_TIMER_ACTIVE=0; MIG_ACTIVE=()
 # The previous script wrote this root-only trusted state file.
 source "$OLD/state.env"
 APP_USER=$USER_NAME; APP_PASSWORD=$USER_PASS; REPL_PASSWORD=$REPL_PASS; MON_PASSWORD=$MON_PASS; AUTO_SCALE=0; AUTO_QPS=100; INITIAL_READERS=1; VECTOR=0
 valid_user "$APP_USER"; valid_pass "$APP_PASSWORD"; valid_ip "$BIND" || die 'Invalid old bind'; valid_cidr "$ALLOW_CIDR" || die 'Invalid old CIDR'
 [[ $REPL_PASSWORD =~ ^[a-f0-9]+$ && $MON_PASSWORD =~ ^[a-f0-9]+$ ]] || die 'Unexpected old internal credential format'
 for n in $(old_names); do if exists "$n"; then old_owned "$n"; if running "$n"; then MIG_ACTIVE+=("$n"); fi; fi; done
 running ai-pg-cluster-primary && running ai-pg-cluster-pool || die 'Old primary and proxy must be running for a verified migration'
 oldvol=ai-pg-cluster-primary-data; [[ $(docker volume inspect -f '{{index .Labels "ai.pg.cluster"}}' "$oldvol") == ai-pg-cluster ]] || die 'Old primary volume ownership mismatch';
 [[ $(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/var/lib/postgresql/data"}}{{.Name}}{{end}}{{end}}' ai-pg-cluster-primary) == "$oldvol" ]] || die 'Old primary mount mismatch'
 sourcepath=$(docker volume inspect -f '{{.Mountpoint}}' "$oldvol")/pgdata
 [[ -f $sourcepath/PG_VERSION && $(cat "$sourcepath/PG_VERSION") == 17 ]] || die 'Only original PostgreSQL 17 layout supported'
 [[ ! -L $sourcepath/pg_wal && -z $(find "$sourcepath/pg_tblspc" -mindepth 1 -maxdepth 1 -print -quit) ]] || die 'External WAL or tablespaces require manual migration'
 size=$(du -sm "$sourcepath" | awk '{print $1}'); integer "$size"; (( $(disk "$ROOT") >= 3840+size*2 && $(disk "$DOCKER_ROOT") >= 3840+size*2 )) || die 'Not enough disk for a separate cold copy and reader'
 # Build before interrupting old service. Redirect build output away from captured ID.
 image_new=$(build_image); IMAGE=$image_new
 log 'Migration requires all applications to stop writes. The old proxy is stopped before the cold copy.'
 if command -v systemctl >/dev/null; then if systemctl is-enabled --quiet ai-pg-cluster-maintenance.timer; then MIG_TIMER_ENABLED=1; fi; if systemctl is-active --quiet ai-pg-cluster-maintenance.timer; then MIG_TIMER_ACTIVE=1; fi; if systemctl is-active --quiet ai-pg-cluster-maintenance.service; then die 'Old maintenance is running; retry after it finishes'; fi; systemctl disable --now ai-pg-cluster-maintenance.timer >/dev/null 2>&1 || true; fi
 rollback_migration(){ local rc=$? j; trap - EXIT; if ((MIG_STAGE<2)); then set +e; log 'Migration failed before public cutover; restoring old containers; partial new data retained'; remove_single; for j in ai-pg-cluster-primary ai-pg-cluster-read-01 ai-pg-cluster-read-02 ai-pg-cluster-read-03 ai-pg-cluster-read-04 ai-pg-cluster-pool; do if [[ " ${MIG_ACTIVE[*]} " == *" $j "* ]]; then docker start "$j" >/dev/null; fi; done; if ((MIG_TIMER_ENABLED)); then systemctl enable ai-pg-cluster-maintenance.timer >/dev/null 2>&1; fi; if ((MIG_TIMER_ACTIVE)); then systemctl start ai-pg-cluster-maintenance.timer >/dev/null 2>&1; fi; else log 'Cutover was attempted; old cluster remains stopped to avoid divergent writes. Inspect the new cluster and backup before any rollback.'; fi; exit "$rc"; }
 trap rollback_migration EXIT
 trap 'exit 130' INT; trap 'exit 143' TERM
 for n in $(old_names); do if running "$n"; then docker stop -t 120 "$n" >/dev/null; fi; done
 check_resources 1 "$((size*2))"; port_check; initialize; cp -a "$sourcepath" "$ROOT/data/primary"; touch "$ROOT/data/.cold-copy"
 # Preserve the old ALTER SYSTEM file as an archive; new config uses its own ports and sync names.
 if [[ -f $ROOT/data/primary/postgresql.auto.conf ]]; then cp -a "$ROOT/data/primary/postgresql.auto.conf" "$ROOT/data/imported-postgresql.auto.conf"; printf '# Managed by single-container configuration\n' > "$ROOT/data/primary/postgresql.auto.conf"; fi
 save; run_container no; wait_ready; ctl test; MIG_STAGE=1
 # No public port was exposed while verifying copied data. Old volumes are unchanged.
 remove_single; MIG_STAGE=2; run_container yes; wait_ready; ctl test; touch "$ROOT/migration-complete"; trap - EXIT INT TERM; log 'Migration verified. Old containers remain stopped and their volumes retained.'; connection
}
setup_docker
case $CMD in
 install)
  if [[ -f $STATE ]]; then load; check_request; if [[ ${VECTOR_REQ:-0} == 1 && ${VECTOR:-0} != 1 ]]; then VECTOR=1; save; fi; if running "$NAME"; then owned; wait_ready; log 'Existing cluster already running; no reinstall/restart'; else start_existing; fi; if [[ ${VECTOR_REQ:-0} == 1 ]]; then owned; ctl vector-install; fi; if [[ $REQ_READERS == auto ]]; then ctl scale auto; elif [[ -n $REQ_READERS ]]; then ctl scale "$REQ_READERS"; fi; connection; exit 0; fi
  exists "$NAME" && die 'Container exists without state; refusing overwrite'; [[ ! -e $ROOT/data ]] || die 'Existing data directory without state; refusing overwrite'; port_check
  APP_USER=${REQ_USER:-ai}; valid_user "$APP_USER"; APP_PASSWORD=$REQ_PASS; if ((PASS_SET==0)); then [[ -t 0 ]] || die 'Supply --password for noninteractive install'; read -rsp 'Database password: ' APP_PASSWORD; echo; fi; valid_pass "$APP_PASSWORD"
  BIND=${REQ_BIND:-0.0.0.0}; ALLOW_CIDR=${REQ_CIDR:-0.0.0.0/0}; valid_ip "$BIND" || die 'Invalid IPv4 bind'; valid_cidr "$ALLOW_CIDR" || die 'Invalid IPv4 CIDR'; AUTO_QPS=${REQ_QPS:-100}; valid_qps "$AUTO_QPS"
  r=${REQ_READERS:-auto}; valid_readers "$r"; AUTO_SCALE=0; INITIAL_READERS=$r; if [[ $r == auto ]]; then INITIAL_READERS=1; fi
  check_resources "$INITIAL_READERS"; REPL_PASSWORD=$(hex); MON_PASSWORD=$(hex); VECTOR=0; ((VECTOR_REQ)) && VECTOR=1; IMAGE=$(build_image); initialize; save; run_container yes; wait_ready; if [[ $r == auto ]]; then ctl scale auto; fi; connection;;
 migrate) migrate;;
 retire-old) load; [[ -f $ROOT/migration-complete ]] || die 'No verified migration marker; old containers retained'; owned; running "$NAME" || die 'New cluster not running'; ctl test; for n in $(old_names); do if exists "$n"; then old_owned "$n"; running "$n" && die "Old container $n is running; refusing removal"; fi; done; for n in $(old_names); do if exists "$n"; then docker rm "$n" >/dev/null; fi; done; log 'Stopped old containers removed; all old database volumes retained';;
 vector-status) [[ -f $STATE ]] || { printf 'pgvector: disabled (no installation state)\n'; exit 0; }; load; owned; running "$NAME" || die 'Cluster not running'; ctl vector-status;;
 *) load; case $CMD in
  status) docker ps -a --filter "name=^/${NAME}$"; if running "$NAME"; then ctl status; fi;;
  doctor|test|lag) owned; ctl "$CMD";;
  repair) repair;;
  logs) owned; docker logs --tail 100 "$NAME"; if running "$NAME"; then docker exec -u postgres "$NAME" sh -c 'for f in /data/logs/*.log; do [ -f "$f" ] || continue; echo "=== $f ==="; tail -25 "$f"; done'; fi;;
  connection) connection;;
  scale) valid_readers "$REQ_READERS"; owned; ctl scale "$REQ_READERS";;
  stop) stop_single;;
  start) start_existing;;
  restart) stop_single; start_existing;;
  backup) owned; backup;;
  upgrade) owned; upgrade;;
  enable-auto-upgrade) command -v systemctl >/dev/null || die 'systemd required'; install -m 700 "$(realpath "$0")" "$ROOT/maintenance.sh"; cat > /etc/systemd/system/ai-pg-single-upgrade.service <<EOF
[Unit]
Description=Single-container PostgreSQL same-major patch update
[Service]
Type=oneshot
ExecStart=/bin/bash $ROOT/maintenance.sh upgrade
EOF
 cat > /etc/systemd/system/ai-pg-single-upgrade.timer <<'EOF'
[Unit]
Description=Weekly PostgreSQL patch maintenance (downtime)
[Timer]
OnCalendar=Sun *-*-* 03:00:00
Persistent=false
[Install]
WantedBy=timers.target
EOF
 systemctl daemon-reload; systemctl enable --now ai-pg-single-upgrade.timer; log 'Weekly upgrade enabled; may interrupt connections';;
  disable-auto-upgrade) systemctl disable --now ai-pg-single-upgrade.timer;;
 esac;;
esac
