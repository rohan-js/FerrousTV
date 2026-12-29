#!/usr/bin/env bash
set -euo pipefail

# License and pin gate for the pinned whatsapp-rust dependency.
#
# Cargo stores git dependencies under:
#   $CARGO_HOME/git/checkouts/<repo>-<hash>/<short-rev>/...
# This script verifies, for the checkout Cargo actually resolved:
#   1. the resolved short rev matches the pinned rev;
#   2. every crate FerrousTV depends on declares a `license` field.
#
# Exits non-zero on failure so CI can gate on it.

PINNED_REV="5c78c7d9125a96c454a8060cf998a66edfaf90db"
PINNED_SHORT="${PINNED_REV:0:7}"
CARGO_HOME_DIR="${CARGO_HOME:-$HOME/.cargo}"
CHECKOUTS_DIR="$CARGO_HOME_DIR/git/checkouts"

# Crates in the whatsapp-rust workspace that FerrousTV pulls in via its
# enabled features (sqlite-storage, tokio-transport, tokio-runtime,
# ureq-client, tokio-native, voip, ring).
REQUIRED_MANIFESTS=(
  "Cargo.toml"
  "wacore/Cargo.toml"
  "wacore/libsignal/Cargo.toml"
  "wacore/appstate/Cargo.toml"
  "wacore/binary/Cargo.toml"
  "wacore/noise/Cargo.toml"
  "wacore/derive/Cargo.toml"
  "waproto/Cargo.toml"
  "storages/sqlite-storage/Cargo.toml"
  "transports/tokio-transport/Cargo.toml"
  "http_clients/ureq-client/Cargo.toml"
)

echo "=== FerrousTV dependency license & pin check (whatsapp-rust) ==="
echo "Cargo checkouts dir: $CHECKOUTS_DIR"
echo "Pinned rev         : $PINNED_REV"

if [[ ! -d "$CHECKOUTS_DIR" ]]; then
  echo "ERROR: Cargo git checkouts directory not found. Run 'cargo fetch' first." >&2
  exit 1
fi

mapfile -t REPO_DIRS < <(find "$CHECKOUTS_DIR" -maxdepth 1 -type d -name "whatsapp-rust-*" 2>/dev/null || true)

if [[ ${#REPO_DIRS[@]} -eq 0 ]]; then
  echo "ERROR: No whatsapp-rust checkout found under $CHECKOUTS_DIR." >&2
  exit 1
fi

failures=0
checked=0
found_rev=0

for repo_dir in "${REPO_DIRS[@]}"; do
  echo ""
  echo "Checking: $repo_dir"

  # Cargo checks out each resolved rev into a subdirectory named by its short hash.
  rev_dir=""
  for candidate in "$repo_dir"/*/; do
    [[ -d "$candidate" ]] || continue
    name="$(basename "$candidate")"
    if [[ "$name" == "$PINNED_SHORT"* ]]; then
      rev_dir="${candidate%/}"
      break
    fi
  done

  if [[ -z "$rev_dir" ]]; then
    echo "  [FAIL] no checkout directory matching pinned rev prefix '$PINNED_SHORT'"
    failures=$((failures + 1))
    continue
  fi
  found_rev=1
  echo "  [OK]   resolved rev directory: $(basename "$rev_dir")"

  for rel in "${REQUIRED_MANIFESTS[@]}"; do
    manifest="$rev_dir/$rel"
    if [[ ! -f "$manifest" ]]; then
      echo "  [FAIL] missing manifest: $rel"
      failures=$((failures + 1))
      continue
    fi
    checked=$((checked + 1))
    if grep -qE '^[[:space:]]*license\.workspace[[:space:]]*=[[:space:]]*true([[:space:]]*(#.*)?)?$' "$manifest"; then
      echo "  [OK]   $rel: license.workspace = true"
    elif grep -qE '^[[:space:]]*license[[:space:]]*=' "$manifest"; then
      raw_license="$(grep -E '^[[:space:]]*license[[:space:]]*=' "$manifest" | head -n 1 | sed 's/^[^=]*=[[:space:]]*//; s/[[:space:]]*#.*$//; s/[[:space:]]*$//')"
      license_val="${raw_license#\"}"
      license_val="${license_val%\"}"
      license_val="${license_val#\'}"
      license_val="${license_val%\'}"
      if [[ -z "$license_val" ]]; then
        echo "  [FAIL] $rel: empty license field"
        failures=$((failures + 1))
      elif [[ "$license_val" =~ ^(MIT|Apache-2\.0|BSD-2-Clause|BSD-3-Clause|ISC|Zlib|Unlicense|CC0-1\.0|0BSD)([[:space:]]+(OR|AND|WITH)[[:space:]]+[A-Za-z0-9.+-]+)*$ ]]; then
        echo "  [OK]   $rel: $raw_license"
      else
        echo "  [FAIL] $rel: unrecognized or non-permissive license '$license_val'"
        failures=$((failures + 1))
      fi
    else
      echo "  [FAIL] $rel: no license field declared"
      failures=$((failures + 1))
    fi
  done
done

echo ""
echo "=== Summary ==="
echo "Checkouts scanned : ${#REPO_DIRS[@]}"
echo "Manifests checked : $checked"
echo "Failures          : $failures"

if [[ $found_rev -eq 0 ]]; then
  echo "ERROR: pinned revision $PINNED_REV was not found in the Cargo checkout cache." >&2
  exit 1
fi
if [[ $failures -gt 0 ]]; then
  echo "ERROR: dependency license/pin check failed." >&2
  exit 1
fi

echo "OK: pinned revision matches and every required crate declares a license."
