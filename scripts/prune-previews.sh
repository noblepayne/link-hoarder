#!/usr/bin/env bash
# Remove preview objects from R2.
#
#   prune-previews.sh EP GUID [SHOW]              # one episode's whole prefix
#   prune-previews.sh --older-than DAYS [SHOW]    # every older preview object
#
# Same credentials/endpoint pattern as publish-previews.sh.
set -euo pipefail

if [ -z "${R2_ACCESS_KEY:-}" ]; then
  for candidate in \
    "${FEED_FUSION_DIR:-$HOME/src/feed-fusion}/.env" \
    "/run/media/wes/5981c4e8-fb33-4d30-b1b5-5dacb4e7b50a/home/wes/src/feed-fusion/.env"; do
    if [ -f "$candidate" ]; then set -a; . "$candidate"; set +a; break; fi
  done
fi
[ -n "${R2_ACCESS_KEY:-}" ] && [ -n "${R2_SECRET:-}" ] && [ -n "${R2_ACCOUNT_ID:-}" ] \
  || { echo "R2 creds unavailable (source feed-fusion/.env)" >&2; exit 1; }
export AWS_ACCESS_KEY_ID="$R2_ACCESS_KEY"
export AWS_SECRET_ACCESS_KEY="$R2_SECRET"
export AWS_REGION=auto AWS_DEFAULT_REGION=auto
ENDPOINT="https://${R2_ACCOUNT_ID}.r2.cloudflarestorage.com"
s5cmd() {
  if type -P s5cmd >/dev/null 2>&1; then command s5cmd --endpoint-url "$ENDPOINT" "$@"
  else nix run nixpkgs#s5cmd -- --endpoint-url "$ENDPOINT" "$@"; fi
}

if [ "${1:-}" = "--older-than" ]; then
  days="${2:?usage: prune-previews.sh --older-than DAYS [SHOW]}"
  show="${3:-lup}"
  prefix="s3://feeds/previews/${show}/"
  listing="$(mktemp /tmp/opencode/preview-ls.XXXXXX)"
  commands="$(mktemp /tmp/opencode/preview-rm.XXXXXX)"
  s5cmd ls "$prefix*" > "$listing"
  python3 - "$listing" "$days" "$commands" <<'PY'
import datetime, re, sys
listing, days, out = sys.argv[1], int(sys.argv[2]), sys.argv[3]
cutoff = datetime.datetime.now() - datetime.timedelta(days=days)
kept = removed = 0
with open(out, "w") as f:
    for line in open(listing):
        m = re.match(r"^(\d{4}/\d{2}/\d{2} \d{2}:\d{2}:\d{2})\s+\d+\s+(s3://\S+)$", line.strip())
        if not m:
            continue
        when = datetime.datetime.strptime(m.group(1), "%Y/%m/%d %H:%M:%S")
        if when < cutoff:
            f.write(f"rm {m.group(2)}\n")
            removed += 1
        else:
            kept += 1
print(f"older than {days}d: removing {removed}, keeping {kept}")
PY
  if [ -s "$commands" ]; then s5cmd run "$commands"; fi
  rm -f "$listing" "$commands"
else
  ep="${1:?usage: prune-previews.sh EP GUID [SHOW]}"
  guid="${2:?usage: prune-previews.sh EP GUID [SHOW]}"
  show="${3:-lup}"
  s5cmd rm "s3://feeds/previews/${show}/${guid}/*"
  echo "removed s3://feeds/previews/${show}/${guid}/*"
fi
