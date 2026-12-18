#!/bin/bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
export LC_ALL=C
ip=${FOLIO_PHONE_IP-}
octet='(0|[1-9][0-9]?|1[0-9][0-9]|2[0-4][0-9]|25[0-5])'
pattern="^100[.](6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])[.]$octet[.]$octet$"
mode=${1:-host}
if [[ $mode == bridge || ${FOLIO_PHONE_IP+x} == x ]] && ! [[ $ip =~ $pattern ]]; then
    echo 'Set FOLIO_PHONE_IP to the paired phone Tailscale IPv4 (100.64.0.0/10).' >&2
    exit 2
fi
case $mode in
    check) exit 0 ;;
    host) src=. ; target=KiriHost ;;
    bridge) src=bridge ; target=FolioMicBridge ;;
    *) echo 'Usage: bash build.sh [host|bridge|check]' >&2; exit 2 ;;
esac
mkdir -p out
work=$(mktemp -d "$PWD/out/$target.XXXXXXXX")
cp -R "$src/Package.swift" "$src/Sources" "$work/"
if [[ $target == KiriHost ]]; then cp -R Tests "$work/"; fi
cd "$work"
if [[ $target == FolioMicBridge ]]; then
    printf 'let peerIP = "%s"\n' "$ip" > "Sources/$target/PhoneConfig.swift"
elif [[ -n $ip ]]; then
    printf 'let pinnedPhoneIP: String? = "%s"\n' "$ip" > Sources/KiriHost/PhoneConfig.swift
else
    printf 'let pinnedPhoneIP: String? = nil\n' > Sources/KiriHost/PhoneConfig.swift
fi
swift build -c release --product "$target" --disable-dependency-cache
bin=$(swift build -c release --show-bin-path)
if [[ -n ${FOLIO_SIGN_IDENTITY-} ]]; then
    SIGN_IDENTITY=$FOLIO_SIGN_IDENTITY
elif command -v security >/dev/null 2>&1 && security find-identity -v -p codesigning 2>/dev/null | grep -q "Folio Local Signing"; then
    SIGN_IDENTITY="Folio Local Signing"
else
    SIGN_IDENTITY="-"
fi
printf 'Signing identity: %s\n' "$SIGN_IDENTITY"
if [[ $target == KiriHost ]]; then
    artifact=Folio.app
    mkdir -p Folio.app/Contents/{MacOS,Resources}
    cp ../../Info.plist Folio.app/Contents/
    cp ../../Resources/{Folio.icns,MenuBarTemplate-18.png,MenuBarTemplate-36.png} Folio.app/Contents/Resources/
    plutil -lint Folio.app/Contents/Info.plist
    cp "$bin/$target" Folio.app/Contents/MacOS/Folio
else
    artifact=$target
    cp "$bin/$target" .
    bundle=$target.app
    mkdir -p "$bundle/Contents/MacOS"
    cp ../../BridgeInfo.plist "$bundle/Contents/Info.plist"
    plutil -lint "$bundle/Contents/Info.plist"
    cp "$artifact" "$bundle/Contents/MacOS/"
    codesign --force --sign "$SIGN_IDENTITY" --timestamp=none "$bundle"
    codesign --verify --strict --verbose=2 "$bundle"
    printf 'Optional bundle: %s/%s\n' "$work" "$bundle"
fi
codesign --force --sign "$SIGN_IDENTITY" --timestamp=none "$artifact"
codesign --verify --strict --verbose=2 "$artifact"
printf 'Built %s/%s\n' "$work" "$artifact"
