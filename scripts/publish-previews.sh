#!/usr/bin/env bash
# Upload a versioned preview set to the public "feeds" R2 bucket.
#
#   publish-previews.sh EP GUID [SHOW] [DIR]
#
# Key layout (GUID makes it hard to stumble on; versions are frozen):
#   s3://feeds/previews/<show>/<guid>/index.html
#   s3://feeds/previews/<show>/<guid>/v001/...
#   s3://feeds/previews/<show>/<guid>/latest/...
# Public URL: https://feeds.jupiterbroadcasting.com/previews/<show>/<guid>/
#
# Run version-previews.py first so index.html and versions/ are current.
# Pattern follows feed-fusion/update_feed.sh: S3 endpoint override, explicit
# creds, no ACLs (R2 public access is a bucket/domain setting), Content-Type
# set at upload time because R2 does not infer it.
set -euo pipefail

EP="${1:?usage: publish-previews.sh EP GUID [SHOW] [DIR]}"
GUID="${2:?usage: publish-previews.sh EP GUID [SHOW] [DIR]}"
SHOW="${3:-lup}"
DIR="${4:-/tmp/opencode/preview${EP}}"

for f in index.html \
         "link-hoarder-rendered-ep${EP}.html" \
         "link-hoarder-rendered-ep${EP}-members.html" \
         "episode-links-ep${EP}.md" \
         "episode-links-ep${EP}-members.md"; do
  [ -f "$DIR/$f" ] || { echo "missing $DIR/$f" >&2; exit 1; }
done

# R2 creds live in feed-fusion's .env; this repo carries no secrets.
if [ -z "${R2_ACCESS_KEY:-}" ]; then
  for candidate in \
    "${FEED_FUSION_DIR:-$HOME/src/feed-fusion}/.env" \
    "/run/media/wes/5981c4e8-fb33-4d30-b1b5-5dacb4e7b50a/home/wes/src/feed-fusion/.env"; do
    if [ -f "$candidate" ]; then
      set -a; . "$candidate"; set +a
      break
    fi
  done
fi
[ -n "${R2_ACCESS_KEY:-}" ] && [ -n "${R2_SECRET:-}" ] && [ -n "${R2_ACCOUNT_ID:-}" ] \
  || { echo "R2 creds unavailable (source feed-fusion/.env)" >&2; exit 1; }
export AWS_ACCESS_KEY_ID="$R2_ACCESS_KEY"
export AWS_SECRET_ACCESS_KEY="$R2_SECRET"
export AWS_REGION=auto AWS_DEFAULT_REGION=auto
ENDPOINT="https://${R2_ACCOUNT_ID}.r2.cloudflarestorage.com"

# nix develop in feed-fusion is broken for s5cmd; nix run is the proven path.
s5cmd() {
  if type -P s5cmd >/dev/null 2>&1; then command s5cmd --endpoint-url "$ENDPOINT" "$@"
  else nix run nixpkgs#s5cmd -- --endpoint-url "$ENDPOINT" "$@"; fi
}
put() { # file, destination key, content-type, cache-control
  s5cmd cp --content-type "$3" --cache-control "$4" "$1" "$2"
}
BUCKET="s3://feeds/previews/${SHOW}/${GUID}"

# Mutable files: no-cache, so a fresh pull shows up immediately.
put "$DIR/index.html" "$BUCKET/index.html" "text/html; charset=utf-8" "no-cache"
put "$DIR/index.html" "$BUCKET/latest/index.html" "text/html; charset=utf-8" "no-cache"
for f in "link-hoarder-rendered-ep${EP}.html" \
         "link-hoarder-rendered-ep${EP}-members.html"; do
  put "$DIR/$f" "$BUCKET/$f" "text/html; charset=utf-8" "no-cache"
done
for f in "episode-links-ep${EP}.md" \
         "episode-links-ep${EP}-members.md"; do
  put "$DIR/$f" "$BUCKET/$f" "text/markdown; charset=utf-8" "no-cache"
done

# Frozen pulls: key includes GUID + version, so a day of cache is safe.
for version in "$DIR"/versions/v[0-9][0-9][0-9]; do
  [ -d "$version" ] || continue
  name="$(basename "$version")"
  for f in "$version"/*; do
    case "$(basename "$f")" in
      *.html) ct="text/html; charset=utf-8" ;;
      *.json) ct="application/json; charset=utf-8" ;;
      *.md)   ct="text/markdown; charset=utf-8" ;;
      *)      ct="application/octet-stream" ;;
    esac
    put "$f" "$BUCKET/versions/$name/$(basename "$f")" "$ct" "public, max-age=86400"
  done
done

URL="https://feeds.jupiterbroadcasting.com/previews/${SHOW}/${GUID}/"
echo "index: $URL"
echo "verify: curl -s -o /dev/null -w '%{http_code} %{content_type}\\n' ${URL}index.html"
