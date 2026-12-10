#!/bin/bash
# Checks the engine image in CI (ARCHITECTURE.md Section 9; TASKS.md, M8a and Step 2): starts it under
# `docker run` with the instance's 1 GiB, then checks inside it (PID 1 is tini, PostgreSQL runs as
# postgres, the engine as engine, SHOW dynamic_shared_memory_type and synchronous_commit), the ports
# (D37), plays one whole show against it with scripts/play.mjs (the smoke test), and times `docker stop`.
# Every fact is printed as a GitHub notice, since the public API serves a run's annotations but not its
# logs; a failed check is an error annotation with the end of the container's log, and exit code 1.
#
#   scripts/check-image.sh <image tag>
set -uo pipefail

image="${1:?usage: scripts/check-image.sh <image tag>}"
name=seatrush-image-check
api=http://localhost:18080
mgmt=http://localhost:18081
failures=0
tmp="${RUNNER_TEMP:-/tmp}"

# One annotation; its text may span lines (GitHub's escapes for %, CR and LF).
annotate() {
	local level=$1 title=$2 text=$3
	text=${text//'%'/'%25'}
	text=${text//$'\r'/'%0D'}
	text=${text//$'\n'/'%0A'}
	echo "::$level title=$title::$text"
}

fail() {
	failures=$((failures + 1))
	annotate error "$1" "$2"
}

container_log() {
	docker logs "$name" 2>&1 | tail -n "${1:-60}"
}

# The container log's error lines without their stack frames: a stack's last lines alone do not name the error.
container_errors() {
	docker logs "$name" 2>&1 | grep -E "ERROR|WARN|Exception|Error|Caused by" | grep -vE "^[[:space:]]+at " | head -n "${1:-30}"
}

ms_since() {
	echo $((($(date +%s%N) - $1) / 1000000))
}

# --- Start, and wait for readiness on the management port --------------------------------------------
docker rm -f "$name" >/dev/null 2>&1 || true
started=$(date +%s%N)
docker run -d --name "$name" --memory=1g -p 127.0.0.1:18080:8080 -p 127.0.0.1:18081:8081 "$image" >/dev/null || {
	fail "docker run" "docker run failed"
	exit 1
}
ready_ms=
for _ in $(seq 1 720); do
	if [ "$(docker inspect -f '{{.State.Running}}' "$name")" != true ]; then break; fi
	if [ "$(curl -s -o /dev/null -w '%{http_code}' --max-time 2 "$mgmt/actuator/health/readiness")" = 200 ]; then
		ready_ms=$(ms_since "$started")
		break
	fi
	sleep 0.25
done
if [ -z "$ready_ms" ]; then
	fail "Engine not ready" "The engine never answered readiness (running: $(docker inspect -f '{{.State.Running}} exit {{.State.ExitCode}}' "$name")). Its log:
$(container_log 80)"
	exit 1
fi
report=$(curl -s --max-time 5 "$mgmt/actuator/engine")
annotate notice "Image start" "docker run to the first ready answer: $ready_ms ms (GitHub runner, --memory=1g, no CPU limit)
$(docker logs "$name" 2>&1 | grep -E 'Started EngineApplication|Runtime: |entrypoint: pid1=' | head -n 3)
engine report stats.runtime: $(jq -c '.stats.runtime' <<<"$report")
image size: $(($(docker image inspect -f '{{.Size}}' "$image") / 1048576)) MiB"

# --- Inside the image ---------------------------------------------------------------------------------
pid1=$(docker exec "$name" cat /proc/1/comm)
pid1_cmd=$(docker exec "$name" sh -c "tr '\0' ' ' < /proc/1/cmdline")
pg_user=$(docker exec "$name" sh -c 'stat -c %U "/proc/$(head -n 1 "$PGDATA/postmaster.pid")"')
engine_user=$(docker exec "$name" sh -c 'for p in /proc/[0-9]*; do if [ "$(cat "$p/comm" 2>/dev/null)" = engine ]; then stat -c %U "$p"; fi; done' | head -n 1)
dsm=$(docker exec -u postgres "$name" psql -XAtq -c 'SHOW dynamic_shared_memory_type')
sync_commit=$(docker exec -u postgres "$name" psql -XAtq -c 'SHOW synchronous_commit')
pg_version=$(docker exec -u postgres "$name" psql -XAtq -c 'SHOW server_version')
listeners=$(docker exec "$name" sh -c 'cat /proc/net/tcp /proc/net/tcp6' | awk '$4 == "0A" { print $2 }' | sort -u | tr '\n' ' ')
annotate notice "Inside the image" "PID 1: $pid1 ($pid1_cmd)
PostgreSQL $pg_version runs as: $pg_user; the engine runs as: $engine_user
SHOW dynamic_shared_memory_type = $dsm; SHOW synchronous_commit = $sync_commit
listening sockets (/proc/net/tcp and tcp6, hex address:port): $listeners"
[ "$pid1" = tini ] || fail "PID 1" "PID 1 is $pid1, not tini"
[ "$pg_user" = postgres ] || fail "PostgreSQL user" "PostgreSQL runs as $pg_user, not postgres"
[ "$engine_user" = engine ] || fail "Engine user" "The engine runs as $engine_user, not engine"
[ "$dsm" = mmap ] || fail "dynamic_shared_memory_type" "SHOW dynamic_shared_memory_type says $dsm, not mmap"
[ "$sync_commit" = off ] || fail "synchronous_commit" "SHOW synchronous_commit says $sync_commit, not off"

# --- Ports (D37) -------------------------------------------------------------------------------------
port_lines=()
expect_status() {
	local url=$1 want=$2 got
	got=$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "$url")
	port_lines+=("$url -> $got (want $want)")
	[ "$got" = "$want" ] || fail "Port check" "$url answered $got, not $want"
}
expect_status "$api/actuator/health" 404
expect_status "$api/actuator/engine" 404
expect_status "$api/bank/charges" 404
expect_status "$api/callbacks/pretend-bank" 404
expect_status "$mgmt/actuator/health" 200
expect_status "$mgmt/actuator/health/readiness" 200
expect_status "$mgmt/actuator/engine" 200
expect_status "$mgmt/actuator" 404
expect_status "$mgmt/api/v1/shows" 404
expect_status "$mgmt/bank/charges" 404
# From outside the container, at its own address: 8080 and 8081 answer; Pretend Bank (8090) and
# PostgreSQL (5432) are bound to 127.0.0.1 inside it, so they refuse.
ip=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$name")
for port in 8080 8081 8090 5432; do
	if timeout 3 bash -c "exec 3<>/dev/tcp/$ip/$port" 2>/dev/null; then reach=open; else reach=refused; fi
	port_lines+=("container address port $port: $reach")
	case "$port:$reach" in
	8080:open | 8081:open | 8090:refused | 5432:refused) ;;
	*) fail "Port check" "port $port at the container's address is $reach" ;;
	esac
