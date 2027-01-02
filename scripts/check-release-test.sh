#!/usr/bin/env bash
#
# Tests check-release.sh and check-published.sh with stand-ins for the tools
# they call. A fake APK is a text file: "<versionName> <versionCode> <commit> <certificate digests>".
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
CERT="$(sed -n 's/^readonly RELEASE_CERT=//p' "$here/release-lib.sh")"
PUBLISHER="$(sed -n 's/^readonly PUBLISHER=//p' "$here/release-lib.sh")"
DEBUG_CERT=1111111111111111111111111111111111111111111111111111111111111111
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
export ANDROID_HOME="$work/sdk" RELEASES="$work/releases" ZAPSTORE="$work/zapstore" PUBLISHER PATH="$work/bin:$PATH"
java="$(command -v "${JAVA_HOME:+$JAVA_HOME/bin/}java" || true)"
unset JAVA_HOME
tools="$ANDROID_HOME/build-tools/37.0.0"
mkdir -p "$work/bin" "$tools" "$ANDROID_HOME/build-tools/9.0.0"

cat > "$tools/aapt2" <<'STUB'
#!/usr/bin/env bash
[ "$1 $2" = "dump badging" ] || exit 1
read -r name code _ < "$3"
[ "$code" != unreadable ] || { echo "package: name='app'"; exit 0; }
echo "package: name='app' versionCode='$code' versionName='$name' platformBuildVersionName='16' platformBuildVersionCode='36'"
echo "sdkVersion:'26'"
STUB
cat > "$tools/apksigner" <<'STUB'
#!/usr/bin/env bash
[ "$1 $2" = "verify --print-certs" ] || exit 1
read -r _ _ _ certs < "$3"
[ "$certs" != unsigned ] || { echo "DOES NOT VERIFY" >&2; exit 1; }
for cert in $certs; do
  echo "V2 Signer: certificate DN: CN=Test"
  echo "V2 Signer: certificate SHA-256 digest: $cert"
  echo "V2 Signer: certificate SHA-1 digest: 22"
