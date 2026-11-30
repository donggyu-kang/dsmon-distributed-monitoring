#!/bin/sh
# Run the DSMon experiment tools (Java, in a container) from the repository root on Linux/macOS:
#   sh monitor/tools/dsmon.sh experiments E1_cpu:5
# Extra docker options (e.g. an SSH key for the multi-VM runner) can be passed in DSMON_DOCKER_OPTS.
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
# shellcheck disable=SC2086
exec docker run --rm -i \
  -v /var/run/docker.sock:/var/run/docker.sock \
  -v "$ROOT:/work" \
  --network sockshop ${DSMON_IP:+--ip $DSMON_IP} \
  -e API="${API:-http://collector:8080}" -e REP_START -e SHOTS -e SOAK_MIN -e INGEST_S \
  -e NODE3_SSH -e PEERS -e FAULT_SCRIPT \
  $DSMON_DOCKER_OPTS \
  dsmon/tools:latest "$@"
