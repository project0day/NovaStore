#!/usr/bin/env bash
# Builds repo/index-v1.json — the "Nova Apps" repository that Nova Store
# ships as a built-in source (your own apps: Nova Store, Zephyr Browser,
# the messenger…). Nova Store then finds and installs their updates like
# any F-Droid repository: real versionCodes, signer check, sha256.
#
# APK files stay in GitHub Releases; the index only points at them.
#
# Usage:  tools/nova-repo/make-index.sh            (reads repo/apps.conf)
#
# repo/apps.conf — one line per published APK, fields separated by " | ":
#   local APK path | download URL | summary | description | icon URL | category | license
# (summary/description/icon/category are taken from the newest line of
# each app; lines starting with # are comments).
#
# Store-page texts and screenshots, F-Droid "localized" style, optional:
#   repo/meta/<package>/<locale>/title.txt        app name in that language
#   repo/meta/<package>/<locale>/summary.txt      one line
#   repo/meta/<package>/<locale>/description.txt  HTML allowed
#   repo/meta/<package>/<locale>/screenshots.txt  one image URL per line
# Nova Store shows the locale that matches the phone, en-US otherwise.
#
# Then commit + push repo/index-v1.json: phones pick it up on their next
# repository refresh.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
CONF="$ROOT/repo/apps.conf"
OUT="$ROOT/repo/index-v1.json"
SDK="${ANDROID_HOME:-${LOCALAPPDATA:-$HOME}/Android/Sdk}"
BT="$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)"
AAPT2="$BT/aapt2"; [ -x "$AAPT2" ] || AAPT2="$BT/aapt2.exe"
APKSIGNER="$BT/apksigner"; [ -x "$APKSIGNER" ] || APKSIGNER="$BT/apksigner.bat"

json() { printf '%s' "$1" | sed -e 's/\\/\\\\/g' -e 's/"/\\"/g' | awk 'BEGIN{ORS="\\n"} {print}' | sed 's/\\n$//'; }

