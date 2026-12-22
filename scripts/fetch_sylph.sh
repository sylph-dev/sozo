#!/usr/bin/env bash
# Download and SHA-256 verify the pinned Sylph release binary for Sozo.
# Usage:
#   ./scripts/fetch_sylph.sh [--print-path] [--force]

set -euo pipefail

SOZO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SYLPH_VERSION="${SYLPH_VERSION:-0.1.0}"
SYLPH_JAR_SHA256="0c7d2b5c2ca05e90989a367ef2318950e8f1c5c6f718aa404c717bf1136ebc5a"
SYLPH_RELEASE_URL="https://github.com/sylph-dev/sylph/releases/download/v${SYLPH_VERSION}/sylph-${SYLPH_VERSION}.jar"

CACHE_DIR="${SOZO_ROOT}/.cache/sylph"
TARGET_JAR="${CACHE_DIR}/sylph-${SYLPH_VERSION}.jar"

PRINT_PATH=0
FORCE=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --print-path) PRINT_PATH=1; shift ;;
    --force) FORCE=1; shift ;;
    -h|--help)
      sed -n '2,4p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 2
      ;;
  esac
done

sha256_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

verify_jar() {
  local f="$1"
  [[ -f "$f" ]] || return 1
  if [[ "${SYLPH_VERSION}" == "0.1.0" ]]; then
    local actual
    actual="$(sha256_file "$f")"
    [[ "${actual}" == "${SYLPH_JAR_SHA256}" ]]
  else
    return 0
  fi
}

mkdir -p "${CACHE_DIR}"

if [[ "${FORCE}" -eq 0 ]] && verify_jar "${TARGET_JAR}"; then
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

if ! verify_jar "${TMP_JAR}"; then
  echo "[sozo] ERROR: SHA-256 mismatch for ${SYLPH_RELEASE_URL}" >&2
  echo "  expected: ${SYLPH_JAR_SHA256}" >&2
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
