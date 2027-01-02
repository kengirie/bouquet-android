#!/usr/bin/env bash
#
# Checks that people can get a release from GitHub and from Zapstore. zsp can
# end without an error although it published nothing. Only reads, so it can be
# run at any time.
#
# Usage: scripts/check-published.sh <tag>
#
# Needs Java 17, jq, curl, ANDROID_HOME and an authenticated gh.
set -euo pipefail

. "$(dirname "$0")/release-lib.sh"

if [ $# -ne 1 ]; then
  echo "usage: $0 <tag>" >&2
  exit 1
fi
tag="$1"
cd "$(dirname "$0")/.."
find_android_tools

commit="$(gh api "repos/{owner}/{repo}/commits/$tag" --jq .sha)"

# check_apk <where it is from> <file>
check_apk() {
  local name
  check_signature "$2" "The APK on $1"
  # Look into a file only if it is ours.
  [ "$failed" -eq 0 ] || return 0
  name="$(apk_field "$2" versionName)"
  echo "$1: version $name, versionCode $(apk_field "$2" versionCode), SHA-256 $(sha256 "$2")"
  [ "v$name" = "$tag" ] || fail "$1 offers version $name under $tag."
  [ "$(apk_commit "$2")" = "$commit" ] || fail "The APK on $1 was not built from the commit of $tag."
}

draft="$(gh release view "$tag" --json isDraft --jq .isDraft)"
if [ "$draft" != false ]; then
  fail "The release $tag on GitHub is only a draft."
fi
gh release download "$tag" --pattern '*.apk' --dir "$work/github"
for github_apk in "$work/github"/*.apk; do
  check_apk GitHub "$github_apk"
done
[ "$failed" -eq 0 ] || exit 1
app="$(apk_field "$github_apk" name)"
version="$(apk_field "$github_apk" versionName)"

# Gets the APK that Zapstore offers. Says why if there is none.
get_from_zapstore() {
  local file url
  ask_zapstore \
    "{\"kinds\":[30063],\"authors\":[\"$PUBLISHER\"],\"#d\":[\"$app@$version\"]}" \
    "{\"kinds\":[3063],\"authors\":[\"$PUBLISHER\"],\"#i\":[\"$app\"]}" \
    "{\"kinds\":[32267],\"authors\":[\"$PUBLISHER\"],\"#d\":[\"$app\"]}" > "$work/events.json" || return 1

  # Without the app itself (32267) its releases are not listed.
  jq -se 'any(.kind == 32267)' "$work/events.json" > /dev/null || { echo "Zapstore's relay does not have the app $app."; return 1; }
  # The release (30063) names its file (3063) in an "e" tag.
  file="$(jq -sr 'unique_by(.id) | map(select(.kind == 30063)) as $releases
    | .[] | select(.kind == 3063) | .id as $id
    | select(any($releases[].tags[]; .[0] == "e" and .[1] == $id))
    | (.tags | map({(.[0]): .[1]}) | add) | "\(.x) \(.url)"' "$work/events.json")" || return 1
  [ -n "$file" ] || { echo "Zapstore's relay has no release $version with a file."; return 1; }
  [ "$(wc -l <<< "$file")" -eq 1 ] || { echo "Zapstore's relay names several files for $version."; return 1; }

  url="${file#* }"
  curl -fsSL --proto '=https' --max-time 120 -o "$work/zapstore.apk" --url "$url" || return 1
  [ "$(sha256 "$work/zapstore.apk")" = "${file%% *}" ] || { echo "$url is not the file that the relay names."; return 1; }
}

# The relay only lists a release after it has looked at the APK.
for ((attempts = ${ATTEMPTS:-20}; attempts > 0; attempts--)); do
  if get_from_zapstore; then
    check_apk Zapstore "$work/zapstore.apk"
    break
  fi
  [ "$attempts" -eq 1 ] || sleep "${RETRY_DELAY:-30}"
done
if [ "$attempts" -eq 0 ]; then
  fail "People cannot get $version from Zapstore. The lines above say what is missing."
  echo "The relay may still be looking at the APK, may have refused it, or may be down."
  echo "'Re-run failed jobs' only checks again. If the release is still missing hours later, 'Re-run all jobs' publishes it again."
fi

[ "$failed" -eq 0 ] || exit 1
passed=1
echo "$tag is available on GitHub and Zapstore."
