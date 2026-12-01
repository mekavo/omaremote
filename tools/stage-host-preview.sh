#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 1 || ! -d $1 ]]; then
    printf 'Usage: %s OUTPUT_DIRECTORY\n' "$0" >&2
    exit 64
fi
output=$(realpath -- "$1")
root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
stage="$work/package"
source="$work/source"
mkdir -- "$stage" "$source"
cd -- "$root"

commit=$(git rev-parse HEAD)
target=x86_64-unknown-linux-gnu
git archive "$commit" linux-server tools/install-host-preview.sh | tar -x -C "$source"
cargo build --locked --release --target "$target" --target-dir "$work/target" \
    --manifest-path "$source/linux-server/Cargo.toml"
binary="$work/target/$target/release/omaremote-host"
python3 - "$binary" <<'ELF'
import struct
import sys

with open(sys.argv[1], "rb") as binary:
    header = binary.read(20)
if (len(header) != 20 or header[:7] != b"\x7fELF\x02\x01\x01"
        or struct.unpack_from("<H", header, 18)[0] != 62):
    sys.exit("Expected an x86-64 ELF host executable")
ELF
git archive "$commit" LICENSE bin/omaremote-host release/early-preview/notices/host \
    linux-server/desktop linux-server/media/omaremote-media.py \
    linux-server/omarchy-lock/RemoteUnlock.qml \
    tools/omaremote-lock-adapter.py tools/omaremote-owner.py tools/omaremote-session.py \
    android-client/app/src/main/res/drawable-nodpi/omaremote_emblem.png |
    tar -x -C "$stage"
mkdir -p -- "$stage/linux-server/target/release"
install -m 0755 "$binary" "$stage/linux-server/target/release/"
printf '%s\n' "$commit" >"$stage/SOURCE-COMMIT"
(
    cd -- "$stage"
    find . -type f ! -path ./SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS
    tar -czf "$output/omaremote-host-x86_64.tar.gz" .
)
(
    cd -- "$output"
    {
        cat "$source/tools/install-host-preview.sh"
        printf '%s\n' __OMAREMOTE_HOST_ARCHIVE__
        cat omaremote-host-x86_64.tar.gz
    } > omaremote-host-install-x86_64.sh
    sha256sum omaremote-host-x86_64.tar.gz > SHA256SUMS
    sha256sum omaremote-host-install-x86_64.sh > omaremote-host-install-x86_64.sh.sha256
)
