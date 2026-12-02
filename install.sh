#!/usr/bin/env bash
# Terminal installer for waterj (local checkout OR `curl -fsSL <raw-url>/install.sh | bash`).
# Installs a self-contained waterj.jar into ~/.local/share/waterj and the `water` command into ~/.local/bin/water.
set -euo pipefail

INSTALL_DIR="${WATERJ_INSTALL_DIR:-$HOME/.local/share/waterj}"
BIN_DIR="${WATERJ_BIN_DIR:-$HOME/.local/bin}"
REPO="${WATERJ_REPO:-NiyushBhandare/waterJ}"
REF="${WATERJ_REF:-main}"

if [ "${1:-}" = "--uninstall" ]; then
  rm -f "$BIN_DIR/water"
  rm -rf "$INSTALL_DIR"
  printf "Removed %s/water and %s\n" "$BIN_DIR" "$INSTALL_DIR"
  printf "Your config/briefings in ~/.waterj were left untouched.\n"
  exit 0
fi

# Verify Java 21+
if ! command -v java >/dev/null 2>&1 || ! command -v javac >/dev/null 2>&1 || ! command -v jar >/dev/null 2>&1; then
  printf "error: JDK 21+ (java, javac, jar) is required.\n" >&2
  printf "  macOS: brew install openjdk@21\n" >&2
  exit 1
fi
JAVA_MAJOR="$(java -version 2>&1 | awk -F'[".]' '/version/ {print $2; exit}')"
if [ -z "$JAVA_MAJOR" ] || [ "$JAVA_MAJOR" -lt 21 ]; then
  printf "error: Java 21+ is required (found Java %s).\n" "${JAVA_MAJOR:-unknown}" >&2
  exit 1
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

# Use local checkout if run inside the repo; otherwise fetch from GitHub.
SCRIPT_DIR=""
if [ -n "${BASH_SOURCE[0]:-}" ] && [ -f "${BASH_SOURCE[0]}" ]; then
  SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
fi

if [ -n "$SCRIPT_DIR" ] && [ -d "$SCRIPT_DIR/src/main/java/water" ]; then
  SRC_ROOT="$SCRIPT_DIR"
else
  if [ -z "$REPO" ]; then
    printf "error: run ./install.sh from a waterj checkout, or set WATERJ_REPO=owner/repo.\n" >&2
    exit 1
  fi
  printf "Downloading %s (%s)...\n" "$REPO" "$REF"
  curl -fsSL "https://github.com/${REPO}/archive/refs/heads/${REF}.tar.gz" -o "$TMP_DIR/src.tar.gz"
  tar -xzf "$TMP_DIR/src.tar.gz" -C "$TMP_DIR"
  SRC_ROOT="$(find "$TMP_DIR" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
fi

printf "Building waterj.jar (JDK %s)...\n" "$JAVA_MAJOR"
mkdir -p "$TMP_DIR/classes"
find "$SRC_ROOT/src/main/java" -name '*.java' > "$TMP_DIR/sources.txt"
javac --release 21 -d "$TMP_DIR/classes" @"$TMP_DIR/sources.txt"
cp -r "$SRC_ROOT/src/main/resources/." "$TMP_DIR/classes/"
jar --create --file "$TMP_DIR/waterj.jar" --main-class water.cli.Cli -C "$TMP_DIR/classes" .

JAVA_BIN="$(command -v java)"
mkdir -p "$INSTALL_DIR" "$BIN_DIR"
mv "$TMP_DIR/waterj.jar" "$INSTALL_DIR/waterj.jar"

cat > "$BIN_DIR/water" <<EOF
#!/usr/bin/env bash
exec "$JAVA_BIN" -jar "$INSTALL_DIR/waterj.jar" "\$@"
EOF
chmod +x "$BIN_DIR/water"

printf "\nInstalled water -> %s/water\n" "$BIN_DIR"
case ":$PATH:" in
  *":$BIN_DIR:"*)
    printf "Ready! Run \`water\` to open the interactive terminal workbench, or \`water --help\`.\n"
    ;;
  *)
    printf "\nAdd %s to your PATH once:\n" "$BIN_DIR"
    printf "  echo 'export PATH=\"%s:\$PATH\"' >> ~/.zshrc && source ~/.zshrc\n" "$BIN_DIR"
    printf "Then run \`water\` from anywhere.\n"
    ;;
esac
