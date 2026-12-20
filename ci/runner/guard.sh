#!/usr/bin/env bash
# Installed outside the checkout. Reject unexpected jobs before their first step.
set -euo pipefail
repo=NyaiiSan/FramegenPlayer
if [[ ${GITHUB_EVENT_NAME:-} != workflow_dispatch ||
      ${GITHUB_REPOSITORY:-} != "$repo" || ${GITHUB_REPOSITORY_ID:-} != 1501833943 ||
      ${GITHUB_ACTOR_ID:-} != 122692574 || ${GITHUB_TRIGGERING_ACTOR:-} != NyaiiSan ||
      ${GITHUB_WORKFLOW_REF:-} != "$repo/.github/workflows/build.yml@refs/heads/"* ||
      ${GITHUB_JOB:-} != elite ]]; then
    echo "This runner accepts only owner-dispatched FrameGen Android builds." >&2
    exit 1
fi
root=$(dirname "$(realpath "$0")")
[[ "$GITHUB_WORKSPACE" == "$root/runner/_work/FramegenPlayer/FramegenPlayer" ]]
exec "$root/cleanup.sh"
