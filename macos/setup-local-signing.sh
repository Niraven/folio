#!/usr/bin/env bash
# One-time setup: creates a persistent self-signed "Folio Local Signing" code-signing
# certificate in your macOS login keychain so rebuilding /Applications/Folio.app never
# resets Screen Recording or Accessibility permissions again.
set -euo pipefail

CERT_NAME="Folio Local Signing"
KEYCHAIN="${HOME}/Library/Keychains/login.keychain-db"

if security find-identity -v -p codesigning "$KEYCHAIN" 2>/dev/null | grep -Fq "$CERT_NAME"; then
  echo "✔ '$CERT_NAME' already exists in $KEYCHAIN."
  exit 0
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

cat > "$TMP_DIR/cert.cnf" <<EOF
[ req ]
distinguished_name = dn
x509_extensions = v3_codesign
prompt = no

[ dn ]
CN = ${CERT_NAME}

[ v3_codesign ]
keyUsage = critical, digitalSignature
extendedKeyUsage = critical, codeSigning
basicConstraints = critical, CA:false
EOF

openssl req -x509 -newkey rsa:2048 -nodes \
  -keyout "$TMP_DIR/key.pem" \
  -out "$TMP_DIR/cert.pem" \
  -days 3650 \
  -config "$TMP_DIR/cert.cnf" 2>/dev/null

# PKCS#12 bundle for macOS keychain import (legacy PBE for macOS security compatibility)
P12_PASS="$(openssl rand -hex 16)"
openssl pkcs12 -export -legacy \
  -inkey "$TMP_DIR/key.pem" \
  -in "$TMP_DIR/cert.pem" \
  -out "$TMP_DIR/folio.p12" \
  -passout "pass:${P12_PASS}" 2>/dev/null || \
openssl pkcs12 -export \
  -inkey "$TMP_DIR/key.pem" \
  -in "$TMP_DIR/cert.pem" \
  -out "$TMP_DIR/folio.p12" \
  -passout "pass:${P12_PASS}" 2>/dev/null

echo "Importing '${CERT_NAME}' into login keychain (macOS may prompt for your login password once)..."
security import "$TMP_DIR/folio.p12" -k "$KEYCHAIN" -P "$P12_PASS" -T /usr/bin/codesign
security add-trusted-cert -p codeSign -k "$KEYCHAIN" "$TMP_DIR/cert.pem"

echo "✔ Installed '${CERT_NAME}'. Verifying:"
security find-identity -v -p codesigning "$KEYCHAIN" | grep -F "$CERT_NAME"
echo ""
echo "Now run ./macos/build.sh once, re-approve Folio in Screen Recording & Accessibility one final time,"
echo "and every future build/update will keep permissions automatically."
