#!/bin/sh
# Run once as the Mac user who packages LanLink.
set -eu
umask 077
dir="$HOME/Library/Application Support/LanLink Signing"
name="LanLink Local Code Signing"
keychain=$(security login-keychain -d user 2>&1 | sed 's/^ *"//;s/"$//')
test -f "$keychain"
mkdir -p "$dir"
if [ -e "$dir/identity" ] || security find-certificate -c "$name" "$keychain" >/dev/null 2>&1; then
  echo "Existing signing configuration or certificate. Restore the original identity instead of replacing it." >&2
  exit 1
fi
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
cat > signing.cnf <<'EOF'
[req]
prompt = no
distinguished_name = dn
x509_extensions = signing
[dn]
CN = LanLink Local Code Signing
[signing]
basicConstraints = critical,CA:FALSE
keyUsage = critical,digitalSignature
extendedKeyUsage = critical,codeSigning
EOF
/usr/bin/openssl req -new -x509 -newkey rsa:3072 -nodes -sha256 -days 3650 \
  -config signing.cnf -keyout key.pem -out cert.pem
fingerprint=$(/usr/bin/openssl x509 -in cert.pem -noout -fingerprint -sha1 | cut -d= -f2 | tr -d :)
test "${#fingerprint}" = 40
password=$(/usr/bin/openssl rand -hex 32)
printf '%s\n' "$password" | /usr/bin/openssl pkcs12 -export -inkey key.pem -in cert.pem \
  -name "$name" -out signing.p12 -passout stdin
security import signing.p12 -k "$keychain" -P "$password" -T /usr/bin/codesign
printf '%s\n' "$fingerprint" > "$dir/identity"
echo "Signing identity $fingerprint installed. Back up the identity and private key from Keychain Access."
