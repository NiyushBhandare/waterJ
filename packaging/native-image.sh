#!/usr/bin/env bash
# Builds a standalone, zero-JDK native `water` executable via GraalVM native-image.
# Cold start drops from ~300 ms (JVM) to ~15 ms for instant hotkey & Claude Code hook runs.
set -euo pipefail
cd "$(dirname "$0")/.."

if ! command -v native-image >/dev/null 2>&1; then
  echo "GraalVM native-image not found on PATH." >&2
  echo "Install GraalVM 21+ (e.g. 'brew install --cask graalvm-jdk') and re-run ./packaging/native-image.sh" >&2
  exit 1
fi

rm -rf out/native && mkdir -p out/native/classes dist
javac --release 21 -Xlint:all -Werror -d out/native/classes $(find src/main/java -name '*.java')
cp -r src/main/resources/. out/native/classes/

jar --create --file out/native/waterj.jar --main-class water.cli.Cli -C out/native/classes .

native-image \
  --no-fallback \
  -O2 \
  -H:+UnlockExperimentalVMOptions \
  -H:Name=dist/water \
  -jar out/native/waterj.jar

echo "Built standalone binary: dist/water ($(du -h dist/water | awk '{print $1}'))"
./dist/water --help | head -n 3
