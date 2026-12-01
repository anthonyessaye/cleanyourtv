#!/usr/bin/env bash
# Local addition (not upstream): push the Home Assistant settings for the power line (TopPower) to the launcher.
#
# Usage: TV_HOST=<tv ip> launcher/ha-power.sh backup/home-assistant.json
#        TV_HOST=<tv ip> launcher/ha-power.sh --off          # remove the settings, the line disappears
#
# The file:
#   {"url": "http://192.168.1.10:8123", "token": "<long-lived access token>",
#    "labels": {"switch.washer_x": "Washer"}, "hide": ["switch.something_y"], "mains": ["switch.main_z"]}
# Every Home Assistant switch with a matching <name>_power sensor is a breaker and shows up on its own; labels (short
# names, up to 16 characters, shown first in that order), hide and mains (breakers that measure a whole supply: their
# power is the total) are optional. Keep the file in backup/ (git-ignored).
#
# It goes through the launcher's ThemeProvider, which only the adb shell can write to. The launcher takes it into
# its private storage and deletes it within 15 seconds while Home is on screen (or the next time Home opens).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PY="$ROOT/tools/venv/bin/python"
[ -x "$PY" ] || PY=python3
URI="content://com.gathin.tvhome.theme/home-assistant.json"
STAGE="/data/local/tmp/home-assistant.json"

if [ "${1:-}" = "" ] || [ "${1:-}" = "--help" ]; then
  sed -n '2,15p' "$0" | sed 's/^# \{0,1\}//'
  exit 2
fi
if [ -z "${TV_HOST:-}" ]; then
  echo "set TV_HOST to the TV IP address, e.g. TV_HOST=192.168.1.50 $0 $1" >&2
  exit 2
fi

if [ "$1" = "--off" ]; then
  src="$(mktemp)"
  trap 'rm -f "$src"' EXIT
  echo '{"url": "", "token": ""}' > "$src"
else
  src="$1"
  [ -r "$src" ] || { echo "cannot read $src" >&2; exit 2; }
  "$PY" -c 'import json,sys
d=json.load(open(sys.argv[1]))
assert d.get("url","").startswith(("http://","https://")), "url must start with http:// or https://"
assert d.get("token"), "token is empty"' "$src" || { echo "$src is not a valid settings file" >&2; exit 2; }
fi

"$PY" "$ROOT/tools/b64push.py" "$src" "$STAGE" >/dev/null
out="$("$PY" "$ROOT/tools/tv.py" "content write --uri $URI < $STAGE; echo status=\$?; rm -f $STAGE")"
case "$out" in
  *status=0*) echo "pushed; the power line updates within 15 seconds while Home is on screen" ;;
  *) echo "the launcher refused the file: $out" >&2; exit 1 ;;
esac
