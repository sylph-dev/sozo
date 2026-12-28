#!/usr/bin/env bash
# Download and SHA-256 verify the pinned Sylph release binary for Sozo.
# Usage:
#   ./scripts/fetch_sylph.sh [--print-path] [--force]
# Environment overrides:
#   SYLPH_VERSION           Release version to fetch (default: pinned 0.3.0).
#   SYLPH_JAR_SHA256        Optional explicit 64-hex SHA-256 checksum. When
#                           omitted for a custom SYLPH_VERSION, SHA256SUMS.txt
#                           from that release is downloaded and required.
#   SYLPH_RELEASE_BASE_URL  Optional base URL for release assets (default: GitHub).

set -euo pipefail

SOZO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PINNED_SYLPH_VERSION="0.3.0"
PINNED_SYLPH_JAR_SHA256="3a6036aa4beade27be8f7d40c7179d3fd352130d8fcd89601ef9f725e656cde1"

SYLPH_VERSION="${SYLPH_VERSION:-${PINNED_SYLPH_VERSION}}"
SYLPH_JAR_SHA256="${SYLPH_JAR_SHA256:-}"
SYLPH_RELEASE_BASE_URL="${SYLPH_RELEASE_BASE_URL:-https://github.com/sylph-dev/sylph/releases/download/v${SYLPH_VERSION}}"
SYLPH_RELEASE_BASE_URL="${SYLPH_RELEASE_BASE_URL%/}"

JAR_NAME="sylph-${SYLPH_VERSION}.jar"
SYLPH_RELEASE_URL="${SYLPH_RELEASE_BASE_URL}/${JAR_NAME}"
SYLPH_SUMS_URL="${SYLPH_RELEASE_BASE_URL}/SHA256SUMS.txt"

CACHE_DIR="${SOZO_ROOT}/.cache/sylph"
TARGET_JAR="${CACHE_DIR}/${JAR_NAME}"

PRINT_PATH=0
FORCE=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --print-path) PRINT_PATH=1; shift ;;
    --force) FORCE=1; shift ;;
    -h|--help)
      sed -n '2,10p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 2
      ;;
  esac
done

if [[ ! "${SYLPH_VERSION}" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$ ]]; then
  echo "[sozo] ERROR: Invalid SYLPH_VERSION: ${SYLPH_VERSION}" >&2
  exit 2
fi

sha256_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print tolower($1)}'
  else
    shasum -a 256 "$1" | awk '{print tolower($1)}'
  fi
}

validate_sha256_hex() {
  local raw="$1"
  local lower
  lower="$(printf '%s' "${raw}" | tr '[:upper:]' '[:lower:]')"
  if [[ ! "${lower}" =~ ^[0-9a-f]{64}$ ]]; then
    return 1
  fi
  printf '%s' "${lower}"
}

resolve_expected_sha256() {
  if [[ -n "${SYLPH_JAR_SHA256}" ]]; then
    local norm
    if ! norm="$(validate_sha256_hex "${SYLPH_JAR_SHA256}")"; then
      echo "[sozo] ERROR: SYLPH_JAR_SHA256 must be a 64-character hex SHA-256 digest" >&2
      exit 2
    fi
    printf '%s' "${norm}"
    return 0
  fi

  if [[ "${SYLPH_VERSION}" == "${PINNED_SYLPH_VERSION}" ]]; then
    printf '%s' "${PINNED_SYLPH_JAR_SHA256}"
    return 0
  fi

  local sums_tmp
  sums_tmp="$(mktemp "${CACHE_DIR}/SHA256SUMS.XXXXXX")"
  if [[ "${PRINT_PATH}" -eq 0 ]]; then
    echo "[sozo] Fetching checksums for Sylph ${SYLPH_VERSION} from ${SYLPH_SUMS_URL}..." >&2
  fi
  if ! curl -fsSL -o "${sums_tmp}" "${SYLPH_SUMS_URL}"; then
    rm -f "${sums_tmp}"
    echo "[sozo] ERROR: Unable to download ${SYLPH_SUMS_URL} for Sylph ${SYLPH_VERSION}; provide SYLPH_JAR_SHA256 or use a release with SHA256SUMS.txt" >&2
    exit 1
  fi

  local matched
  matched="$(awk -v target="${JAR_NAME}" '
    NF >= 2 {
      name = $2
      sub(/^\*/, "", name)
      if (name == target) {
        print tolower($1)
        count++
      }
    }
    END {
      if (count != 1) exit 1
    }
  ' "${sums_tmp}" 2>/dev/null || true)"
  rm -f "${sums_tmp}"

  local norm
  if [[ -z "${matched}" ]] || ! norm="$(validate_sha256_hex "${matched}")"; then
    echo "[sozo] ERROR: ${SYLPH_SUMS_URL} does not contain a unique valid SHA-256 entry for ${JAR_NAME}" >&2
    exit 1
  fi
  printf '%s' "${norm}"
}

verify_jar() {
  local f="$1"
  local expected="$2"
  [[ -f "$f" ]] || return 1
  local actual
  actual="$(sha256_file "$f")"
  [[ "${actual}" == "${expected}" ]]
}

mkdir -p "${CACHE_DIR}"
EXPECTED_SHA256="$(resolve_expected_sha256)"

if [[ "${FORCE}" -eq 0 ]] && verify_jar "${TARGET_JAR}" "${EXPECTED_SHA256}"; then
  if [[ "${PRINT_PATH}" -eq 1 ]]; then
    printf '%s\n' "${TARGET_JAR}"
  else
    echo "[sozo] Sylph ${SYLPH_VERSION} binary verified: ${TARGET_JAR}"
  fi
  exit 0
fi

TMP_JAR="${TARGET_JAR}.tmp.$$"
trap 'rm -f "${TMP_JAR}"' EXIT

if [[ "${PRINT_PATH}" -eq 0 ]]; then
  echo "[sozo] Downloading Sylph ${SYLPH_VERSION} from ${SYLPH_RELEASE_URL}..."
fi
curl -fsSL -o "${TMP_JAR}" "${SYLPH_RELEASE_URL}"

if ! verify_jar "${TMP_JAR}" "${EXPECTED_SHA256}"; then
  echo "[sozo] ERROR: SHA-256 mismatch for ${SYLPH_RELEASE_URL}" >&2
  echo "  expected: ${EXPECTED_SHA256}" >&2
  echo "  actual:   $(sha256_file "${TMP_JAR}")" >&2
  exit 1
fi

mv -f "${TMP_JAR}" "${TARGET_JAR}"

if [[ "${PRINT_PATH}" -eq 1 ]]; then
  printf '%s\n' "${TARGET_JAR}"
else
  echo "[sozo] Verified & cached Sylph ${SYLPH_VERSION} -> ${TARGET_JAR}"
  java -jar "${TARGET_JAR}" version
fi
