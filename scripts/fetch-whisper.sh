#!/usr/bin/env bash
# Fetch the pinned whisper.cpp source for the ClipForge native build.
# Run once after cloning:  ./scripts/fetch-whisper.sh
set -euo pipefail

VERSION="v1.7.4"
DEST="$(cd "$(dirname "$0")/.." && pwd)/native/whisper.cpp"

if [ -d "$DEST/include" ]; then
    echo "whisper.cpp already present at $DEST — skipping."
    exit 0
fi

echo "Cloning whisper.cpp $VERSION into $DEST ..."
mkdir -p "$(dirname "$DEST")"
git clone --depth 1 --branch "$VERSION" \
    https://github.com/ggerganov/whisper.cpp.git "$DEST"
echo "Done. whisper.cpp $VERSION ready."
