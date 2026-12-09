#!/bin/sh
# The engine container's start script (ARCHITECTURE.md Section 9), run by tini, which is PID 1, as root.
#
# 1. Starts PostgreSQL as the postgres user (through gosu; PostgreSQL refuses to run as root).
#    `pg_ctl -w` returns once it accepts connections.
# 2. Records the container checks that M9 reads on Cloudflare (PID 1, the user PostgreSQL runs as, the
#    size of /dev/shm, two PostgreSQL settings) in SEATRUSH_CONTAINER_CHECKS, which the engine report
#    carries (stats.runtime.container), since nothing else of the container's output can be read there.
# 3. Starts the engine as the `engine` user, with an explicit heap, and waits on it.
#
# On SIGTERM or SIGINT it stops the engine first, then PostgreSQL (`pg_ctl stop -m fast`), and exits 0. If
# the engine exits by itself, it stops PostgreSQL and exits with the engine's code, so the container stops
# and the Durable Object's monitor() reports it.
set -eu

# The engine's heap. The instance has 1 GiB (D4, `basic`), which PostgreSQL shares.
ENGINE_HEAP="${ENGINE_HEAP:-384m}"

stopping=0
engine_pid=
on_signal() {
	stopping=1
	if [ -n "$engine_pid" ]; then
		kill -TERM "$engine_pid" 2>/dev/null || true
	fi
}
trap on_signal TERM INT

echo "entrypoint: starting PostgreSQL"
gosu postgres pg_ctl -D "$PGDATA" -w -t 60 start

pg_pid=$(head -n 1 "$PGDATA/postmaster.pid")
# Busybox-free parsing: df -P prints one line per file system after its header.
shm_kib=$(df -Pk /dev/shm | tail -n 1 | { read -r _ size _; echo "$size"; })
dsm=$(gosu postgres psql -XAtq -c 'SHOW dynamic_shared_memory_type')
sync_commit=$(gosu postgres psql -XAtq -c 'SHOW synchronous_commit')
SEATRUSH_CONTAINER_CHECKS="pid1=$(cat /proc/1/comm) postgresUser=$(stat -c %U "/proc/$pg_pid") devShmKiB=$shm_kib dynamicSharedMemoryType=$dsm synchronousCommit=$sync_commit"
export SEATRUSH_CONTAINER_CHECKS
echo "entrypoint: $SEATRUSH_CONTAINER_CHECKS"

status=0
if [ "$stopping" -eq 0 ]; then
	echo "entrypoint: starting the engine"
	gosu engine /opt/seatrush/engine "-Xmx$ENGINE_HEAP" \
		--spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/seatrush \
		--spring.datasource.username=engine &
	engine_pid=$!
	# A signal between the start and the line above found no engine to stop.
	if [ "$stopping" -eq 1 ]; then
		kill -TERM "$engine_pid" 2>/dev/null || true
	fi
	# A trapped signal cuts `wait` short; wait again until the engine has exited.
	while :; do
		if wait "$engine_pid"; then status=0; else status=$?; fi
		kill -0 "$engine_pid" 2>/dev/null || break
	done
	echo "entrypoint: the engine exited with $status"
fi

echo "entrypoint: stopping PostgreSQL"
gosu postgres pg_ctl -D "$PGDATA" -m fast -w -t 20 stop || true

# A stop that was asked for ends the container cleanly; SIGTERM's 143 is the engine's answer to it.
if [ "$stopping" -eq 1 ] && { [ "$status" -eq 0 ] || [ "$status" -eq 143 ]; }; then
	exit 0
fi
exit "$status"