done
annotate notice "Port checks" "$(printf '%s\n' "${port_lines[@]}")"

# --- The smoke test: one whole show --------------------------------------------------------------------
if node scripts/play.mjs "$api" --report "$mgmt" >"$tmp/play.log" 2>&1; then
	annotate notice "Smoke-test show" "scripts/play.mjs played one whole show in the image (exit 0):
$(grep -E 'POST /shows|result |ticket |polls;|^play: (ok|FAILED)' "$tmp/play.log")"
	# The container's peak memory and CPU time over the whole show (the cgroup's, PostgreSQL included),
	# from the engine report, for Section 14's "fit in 1 GiB" row until M9 measures it on Cloudflare.
	after=$(curl -s --max-time 5 "$mgmt/actuator/engine")
	annotate notice "Engine report after the show" "stats.runtime: $(jq -c '.stats.runtime' <<<"$after" 2>&1)"
else
	fail "Smoke-test show" "scripts/play.mjs failed:
$(tail -n 20 "$tmp/play.log")
The container's errors:
$(container_errors 30)"
fi

# --- docker stop: both processes end within 10 s -------------------------------------------------------
stop_started=$(date +%s%N)
docker stop -t 10 "$name" >/dev/null
stop_ms=$(ms_since "$stop_started")
exit_code=$(docker inspect -f '{{.State.ExitCode}}' "$name")
stop_log=$(docker logs "$name" 2>&1 | grep -E 'entrypoint: (the engine exited|stopping PostgreSQL)|database system is shut down|Commencing graceful shutdown|Graceful shutdown complete' | tail -n 6)
annotate notice "docker stop" "docker stop -t 10 returned after $stop_ms ms; exit code $exit_code (137 would mean killed at 10 s)
$stop_log"
if [ "$exit_code" != 0 ] || [ "$stop_ms" -ge 10000 ]; then
	fail "docker stop" "exit code $exit_code after $stop_ms ms. The container's log:
$(container_log 40)"
fi
engine_line=$(grep -n 'entrypoint: the engine exited' <<<"$stop_log" | cut -d: -f1 | head -n 1)
pg_line=$(grep -n 'database system is shut down' <<<"$stop_log" | cut -d: -f1 | tail -n 1)
if [ -z "$engine_line" ] || [ -z "$pg_line" ] || [ "$engine_line" -ge "$pg_line" ]; then
	fail "Stop order" "The log does not show the engine stopping before PostgreSQL:
$stop_log"
fi
docker rm -f "$name" >/dev/null 2>&1 || true

if [ "$failures" -gt 0 ]; then
	echo "check-image: $failures check(s) failed"
	exit 1
fi
echo "check-image: every check passed"
