#!/usr/bin/env bash
# Run the deterministic Phase 5 evaluation harness (and optional `--ollama <model>` live scoring).
# Writes results/eval.md and results/eval-pareto.svg.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p out/main out/bench results
javac --release 21 -Xlint:all -Werror -d out/main $(find src/main/java -name '*.java')
cp -r src/main/resources/. out/main/
javac --release 21 -Xlint:all -Werror -cp out/main -d out/bench $(find src/bench/java -name '*.java')
java -Xmx2g -cp out/main:out/bench water.bench.EvalHarness "$@"
