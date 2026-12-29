#!/usr/bin/env bash
# Single-command verification runner for Sozo:
#   1. Repository hygiene scan (scripts/hygiene_check.sh)
#   2. Scripts Python 3 unittest suite (scripts/test_*.py)
#   3. All 6 Java 17 Gradle modules (check; plus installDist on sozostudio, which runs jsTest)
#   4. Kataribe Python 3 unittest suite
#   5. Plugin scaffolder smoke test (scripts/new_plugin.py in a temporary directory)
#
# Optional flags:
#   --publish-local   Also run publishToMavenLocal into a temporary staging repo.

set -euo pipefail

SOZO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PUBLISH_LOCAL=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --publish-local) PUBLISH_LOCAL=1; shift ;;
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

TMP_WORK="$(mktemp -d)"
trap 'rm -rf "${TMP_WORK}"' EXIT

RESULTS=()
FAILURES=0

run_step() {
  local label="$1"
  shift
  echo ""
  echo "========================================================================"
  echo "[check_all] ${label}"
  echo "========================================================================"
  if "$@"; then
    RESULTS+=("PASS  ${label}")
  else
    RESULTS+=("FAIL  ${label}")
    FAILURES=$((FAILURES + 1))
  fi
}

run_gradle() {
  local mod="$1"
  shift
  (cd "${SOZO_ROOT}/${mod}" && ./gradlew --no-daemon "$@")
}

run_scaffolder_smoke() {
  local out_dir="${TMP_WORK}/sample_rpg_plugin"
  python3 "${SOZO_ROOT}/scripts/new_plugin.py" sample_rpg \
    --out "${out_dir}" \
    --display-name "Sample Action RPG" || return 1
  python3 "${SOZO_ROOT}/scripts/lift_status.py" validate "${out_dir}/lift-status.json" --strict || return 1
  python3 "${SOZO_ROOT}/scripts/lift_status.py" render "${out_dir}/lift-status.json" --check-readme "${out_dir}/README.md" || return 1
  (cd "${out_dir}" && "${SOZO_ROOT}/sozostudio/gradlew" --no-daemon check -PsozoRoot="${SOZO_ROOT}") || return 1
  PYTHONPATH="${SOZO_ROOT}/kataribe/src" python3 -m unittest discover -s "${out_dir}/kataribe" -v || return 1
}

run_publish_smoke() {
  local m2_dir="${TMP_WORK}/m2"
  mkdir -p "${m2_dir}" || return 1
  local mod
  for mod in sozo-plugin-api kintsugi luascript sozomap sozosprite sozostudio; do
    (cd "${SOZO_ROOT}/${mod}" && ./gradlew --no-daemon publishToMavenLocal "-Dmaven.repo.local=${m2_dir}") || return 1
  done
}

run_step "hygiene" "${SOZO_ROOT}/scripts/hygiene_check.sh"
run_step "python:scripts" bash -euo pipefail -c "cd \"${SOZO_ROOT}\" && python3 -m unittest discover -s scripts -p 'test_*.py' -v"

for mod in sozo-plugin-api kintsugi luascript sozomap sozosprite; do
  run_step "gradle:${mod}" run_gradle "${mod}" check
done

run_step "gradle:sozostudio (check + jsTest + installDist)" run_gradle sozostudio check installDist
run_step "python:kataribe" bash -euo pipefail -c "cd \"${SOZO_ROOT}/kataribe\" && python3 -m unittest discover -s tests -v"
run_step "smoke:new_plugin" run_scaffolder_smoke

if [[ "${PUBLISH_LOCAL}" -eq 1 ]]; then
  run_step "maven:publishToMavenLocal (staging)" run_publish_smoke
fi

echo ""
echo "========================================================================"
echo "[check_all] Summary"
echo "========================================================================"
for line in "${RESULTS[@]}"; do
  echo "  ${line}"
done

if [[ "${FAILURES}" -ne 0 ]]; then
  echo "[check_all] FAILED (${FAILURES} step(s) failed)." >&2
  exit 1
fi
echo "[check_all] ALL PASSED (${#RESULTS[@]} steps)."
