#!/usr/bin/env bash
# GBL-013 US-5 (wave 2) — CI contract for planner-gradle.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

job="${1:-}"
# GBL-014 — publication channel (jitpack default until the Sonatype reset).
channel="${CHANNEL:-central}"
case "$job" in
  fast|test)
    ./gradlew :planner-plugin:build -Pchannel="$channel" --no-daemon --console=plain
    ;;
  smoke)
    # GBL-019 US-6 — deliverable smoke: truncated/dirty LLM fixtures are repaired
    # by the production planner, plan.json is persisted, reloaded and one of its
    # Gradle tasks is really executed (TestKit, offline). Deliberately outside
    # `check`.
    ./gradlew :planner-plugin:smokeTest -Pchannel="$channel" --no-daemon --console=plain
    ;;
  *)
    printf 'unsupported job for planner-gradle: %s\n' "${job:-<none>}" >&2
    printf 'supported: fast | test | smoke\n' >&2
    exit 2
    ;;
esac
