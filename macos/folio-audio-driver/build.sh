#!/bin/sh
set -eu
cd "$(dirname "$0")"
bundle=FolioMicrophone.driver
bin="$bundle/Contents/MacOS/FolioMicrophone"
plutil -lint Info.plist
mkdir -p "$bundle/Contents/MacOS"
cp Info.plist "$bundle/Contents/Info.plist"
xcrun clang -std=c11 -O3 -Wall -Wextra -Werror -Wno-unused-parameter \
  -bundle -mmacosx-version-min=15.0 -fvisibility=hidden \
  FolioMicrophone.c -framework CoreFoundation -framework CoreAudio -o "$bin"
codesign --force --sign - --timestamp=none "$bundle"
codesign --verify --strict --verbose=2 "$bundle"
file "$bin"
nm -gU "$bin" | grep ' T _FolioMicrophoneFactory$'
shasum -a 256 "$bin" "$bundle/Contents/Info.plist"