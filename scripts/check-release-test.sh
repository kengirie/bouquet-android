#!/usr/bin/env bash
#
# Tests check-release.sh with stand-ins for the tools it calls. A fake APK is a
# text file: "<versionName> <versionCode> <commit> <certificate digests>".
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
CERT="$(sed -n 's/^readonly RELEASE_CERT=//p' "$here/check-release.sh")"
PUBLISHER="$(sed -n 's/^readonly PUBLISHER=//p' "$here/check-release.sh")"
DEBUG_CERT=1111111111111111111111111111111111111111111111111111111111111111
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
export ANDROID_HOME="$work/sdk" RELEASES="$work/releases" PUBLISHER PATH="$work/bin:$PATH"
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
  "release view")
    [ ! -e "$RELEASES/view-fails" ] || { echo "gh: HTTP 502" >&2; exit 1; }
    ls "$RELEASES/$tag" ;;
  "release download")
    while [ "$1" != --dir ]; do shift; done
    ls "$RELEASES/$tag"/*.apk > /dev/null 2>&1 || { echo "no assets match the file pattern" >&2; exit 1; }
    mkdir -p "$2" && cp "$RELEASES/$tag"/*.apk "$2" ;;
esac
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
# A project that is ready to release 0.4.0 after 0.3.1. Each test breaks it.
reset() {
  rm -rf "$work/project" "$RELEASES"
  mkdir -p "$work/project/scripts" "$RELEASES"
  cp "$here/check-release.sh" "$work/project/scripts/"
  cd "$work/project"
  cp "$work/bin/zsp" zsp
  export SIGN_WITH=nsec1test
  apk 0.4.0 5 c4 "$CERT"
  printf '# Changelog\n\n## [0.4.0]\n\n### Fixed\n\n- A bug.\n' > CHANGELOG.md
  printf '### Fixed\n\n- A bug.' > notes.txt
  echo '[]' > "$RELEASES/list.json"
  release v0.3.1 2027-01-01 false "0.3.1 4 c3 $CERT"
  release v0.3.0 2026-12-30 false "0.3.0 3 c2 $CERT"
}

tests=0
failures=0
# expect <pass|fail> <description> <text the output must contain> [arguments]
expect() {
  local wanted="$1" description="$2" text="$3" result=pass output
  shift 3
  output="$(./scripts/check-release.sh "$@" 2>&1)" || result=fail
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

echo "$((tests - failures)) of $tests release check tests passed."
[ "$failures" -eq 0 ]
