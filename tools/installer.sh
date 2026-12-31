#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
: "${HOME:?HOME must be set to install Voltless}"

BIN_DIR="$HOME/.local/bin"
DATA_DIR="${XDG_DATA_HOME:-$HOME/.local/share}"
APP_DIR="$DATA_DIR/applications"
ICON_DIR="$DATA_DIR/icons/hicolor/scalable/apps"
APP="$BIN_DIR/voltless"

for file in "$SCRIPT_DIR/voltless" "$SCRIPT_DIR/voltless.svg"; do
    if [[ ! -f "$file" ]]; then
        printf 'Required package file is missing: %s\n' "$file" >&2
        exit 1
    fi
done

install -d "$BIN_DIR" "$APP_DIR" "$ICON_DIR"
install -m 0755 "$SCRIPT_DIR/voltless" "$APP"
install -m 0644 "$SCRIPT_DIR/voltless.svg" "$ICON_DIR/voltless.svg"

cat > "$APP_DIR/voltless.desktop" <<EOF
[Desktop Entry]
Version=1.0
Type=Application
Name=Voltless
Comment=Send files between Android and Linux
Exec="$APP" --send %F
TryExec="$APP"
Icon=voltless
Terminal=false
StartupNotify=true
StartupWMClass=io.github.auren-coffee.voltless
Categories=Utility;Network;FileTransfer;
EOF

if command -v update-desktop-database >/dev/null 2>&1; then
    update-desktop-database "$APP_DIR"
fi

printf 'Voltless installed.\nExecutable: %s\nDesktop entry: %s\n' \
    "$APP" "$APP_DIR/voltless.desktop"
