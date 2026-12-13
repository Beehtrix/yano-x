#!/bin/bash
# Sourced first by each ADR-073 drill, before qa/harness/common.sh and before any trap: RUN becomes an absolute,
# empty directory, and the drill's PID file lives in it, so a drill only ever stops the processes it started.
case "${RUN:-}" in
  "") echo "set RUN to an empty working directory" >&2; exit 2 ;;
esac
mkdir -p "$RUN" || exit 2
RUN=$(cd "$RUN" && pwd) || exit 2
if [ -n "$(ls -A "$RUN")" ]; then echo "RUN $RUN is not empty; use a new directory" >&2; exit 2; fi
export RUN SP=$RUN PIDFILE=$RUN/pids.txt
