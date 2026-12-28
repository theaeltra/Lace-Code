#!/data/data/com.termux/files/usr/bin/bash
# Builds everything.
set -euo pipefail

readonly OUT="${1:-dist}"

build() {
  local name="$1"
  if [[ -z "$name" ]]; then
    echo "usage: build NAME" >&2
    return 2
  fi
  cargo build --release -p "$name" && cp "target/release/$name" "$OUT/"
}

mkdir -p "$OUT"
for crate in app host; do
  build "$crate" || exit $?
done
