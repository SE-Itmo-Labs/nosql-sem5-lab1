#!/usr/bin/env bash
set -euo pipefail

scripts_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
cd "$scripts_dir/../.."

compose() {
  docker compose --env-file "${LAB3_ENV_FILE:-credentials.env}" "$@"
}

measure() {
  compose exec -T cassandra-3 python3 - "$@" < "$scripts_dir/measure.py"
}

nodetool() {
  compose exec -T cassandra-3 nodetool "$@"
}

wait_for_nodes() {
  for attempt in {1..30}; do
    if status=$(nodetool status lab3) &&
       [[ $(awk '$1 == "UN" { n++ } END { print n+0 }' <<< "$status") == "$1" ]]; then
      printf '%s\n' "$status" >&2
      return
    fi
    sleep 2
  done
  echo "Не удалось дождаться $1 узлов Cassandra в состоянии UN" >&2
  return 1
}

restore() {
  compose start "${stopped[@]}" >&2
}

usage() {
  echo 'Использование: bash scripts/experiments/run.sh КОМАНДА'
  echo '  consistency [40]  Сравнить чтение и запись на ONE, QUORUM и ALL. Вывод CSV'
  echo '  fault 1|2         Остановить реплики, повторить замер и вернуть их. Вывод CSV'
  echo '  boundary          Записать 100 001 событие и измерить две партиции'
  echo '  hot               Сравнить частоту чтения партиций через nodetool'
  echo '  load [2000]       Сравнить нагрузку с 1 и 16 потоками. Вывод CSV'
}

mode=${1:-help}
case "$mode" in
  help|-h|--help) usage; exit ;;
  fault) [[ ${2:-} == 1 || ${2:-} == 2 ]] || { usage >&2; exit 2; } ;;
  consistency|load) [[ ${2:-1} =~ ^[1-9][0-9]*$ ]] || { usage >&2; exit 2; } ;;
  boundary|hot) ;;
  *) usage >&2; exit 2 ;;
esac

wait_for_nodes 3
measure setup

case "$mode" in
  consistency) measure consistency 3 "${2:-40}" ;;
  fault)
    stopped=(cassandra-2)
    if [[ $2 == 2 ]]; then stopped+=(cassandra-1); fi
    trap restore EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM
    compose stop "${stopped[@]}" >&2
    wait_for_nodes "$((3 - $2))"
    measure consistency "$((3 - $2))" 40
    restore
    trap - EXIT
    wait_for_nodes 3
    ;;
  boundary)
    measure boundary
    nodetool flush lab3_experiments boundary_events
    nodetool compact lab3_experiments boundary_events
    compose exec -T cassandra-3 sh -c 'MAX_HEAP_SIZE=128M HEAP_NEWSIZE=32M \
      /opt/cassandra/tools/bin/sstablepartitions --min-rows 1 --csv \
      /var/lib/cassandra/data/lab3_experiments/boundary_events-*/*-Data.db'
    ;;
  hot)
    measure seed
    for scenario in uniform hot; do
      echo "Профиль: $scenario"
      nodetool toppartitions -a READS -k 6 lab3_experiments load_events 11000 &
      sampler=$!
      sleep 2
      measure sample "$scenario"
      wait "$sampler"
    done
    ;;
  load)
    measure seed
    measure load "${2:-2000}"
    ;;
esac
