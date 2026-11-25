#!/usr/bin/env bash
# Run benchmarks. Results also saved to results/bench.md.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p out/bench results
javac --release 21 -Xlint:all -Werror -d out/main $(find src/main/java -name '*.java')
cp -r src/main/resources/. out/main/
javac --release 21 -Xlint:all -Werror -cp out/main -d out/bench $(find src/bench/java -name '*.java')
java -Xmx2g -cp out/main:out/bench water.bench.Bench | tee results/bench.md
java -cp out/main:out/bench water.bench.SvgCharts results/bench.md results
