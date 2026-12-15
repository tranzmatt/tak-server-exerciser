#!/usr/bin/env bash
# Checks that the TAKX methods the adapter calls (plugin/api-calls.txt) still exist in a TAKX install.
# Not run in CI: it needs a real TAKX, which CI does not have.
#   ./check-api.sh [--platform DIR] [--calls FILE]
set -euo pipefail
cd "$(dirname "$0")"
PLATFORM=/opt/TAKX-CIV
CALLS=plugin/api-calls.txt
while [ $# -gt 0 ]; do
  case "$1" in
    --platform) PLATFORM="$2"; shift 2;;
    --calls) CALLS="$2"; shift 2;;
    *) echo "usage: $0 [--platform DIR] [--calls FILE]" >&2; exit 2;;
  esac
done
ls "$PLATFORM"/load/platform-*.jar >/dev/null 2>&1 || { echo "no TAKX platform jar under $PLATFORM/load" >&2; exit 2; }
CP="$(find "$PLATFORM/load" "$PLATFORM/lib" "$PLATFORM/modules" -name '*.jar' 2>/dev/null | tr '\n' ':')"
VERSION="$(unzip -p "$(ls "$PLATFORM"/load/platform-*.jar | head -1)" META-INF/MANIFEST.MF | tr -d '\r' | sed -n 's/^Implementation-Version: //p')"

declare -A listing
missing=0
checked=0
while IFS= read -r line || [ -n "$line" ]; do
  case "$line" in ''|'#'*) continue;; esac
  cls="${line%%#*}"
  method="${line#*#}"
  if [ -z "${listing[$cls]+x}" ]; then
    listing[$cls]="$(javap -cp "$CP" "$cls" 2>/dev/null || echo __NO_CLASS__)"
  fi
  checked=$((checked + 1))
  if [ "${listing[$cls]}" = "__NO_CLASS__" ]; then
    echo "MISSING CLASS  $cls"; missing=$((missing + 1))
  elif ! grep -q -E "[ .]${method}\(" <<<"${listing[$cls]}"; then
    echo "MISSING METHOD $cls#$method"; missing=$((missing + 1))
  fi
done < "$CALLS"

if [ "$missing" -gt 0 ]; then
  echo "FAIL: $missing of $checked TAKX calls are missing in TAKX $VERSION ($PLATFORM)" >&2
  exit 1
fi
echo "ok: all $checked TAKX calls the adapter makes exist in TAKX $VERSION ($PLATFORM)"
