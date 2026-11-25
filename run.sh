#!/usr/bin/env bash
# Start Water. Usage: ./run.sh [port]   (default 18015)
set -euo pipefail
cd "$(dirname "$0")"
if [ ! -d out/main ]; then
  mkdir -p out/main
  javac --release 21 -Xlint:all -Werror -d out/main $(find src/main/java -name '*.java')
  cp -r src/main/resources/. out/main/
fi
exec java -cp out/main water.Main "$@"
