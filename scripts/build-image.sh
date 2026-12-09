#!/bin/sh
# Builds the engine's container image the way `wrangler deploy` does (ARCHITECTURE.md Section 9): the
# repository root as the context, engine/Dockerfile on standard input (so the root .dockerignore applies),
# linux/amd64 and no provenance. wrangler 4.171.0 runs
#   docker build --load -t <tag> --platform linux/amd64 --provenance=false -f - <context>
# Every workflow builds the image through this script. It needs Docker, so it runs in GitHub Actions, not
# on the Windows development machine.
#
#   scripts/build-image.sh [tag]        (default tag: seat-rush-engine:local)
set -eu
cd "$(dirname "$0")/.."
tag="${1:-seat-rush-engine:local}"
docker build --load -t "$tag" --platform linux/amd64 --provenance=false -f - . < engine/Dockerfile
