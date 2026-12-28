#!/bin/sh
# Fetches the offline Vosk speech model (Apache-2.0, no key) into app assets. Run from the project root.
set -e
URL=https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip
SHA=30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498
DEST=app/src/main/assets/vosk-model-small-en-us
ZIP=${TMPDIR:-/tmp}/vosk-model-small-en-us-0.15.zip
[ -f "$DEST/uuid" ] && [ "$(cat $DEST/uuid)" = "$SHA" ] && { echo model already present; exit 0; }
[ -f "$ZIP" ] || curl -sSL -o "$ZIP" "$URL"
echo "$SHA  $ZIP" | sha256sum -c -
T=$(mktemp -d); unzip -q "$ZIP" -d "$T"; mkdir -p "$DEST"; cp -r "$T"/vosk-model-small-en-us-0.15/* "$DEST"/; printf %s "$SHA" > "$DEST/uuid"; echo model ready
