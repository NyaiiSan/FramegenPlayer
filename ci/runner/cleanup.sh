#!/usr/bin/env bash
# This script lives beside the runner directory. Never take a path from a job.
set -euo pipefail
root=$(dirname "$(realpath "$0")")
[[ -f "$root/runner/.runner" && "$root" != / ]]
workspace="$root/runner/_work/FramegenPlayer/FramegenPlayer"
[[ "$(realpath -m "$workspace")" == "$workspace" ]]

# The runner handles jobs serially. Catch containers left after a cancelled client.
containers=$(docker ps -aq --filter label=dev.framegen.runner=framegen-debian)
for id in $containers; do
    [[ "$id" =~ ^[a-f0-9]+$ ]]
    docker rm -f "$id" >/dev/null || ! docker inspect "$id" >/dev/null 2>&1
done
[[ -d "$workspace" ]] || exit 0
if [[ ${1:-} == outputs ]]; then
    # Leave Git metadata for the checkout action's post-job step.
    for item in build app/build .local; do
        path="$workspace/$item"
        [[ "$(realpath -m "$path")" == "$path" ]]
        rm -rf --one-file-system -- "$path"
    done
else
    find "$workspace" -xdev -mindepth 1 -maxdepth 1 -exec rm -rf --one-file-system -- {} +
fi
