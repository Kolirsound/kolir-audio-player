#!/usr/bin/env bash
# Copyright (c) 2026 KOLAB. All rights reserved.
#
# CI-помощник KOLIR: Android SDK есть только в GitHub Actions, поэтому сборку
# и тесты проверяем по прогонам build.yml через gh.
#
#   tools/ci.sh check [ветка]   дождаться прогона для HEAD ветки и вывести отчёт (код выхода = итог)
#   tools/ci.sh watch [ветка]   только дождаться последнего прогона ветки
#   tools/ci.sh report [run-id] шаги, сводка тестов, ошибки Kotlin/Gradle (по умолчанию последний прогон ветки)
#   tools/ci.sh release         последний релиз build-N, его APK и постоянная ссылка
#
# Переменные: KOLIR_REPO (по умолчанию Kolirsound/kolir-audio-player),
#             CI_TIMEOUT (секунды ожидания, по умолчанию 1800), CI_POLL (по умолчанию 20).
set -euo pipefail

REPO="${KOLIR_REPO:-Kolirsound/kolir-audio-player}"
WORKFLOW="build.yml"
TIMEOUT="${CI_TIMEOUT:-1800}"
POLL="${CI_POLL:-20}"

die() { echo "ci.sh: $*" >&2; exit 2; }
current_branch() { git rev-parse --abbrev-ref HEAD; }

# Последний прогон build.yml для ветки; при заданном sha — только для этого коммита.
find_run() {
  local branch="$1" sha="${2:-}" filter='.workflow_runs'
  [ -n "$sha" ] && filter+=" | map(select(.head_sha == \"$sha\"))"
  gh api "repos/$REPO/actions/workflows/$WORKFLOW/runs?branch=$branch&per_page=20" \
    --jq "$filter | sort_by(.created_at) | last | .id // empty"
}

run_field() { gh api "repos/$REPO/actions/runs/$1" --jq "$2"; }

wait_run() {
  local run="$1" waited=0 status
  while :; do
    status=$(run_field "$run" '.status')
    [ "$status" = "completed" ] && break
    [ "$waited" -ge "$TIMEOUT" ] && die "прогон $run не завершился за ${TIMEOUT}s (статус: $status)"
    echo "… прогон $run: $status (${waited}s)" >&2
    sleep "$POLL"; waited=$((waited + POLL))
  done
}

# Ждём, пока для коммита появится прогон (после push он создаётся не сразу).
wait_for_sha_run() {
  local branch="$1" sha="$2" waited=0 run
  while :; do
    run=$(find_run "$branch" "$sha")
    [ -n "$run" ] && { echo "$run"; return; }
    [ "$waited" -ge 300 ] && die "нет прогона $WORKFLOW для $sha в ветке $branch (ветка запушена?)"
    echo "… жду появления прогона для ${sha:0:7}" >&2
    sleep 10; waited=$((waited + 10))
  done
}

report() {
  local run="$1" conclusion url log
  conclusion=$(run_field "$run" '.conclusion // "in_progress"')
  url=$(run_field "$run" '.html_url')
  echo "== Прогон $run: $conclusion"
  echo "   $url"
  echo "   коммит $(run_field "$run" '.head_sha[0:7]') · ветка $(run_field "$run" '.head_branch') · событие $(run_field "$run" '.event')"
  echo "== Шаги"
  gh api "repos/$REPO/actions/runs/$run/jobs" \
    --jq '.jobs[] | .steps[] | select(.name | test("^(Set up job|Complete job|Post )") | not) | "   \(.conclusion // .status)\t\(.name)"'

  # Лог: "job<TAB>step<TAB>время текст" → только текст без метки времени.
  log=$(gh run view "$run" -R "$REPO" --log 2>/dev/null | cut -f3- | sed -E 's/^[0-9]{4}-[0-9-]+T[0-9:.]+Z ?//') \
    || log=""
  if [ -z "$log" ]; then
    echo "== Лог недоступен (прогон ещё идёт или лог удалён)"
    return
  fi
  echo "== Тесты"
  if grep -q '^KOLIR-TESTS ' <<<"$log"; then
    grep -E '^KOLIR-TESTS|^KOLIR-TEST-FAILED' <<<"$log" | sed 's/^/   /' | head -60
  else
    echo "   сводки KOLIR-TESTS нет; строки Gradle о тестах:"
    grep -E 'tests completed|> Task :[a-z-]+:testDebugUnitTest|FAILED$' <<<"$log" | sed 's/^/   /' | head -40 \
      || echo "   (ничего — проверьте, запускались ли тесты)"
  fi
  local errors
  errors=$(grep -E '^e: |^\* What went wrong|^> .*(failed|error)|error: |##\[error\]' <<<"$log" | head -40 || true)
  if [ -n "$errors" ]; then
    echo "== Ошибки"
    sed 's/^/   /' <<<"$errors"
  fi
}

release() {
  gh api "repos/$REPO/releases/latest" --jq '
    "== Последний релиз: \(.tag_name) — \(.name)",
    "   опубликован \(.published_at), коммит \(.target_commitish[0:7])",
    (.assets[] | "   \(.name)\t\(.size / 1048576 * 10 | floor / 10) МБ\t\(.browser_download_url)")'
  echo "   Постоянная ссылка: https://github.com/$REPO/releases/latest"
}

cmd="${1:-check}"; shift || true
case "$cmd" in
  check)
    branch="${1:-$(current_branch)}"
    sha=$(git rev-parse -q --verify "origin/$branch^{commit}" || git rev-parse HEAD)
    run=$(wait_for_sha_run "$branch" "$sha")
    wait_run "$run"
    report "$run"
    [ "$(run_field "$run" '.conclusion')" = "success" ]
    ;;
  watch)
    branch="${1:-$(current_branch)}"
    run=$(find_run "$branch"); [ -n "$run" ] || die "нет прогонов для ветки $branch"
    wait_run "$run"
    echo "прогон $run: $(run_field "$run" '.conclusion') — $(run_field "$run" '.html_url')"
    ;;
  report)
    run="${1:-$(find_run "$(current_branch)")}"; [ -n "$run" ] || die "нет прогонов для ветки"
    report "$run"
    ;;
  release) release ;;
  -h|--help|help) sed -n '3,14p' "$0" | sed 's/^# \{0,1\}//' ;;
  *) die "неизвестная команда: $cmd (check | watch | report | release)" ;;
esac
