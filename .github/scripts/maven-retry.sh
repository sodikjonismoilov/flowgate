#!/usr/bin/env bash
set -uo pipefail

if (( $# == 0 )); then
  echo "Usage: maven-retry.sh <command> [args...]" >&2
  exit 2
fi

log_file="$(mktemp)"
trap 'rm -f "$log_file"' EXIT

for attempt in 1 2 3; do
  "$@" 2>&1 | tee "$log_file"
  status=${PIPESTATUS[0]}

  if (( status == 0 )); then
    exit 0
  fi

  if (( attempt == 3 )) || ! grep -Eiq 'status code: 429|HTTP 429|Too Many Requests' "$log_file"; then
    exit "$status"
  fi

  delay=$((attempt * 15))
  echo "Maven Central returned HTTP 429; retrying in ${delay}s (attempt $((attempt + 1))/3)."
  sleep "$delay"
done
