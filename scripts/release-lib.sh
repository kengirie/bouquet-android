# What check-release.sh and check-published.sh have in common.

# SHA-256 of the release certificate. Android refuses to update an installed
# app to an APK signed with any other key.
readonly RELEASE_CERT=edf77dfd5221e8ab169e69438f2fbda98bafdcbbedc040a2c150e8919c2804c5
# The Nostr key that publishes on Zapstore, the pubkey in zapstore.yaml in hex.
readonly PUBLISHER=83279ad28eec4785e2139dc529a9650fdbb424366d4645e5c2824f7cbd49240d

failed=0
fail() {
  echo "::error::$1"
  failed=1
}

# However the script ends, it only succeeds if it got through every check.
passed=0
work="$(mktemp -d)"
finish() {
  rm -rf "$work"
  [ "$passed" -eq 0 ] || return 0
  [ "$failed" -ne 0 ] || echo "::error::The release could not be checked. See the message above."
  exit 1
}
trap finish EXIT

find_android_tools() {
  [ -n "${ANDROID_HOME:-}" ] || { echo "ANDROID_HOME must point to the Android SDK."; exit 1; }
  tools="$ANDROID_HOME/build-tools/$(ls "$ANDROID_HOME/build-tools" | sort -V | tail -1)"
}

# Prints the name (application id), versionCode or versionName of an APK.
apk_field() {
  "$tools/aapt2" dump badging "$1" | sed -n "s/^package:.* $2='\([^']*\)'.*/\1/p"
}

# Prints the commit an APK was built from, which Gradle stores in it.
apk_commit() {
  { unzip -p "$1" META-INF/version-control-info.textproto 2> /dev/null || true; } | sed -n 's/.*revision: "\(.*\)".*/\1/p'
}

# check_signature <file> <what it is> [hint]
check_signature() {
  local certs
  certs="$("$tools/apksigner" verify --print-certs "$1" | sed -n 's/.*certificate SHA-256 digest: //p' | sort -u | tr '\n' ' ')"
  [ "$certs" = "$RELEASE_CERT " ] || fail "$2 is not signed with the release key (found: ${certs:-none}).${3:+ $3}"
}

# Prints the events that Zapstore's relay has for some filters, one per line.
ask_zapstore() {
  "${JAVA_HOME:+$JAVA_HOME/bin/}java" scripts/NostrQuery.java wss://relay.zapstore.dev "$@" | jq -c '.[2]'
}

sha256() {
  shasum -a 256 "$1" | cut -d ' ' -f 1
}
