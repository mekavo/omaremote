#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 1 || ! -d $1 ]]; then
    printf 'Usage: %s OUTPUT_DIRECTORY\n' "$0" >&2
    exit 64
fi
output=$(realpath -- "$1")
root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
stage=$(mktemp -d)
trap 'rm -rf -- "$stage"' EXIT
cd -- "$root"

commit=$(git rev-parse HEAD)
git archive "$commit" LICENSE bin/omaremote-host \
    linux-server/desktop linux-server/media/omaremote-media.py \
    linux-server/omarchy-lock/RemoteUnlock.qml \
    tools/omaremote-lock-adapter.py tools/omaremote-owner.py tools/omaremote-session.py \
    android-client/app/src/main/res/drawable-nodpi/omaremote_emblem.png |
    tar -x -C "$stage"
mkdir -p -- "$stage/linux-server/target/release"
install -m 0755 linux-server/target/release/omaremote-host "$stage/linux-server/target/release/"
printf '%s\n' "$commit" >"$stage/SOURCE-COMMIT"
(
    cd -- "$stage"
    find . -type f ! -path ./SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS
    tar -czf "$output/omaremote-host-x86_64.tar.gz" .
)
(cd -- "$output" && sha256sum omaremote-host-x86_64.tar.gz > SHA256SUMS)
