#!/bin/sh
# Run from anywhere. All outputs go into a fresh directory, never the data source.
set -eu
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
out=${1:-"$here/artifacts/$(date +%Y%m%d-%H%M%S)"}
py=${PYTHON:-python3}
if [ -x /usr/libexec/java_home ] && /usr/libexec/java_home -v 21 >/dev/null 2>&1; then
    JAVA_HOME=$(/usr/libexec/java_home -v 21)
    export JAVA_HOME
fi
mkdir -p "$(dirname -- "$out")"
mkdir "$out"
bench() { "$py" -B "$here/bench.py" "$@"; }
compare() {
    bench compare "$out/$1" "$out/$2" --out "$out/$3" > "$out/$3.log"
    printf '%s\n' "$out/$3/index.html"
}
for suite in stress core; do
    bench local "$suite" --strict --out "$out/$suite"
    bench local "$suite" --strict --strategy parent-child --out "$out/$suite-pc"
    compare "$suite" "$suite-pc" "$suite-compare"
    if [ "${WINDOW:-0}" = 1 ]; then
        bench local "$suite" --strict --strategy sentence-window --out "$out/$suite-sw"
        compare "$suite" "$suite-sw" "$suite-window"
    fi
done
if [ "${PUBLIC:-0}" = 1 ]; then
    : "${RAG4PRO_EVAL:?Set RAG4PRO_EVAL to the rag4pro/evaluation directory}"
    for suite in scifact nfcorpus hotpot squad2; do
        bench local "$suite" --strict --out "$out/$suite"
    done
    for profile in baseline test; do
        for strategy in standard rrf; do
            bench history scifact --profile "$profile" --strategy "$strategy" --out "$out/sci-$profile-$strategy"
        done
        compare "sci-$profile-standard" "sci-$profile-rrf" "sci-$profile-compare"
    done
    for profile in local gateway; do
        for strategy in standard lexical dense rrf; do
            bench history nfcorpus --profile "$profile" --strategy "$strategy" --out "$out/nf-$profile-$strategy"
        done
        compare "nf-$profile-standard" "nf-$profile-rrf" "nf-$profile-compare"
        for suite in hotpot squad2; do
            bench history "$suite" --profile "$profile" --out "$out/$suite-$profile"
        done
    done
    bench history hotpot --profile gateway --retry --out "$out/hotpot-retry"
    compare hotpot-gateway hotpot-retry hotpot-retries
    compare squad2-local squad2-gateway squad2-compare
    if [ -n "${MODEL:-}" ]; then
        for suite in hotpot squad2; do
            bench generate "$out/$suite" --port "${OLLAMA_PORT:-11434}" --model "$MODEL" --out "$out/$suite-qa"
        done
    fi
fi
if [ "${DASHBOARD:-0}" = 1 ]; then
    bench dashboard "$out" --out "$out/dashboard"
    printf '评测总览 %s/dashboard/index.html\n' "$out"
else
    printf '演示入口 %s/stress-compare/index.html\n' "$out"
fi
