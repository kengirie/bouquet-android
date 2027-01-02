#!/usr/bin/env bash
#
# Checks an APK before it is published. A release on Zapstore cannot be fully
# undone, so anything that cannot be confirmed stops the release.
#
# Usage: scripts/check-release.sh <apk>         what must always hold on main
#        scripts/check-release.sh <apk> <tag>   the above, and that the tag fits
#
# Needs Java 17, jq, ANDROID_HOME, zsp (./zsp or $ZSP) with SIGN_WITH set, and for
# a tag also an authenticated gh.
set -euo pipefail

. "$(dirname "$0")/release-lib.sh"

# Succeeds if a jq condition holds for the events zsp would publish.
events_match() {
  jq -se --arg publisher "$PUBLISHER" --arg sha "$sha" --rawfile changelog CHANGELOG.md \
    "flatten | $1" "$work/events.json" > /dev/null
}

if [ $# -lt 1 ] || [ $# -gt 2 ]; then
  echo "usage: $0 <apk> [tag]" >&2
  exit 1
fi
[ -f "$1" ] || { echo "No APK at $1"; exit 1; }
apk="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"
cd "$(dirname "$0")/.."

find_android_tools

version_name="$(apk_field "$apk" versionName)"
version_code="$(apk_field "$apk" versionCode)"
echo "APK: version $version_name, versionCode $version_code"

check_signature "$apk" "The APK" "Check the KEYSTORE_* and KEY_* secrets."

# Rehearse the Zapstore release: offline, zsp signs the events it would publish
# but sends nothing. Never print them, because anyone could then publish them.
if "${ZSP:-./zsp}" publish -quiet --offline > "$work/events.json" 2> "$work/zsp.log" < /dev/null; then
  sha="$(sha256 "$apk")"
  if ! events_match 'map(.kind) | sort == [3063, 30063, 32267]'; then
    fail "zsp would not publish exactly one app, release and asset event."
  fi
  if ! events_match 'all(.pubkey == $publisher and (.sig | length) == 128)'; then
    fail "zsp would not sign as the Zapstore publisher. Check the ZAPSTORE_SIGN_WITH secret."
  fi
  if ! events_match 'map(select(.kind == 3063).tags[] | select(.[0] == "x")[1]) == [$sha]'; then
    fail "zsp would publish a different APK. Check release_source in zapstore.yaml."
  fi

  # Without a section for the version, zsp takes the whole file, headings and all.
  notes='map(select(.kind == 30063).content)[0]'
  if events_match "$notes | . == \$changelog or (split(\"\n\") | any(startswith(\"## \")))"; then
    fail "CHANGELOG.md has no notes under '## [$version_name]', so zsp would publish the whole file."
  elif ! events_match "$notes | split(\"\n\") | any(test(\"^\\\\s*[^#\\\\s]\"))"; then
    fail "The release notes are empty. Check '## [$version_name]' in CHANGELOG.md and release_notes in zapstore.yaml."
  else
    echo "Release notes:"
    jq -sr 'flatten[] | select(.kind == 30063).content' "$work/events.json" | sed 's/^/  | /'
  fi
else
  cat "$work/zsp.log"
  fail "zsp could not prepare the Zapstore release."
fi

if [ $# -eq 2 ]; then
  tag="$2"
  if [ "$tag" != "v$version_name" ]; then
    fail "The tag is '$tag', but the APK is version $version_name. Expected 'v$version_name'."
  fi

  # Zapstore wants a proof (NIP-C1, a "claim") that the publisher also holds the
  # release key. Once there was one, the relay holds releases back when it has
  # expired, and it has announced to do the same for apps that never had one.
  # The newest valid proof counts. It may name the publisher as a delegate.
  if ! ask_zapstore "{\"kinds\":[30509],\"#d\":[\"$RELEASE_CERT\"]}" > "$work/proofs.json"; then
    fail "Zapstore's relay cannot be asked for the proof for the release key. Try again later."
  elif ! jq -se --arg publisher "$PUBLISHER" 'map(select(any(.tags[]; .[0] == "revoked") | not)
      | .until = (.tags | map(select(.[0] == "expiry")[1])[0] | tonumber) | select(.until > now))
      | max_by(.created_at)
      | .until > now + 30 * 24 * 3600 and (.pubkey == $publisher or any(.tags[]; . == ["delegation", $publisher]))' \
      "$work/proofs.json" > /dev/null; then
    fail "Zapstore has no proof for the release key that lets this publisher publish for another 30 days. Sign in to https://zapstore.dev/apps/$(apk_field "$apk" name) with the pubkey from zapstore.yaml, and claim the app or renew the proof."
  fi

  gh release list --limit 100 --json tagName,publishedAt,isDraft > "$work/releases.json"

  previous="$(jq -r --arg tag "$tag" \
    'map(select(.tagName != $tag and (.isDraft | not))) | sort_by(.publishedAt) | last | .tagName // empty' "$work/releases.json")"
  if [ -z "$previous" ]; then
    echo "No earlier release to compare with."
  elif gh release download "$previous" --pattern '*.apk' --dir "$work/previous"; then
    for previous_apk in "$work/previous"/*.apk; do
      previous_code="$(apk_field "$previous_apk" versionCode)"
      echo "Previous release: $previous, versionCode $previous_code"
      if ! [ "$version_code" -gt "$previous_code" ]; then
        fail "versionCode $version_code must be higher than $previous_code, which $previous uses."
      fi
    done
  else
    fail "Could not get the APK of the previous release $previous to compare versionCode."
  fi

  # A failed release may be run again, but only from the same commit. Otherwise
  # people would get different apps under one version, without an update. Drafts
  # count, because GitHub turns a release into one when its tag is deleted.
  released=""
  if jq -e --arg tag "$tag" 'any(.tagName == $tag)' "$work/releases.json" > /dev/null; then
    released="$(gh release view "$tag" --json assets --jq '.assets[].name')"
  fi
  if [ -n "$released" ]; then
    gh release download "$tag" --pattern '*.apk' --dir "$work/same"
    commit="$(apk_commit "$apk")"
    for released_apk in "$work/same"/*.apk; do
      if [ -z "$commit" ] || [ "$commit" != "$(apk_commit "$released_apk")" ]; then
        fail "$tag is already released from another commit. Raise the version instead of moving the tag, or delete the release if it is only an unfinished draft."
      fi
    done
  fi
fi

if [ "$failed" -ne 0 ]; then
  echo "Not ready for release."
  exit 1
fi
passed=1
echo "All release checks passed."
