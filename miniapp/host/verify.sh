#!/usr/bin/env bash
# Checks a published Mini App against the repo (Specification §13.1, §13.5, §13.6).
#
#   miniapp/host/verify.sh https://<worker>.<account-subdomain>.workers.dev/
#
# Prints PASS/FAIL per check and exits 1 on any failure. Uses only curl and sha256sum
# (shasum on macOS); never follows a redirect, and only speaks HTTPS.
set -uo pipefail

# Specification §13.1 "Deployed files" (same list as stage.sh; app.test.js checks both).
FILES=(index.html quiet.js app.js crypto.js style.css vendor/telegram-web-app.js)
# Repo and tooling paths that must not be served.
ABSENT=(test/harness.html test/harness.js test/app.test.js test/crypto.test.js package.json
  testvectors/crypto-v1.json testvectors/generate-crypto-v1.mjs Specification.md
  _headers host/stage.sh host/verify.sh host/cloudflare/_headers miniapp/index.html .git/config)

if [ $# -ne 1 ]; then
  echo "usage: $0 https://<host>/<path>/" >&2
  exit 2
fi
base="$1"
case "$base" in
  https://*/) ;;
  *) echo "the URL must start with https:// and end with /" >&2; exit 2 ;;
esac
origin="$(printf '%s' "$base" | sed -E 's|^(https://[^/]+).*|\1|')"

miniapp="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
spec="$miniapp/../Specification.md"
csp="$(sed -n 's/^  Content-Security-Policy: //p' "$miniapp/host/cloudflare/_headers")"
vendor_sha="$(grep '^| `telegram-web-app.js`' "$spec" | sed -E 's/.*SHA-256 `([0-9a-f]{64})`.*/\1/')"

# GNU coreutils has sha256sum; macOS has shasum. Both print the hash first.
if command -v sha256sum >/dev/null 2>&1; then
  sha256() { sha256sum "$@"; }
else
  sha256() { shasum -a 256 "$@"; }
fi

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
fails=0
pass() { echo "PASS $*"; }
fail() { echo "FAIL $*"; fails=$((fails + 1)); }

# fetch <url>: body → $tmp/body, headers → $tmp/head; sets status, ctype and redirect
# (status 000 when the request fails).
fetch() {
  local meta
  meta="$(curl -sS --proto '=https' --max-redirs 0 --connect-timeout 10 --max-time 30 \
    -o "$tmp/body" -D "$tmp/head" -w '%{http_code}\n%{content_type}\n%{redirect_url}' "$1")"
  status="$(sed -n 1p <<<"$meta")"; ctype="$(sed -n 2p <<<"$meta")"; redirect="$(sed -n 3p <<<"$meta")"
  status="${status:-000}"
}
header() { grep -i "^$1:" "$tmp/head" | head -n1 | sed -E 's/^[^:]*:[[:space:]]*//; s/\r$//'; }

for f in "${FILES[@]}"; do
  if [ "$f" = index.html ]; then url="$base"; else url="$base$f"; fi
  fetch "$url"
  [ "$status" = 200 ] && pass "$f: 200" || { fail "$f: status $status ($url)"; continue; }

  case "$f" in
    *.html) want='^text/html' ;;
    # Any "JavaScript MIME type" of the WHATWG MIME Sniffing standard: module scripts and
    # nosniff accept all of them (Cloudflare serves application/x-javascript).
    *.js) want='^((application|text)/(x-)?(javascript|ecmascript)|text/(javascript1\.[0-5]|jscript|livescript))(;|$)' ;;
    *.css) want='^text/css' ;;
  esac
  [[ "$ctype" =~ $want ]] && pass "$f: Content-Type $ctype" || fail "$f: Content-Type $ctype"

  served="$(sha256 < "$tmp/body" | cut -d' ' -f1)"
  repo="$(sha256 < "$miniapp/$f" | cut -d' ' -f1)"
  [ "$served" = "$repo" ] && pass "$f: SHA-256 equals the repo" || fail "$f: SHA-256 $served != repo $repo"
  if [ "$f" = vendor/telegram-web-app.js ]; then
    [ "$served" = "$vendor_sha" ] && pass "$f: SHA-256 equals §1" || fail "$f: SHA-256 != §1 $vendor_sha"
  fi

  [ "$(header x-content-type-options)" = nosniff ] && pass "$f: nosniff" || fail "$f: X-Content-Type-Options"
  [ "$(header referrer-policy)" = no-referrer ] && pass "$f: no-referrer" || fail "$f: Referrer-Policy"
  [[ "$(header cache-control)" == *no-cache* ]] && pass "$f: Cache-Control no-cache" || fail "$f: Cache-Control '$(header cache-control)'"
  [ "$(header content-security-policy)" = "$csp" ] && pass "$f: CSP header" || fail "$f: CSP header '$(header content-security-policy)'"
done

for p in "${ABSENT[@]}"; do
  fetch "$base$p"
  [ "$status" = 404 ] && pass "/$p: 404" || fail "/$p: status $status (expected 404)"
done

# /index.html may redirect (Cloudflare drops index.html), but never off the host.
fetch "${base}index.html"
case "$status" in
  200) pass "index.html: 200 without redirect" ;;
  30[1278])
    case "$redirect" in
      "$origin"/*) pass "index.html: $status → $redirect (same host)" ;;
      *) fail "index.html: $status redirects off the host → $redirect" ;;
    esac ;;
  *) fail "index.html: status $status" ;;
esac

if [ "$fails" -eq 0 ]; then echo "ALL PASS"; else echo "$fails FAILED"; exit 1; fi
