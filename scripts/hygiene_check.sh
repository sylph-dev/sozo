#!/usr/bin/env bash
# Automated clean-room, anonymity, and public-terminology scanner for Sozo.
# Scans tracked repository files (git ls-files) and exits non-zero on any finding.
#
# Optional: set SOZO_HYGIENE_EXTRA_PATTERNS_FILE to a local, untracked file of
# additional extended regular expressions (one per line, # comments ignored) to
# enforce extra private blocklists without embedding those terms in the repo.

set -euo pipefail

SOZO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${SOZO_ROOT}"

if ! git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  echo "[hygiene] ERROR: must be run inside a git checkout" >&2
  exit 2
fi

FAIL=0

report_fail() {
  local title="$1"
  local output="$2"
  echo "[hygiene] FAIL: ${title}" >&2
  printf '%s\n' "${output}" | sed 's/^/  /' >&2
  FAIL=1
}

# 1. Forbidden binary artifacts or tracked workspace outputs.
BAD_FILES="$(git ls-files | grep -iE '\.(sfc|smc|swc|fig|mgd|ufo|gd3|gd7|bs|st|bin|rom|srm|state|gstate|bps|ips|sqlite|sqlite3|db)$|^(sample_projects|kb|roms)/|^[^/]+-studio/' || true)"
if [[ -n "${BAD_FILES}" ]]; then
  report_fail "Forbidden tracked artifact or game-specific directory" "${BAD_FILES}"
fi

# 2. Local absolute home paths (Unix/macOS/Windows).
# Patterns use generic character classes so no personal or corporate names appear here.
BS='\\'
HOME_PATH_RE="(/usr/local/[a-z0-9_-]+/home/|/Users/[A-Za-z0-9._-]+/|/home/[A-Za-z0-9._-]+/|C:${BS}Users${BS}|~/[a-z0-9_-]+/[A-Za-z0-9._-]+)"
BAD_PATHS="$(git grep -nIiE "${HOME_PATH_RE}" -- . || true)"
if [[ -n "${BAD_PATHS}" ]]; then
  report_fail "Local absolute home path found in tracked files" "${BAD_PATHS}"
fi

# 3. Corporate-style internal hostnames, proxy domains, or depot paths.
CORP_RE='(\.corp\.[a-z]{2,}|proxy\.[a-z0-9-]*prod\.com|/[a-z0-9_-]+/src/files/head/depot/)'
BAD_CORP="$(git grep -nIiE "${CORP_RE}" -- . || true)"
if [[ -n "${BAD_CORP}" ]]; then
  report_fail "Internal/corporate hostname or depot path found in tracked files" "${BAD_CORP}"
fi

# 4. Non-anonymous email addresses (allow GitHub noreply and RFC 2606 example/invalid domains).
EMAIL_RE='[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}'
BAD_EMAILS="$(git grep -nIiE "${EMAIL_RE}" -- . \
  | grep -vE '@(users\.noreply\.github\.com|example\.(com|org|net)|local\.invalid)\b' || true)"
if [[ -n "${BAD_EMAILS}" ]]; then
  report_fail "Non-anonymous email address found in tracked files" "${BAD_EMAILS}"
fi

# 5. Public terminology check (bracket class avoids matching this script line).
TERM_RE='revers[e][- ]enginee[r]'
BAD_TERMS="$(git grep -nIiE "${TERM_RE}" -- . || true)"
if [[ -n "${BAD_TERMS}" ]]; then
  report_fail "Disallowed non-public terminology (use research/analysis/tracing/mapping)" "${BAD_TERMS}"
fi

# 6. Optional caller-supplied extra pattern list (kept outside the repository).
if [[ -n "${SOZO_HYGIENE_EXTRA_PATTERNS_FILE:-}" ]]; then
  if [[ ! -f "${SOZO_HYGIENE_EXTRA_PATTERNS_FILE}" ]]; then
    echo "[hygiene] ERROR: SOZO_HYGIENE_EXTRA_PATTERNS_FILE not found: ${SOZO_HYGIENE_EXTRA_PATTERNS_FILE}" >&2
    exit 2
  fi
  FILTERED_TMP="$(mktemp)"
  trap 'rm -f "${FILTERED_TMP}"' EXIT
  grep -vE '^[[:space:]]*(#|$)' "${SOZO_HYGIENE_EXTRA_PATTERNS_FILE}" > "${FILTERED_TMP}" || true
  if [[ -s "${FILTERED_TMP}" ]]; then
    BAD_EXTRA="$(git grep -nIiE -f "${FILTERED_TMP}" -- . || true)"
    if [[ -n "${BAD_EXTRA}" ]]; then
      report_fail "Extra hygiene blocklist match" "${BAD_EXTRA}"
    fi
  fi
fi

if [[ "${FAIL}" -ne 0 ]]; then
  echo "[hygiene] Hygiene scan FAILED." >&2
  exit 1
fi

echo "[hygiene] OK — $(git ls-files | wc -l | tr -d ' ') tracked files checked."