# {"en-US":{"name":…,"summary":…,"description":…,"phoneScreenshots":[…]},…} or empty.
localized() {
  local dir="$ROOT/repo/meta/$1" out="" loc fields f
  [ -d "$dir" ] || return 0
  for loc in "$dir"/*/; do
    loc="$(basename "$loc")"; fields=""
    for f in title:name summary:summary description:description; do
      if [ -s "$dir/$loc/${f%%:*}.txt" ]; then
        fields+="${fields:+,}\"${f##*:}\":\"$(json "$(tr -d '\r' <"$dir/$loc/${f%%:*}.txt")")\""
      fi
    done
    if [ -s "$dir/$loc/screenshots.txt" ]; then
      local shots
      shots="$(tr -d '\r' <"$dir/$loc/screenshots.txt" | sed '/^[[:space:]]*$/d' | while IFS= read -r u; do printf '"%s",' "$(json "$u")"; done)"
      fields+="${fields:+,}\"phoneScreenshots\":[${shots%,}]"
    fi
    [ -n "$fields" ] && out+="${out:+,}\"$loc\":{$fields}"
  done
  [ -n "$out" ] && printf ',"localized":{%s}' "$out"
  return 0
}

declare -A APP_META APP_LAST VERSIONS
ORDER=()
NOW_MS=$(( $(date +%s) * 1000 ))

while IFS= read -r line || [ -n "$line" ]; do
  [[ -z "${line// }" || "$line" == \#* ]] && continue
  IFS="|" read -r apk url summary description icon category license <<<"$line"
  apk="$(echo "$apk" | xargs)"; url="$(echo "$url" | xargs)"
  summary="$(echo "$summary" | xargs)"; description="$(echo "$description" | xargs)"
  icon="$(echo "$icon" | xargs)"; category="$(echo "${category:-System}" | xargs)"
  license="$(echo "${license:-Proprietary}" | xargs)"
  [[ "$apk" = /* || "$apk" =~ ^[A-Za-z]: ]] || apk="$ROOT/$apk"
  [ -f "$apk" ] || { echo "missing APK: $apk" >&2; exit 1; }

  badging="$("$AAPT2" dump badging "$apk" 2>/dev/null | tr -d '\r')"
  pkg="$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<<"$badging" | head -1)"
  vcode="$(sed -n "s/.*versionCode='\([0-9]*\)'.*/\1/p" <<<"$badging" | head -1)"
  vname="$(sed -n "s/.*versionName='\([^']*\)'.*/\1/p" <<<"$badging" | head -1)"
  label="$(sed -n "s/^application-label:'\(.*\)'$/\1/p" <<<"$badging" | head -1)"
  minsdk="$(sed -n "s/^\(min\)\{0,1\}sdkVersion:'\([0-9]*\)'.*/\2/p" <<<"$badging" | head -1)"
  target="$(sed -n "s/^targetSdkVersion:'\([0-9]*\)'.*/\1/p" <<<"$badging" | head -1)"
  native="$(sed -n "s/^native-code: //p" <<<"$badging" | head -1 | sed "s/'/\"/g; s/\" \"/\",\"/g")"
  signer="$("$APKSIGNER" verify --print-certs "$apk" | tr -d '\r' | sed -n 's/.*certificate SHA-256 digest: //p' | head -1)"
  hash="$(sha256sum "$apk" | cut -d' ' -f1)"
  size="$(stat -c %s "$apk")"
  [ -n "$pkg" ] && [ -n "$vcode" ] || { echo "could not read $apk" >&2; exit 1; }
  echo "  $pkg $vname ($vcode) signer ${signer:0:12}…"

  version="{\"versionCode\":$vcode,\"versionName\":\"$(json "$vname")\",\"apkName\":\"$(json "$url")\",\"hash\":\"$hash\",\"hashType\":\"sha256\",\"size\":$size,\"minSdkVersion\":${minsdk:-21},\"targetSdkVersion\":${target:-${minsdk:-21}},\"added\":$NOW_MS,\"signer\":\"$signer\"${native:+,\"nativecode\":[$native]}}"
  if [ -z "${VERSIONS[$pkg]+x}" ]; then ORDER+=("$pkg"); VERSIONS[$pkg]="$version"; else VERSIONS[$pkg]="${VERSIONS[$pkg]},$version"; fi

  if [ -z "${APP_LAST[$pkg]+x}" ] || [ "$vcode" -ge "${APP_LAST[$pkg]}" ]; then
    APP_LAST[$pkg]="$vcode"
    APP_META[$pkg]="{\"packageName\":\"$pkg\",\"name\":\"$(json "$label")\",\"summary\":\"$(json "$summary")\",\"description\":\"$(json "$description")\",\"authorName\":\"Nova\",\"license\":\"$(json "$license")\",\"categories\":[\"$(json "$category")\"],${icon:+\"icon\":\"$(json "$icon")\",}\"suggestedVersionCode\":\"$vcode\",\"added\":$NOW_MS,\"lastUpdated\":$NOW_MS$(localized "$pkg")}"
  fi
done <"$CONF"

{
  printf '{"repo":{"name":"Nova Apps","description":"Apps by the Nova Store developer","timestamp":%s,"version":20000,"address":"https://raw.githubusercontent.com/project0day/NovaStore/main/repo"},"requests":{"install":[],"uninstall":[]},"apps":[' "$NOW_MS"
  first=1; for p in "${ORDER[@]}"; do [ $first -eq 1 ] || printf ','; first=0; printf '%s' "${APP_META[$p]}"; done
  printf '],"packages":{'
  first=1; for p in "${ORDER[@]}"; do [ $first -eq 1 ] || printf ','; first=0; printf '"%s":[%s]' "$p" "${VERSIONS[$p]}"; done
  printf '}}\n'
} >"$OUT"
echo "wrote $OUT (${#ORDER[@]} apps)"