done
STUB
cat > "$work/bin/unzip" <<'STUB'
#!/usr/bin/env bash
read -r _ _ commit _ < "$2"
[ "$commit" != none ] || { echo "caution: filename not matched" >&2; exit 11; }
printf 'repositories {\n  system: GIT\n  revision: "%s"\n}\n' "$commit"
STUB
# Signs zsp-apk and notes.txt, which stand for what the real zsp would read.
cat > "$work/bin/zsp" <<'STUB'
#!/usr/bin/env bash
[[ " $* " == *" --offline "* ]] || { echo "PUBLISHED FOR REAL"; exit 1; }
[ -n "${SIGN_WITH:-}" ] || { echo "Error: SIGN_WITH environment variable is required" >&2; exit 1; }
sig="$(printf 'a%.0s' {1..128})" pubkey="$PUBLISHER"
case "$SIGN_WITH" in npub*) sig="" ;; other) pubkey=bbbb ;; esac
event() { jq -cn --arg p "$pubkey" --arg s "$sig" --argjson k "$1" --argjson t "$2" --rawfile c "$3" '{kind: $k, pubkey: $p, tags: $t, content: $c, sig: $s}'; }
event 32267 '[["d","app"]]' /dev/null
event 30063 '[["d","app@1"]]' notes.txt
[ -e no-asset ] || event 3063 "[[\"x\",\"$(shasum -a 256 zsp-apk | cut -d ' ' -f 1)\"]]" /dev/null
[ ! -e second-asset ] || event 3063 '[["x","other"]]' /dev/null
echo "Make sure to upload these files" >&2
STUB
cat > "$work/bin/gh" <<'STUB'
#!/usr/bin/env bash
[ ! -e "$RELEASES/offline" ] || { echo "gh: no connection" >&2; exit 1; }
tag="$3"
case "$1 $2" in
  "release list")
    cat "$RELEASES/list.json" ;;
  "api repos/{owner}/{repo}/commits/v"*)
    cat "$RELEASES/commit" ;;
  "release view")
    [ ! -e "$RELEASES/view-fails" ] || { echo "gh: HTTP 502" >&2; exit 1; }
    [ -d "$RELEASES/$tag" ] || { echo "release not found" >&2; exit 1; }
    [ "$5" != isDraft ] || { jq --arg t "$tag" '.[] | select(.tagName == $t).isDraft' "$RELEASES/list.json"; exit; }
    ls "$RELEASES/$tag" ;;
  "release download")
    while [ "$1" != --dir ]; do shift; done
    ls "$RELEASES/$tag"/*.apk > /dev/null 2>&1 || { echo "no assets match the file pattern" >&2; exit 1; }
    mkdir -p "$2" && cp "$RELEASES/$tag"/*.apk "$2" ;;
esac
STUB
# Answers like Zapstore's relay. Each query uses up a file named "busy".
cat > "$work/bin/java" <<'STUB'
#!/usr/bin/env bash
[ "$1 $2" = "scripts/NostrQuery.java wss://relay.zapstore.dev" ] || exit 1
[ ! -e "$ZAPSTORE/offline" ] || { echo "No full answer" >&2; exit 1; }
[ ! -e "$ZAPSTORE/busy" ] || { rm "$ZAPSTORE/busy"; exit 0; }
jq -c --argjson filters "$(jq -cs . <<< "${@:3}")" 'select(.[2] | . as $e | any($filters[];
  . as $f | ($f.kinds | index($e.kind)) and ($f.authors // [$e.pubkey] | index($e.pubkey)) and
  ($e.tags | any(.[0] as $n | .[1] as $v | ($f["#" + $n] // []) | index($v)))))' "$ZAPSTORE/events.json"
STUB
cat > "$work/bin/curl" <<'STUB'
#!/usr/bin/env bash
[[ " $* " == *" --proto =https "* ]] || exit 1
while [ "$1" != -o ]; do shift; done
[ "$1 $3" = "-o --url" ] || exit 1
cp "$ZAPSTORE/$(basename "$4")" "$2"
STUB
chmod +x "$work/bin/"* "$tools/"*

apk() { echo "$*" > app.apk; cp app.apk zsp-apk; }
# release <tag> <date> <draft> <fake APK, or nothing for a release without one>
release() {
  mkdir -p "$RELEASES/$1"
  [ -z "$4" ] || echo "$4" > "$RELEASES/$1/app.apk"
  jq --arg t "$1" --arg d "$2T00:00:00Z" --argjson f "$3" '. + [{tagName: $t, publishedAt: $d, isDraft: $f}]' \
    "$RELEASES/list.json" > "$RELEASES/new.json" && mv "$RELEASES/new.json" "$RELEASES/list.json"
}
# zapstore_event <kind> <id> <tags> [pubkey] [created_at]
zapstore_event() {
  jq -cn --argjson k "$1" --arg id "$2" --argjson t "$3" --arg p "${4:-$PUBLISHER}" --argjson at "${5:-1}" \
    '["EVENT", "q", {kind: $k, id: $id, pubkey: $p, created_at: $at, tags: $t}]' >> "$ZAPSTORE/events.json"
}
# zapstore_release <version> <fake APK>
zapstore_release() {
  echo "$2" > "$ZAPSTORE/file-$1"
  zapstore_event 3063 "asset-$1" "$(jq -cn --arg v "$1" --arg x "$(shasum -a 256 "$ZAPSTORE/file-$1" | cut -d ' ' -f 1)" \
    '[["i", "app"], ["x", $x], ["version", $v], ["url", "https://cdn.example/file-\($v)"]]')"
  zapstore_event 30063 "release-$1" "[[\"i\", \"app\"], [\"d\", \"app@$1\"], [\"e\", \"asset-$1\"]]"
}
# unpublish <kind> <version>
unpublish() {
  sed -i.bak "/\"kind\":$1,\"id\":\"[a-z]*-$2\"/d" "$ZAPSTORE/events.json"
}
# A project that is ready to release 0.4.0 after 0.3.1. Each test breaks it.
reset() {
  rm -rf "$work/project" "$RELEASES" "$ZAPSTORE"
  mkdir -p "$work/project/scripts" "$RELEASES" "$ZAPSTORE"
  cp "$here/"*.sh "$work/project/scripts/"
  cd "$work/project"
  cp "$work/bin/zsp" zsp
  export SIGN_WITH=nsec1test
  apk 0.4.0 5 c4 "$CERT"
  printf '# Changelog\n\n## [0.4.0]\n\n### Fixed\n\n- A bug.\n' > CHANGELOG.md
  printf '### Fixed\n\n- A bug.' > notes.txt
  echo '[]' > "$RELEASES/list.json"
  release v0.3.1 2027-01-01 false "0.3.1 4 c3 $CERT"
  release v0.3.0 2026-12-30 false "0.3.0 3 c2 $CERT"
  echo c3 > "$RELEASES/commit"
  zapstore_release 0.3.0 "0.3.0 3 c2 $CERT"
  zapstore_release 0.3.1 "0.3.1 4 c3 $CERT"
  zapstore_event 32267 app '[["d", "app"]]'
  zapstore_event 30509 proof "[[\"d\", \"$CERT\"], [\"expiry\", \"$(($(date +%s) + 31536000))\"]]"
}

script=check-release.sh
tests=0
failures=0
# expect <pass|fail> <description> <text the output must contain> [arguments]
expect() {
  local wanted="$1" description="$2" text="$3" result=pass output
  shift 3
  output="$("./scripts/$script" "$@" 2>&1)" || result=fail
  tests=$((tests + 1))
  if [ "$result" != "$wanted" ] || [[ "$output" != *"$text"* ]] || [[ "$output" == *'"sig"'* ]]; then
    failures=$((failures + 1))
    printf 'FAILED: %s (wanted %s with "%s", got %s)\n%s\n\n' "$description" "$wanted" "$text" "$result" "$output"
  fi
  reset
}

reset
expect pass "a correct release" "All release checks passed" app.apk v0.4.0
expect pass "main, without a tag" "All release checks passed" app.apk
expect pass "shows the release notes" "| - A bug." app.apk
expect fail "missing APK" "No APK at" missing.apk v0.4.0
expect fail "no arguments" "usage:"
ANDROID_HOME= expect fail "no Android SDK" "ANDROID_HOME must point" app.apk v0.4.0
ANDROID_HOME="$work" expect fail "incomplete Android SDK" "could not be checked" app.apk v0.4.0

# Signature
apk 0.4.0 5 c4 "$DEBUG_CERT"
expect fail "debug signature" "not signed with the release key" app.apk v0.4.0
apk 0.4.0 5 c4 "$DEBUG_CERT"
expect fail "debug signature on main" "not signed with the release key" app.apk
apk 0.4.0 5 c4 "$CERT $DEBUG_CERT"
expect fail "a second signer" "not signed with the release key" app.apk v0.4.0
apk 0.4.0 5 c4 unsigned
expect fail "no signature" "DOES NOT VERIFY" app.apk v0.4.0
apk 0.4.0 5 c4
expect fail "no certificate found" "found: none" app.apk v0.4.0

# What zsp would publish
export SIGN_WITH=
expect fail "no Nostr key" "SIGN_WITH environment variable is required" app.apk v0.4.0
export SIGN_WITH=other
expect fail "another Nostr key" "not sign as the Zapstore publisher" app.apk v0.4.0
export SIGN_WITH=npub1test
expect fail "public key only, so nothing is signed" "not sign as the Zapstore publisher" app.apk
echo "0.4.0 5 c4 other" > zsp-apk
expect fail "zsp reads another APK" "a different APK" app.apk v0.4.0
touch second-asset
expect fail "a second asset" "exactly one app, release and asset" app.apk v0.4.0
touch no-asset
expect fail "an event is missing" "exactly one app, release and asset" app.apk v0.4.0
printf '# Changelog\n\n## [0.3.1]\n\n- Older.\n' > notes.txt
expect fail "whole changelog as notes" "no notes under '## [0.4.0]'" app.apk v0.4.0
printf '# 0.4.0\n\n- A bug.\n\n# 0.3.1\n\n- Older.\n' | tee CHANGELOG.md > notes.txt
expect fail "whole changelog with other headings" "no notes under '## [0.4.0]'" app.apk v0.4.0
: > notes.txt
expect fail "no notes" "release notes are empty" app.apk v0.4.0
printf '### Fixed\n\n' > notes.txt
expect fail "notes with headings only" "release notes are empty" app.apk
printf '### 修正\n\n- 直しました。' > notes.txt
expect pass "Japanese notes" "直しました" app.apk v0.4.0

# The proof that the publisher holds the release key
proof() { zapstore_event 30509 "proof-$RANDOM" "[[\"d\", \"${4:-$CERT}\"], [\"expiry\", \"$(($(date +%s) + $1 * 86400))\"]${2:-}]" "${3:-}" "${5:-1}"; }
unclaim() { sed -i.bak '/"kind":30509/d' "$ZAPSTORE/events.json"; }
unclaim
expect fail "app not claimed" "no proof for the release key" app.apk v0.4.0
unclaim
expect pass "app not claimed, on main" "All release checks passed" app.apk
unclaim; proof -1
expect fail "proof expired" "https://zapstore.dev/apps/app with" app.apk v0.4.0
unclaim; proof 29
expect fail "proof expires soon" "for another 30 days" app.apk v0.4.0
unclaim; proof 31
expect pass "proof valid long enough" "All release checks passed" app.apk v0.4.0
unclaim; proof 365 ', ["revoked", "lost key"]'
expect fail "proof revoked" "no proof for the release key" app.apk v0.4.0
unclaim; proof 365 "" someone-else
expect fail "someone else's proof" "no proof for the release key" app.apk v0.4.0
unclaim; proof 365 ", [\"delegation\", \"$PUBLISHER\"]" someone-else
expect pass "the publisher is a delegate" "All release checks passed" app.apk v0.4.0
proof 365 "" someone-else "" 2
expect fail "a newer proof names someone else" "no proof for the release key" app.apk v0.4.0
proof -1 "" someone-else "" 2
expect pass "a newer proof that has expired" "All release checks passed" app.apk v0.4.0
unclaim; proof 365 "" "" "$DEBUG_CERT"
expect fail "proof for another key" "no proof for the release key" app.apk v0.4.0
unclaim; zapstore_event 30509 proof "[[\"d\", \"$CERT\"]]"
expect fail "proof without an end" "no proof for the release key" app.apk v0.4.0
touch "$ZAPSTORE/offline"
expect fail "Zapstore unreachable before a release" "cannot be asked" app.apk v0.4.0

# Tag
expect fail "another version's tag" "Expected 'v0.4.0'" app.apk v0.5.0
expect fail "tag without v" "Expected 'v0.4.0'" app.apk 0.4.0
expect fail "release candidate tag" "Expected 'v0.4.0'" app.apk v0.4.0-rc1
expect fail "empty tag" "Expected 'v0.4.0'" app.apk ""

# versionCode
apk 0.4.0 4 c4 "$CERT"
expect fail "versionCode not raised" "must be higher than 4" app.apk v0.4.0
apk 0.4.0 3 c4 "$CERT"
expect fail "versionCode lowered" "must be higher than 4" app.apk v0.4.0
apk 0.4.0 10 c4 "$CERT"; echo "0.3.1 9 c3 $CERT" > "$RELEASES/v0.3.1/app.apk"
expect pass "versionCode compared as a number" "All release checks passed" app.apk v0.4.0
echo "0.3.1 unreadable c3 $CERT" > "$RELEASES/v0.3.1/app.apk"
expect fail "previous versionCode unreadable" "must be higher than" app.apk v0.4.0
echo "0.3.1 6 c3 $CERT" > "$RELEASES/v0.3.1/other.apk"
expect fail "every APK of the previous release counts" "must be higher than 6" app.apk v0.4.0
release v0.10.0 2027-01-05 false "0.10.0 7 c3 $CERT"; release v0.9.0 2027-01-04 false "0.9.0 1 c3 $CERT"
expect fail "newest release by date, not by name" "must be higher than 7" app.apk v0.4.0
echo '[]' > "$RELEASES/list.json"
expect pass "first release" "No earlier release" app.apk v0.4.0
release v0.9.0 2027-02-01 true ""
expect pass "drafts do not count" "Previous release: v0.3.1" app.apk v0.4.0
touch "$RELEASES/offline"
expect fail "GitHub unreachable" "no connection" app.apk v0.4.0
touch "$RELEASES/offline"
expect fail "every stop has an annotation" "::error::The release could not be checked" app.apk v0.4.0
rm "$RELEASES/v0.3.1/app.apk"
expect fail "previous release has no APK" "previous release v0.3.1" app.apk v0.4.0

# The tag's own release
release v0.4.0 2027-01-09 false "0.4.0 5 c4 $CERT"
expect pass "running a release again from the same commit" "Previous release: v0.3.1" app.apk v0.4.0
release v0.4.0 2027-01-09 false "0.4.0 5 c9 $CERT"
expect fail "tag moved after its release" "already released from another commit" app.apk v0.4.0
release v0.4.0 2027-01-09 false "0.4.0 5 c4 $CERT"; echo "0.4.0 5 c9 $CERT" > "$RELEASES/v0.4.0/other.apk"
expect fail "every APK of the tag's release counts" "already released from another commit" app.apk v0.4.0
release v0.4.0 2027-01-09 true "0.4.0 5 c9 $CERT"
expect fail "tag deleted and pushed again after its release" "already released from another commit" app.apk v0.4.0
release v0.4.0 2027-01-09 false "0.4.0 5 none $CERT"; apk 0.4.0 5 none "$CERT"
expect fail "commits unknown" "already released from another commit" app.apk v0.4.0
release v0.4.0 2027-01-09 false ""
expect pass "release exists, but its upload failed" "All release checks passed" app.apk v0.4.0
release v0.4.0 2027-01-09 false "0.4.0 5 c9 $CERT"; touch "$RELEASES/view-fails"
expect fail "the tag's release cannot be read" "HTTP 502" app.apk v0.4.0

apk 0.4.0 4 c4 "$DEBUG_CERT"; : > notes.txt
expect fail "reports every problem at once" "must be higher than 4" app.apk v0.4.0

# After publishing
script=check-published.sh
export ATTEMPTS=2 RETRY_DELAY=0
expect pass "a published release" "v0.3.1 is available on GitHub and Zapstore" v0.3.1
expect fail "no tag given" "usage:"
touch "$ZAPSTORE/busy"
expect pass "Zapstore needs a moment" "v0.3.1 is available" v0.3.1
touch "$ZAPSTORE/offline"
expect fail "Zapstore's relay unreachable" "cannot get 0.3.1 from Zapstore" v0.3.1
: > "$ZAPSTORE/events.json"
expect fail "nothing published on Zapstore" "does not have the app" v0.3.1
sed -i.bak '/"kind":32267/d' "$ZAPSTORE/events.json"
expect fail "releases without the app" "does not have the app" v0.3.1
zapstore_event 30063 release-0.3.1 '[["d", "app@0.3.1"], ["e", "asset-0.3.1"]]'
zapstore_event 3063 asset-0.3.1 "$(jq -c 'select(.[2].id == "asset-0.3.1")[2].tags' "$ZAPSTORE/events.json")"
expect pass "events that the relay sends twice" "v0.3.1 is available" v0.3.1
echo "0.3.1 4 c3  $CERT" > "$RELEASES/v0.3.1/app.apk"
expect pass "the APK was built again for GitHub" "v0.3.1 is available" v0.3.1
release v0.4.0 2027-01-09 false "0.4.0 5 c3 $CERT"
expect fail "only older versions on Zapstore" "has no release 0.4.0" v0.4.0
zapstore_event 30063 second-release '[["d", "app@0.3.1"], ["e", "asset-0.3.0"]]'
expect fail "two files for one version" "names several files" v0.3.1
unpublish 30063 0.3.1; zapstore_event 30063 release-0.3.1 '[["d", "app@0.3.1"], ["a", "asset-0.3.1"]]'
expect fail "release that only mentions the file" "has no release 0.3.1 with a file" v0.3.1
unpublish 3063 0.3.1
expect fail "release without its file" "has no release 0.3.1 with a file" v0.3.1
unpublish 30063 0.3.1
expect fail "file without its release" "has no release 0.3.1" v0.3.1
sed -i.bak "s/$PUBLISHER/someone-else/" "$ZAPSTORE/events.json"
expect fail "published by someone else" "does not have the app" v0.3.1
rm "$ZAPSTORE/file-0.3.1"
expect fail "file missing on the server" "cannot get 0.3.1 from Zapstore" v0.3.1
echo "0.3.1 4 c3 $CERT changed" > "$ZAPSTORE/file-0.3.1"
expect fail "another file on the server" "is not the file that the relay names" v0.3.1
unpublish 30063 0.3.1; unpublish 3063 0.3.1; zapstore_release 0.3.1 "0.3.1 4 c3 $DEBUG_CERT"
expect fail "wrong signature on Zapstore" "APK on Zapstore is not signed with the release key" v0.3.1
unpublish 30063 0.3.1; unpublish 3063 0.3.1; zapstore_release 0.3.1 "0.3.1 4 c9 $CERT"
expect fail "another commit on Zapstore" "APK on Zapstore was not built from the commit of v0.3.1" v0.3.1
unpublish 30063 0.3.1; unpublish 3063 0.3.1; zapstore_release 0.3.1 "0.3.0 3 c3 $CERT"
expect fail "older app under the new version" "Zapstore offers version 0.3.0 under v0.3.1" v0.3.1
for name in a z; do
  echo "0.3.1 4 c3 $DEBUG_CERT" > "$RELEASES/v0.3.1/$name.apk"
  expect fail "every APK on GitHub counts ($name)" "APK on GitHub is not signed" v0.3.1
done
echo c9 > "$RELEASES/commit"
expect fail "tag moved" "APK on GitHub was not built from the commit of v0.3.1" v0.3.1
echo "0.3.1 4 c3 $DEBUG_CERT" > "$RELEASES/v0.3.1/app.apk"
expect fail "wrong signature on GitHub" "APK on GitHub is not signed with the release key" v0.3.1
rm "$RELEASES/v0.3.1/app.apk"
expect fail "no APK on GitHub" "no assets match" v0.3.1
release v0.4.0 2027-01-09 true "0.4.0 5 c3 $CERT"; zapstore_release 0.4.0 "0.4.0 5 c3 $CERT"
expect fail "GitHub release is a draft" "only a draft" v0.4.0
expect fail "no release for the tag" "release not found" v0.5.0
touch "$RELEASES/view-fails"
expect fail "the release cannot be read" "could not be checked" v0.3.1
touch "$RELEASES/offline"
expect fail "GitHub unreachable after publishing" "could not be checked" v0.3.1

# The relay client, for real
if [ -n "$java" ] && "$java" -version 2> /dev/null; then
  printf '#!/usr/bin/env bash\n"%s" "$@"\n' "$java" > "$work/project/scripts/real-java"
  chmod +x "$work/project/scripts/real-java"
  cp "$here/NostrQuery.java" "$work/project/scripts/"
  script=real-java
  expect fail "a relay that does not answer" "No full answer from ws://127.0.0.1:1" scripts/NostrQuery.java ws://127.0.0.1:1 '{}'
else
  echo "No Java, so NostrQuery.java is not tested."
fi

echo "$((tests - failures)) of $tests release check tests passed."
[ "$failures" -eq 0 ]
