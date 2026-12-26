#!/usr/bin/env bash
# Offline fixtures run the exact verifier from the APK step, without any signing material.
set -euo pipefail
workflow="$(dirname "$0")/custom-release.yml"
source <(sed -n '/^ *apk_signer_matches() {$/,/^ *if ! apk_signer_matches /p' "$workflow" | sed '$d')
declare -F apk_signer_matches >/dev/null

digest="$(printf 'a%.0s' {1..64})"
one='Number of signers: 1'
v3="V3.0 Signer: certificate SHA-256 digest: $digest"
legacy="Signer #1 certificate SHA-256 digest: $digest"
expect() {
  local expected="$1" actual=reject
  shift
  if printf '%s\n' "$@" | apk_signer_matches "$digest"; then actual=pass; fi
  [[ "$actual" == "$expected" ]] || { echo "Unexpected signing policy result at line ${BASH_LINENO[0]}" >&2; exit 1; }
}
expect pass "$one" "V3.0 Signer: certificate DN: CN=Release" "$v3" "V3.0 Signer: public key SHA-256 digest: $digest"
expect pass "$one" "Signer #1 certificate DN: CN=Release" "$legacy"
expect reject "$one" "V3.0 Signer: certificate DN: CN=Android Debug" "$v3"
expect reject "$one" "${v3%a}b"
expect reject "$one" "${v3/certificate/public key}"
expect reject "$one" "${v3/V3.0/Unknown}"
expect reject "Number of signers: 2" "$v3"
expect reject "$one" "$v3" "$legacy"
expect reject "$one" "$legacy" "Signer #2 certificate DN: CN=Another"
expect reject "$v3"
expect reject "$one"
