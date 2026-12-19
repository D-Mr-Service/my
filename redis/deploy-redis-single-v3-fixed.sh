#!/usr/bin/env bash
# 单容器 Redis 7.4 + Nginx + RESP2/RESP3 读写代理；Ubuntu Docker 宿主。
# 保留 PostgreSQL 脚本的单容器、独立持久目录、重复安装保护和运维入口设计。
# 不迁移或修改 PostgreSQL、不自动主从切换、不删除数据、不自动升级。
set -Eeuo pipefail
umask 077
ROOT=/opt/ai-redis-single
NAME=ai-redis-single
TAG=ai-redis-single:7.4
STATE=$ROOT/settings/settings.env
PORT=16379
SCRIPT_REV=3.0
log(){ printf '[%s] %s\n' "$(date '+%F %T')" "$*"; }
die(){ printf 'ERROR: %s\n' "$*" >&2; exit 1; }
usage(){ cat <<'HELP'
Usage (Ubuntu host with Docker, root):
  sudo bash deploy-redis-single-v3-fixed.sh [install] [--username default] [--port 16379] [--password-file /root/redis-password] [--bind 127.0.0.1] [--allow-cidr 192.168.1.0/24] [--readers auto|1|2|3|4] [--maxmemory-mb auto|64..16384] [--read-mode fenced|eventual|primary] [--max-clients 128] [--primary-prefixes lock:,quota:]
  sudo bash deploy-redis-single-v3-fixed.sh status|test|connection|password|logs|start|stop|restart|repair
  repair: rebuild the image and recreate only the owned Redis container; preserve data and credentials.
Default: auto-size replicas and maxmemory once at first install; host 127.0.0.1:16379 only; generated random password; noeviction.
Remote access: --bind 0.0.0.0; optional --allow-cidr <trusted-IPv4-CIDR>. Omitting CIDR permits all IPv4 sources. Use a trusted LAN/VPN or firewall; no public Internet exposure.
--password '...' also supported; prefer --password-file to avoid shell history.
Fenced: sample primary replication offset, route eligible reads to a caught-up replica, else primary.
Eventual: healthy replicas may return old data. Primary: all commands to primary.
Same-container failover of replicas only; no cross-host HA or auto promotion. No TLS; use trusted LAN/VPN.
Auto-sizing is installation-time only (no live autoscaling); resolved values persist until separately planned maintenance. Data survives container restart.
HELP
}
[[ ${1:-} != -h && ${1:-} != --help ]] || { usage; exit 0; }
CMD=install; [[ $# == 0 || $1 == --* ]] || { CMD=$1; shift; }
declare -A REQ=()
case $CMD in
 install) while (($#)); do [[ $# -ge 2 ]] || die "Missing value for $1"; case $1 in
 --port) key=PORT;; --username) key=APP_USER;; --password) key=APP_PASSWORD;; --password-file) key=PASSWORD_FILE;; --bind) key=BIND;; --allow-cidr) key=ALLOW_CIDR;; --readers) key=READERS;; --maxmemory-mb) key=MEM_MB;; --read-mode) key=READ_MODE;; --max-clients) key=MAX_CLIENTS;; --primary-prefixes) key=PRIMARY_PREFIXES;; *) die "Unknown option $1";; esac; [[ ! ${REQ[$key]+yes} ]] || die "Duplicate option $1"; REQ[$key]=$2; shift 2; done;;
 status|test|connection|password|logs|start|stop|restart|repair) [[ $# == 0 ]] || die 'Unexpected arguments';;
 *) usage; die "Unknown command $CMD";;
esac
[[ $EUID == 0 ]] || die 'Run with sudo or root'
command -v docker >/dev/null || die 'Docker is required on the Ubuntu host'
docker info >/dev/null 2>&1 || die 'Docker daemon is not available; start docker first'
# Local bind mounts are intentional; do not accidentally deploy to a remote Docker host.
endpoint=${DOCKER_HOST:-$(docker context inspect --format '{{.Endpoints.docker.Host}}' "$(docker context show)")}; [[ $endpoint == unix://* ]] || die 'A local Unix-socket Docker daemon is required'
install -d -m 700 "$ROOT"
exec 9>"$ROOT/host.lock"; flock -n 9 || die 'Another deployment or maintenance operation is running'
trap 'rc=$?; printf "ERROR at line %s (exit %s); data retained. Inspect logs/status.\n" "$LINENO" "$rc" >&2; exit "$rc"' ERR
valid_ip(){ local a b c d x; [[ $1 =~ ^([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})$ ]] || return 1; IFS=. read -r a b c d <<< "$1"; for x in "$a" "$b" "$c" "$d"; do ((10#$x<=255)) || return 1; [[ $x == 0 || $x != 0* ]] || return 1; done; }
valid_cidr(){ [[ $1 == */* ]] && valid_ip "${1%/*}" && [[ ${1#*/} =~ ^([0-9]|[12][0-9]|3[012])$ ]]; }
valid_pass(){ [[ $1 =~ ^[A-Za-z0-9_@%+=.!-]{8,128}$ ]] || die 'Password must be 8–128 ASCII characters: A-Z a-z 0-9 _ @ % + = . ! -'; }
hex(){ od -An -N24 -tx1 /dev/urandom | tr -d ' \n'; }
exists(){ docker container inspect "$NAME" >/dev/null 2>&1; }
running(){ [[ $(docker inspect -f '{{.State.Running}}' "$NAME" 2>/dev/null || true) == true ]]; }
owned(){ [[ $(docker inspect -f '{{index .Config.Labels "ai.redis.single"}}' "$NAME" 2>/dev/null) == "$NAME" ]] || die 'Container name belongs to another installation; refusing modification'; }
load(){ [[ -f $STATE ]] || die 'No saved deployment state'; source "$STATE"; validate; }
valid_port(){ [[ $PORT =~ ^[1-9][0-9]{0,4}$ ]] && ((PORT<=65535)) || die 'Invalid TCP port (1..65535)'; }
validate(){ valid_port; [[ $APP_USER =~ ^[a-z][a-z0-9_]{0,30}$ && $APP_USER != internal_repl ]] || die 'Invalid or reserved Redis username'; valid_pass "$APP_PASSWORD"; valid_ip "$BIND" || die 'Invalid IPv4 bind'; valid_cidr "$ALLOW_CIDR" || die 'Invalid IPv4 CIDR'; [[ $READERS =~ ^[1-4]$ ]] || die 'readers must be 1..4'; [[ $MEM_MB =~ ^[1-9][0-9]{1,4}$ ]] && ((MEM_MB>=64 && MEM_MB<=16384)) || die 'maxmemory-mb must be 64..16384'; [[ $MAX_CLIENTS =~ ^[1-9][0-9]{0,2}$ ]] && ((MAX_CLIENTS<=512)) || die 'max-clients must be 1..512'; [[ $READ_MODE == fenced || $READ_MODE == eventual || $READ_MODE == primary ]] || die 'Invalid read mode'; [[ $PRIMARY_PREFIXES =~ ^[A-Za-z0-9_:.,-]{1,512}$ ]] || die 'Invalid primary-prefixes (comma-separated key prefixes)'; }
if [[ ${REQ[PASSWORD_FILE]+yes} ]]; then [[ ! ${REQ[APP_PASSWORD]+yes} ]] || die 'Use only one password option'; [[ -f ${REQ[PASSWORD_FILE]} ]] || die 'Password file missing'; REQ[APP_PASSWORD]=$(cat -- "${REQ[PASSWORD_FILE]}"); unset 'REQ[PASSWORD_FILE]'; fi
port_check(){ if command -v ss >/dev/null && [[ -n $(ss -H -lnt "sport = :$PORT") ]]; then die "Port $PORT is already in use; unrelated services will not be stopped"; fi; }
# Resolve auto values once, before writing persistent state. Keep headroom for the
# existing PostgreSQL and other services. Do not infer a trusted subnet from host interfaces.
# Args are explicit measurements for deterministic tests (MiB, CPU count).
auto_size(){
 local available=$1 cpus=$2 free_disk=$3 candidate max_by_ram max_by_disk budget n m requested_readers=$READERS requested_mem=$MEM_MB
 [[ $available =~ ^[0-9]+$ && $cpus =~ ^[1-9][0-9]*$ && $free_disk =~ ^[0-9]+$ ]] || die 'Cannot measure host capacity'
 [[ $READERS == auto || $READERS =~ ^[1-4]$ ]] || die 'readers must be auto or 1..4'
 if [[ $MEM_MB != auto ]]; then [[ $MEM_MB =~ ^[1-9][0-9]{1,4}$ ]] && ((MEM_MB>=64 && MEM_MB<=16384)) || die 'maxmemory-mb must be auto or 64..16384'; fi
 if [[ $READERS == auto ]]; then
  n=1
  if ((cpus>=16 && available>=16384)); then n=4
  elif ((cpus>=8 && available>=8192)); then n=3
  elif ((cpus>=4 && available>=3072)); then n=2; fi
 else n=$READERS; fi
 # Automatic memory aims for <= 1/4 of available RAM in total data limits,
 # with an absolute 1 GiB per node cap; permit smaller machines with 64 MiB.
 budget=$((available/4))
 while :; do
  if [[ $requested_mem == auto ]]; then
   max_by_ram=$(((available-512)/(2*(n+1))))
   max_by_disk=$(((free_disk-2048)/(3*(n+1))))
   candidate=$((budget/(n+1)))
   ((candidate<=max_by_ram)) || candidate=$max_by_ram
   ((candidate<=max_by_disk)) || candidate=$max_by_disk
   MEM_MB=64
   for m in 128 256 512 1024; do if ((m<=candidate)); then MEM_MB=$m; fi; done
  fi
  if ((available>=2*(n+1)*MEM_MB+512 && free_disk>=2048+3*(n+1)*MEM_MB)); then break; fi
  if [[ $requested_readers == auto ]] && ((n>1)); then n=$((n-1)); else die 'Insufficient available RAM or disk for requested Redis topology; free resources or choose smaller explicit limits'; fi
 done
 READERS=$n
}
resource_check(){ local mem disk need; mem=$(awk '/^MemAvailable:/ {print int($2/1024)}' /proc/meminfo); disk=$(df -Pm "$ROOT" | awk 'NR==2{print $4}'); need=$((2*(READERS+1)*MEM_MB+512)); ((mem>=need)) || die "Estimated available RAM needed: ${need} MiB (includes persistence headroom)"; ((disk>=2048+(READERS+1)*MEM_MB*3)) || die 'Insufficient free disk space for image and Redis persistence'; }
write_build(){
 install -d -m 700 "$ROOT/build"
 cat > "$ROOT/build/Dockerfile" <<'DOCKER'
FROM golang:1.25-bookworm AS builder
WORKDIR /src
COPY proxy.go .
RUN CGO_ENABLED=0 go build -trimpath -ldflags='-s -w' -o /out/redis-router proxy.go
FROM redis:7.4-bookworm
LABEL ai.redis.single.revision="3.0"
RUN printf '#!/bin/sh\nexit 101\n' > /usr/sbin/policy-rc.d && chmod +x /usr/sbin/policy-rc.d && apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends nginx libnginx-mod-stream tini curl ca-certificates gosu && rm -rf /var/lib/apt/lists/*
COPY --from=builder /out/redis-router /usr/local/bin/redis-router
COPY boot redisctl /usr/local/bin/
RUN chmod 755 /usr/local/bin/boot /usr/local/bin/redisctl && bash -n /usr/local/bin/boot && bash -n /usr/local/bin/redisctl \
    && command -v gosu && command -v nginx && command -v redis-server && command -v redis-cli \
    && test -r /usr/lib/nginx/modules/ngx_stream_module.so \
    && test "$(gosu redis id -un)" = redis \
    && redis-server --version && nginx -V
EXPOSE 6379
STOPSIGNAL SIGTERM
HEALTHCHECK --interval=30s --timeout=10s --start-period=240s --retries=3 CMD /usr/local/bin/redisctl health
ENTRYPOINT ["/usr/bin/tini","--","/usr/local/bin/boot"]
CMD []
DOCKER
 cat > "$ROOT/build/proxy.go" <<'REDIS_ROUTER_GO'
package main

// Conservative, binary-safe Redis RESP2/RESP3 router. It only splits a small
// allowlist of stateless reads; unknown/stateful commands stay on one primary
// connection for the rest of that client session. Never retries a write.
import (
	"bufio"
	"bytes"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"strconv"
	"strings"
	"sync/atomic"
	"time"
)

const limit = 32 << 20
const maxItems = 1 << 18

var timeout = 10 * time.Second
var readNames = names("GET MGET EXISTS TYPE TTL PTTL STRLEN GETRANGE HGET HMGET HGETALL HEXISTS HLEN HKEYS HVALS HSTRLEN LLEN LINDEX LRANGE SCARD SISMEMBER SMISMEMBER SMEMBERS ZCARD ZCOUNT ZLEXCOUNT ZRANK ZREVRANK ZSCORE ZMSCORE ZRANGE ZREVRANGE ZRANGEBYSCORE ZREVRANGEBYSCORE XLEN")
var simpleWrites = names("SET SETEX PSETEX SETNX MSET MSETNX GETSET GETDEL GETEX DEL UNLINK INCR INCRBY INCRBYFLOAT DECR DECRBY APPEND SETRANGE EXPIRE PEXPIRE EXPIREAT PEXPIREAT PERSIST HSET HSETNX HMSET HDEL HINCRBY HINCRBYFLOAT LPUSH LPUSHX RPUSH RPUSHX LPOP RPOP LSET LTRIM LREM LINSERT SADD SREM SPOP SMOVE ZADD ZINCRBY ZREM ZREMRANGEBYRANK ZREMRANGEBYSCORE ZREMRANGEBYLEX ZPOPMIN ZPOPMAX XADD XDEL XTRIM RENAME RENAMENX COPY")

func names(s string) map[string]bool {
	m := map[string]bool{}
	for _, v := range strings.Fields(s) {
		m[v] = true
	}
	return m
}
func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}
func num(s string) (int, error) { return strconv.Atoi(s) }
func line(r *bufio.Reader, b *bytes.Buffer) (string, error) {
	p, e := r.ReadSlice('\n')
	if e != nil {
		return "", e
	}
	if len(p) < 2 || p[len(p)-2] != '\r' {
		return "", errors.New("bad RESP line")
	}
	if b.Len()+len(p) > limit {
		return "", errors.New("frame too large")
	}
	b.Write(p)
	return string(p[:len(p)-2]), nil
}
func body(r *bufio.Reader, b *bytes.Buffer, n int) ([]byte, error) {
	if n < 0 || n > limit-2 || b.Len()+n+2 > limit {
		return nil, errors.New("frame too large")
	}
	off := b.Len()
	if _, e := io.CopyN(b, r, int64(n+2)); e != nil {
		return nil, e
	}
	p := b.Bytes()[off:]
	if p[n] != '\r' || p[n+1] != '\n' {
		return nil, errors.New("bad RESP bulk")
	}
	return p[:n], nil
}

// Redis request arrays consist of bulk strings. Preserve exact bytes for forwarding.
func request(r *bufio.Reader) ([]byte, [][]byte, error) {
	var b bytes.Buffer
	h, e := line(r, &b)
	if e != nil {
		return nil, nil, e
	}
	if len(h) < 2 || h[0] != '*' {
		return nil, nil, errors.New("expected request array")
	}
	n, e := num(h[1:])
	if e != nil || n < 1 || n > maxItems {
		return nil, nil, errors.New("bad request length")
	}
	args := make([][]byte, 0, n)
	for i := 0; i < n; i++ {
		h, e = line(r, &b)
		if e != nil {
			return nil, nil, e
		}
		if len(h) < 2 || h[0] != '$' {
			return nil, nil, errors.New("expected bulk argument")
		}
		z, e := num(h[1:])
		if e != nil || z < 0 {
			return nil, nil, errors.New("bad bulk length")
		}
		p, e := body(r, &b, z)
		if e != nil {
			return nil, nil, e
		}
		args = append(args, append([]byte(nil), p...))
	}
	return b.Bytes(), args, nil
}
func responsePart(r *bufio.Reader, b *bytes.Buffer, depth int) error {
	if depth > 64 {
		return errors.New("too much nesting")
	}
	h, e := line(r, b)
	if e != nil {
		return e
	}
	if len(h) == 0 {
		return errors.New("empty response")
	}
	switch h[0] {
	case '+', '-', ':', ',', '#', '_', '(':
		return nil
	case '$', '!', '=':
		n, e := num(h[1:])
		if e != nil || n < -1 {
			return errors.New("bad response bulk")
		}
		if n < 0 {
			return nil
		}
		_, e = body(r, b, n)
		return e
	case '*', '~', '%', '>', '|':
		n, e := num(h[1:])
		if e != nil || n < -1 || n > maxItems {
			return errors.New("bad aggregate")
		}
		if n < 0 {
			return nil
		}
		if h[0] == '%' || h[0] == '|' {
			n *= 2
		}
		if h[0] == '|' {
			n++
		}
		for i := 0; i < n; i++ {
			if e = responsePart(r, b, depth+1); e != nil {
				return e
			}
		}
		return nil
	default:
		return fmt.Errorf("unsupported response type %q", h[0])
	}
}
func response(r *bufio.Reader) ([]byte, error) {
	var b bytes.Buffer
	e := responsePart(r, &b, 0)
	return b.Bytes(), e
}
func encode(args ...string) []byte {
	var b bytes.Buffer
	fmt.Fprintf(&b, "*%d\r\n", len(args))
	for _, s := range args {
		fmt.Fprintf(&b, "$%d\r\n%s\r\n", len(s), s)
	}
	return b.Bytes()
}
func iserr(p []byte) bool { return len(p) == 0 || p[0] == '-' || p[0] == '!' }
func okay(p []byte) bool  { return bytes.Equal(p, []byte("+OK\r\n")) }
// INFO returns a bulk string in RESP2 and a txt: verbatim string in RESP3.
func bulk(p []byte) (string, error) {
	i := bytes.Index(p, []byte("\r\n"))
	if i < 2 || (p[0] != '$' && p[0] != '=') {
		return "", errors.New("expected bulk or verbatim reply")
	}
	n, e := num(string(p[1:i]))
	if e != nil || n < 0 || n > limit || n != len(p)-i-4 || !bytes.HasSuffix(p, []byte("\r\n")) {
		return "", errors.New("bad text reply")
	}
	v := p[i+2 : i+2+n]
	if p[0] == '=' {
		if !bytes.HasPrefix(v, []byte("txt:")) {
			return "", errors.New("expected txt verbatim reply")
		}
		v = v[4:]
	}
	return string(v), nil
}
func writeAll(w io.Writer, p []byte) error {
	for len(p) > 0 {
		n, e := w.Write(p)
		if e != nil {
			return e
		}
		if n <= 0 {
			return io.ErrShortWrite
		}
		p = p[n:]
	}
	return nil
}

type backend struct {
	c net.Conn
	r *bufio.Reader
}

func connect(addr string) (*backend, error) {
	c, e := net.DialTimeout("tcp", addr, 2*time.Second)
	if e != nil {
		return nil, e
	}
	return &backend{c, bufio.NewReaderSize(c, 64<<10)}, nil
}
func (b *backend) call(p []byte) ([]byte, error) {
	b.c.SetDeadline(time.Now().Add(timeout))
	if e := writeAll(b.c, p); e != nil {
		return nil, e
	}
	v, e := response(b.r)
	b.c.SetDeadline(time.Time{})
	return v, e
}
func (b *backend) close() {
	if b != nil {
		b.c.Close()
	}
}
func (b *backend) info() (map[string]string, error) {
	p, e := b.call(encode("INFO", "replication"))
	if e != nil {
		return nil, e
	}
	s, e := bulk(p)
	if e != nil {
		return nil, e
	}
	m := map[string]string{}
	for _, l := range strings.Split(s, "\r\n") {
		if a, z, ok := strings.Cut(l, ":"); ok {
			m[a] = z
		}
	}
	return m, nil
}
func offset(s string) (int64, bool) {
	v, e := strconv.ParseInt(s, 10, 64)
	return v, e == nil && v >= 0
}
func replicaReady(primary, rep map[string]string, mode string) bool {
	if rep["role"] != "slave" || rep["master_link_status"] != "up" || rep["master_sync_in_progress"] != "0" {
		return false
	}
	lag, ok := offset(rep["master_last_io_seconds_ago"])
	if !ok || lag > 15 {
		return false
	}
	if mode == "eventual" {
		return true
	}
	if primary["role"] != "master" || primary["master_replid"] == "" || primary["master_replid"] != rep["master_replid"] {
		return false
	}
	a, ok := offset(primary["master_repl_offset"])
	b, ok2 := offset(rep["slave_repl_offset"])
	return ok && ok2 && b >= a
}

type router struct {
	primary              string
	replicas             []string
	user, password, mode string
	prefixes             []string
	rr                   atomic.Uint64
	reads                []atomic.Uint64
	fallback             atomic.Uint64
	primaryReads         atomic.Uint64
	primaryCommands      atomic.Uint64
	tunnels              atomic.Uint64
	slots                chan struct{}
}

func (x *router) stats(w http.ResponseWriter, r *http.Request) {
	if r.URL.Path != "/stats" {
		http.NotFound(w, r)
		return
	}
	a := make([]uint64, len(x.reads))
	for i := range a {
		a[i] = x.reads[i].Load()
	}
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(map[string]any{"read_mode": x.mode, "replica_reads": a, "fallback": x.fallback.Load(), "primary_reads": x.primaryReads.Load(), "primary_commands": x.primaryCommands.Load(), "primary_tunnels": x.tunnels.Load()})
}
func (x *router) matching(u, p string) bool {
	return subtle.ConstantTimeCompare([]byte(u), []byte(x.user)) == 1 && subtle.ConstantTimeCompare([]byte(p), []byte(x.password)) == 1
}
func (x *router) protected(args [][]byte) bool {
	for _, a := range args[1:] {
		for _, p := range x.prefixes {
			if p != "" && bytes.HasPrefix(a, []byte(p)) {
				return true
			}
		}
	}
	return false
}

// A raw, dedicated connection is used for transactions, Lua, subscriptions,
// blocking operations, tracking, inline protocol and all unclassified commands.
func tunnel(c net.Conn, cr *bufio.Reader, b *backend, first []byte) {
	c.SetDeadline(time.Time{})
	b.c.SetDeadline(time.Time{})
	if len(first) > 0 {
		b.c.SetWriteDeadline(time.Now().Add(timeout))
		if writeAll(b.c, first) != nil {
			return
		}
		b.c.SetWriteDeadline(time.Time{})
	}
	done := make(chan struct{}, 2)
	go func() { io.Copy(b.c, cr); done <- struct{}{} }()
	go func() { io.Copy(c, b.r); done <- struct{}{} }()
	<-done
	c.Close()
	b.close()
	<-done
}
func (x *router) serve(c net.Conn) {
	defer c.Close()
	select {
	case x.slots <- struct{}{}:
		defer func() { <-x.slots }()
	default:
		writeAll(c, []byte("-ERR proxy connection limit\r\n"))
		return
	}
	p, e := connect(x.primary)
	if e != nil {
		writeAll(c, []byte("-ERR primary unavailable\r\n"))
		return
	}
	defer p.close()
	cr := bufio.NewReaderSize(c, 64<<10)
	reps := make([]*backend, len(x.replicas))
	defer func() {
		for _, b := range reps {
			b.close()
		}
	}()
	reset := func() {
		for i, b := range reps {
			b.close()
			reps[i] = nil
		}
	}
	authed := false
	proto := 2
	db := "0"
	send := func(v []byte) bool {
		c.SetWriteDeadline(time.Now().Add(timeout))
		e := writeAll(c, v)
		c.SetWriteDeadline(time.Time{})
		return e == nil
	}
	for {
		c.SetReadDeadline(time.Time{})
		first, e := cr.Peek(1)
		if e != nil {
			return
		}
		if first[0] != '*' {
			reset()
			x.tunnels.Add(1)
			tunnel(c, cr, p, nil)
			return
		}
		c.SetReadDeadline(time.Now().Add(30 * time.Second))
		raw, a, e := request(cr)
		c.SetReadDeadline(time.Time{})
		if e != nil {
			send([]byte("-ERR invalid or oversized RESP request\r\n"))
			return
		}
		cmd := strings.ToUpper(string(a[0]))
		sub := ""
		if len(a) > 1 {
			sub = strings.ToUpper(string(a[1]))
		}
		known := readNames[cmd] || simpleWrites[cmd] || cmd == "PING" || cmd == "ECHO" || cmd == "AUTH" || cmd == "HELLO" || cmd == "SELECT" || cmd == "INFO" || cmd == "ROLE" || cmd == "COMMAND" || cmd == "CLIENT" && (sub == "SETINFO" || sub == "SETNAME" || sub == "GETNAME" || sub == "ID")
		if !known {
			reset()
			x.tunnels.Add(1)
			tunnel(c, cr, p, raw)
			return
		}
		if readNames[cmd] && authed && x.mode != "primary" && !x.protected(a) && len(x.replicas) > 0 {
			var pri map[string]string
			if x.mode == "fenced" {
				pri, e = p.info()
				if e != nil {
					log.Printf("primary replication probe failed (RESP%d): %v", proto, e)
					send([]byte("-ERR proxy primary replication probe failed\r\n"))
					return
				}
			}
			start := int((x.rr.Add(1) - 1) % uint64(len(reps)))
			var v []byte
			hit := false
			for j := 0; j < len(reps); j++ {
				i := (start + j) % len(reps)
				b := reps[i]
				if b == nil {
					b, e = connect(x.replicas[i])
					if e != nil {
						continue
					}
					reps[i] = b
					var auth []byte
					if proto == 3 {
						auth = encode("HELLO", "3", "AUTH", x.user, x.password)
					} else {
						auth = encode("AUTH", x.user, x.password)
					}
					v, e = b.call(auth)
					if e == nil && !iserr(v) && db != "0" {
						v, e = b.call(encode("SELECT", db))
					}
					if e != nil || iserr(v) {
						b.close()
						reps[i] = nil
						continue
					}
				}
				info, err := b.info()
				if err != nil {
					b.close()
					reps[i] = nil
					continue
				}
				if !replicaReady(pri, info, x.mode) {
					continue
				}
				v, e = b.call(raw)
				if e != nil || iserr(v) {
					b.close()
					reps[i] = nil
					continue
				}
				x.reads[i].Add(1)
				hit = true
				break
			}
			if hit {
				if !send(v) {
					return
				}
				continue
			}
			x.fallback.Add(1)
		}
		x.primaryCommands.Add(1)
		if readNames[cmd] {
			x.primaryReads.Add(1)
		}
		v, e := p.call(raw)
		if e != nil {
			return
		}
		if !send(v) {
			return
		}
		// Only known, successfully authenticated sessions can borrow replica connections.
		if cmd == "AUTH" {
			reset()
			if okay(v) {
				authed = (len(a) == 2 && x.matching("default", string(a[1]))) || (len(a) == 3 && x.matching(string(a[1]), string(a[2])))
			} else {
				authed = false
			}
		}
		if cmd == "HELLO" && !iserr(v) {
			reset()
			if len(a) >= 2 {
				if string(a[1]) == "3" {
					proto = 3
				} else if string(a[1]) == "2" {
					proto = 2
				} else {
					authed = false
				}
			}
			for i := 2; i < len(a); i++ {
				switch strings.ToUpper(string(a[i])) {
				case "AUTH":
					if i+2 < len(a) {
						authed = x.matching(string(a[i+1]), string(a[i+2]))
						i += 2
					} else {
						authed = false
					}
				case "SETNAME":
					i++
				}
			}
		}
		if cmd == "SELECT" && okay(v) && len(a) == 2 {
			db = string(a[1])
			reset()
		}
	}
}
func main() {
	n, e := strconv.Atoi(env("READERS", "2"))
	if e != nil || n < 1 || n > 4 {
		log.Fatal("invalid READERS")
	}
	max, e := strconv.Atoi(env("MAX_CLIENTS", "128"))
	if e != nil || max < 1 || max > 512 {
		log.Fatal("invalid MAX_CLIENTS")
	}
	mode := env("READ_MODE", "fenced")
	if mode != "fenced" && mode != "eventual" && mode != "primary" {
		log.Fatal("invalid READ_MODE")
	}
	x := &router{primary: "127.0.0.1:6380", user: env("APP_USER", "default"), password: os.Getenv("APP_PASSWORD"), mode: mode, prefixes: strings.Split(env("PRIMARY_PREFIXES", "lock:,lease:,quota:,circuit:,agent:lock:,agent:lease:,agent:quota:,agent:circuit:"), ","), reads: make([]atomic.Uint64, n), slots: make(chan struct{}, max)}
	if x.password == "" {
		log.Fatal("missing password")
	}
	for i := 1; i <= n; i++ {
		x.replicas = append(x.replicas, fmt.Sprintf("127.0.0.1:%d", 6380+i))
	}
	l, e := net.Listen("tcp", "127.0.0.1:6390")
	if e != nil {
		log.Fatal(e)
	}
	go func() {
		s := &http.Server{Addr: "127.0.0.1:6391", Handler: http.HandlerFunc(x.stats), ReadHeaderTimeout: 3 * time.Second, WriteTimeout: 5 * time.Second}
		if e := s.ListenAndServe(); e != nil {
			log.Fatal(e)
		}
	}()
	log.Printf("Redis routing ready; mode=%s replicas=%d", mode, n)
	for {
		c, e := l.Accept()
		if e != nil {
			log.Fatal(e)
		}
		go x.serve(c)
	}
}
REDIS_ROUTER_GO
 cat > "$ROOT/build/boot" <<'REDIS_BOOT_SH'
#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
source /settings/settings.env
export APP_USER APP_PASSWORD READERS READ_MODE MAX_CLIENTS PRIMARY_PREFIXES
D=/data; C=/run/redis-single
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
log(){ printf '[redis boot] %s\n' "$*"; }
for tool in gosu redis-server redis-cli nginx curl timeout; do command -v "$tool" >/dev/null || { echo "Missing runtime dependency: $tool" >&2; exit 1; }; done
log 'Preparing configuration and persistent data' 
install -d -m 700 -o redis -g redis "$C"
chown redis:redis "$D"
passhash(){ printf '%s' "$1" | sha256sum | cut -d' ' -f1; }
app_rules='+@all -@admin -@dangerous +auth +hello +ping +select +info +role +command +client|setname +client|setinfo +client|getname +client|id +client|tracking +client|trackinginfo +client|caching +client|reply +eval +evalsha +eval_ro +evalsha_ro +script|load +script|exists +multi +exec +discard +watch +unwatch +wait +waitaof'
{
 [[ $APP_USER == default ]] || printf 'user default off\n'
 printf 'user %s on #%s ~* &* %s\n' "$APP_USER" "$(passhash "$APP_PASSWORD")" "$app_rules"
 printf 'user internal_repl on #%s +psync +replconf +ping\n' "$(passhash "$REPL_PASSWORD")"
} > "$C/users.acl"
chown redis:redis "$C/users.acl"; chmod 600 "$C/users.acl"
for ((i=0;i<=READERS;i++)); do
 p=$((6380+i)); dir="$D/node-$i"; install -d -m 700 -o redis -g redis "$dir"
 cat > "$C/node-$i.conf" <<CONF
bind 127.0.0.1
protected-mode yes
port $p
daemonize no
supervised no
logfile ""
loglevel notice
aclfile $C/users.acl
dir $dir
dbfilename dump.rdb
appendonly yes
appendfsync everysec
no-appendfsync-on-rewrite no
auto-aof-rewrite-percentage 100
auto-aof-rewrite-min-size 64mb
save 900 1
save 300 100
save 60 10000
maxmemory ${MEM_MB}mb
maxmemory-policy noeviction
maxclients 2048
tcp-keepalive 60
repl-backlog-size 16mb
repl-diskless-sync yes
repl-diskless-sync-delay 1
CONF
 if ((i>0)); then cat >> "$C/node-$i.conf" <<CONF
replicaof 127.0.0.1 6380
masteruser internal_repl
masterauth $REPL_PASSWORD
replica-read-only yes
replica-serve-stale-data no
CONF
 fi
 chown redis:redis "$C/node-$i.conf"; chmod 600 "$C/node-$i.conf"
done
cat > "$C/nginx.conf" <<CONF
load_module /usr/lib/nginx/modules/ngx_stream_module.so;
worker_processes 2;
error_log stderr warn;
pid $C/nginx.pid;
events { worker_connections 2048; }
stream {
    server {
        listen 0.0.0.0:6379;
        allow 127.0.0.1/32;
        allow $ALLOW_CIDR;
        deny all;
        proxy_connect_timeout 3s;
        proxy_timeout 1h;
        proxy_pass 127.0.0.1:6390;
    }
}
CONF
chown redis:redis "$C/nginx.conf"
cli(){ REDISCLI_AUTH="$APP_PASSWORD" timeout 8 redis-cli --no-auth-warning --user "$APP_USER" -h 127.0.0.1 -p "$1" -e --raw "${@:2}"; }
declare -a pids=()
nginx_pid=; router_pid=
cleanup(){ trap - EXIT TERM INT; set +e; [[ -z $nginx_pid ]] || kill -TERM "$nginx_pid" 2>/dev/null; [[ -z $router_pid ]] || kill -TERM "$router_pid" 2>/dev/null; for ((i=READERS;i>=0;i--)); do [[ -z ${pids[i]:-} ]] || kill -TERM "${pids[i]}" 2>/dev/null; done; wait; }
trap cleanup EXIT
trap 'exit 0' TERM INT
start_node(){ gosu redis redis-server "$C/node-$1.conf" & pids[$1]=$!; }
wait_primary(){ local j; for ((j=0;j<120;j++)); do kill -0 "${pids[0]}" 2>/dev/null || return 1; if [[ $(cli 6380 PING 2>/dev/null || true) == PONG ]]; then return 0; fi; sleep 1; done; return 1; }
log "Starting primary on 6380"; start_node 0; wait_primary || { echo 'Primary did not start' >&2; exit 1; }
log "Primary ready; starting $READERS replica(s)"
for ((i=1;i<=READERS;i++)); do start_node "$i"; done
# Router checks replication readiness per read; primary can serve before replicas finish syncing.
log 'Starting RESP router and Nginx; replicas synchronize independently' 
# nginx and router run as redis, not root. Redis internal ports never bind outside loopback.
gosu redis /usr/local/bin/redis-router & router_pid=$!
gosu redis nginx -t -e stderr -c "$C/nginx.conf"
gosu redis nginx -e stderr -c "$C/nginx.conf" -g 'daemon off;' & nginx_pid=$!
log 'Ingress started on container port 6379; replication and health checks follow'
while :; do
 sleep 5 & wait $! || true
 kill -0 "${pids[0]}" 2>/dev/null && kill -0 "$router_pid" 2>/dev/null && kill -0 "$nginx_pid" 2>/dev/null || { echo 'Primary/router/nginx unavailable; container will restart, no promotion' >&2; exit 1; }
 for ((i=1;i<=READERS;i++)); do if ! kill -0 "${pids[i]}" 2>/dev/null; then wait "${pids[i]}" || true; echo "Restarting replica $i" >&2; start_node "$i"; fi; done
done
REDIS_BOOT_SH
 cat > "$ROOT/build/redisctl" <<'REDIS_CTL_SH'
#!/usr/bin/env bash
set -Eeuo pipefail
source /settings/settings.env
RESP_FLAGS=()
cli(){ REDISCLI_AUTH="$APP_PASSWORD" timeout 8 redis-cli "${RESP_FLAGS[@]}" --no-auth-warning --user "$APP_USER" -h 127.0.0.1 -p "$1" -e --raw "${@:2}"; }
health(){ [[ $(cli 6380 PING) == PONG && $(cli 6379 PING) == PONG ]] && curl --max-time 3 -fsS http://127.0.0.1:6391/stats >/dev/null; }
status(){ for ((i=0;i<=READERS;i++)); do p=$((6380+i)); printf '\n=== Redis %s ===\n' "$p"; cli "$p" INFO replication | tr -d '\r' | grep -E '^(role|connected_slaves|master_link_status|master_sync_in_progress|master_repl_offset|slave_repl_offset):' || true; done; printf '\n=== Router ===\n'; curl --max-time 3 -fsS http://127.0.0.1:6391/stats; }
counts(){ curl --max-time 3 -fsS http://127.0.0.1:6391/stats | sed -n 's/.*"replica_reads":\[\([^]]*\)\].*/\1/p'; }
test_all(){
 printf 'Testing %s through Nginx ingress\n' "${RESP_FLAGS[0]:-RESP2 (default)}"; health; IFS=, read -ra before <<< "$(counts)"; [[ ${#before[@]} == "$READERS" ]]; k="__ai_redis_probe:$(od -An -N12 -tx1 /dev/urandom | tr -d ' \n')"; v="test-$(date +%s%N)"; trap 'cli 6379 DEL "$k" >/dev/null 2>&1 || true' EXIT
 [[ $(cli 6379 SET "$k" "$v" PX 180000 NX) == OK ]]; if [[ $READ_MODE != eventual ]]; then [[ $(cli 6379 GET "$k") == "$v" ]]; fi
 # Test the same write via the public ingress and all independent replica datasets.
 for ((i=1;i<=READERS;i++)); do p=$((6380+i)); for ((j=0;j<60;j++)); do [[ $(cli "$p" GET "$k" 2>/dev/null || true) != "$v" ]] || break; sleep 1; done; ((j<60)) || { echo "Replica $i not caught up" >&2; exit 1; }; done
 for ((j=0;j<READERS*4;j++)); do [[ $(cli 6379 GET "$k") == "$v" ]]; done
 if [[ $READ_MODE != primary ]]; then
  # A healthy caught-up replica must actually serve reads, not only receive replication.
  for ((j=0;j<60;j++)); do
   IFS=, read -ra after <<< "$(counts)"; [[ ${#after[@]} == "$READERS" ]]; good=0
   for ((i=0;i<READERS;i++)); do [[ ${after[i]} =~ ^[0-9]+$ && ${before[i]} =~ ^[0-9]+$ ]]; if ((after[i]>before[i])); then good=$((good+1)); fi; done
   ((good!=READERS)) || break
   for ((i=0;i<READERS;i++)); do [[ $(cli 6379 GET "$k") == "$v" ]]; done; sleep 1
  done
  ((j<60)) || { echo 'Read distribution test did not observe every replica; inspect routing and replication lag' >&2; exit 1; }
 fi
 # An authenticated transaction and Lua call must stay on the primary.
 tx=$(printf 'MULTI\nSET %s tx PX 180000\nGET %s\nEXEC\n' "$k" "$k" | REDISCLI_AUTH="$APP_PASSWORD" timeout 8 redis-cli "${RESP_FLAGS[@]}" --no-auth-warning --user "$APP_USER" -h 127.0.0.1 -p 6379 -e --raw); grep -qx 'tx' <<< "$tx"
 [[ $(cli 6379 EVAL 'return redis.call("GET", KEYS[1])' 1 "$k") == tx ]]
 [[ $(cli 6379 DEL "$k") == 1 ]]; trap - EXIT
 for ((i=1;i<=READERS;i++)); do p=$((6380+i)); for ((j=0;j<60;j++)); do if got=$(cli "$p" EXISTS "$k" 2>/dev/null) && [[ $got == 0 ]]; then break; fi; sleep 1; done; ((j<60)) || { echo "Delete not replicated on replica $i" >&2; exit 1; }; done
 printf 'PASS: gateway SET/GET, replica propagation, MULTI/EXEC, EVAL, DEL. Inspect replica_reads below to confirm read distribution.\n'; status
}
case ${1:-} in health) health;; status) status;; test) RESP_FLAGS=(); test_all; RESP_FLAGS=(-3); test_all; printf 'PASS: RESP2 and RESP3 regression tests\n';; *) exit 2;; esac
REDIS_CTL_SH
 chmod 755 "$ROOT/build/boot" "$ROOT/build/redisctl"
 bash -n "$ROOT/build/boot"; bash -n "$ROOT/build/redisctl"
}
save(){ install -d -m 700 "$ROOT/settings"; { for k in APP_USER APP_PASSWORD REPL_PASSWORD BIND ALLOW_CIDR READERS MEM_MB READ_MODE MAX_CLIENTS PRIMARY_PREFIXES IMAGE PORT; do printf '%s=%q\n' "$k" "${!k}"; done; } > "$STATE.tmp"; mv "$STATE.tmp" "$STATE"; chmod 600 "$STATE"; }
run_container(){ port_check; log "Creating $NAME, external port $PORT -> 6379"; docker run -d --name "$NAME" --label "ai.redis.single=$NAME" --restart unless-stopped --stop-timeout 120 --ulimit nofile=8192:8192 --log-opt max-size=20m --log-opt max-file=3 --mount "type=bind,source=$ROOT/data,target=/data" --mount "type=bind,source=$ROOT/settings,target=/settings,readonly" -p "$BIND:$PORT:6379" "$IMAGE" >/dev/null; }
ctl(){ docker exec "$NAME" /usr/local/bin/redisctl "$@"; }
wait_ready(){
 local state restarts baseline start=$SECONDS elapsed next=0
 baseline=$(docker inspect -f '{{.RestartCount}}' "$NAME" 2>/dev/null || echo 0); [[ $baseline =~ ^[0-9]+$ ]] || baseline=0
 log 'Checking Redis primary and ingress health'
 while ((SECONDS-start<240)); do
  state=$(docker inspect -f '{{.State.Status}}' "$NAME" 2>/dev/null || true)
  restarts=$(docker inspect -f '{{.RestartCount}}' "$NAME" 2>/dev/null || echo 0)
  if [[ $state == exited || $state == dead || -z $state ]] || { [[ $restarts =~ ^[0-9]+$ ]] && ((restarts>=baseline+2)); }; then
   docker logs --tail 80 "$NAME" >&2 || true; die "Container failed during startup (state=$state, restarts=$restarts); data retained"
  fi
  if [[ $state == running ]] && timeout 12 docker exec "$NAME" /usr/local/bin/redisctl health >/dev/null 2>&1; then log 'Primary and Nginx ingress healthy'; return 0; fi
  elapsed=$((SECONDS-start)); if ((elapsed>=next)); then log "Startup: ${elapsed}s; state=$state; restarts=$restarts"; docker logs --tail 8 "$NAME" >&2 || true; next=$((elapsed+10)); fi
  sleep 2
 done
 docker logs --tail 80 "$NAME" >&2 || true; die 'Startup timeout; inspect retained container/data'
}
image_current(){ [[ $(docker image inspect -f '{{index .Config.Labels "ai.redis.single.revision"}}' "$IMAGE" 2>/dev/null || true) == "$SCRIPT_REV" ]]; }
build_image(){
 write_build; log 'Building Redis + Nginx + RESP router image (including gosu)';
 docker build --pull -t "$TAG" "$ROOT/build";
 NEW_IMAGE=$(docker image inspect -f '{{.Id}}' "$TAG"); [[ $NEW_IMAGE == sha256:* ]] || die 'Could not identify built image';
 [[ $(docker image inspect -f '{{index .Config.Labels "ai.redis.single.revision"}}' "$NEW_IMAGE") == "$SCRIPT_REV" ]] || die 'Image revision check failed';
 log 'Image built; runtime dependency checks passed during build';
}
repair_existing(){
 [[ -d $ROOT/data ]] || die 'Persistent data directory missing; refusing repair';
 if exists; then owned; fi
 # Build first. Never remove or overwrite the persistent data directory.
 build_image
 if exists; then log 'Stopping and replacing only the owned Redis container'; stop_single; docker rm "$NAME" >/dev/null; fi
 port_check
 cp -p "$STATE" "$STATE.pre-repair.$(date +%Y%m%d-%H%M%S)"
 IMAGE=$NEW_IMAGE; save; run_container; wait_ready
 log 'Testing RESP2 and RESP3: replication, read routing, transactions and Lua'; ctl test; log 'Repair verified'; connection
}
start_existing(){ if exists; then owned; local mapped; mapped=$(docker inspect -f '{{range (index .HostConfig.PortBindings "6379/tcp")}}{{.HostPort}}{{end}}' "$NAME"); [[ $mapped == "$PORT" ]] || die "Existing container port $mapped differs from configured $PORT; run repair"; if ! running; then port_check; docker start "$NAME" >/dev/null; fi; else [[ -d $ROOT/data ]] || die 'Persistent data directory missing; refusing creation'; run_container; fi; wait_ready; }
stop_single(){ if exists; then owned; if running; then docker stop -t 120 "$NAME" >/dev/null; fi; fi; }
connection(){ cat <<INFO
Container:    $NAME (one container)
Redis host:   $BIND (use host actual IP for remote clients)
Redis port:   $PORT
Username:     $APP_USER
Password:     sudo bash deploy-redis-single-v3-fixed.sh password
Database:     0 (standalone; SELECT also supported)
Topology:     1 primary + $READERS replicas
Read mode:    $READ_MODE
Maxmemory:    ${MEM_MB} MiB per Redis process, noeviction
Primary prefixes: $PRIMARY_PREFIXES
Allowed CIDR: $ALLOW_CIDR
Data:         $ROOT/data (do not delete)
State:        $STATE (root-only)
INFO
}
case $CMD in
 install)
  if [[ -f $STATE ]]; then load; if exists; then owned; fi; for k in "${!REQ[@]}"; do if [[ ( $k == READERS || $k == MEM_MB ) && ${REQ[$k]} == auto ]]; then continue; fi; [[ ${REQ[$k]} == "${!k}" ]] || die "Existing configuration differs: $k (no changes applied)"; done; if ! image_current; then log 'Older or missing image detected; repairing without deleting data'; repair_existing; else start_existing; log 'Existing installation retained'; connection; fi; exit 0; fi
  exists && die 'Container already exists without this state; refusing modification'; [[ ! -e $ROOT/data ]] || die 'Data directory exists without state; refusing overwrite'; PORT=${REQ[PORT]:-16379}; valid_port; port_check
  APP_USER=${REQ[APP_USER]:-default}; APP_PASSWORD=${REQ[APP_PASSWORD]:-$(hex)}; REPL_PASSWORD=$(hex); BIND=${REQ[BIND]:-127.0.0.1}; ALLOW_CIDR=${REQ[ALLOW_CIDR]:-0.0.0.0/0}; READERS=${REQ[READERS]:-auto}; MEM_MB=${REQ[MEM_MB]:-auto}; READ_MODE=${REQ[READ_MODE]:-fenced}; MAX_CLIENTS=${REQ[MAX_CLIENTS]:-128}; PRIMARY_PREFIXES=${REQ[PRIMARY_PREFIXES]:-lock:,lease:,quota:,circuit:,agent:lock:,agent:lease:,agent:quota:,agent:circuit:}
  auto_size "$(awk '/^MemAvailable:/ {print int($2/1024)}' /proc/meminfo)" "$(nproc)" "$(df -Pm "$ROOT" | awk 'NR==2{print $4}')"
  validate; resource_check
  log "Resolved topology: 1 primary + $READERS replicas; ${MEM_MB} MiB maxmemory per node (fixed at installation)"
  if [[ $BIND != 127.0.0.1 && $ALLOW_CIDR == */0 ]]; then printf '%s\n' 'WARNING: all IPv4 sources permitted; Redis transport has no TLS. Restrict network access at the host/cloud firewall or use a trusted VPN/LAN.' >&2; fi
  build_image; IMAGE=$NEW_IMAGE; install -d -m 700 "$ROOT/data"; save; run_container; wait_ready; log 'Testing RESP2 and RESP3: replication, read routing, transactions and Lua'; ctl test; log 'Deployment verified'; connection;;
 *) load; case $CMD in
  connection) connection;; password) printf '%s\n' "$APP_PASSWORD";; status) docker ps -a --filter "name=^/${NAME}$"; if running; then owned; ctl status; fi;;
  test) exists || die 'Container missing; run start or repair'; owned; ctl test;; logs) exists || die 'Container missing'; owned; docker logs --tail 120 "$NAME";; repair) repair_existing;; start) if image_current; then start_existing; else repair_existing; fi;; stop) stop_single;; restart) if image_current; then stop_single; start_existing; else repair_existing; fi;;
 esac;;
esac
