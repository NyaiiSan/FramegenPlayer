#!/usr/bin/env bash
set -euo pipefail

if [[ "${GITHUB_ACTIONS:-}" != true ]]; then
    exec ./gradlew "$@"
fi

# A repository answering 429/5xx can be disabled for the whole invocation.
# Retry in a new invocation, switching between the mirror and the original
# project repositories. Never retry compiler errors or failing tests.
log=$(mktemp)
trap 'rm -f "$log"' EXIT
delays=(0 15 45)
for attempt in 0 1 2; do
    args=(--max-workers=2)
    if (( attempt != 1 )); then
        args+=(--init-script ci/central-mirror.gradle)
    fi
    delay=${delays[attempt]}
    if (( delay > 0 )); then
        echo "::warning::Dependency download failed, switching repositories in ${delay}s"
        sleep "$delay"
    fi
    if ./gradlew "${args[@]}" "$@" 2>&1 | tee "$log"; then
        exit 0
    else
        status=$?
    fi
    if ! grep -Eq 'Received status code (429|500|502|503|504)( |$)|Could not (GET|HEAD) .* (timed out|Connection reset)' "$log"; then
        exit "$status"
    fi
done
exit "$status"
