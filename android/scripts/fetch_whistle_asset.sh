#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
target="$repo_root/app/src/main/assets/whistle/whistle.cact"
url="https://huggingface.co/Cactus-Compute/whistle/resolve/b358ddadd89b7a713b5aa131f23032d3cca1b251/whistle.cact"
expected_size=16919407
expected_sha256="b6e02f048568ac5d01a2042556c658061e699acbc0aa2a1439f52f3d461dffeb"

verify_asset() {
    test -f "$1" &&
        test "$(wc -c < "$1" | tr -d '[:space:]')" = "$expected_size" &&
        test "$(shasum -a 256 "$1" | awk '{print $1}')" = "$expected_sha256"
}
if verify_asset "$target"; then
    printf 'Bundled Whistle verified: %s bytes\n' "$expected_size"
    exit 0
fi
if [[ "${1:-}" == "--verify-only" ]]; then
    printf 'Bundled Whistle missing or corrupt. Run scripts/fetch_whistle_asset.sh before building.\n' >&2
    exit 1
fi

mkdir -p "$(dirname "$target")"
tmp="$target.part"
trap 'rm -f "$tmp"' EXIT
curl --fail --location --retry 3 --connect-timeout 20 --max-time 900 --output "$tmp" "$url"
actual_size="$(wc -c < "$tmp" | tr -d '[:space:]')"
actual_sha256="$(shasum -a 256 "$tmp" | awk '{print $1}')"
test "$actual_size" = "$expected_size"
test "$actual_sha256" = "$expected_sha256"
mv "$tmp" "$target"
printf 'Whistle asset verified: %s bytes, %s\n' "$actual_size" "$actual_sha256"
