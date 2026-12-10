# The engine's container image, linux/amd64 (ARCHITECTURE.md Section 9; D5, D6, D37). Built with the
# repository root as its context, by `wrangler deploy` (wrangler.live.jsonc: build_context ".") and by
# scripts/build-image.sh, which runs the same command; the root .dockerignore lets in only what this
# file copies.
#
# Base images are pinned by digest, with the tag each digest was read from (Section 9 records when).
# A newer one: read the tag's index digest from the registry's API, and change it here and there.

# Stage native-build: GraalVM Community 25 (JDK 25.0.5.1, Oracle Linux 10) compiles the engine into one
# Linux binary, so the C library it links against is chosen in this file, with the runtime image below.
FROM ghcr.io/graalvm/native-image-community:25i6-25.0.5.1-ol10@sha256:821333cda14e1f820a6905960f2ff415c6c8ef9fa4ee0978e5b04083bbea0feb AS native-build
# The Maven Wrapper unpacks Maven's zip with unzip. Without it, the wrapper fetches the .tar.gz instead,
# whose checksum is not the one .mvn/wrapper/maven-wrapper.properties pins, and stops.
RUN microdnf install -y unzip && microdnf clean all
WORKDIR /build
# .mvn/ whole: its maven.config gives ./mvnw the Maven Central settings here too (M1's second review).
COPY mvnw pom.xml ./
COPY .mvn/ .mvn/
# Maven itself, fetched by the wrapper before the sources come in. The wrapper calls curl once, silently,
# and never retries. That call failed at once in a31f1ad's and 6906d08's CI builds (2026-12-10 UTC, "curl:
# Failed to fetch ... apache-maven-3.10.2-bin.zip"; in 6906d08's, four tries 15 s apart all failed), and
# 72236eb's stopped at the same point. curl reads ~/.curlrc on every call, so it gets retries with backoff
# (honouring Retry-After) for up to 4 minutes and shows its error, and the step runs twice.
RUN printf 'retry = 8\nretry-all-errors\nretry-max-time = 240\nconnect-timeout = 20\nshow-error\n' > "$HOME/.curlrc"
RUN for try in 1 2; do ./mvnw -B -ntp --version && exit 0; sleep 30; done; exit 1
COPY shared/show-settings.json shared/
COPY engine/pom.xml engine/
COPY engine/src/main/ engine/src/main/
# -pl engine: a prefixed goal given at the root would also run on the aggregator (Section 9, found in M1).
RUN ./mvnw -B -ntp -pl engine -Pnative -Dmaven.test.skip=true native:compile

# The image that runs: PostgreSQL 18's official image (Debian 13; it brings gosu), tini, the binary and
# the start script.
FROM postgres:18@sha256:64c8b0d31e4ab6ea665e8426ea406a94bf52de3c05b3a4a8bf713704eefa9328
RUN apt-get update \
	&& apt-get install -y --no-install-recommends tini \
	&& rm -rf /var/lib/apt/lists/*
# The data directory lives outside /var/lib/postgresql, which the base image declares a volume. It is made
# here, at build time, and thrown away with the container (D6). PostgreSQL listens on 127.0.0.1 only, with
# small memory settings, mmap shared memory (so the size of /dev/shm in Cloudflare's VM does not matter)
# and synchronous_commit off. Trust authentication: only processes inside this container reach 127.0.0.1.
# The engine connects as `engine`, a role without superuser rights that owns the database `seatrush`.
ENV PGDATA=/var/lib/seatrush/postgres
RUN set -eux; \
	useradd --system --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin engine; \
	mkdir -p "$PGDATA"; \
	chown postgres:postgres "$PGDATA"; \
	chmod 700 "$PGDATA"; \
	gosu postgres initdb -D "$PGDATA" --username=postgres --auth=trust --encoding=UTF8; \
	{ \
		echo "listen_addresses = '127.0.0.1'"; \
		echo "max_connections = 20"; \
		echo "shared_buffers = 64MB"; \
		echo "dynamic_shared_memory_type = mmap"; \
		echo "synchronous_commit = off"; \
	} >> "$PGDATA/postgresql.conf"; \
	gosu postgres pg_ctl -D "$PGDATA" -w start; \
	gosu postgres psql -v ON_ERROR_STOP=1 -c "CREATE ROLE engine LOGIN" -c "CREATE DATABASE seatrush OWNER engine"; \
	gosu postgres pg_ctl -D "$PGDATA" -m fast -w stop
COPY --from=native-build /build/engine/target/engine /opt/seatrush/engine
COPY engine/entrypoint.sh /opt/seatrush/entrypoint.sh
RUN chmod 755 /opt/seatrush/engine /opt/seatrush/entrypoint.sh
# D37: the API and the management port. Pretend Bank (8090) and PostgreSQL (5432) are loopback only.
EXPOSE 8080 8081
# The base image stops with SIGINT; Cloudflare's stop is SIGTERM (signal(15)), and so is this image's.
STOPSIGNAL SIGTERM
# tini is PID 1: it reaps zombies and passes signals to the start script, which stops the engine first.
ENTRYPOINT ["/usr/bin/tini", "--", "/opt/seatrush/entrypoint.sh"]
