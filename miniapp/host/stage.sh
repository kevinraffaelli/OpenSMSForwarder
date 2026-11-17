#!/usr/bin/env bash
# Builds the Mini App deploy folder for the Cloudflare Worker (Specification §13.1, §13.6).
# The only way to make a deploy folder: it copies exactly the deployed files of §13.1
# plus the two Cloudflare files, and nothing else (no test/, package.json, testvectors/).
#
#   miniapp/host/stage.sh <out-dir>     # <out-dir> must be new or empty, outside the repo
#
# Then upload that folder to the same Worker in the Cloudflare dashboard (or run
# `npx wrangler deploy --assets <out-dir> --name <worker>` from outside the repo), and
# run miniapp/host/verify.sh <url>.
set -euo pipefail

# Specification §13.1 "Deployed files". app.test.js checks this list against the spec.
FILES=(index.html quiet.js app.js crypto.js style.css vendor/telegram-web-app.js)
# Cloudflare only: _headers is read by Cloudflare and never served; 404.html gives unknown
# paths a real 404 instead of a single-page-app fallback (Specification §13.6).
HOST_FILES=(_headers 404.html)

if [ $# -ne 1 ]; then
  echo "usage: $0 <out-dir>" >&2
  exit 2
fi

miniapp="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
repo="$(cd "$miniapp/.." && pwd -P)"
out="$1"

if [ -e "$out" ] && [ -n "$(ls -A "$out")" ]; then
  echo "refusing: $out is not empty" >&2
  exit 1
fi
mkdir -p "$out"
out="$(cd "$out" && pwd -P)"
case "$out/" in
  "$repo"/*) echo "refusing: $out is inside the repo" >&2; rmdir "$out" 2>/dev/null || true; exit 1 ;;
esac

# mkdir + cp + chmod rather than GNU `install -D`, which BSD and macOS don't have.
copy() {
  mkdir -p "$(dirname "$2")"
  cp "$1" "$2"
  chmod 644 "$2"
}
# GNU coreutils has sha256sum; macOS has shasum. Both print "<hash>  <file>".
if command -v sha256sum >/dev/null 2>&1; then
  sha256() { sha256sum "$@"; }
else
  sha256() { shasum -a 256 "$@"; }
fi

for f in "${FILES[@]}"; do
  copy "$miniapp/$f" "$out/$f"
done
for f in "${HOST_FILES[@]}"; do
  copy "$miniapp/host/cloudflare/$f" "$out/$f"
done

echo "Staged in $out:"
(cd "$out" && find . -type f | sed 's|^\./||' | LC_ALL=C sort | while IFS= read -r f; do sha256 "$f"; done)
