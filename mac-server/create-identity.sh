#!/usr/bin/env bash
set -euo pipefail
umask 077
directory="${1:-.local/hongguo-mac}"
mkdir -p "$directory"
if [[ -e "$directory/identity.p12" || -e "$directory/secret.hex" ]]; then
    printf 'Pairing material already exists in %s\n' "$directory" >&2
    exit 1
fi
temporary="$(mktemp -d)"
trap 'rm -rf "$temporary"' EXIT
openssl req -x509 -newkey rsa:3072 -nodes -sha256 -days 3650 \
    -subj "/CN=Hongguo VSR" -keyout "$temporary/key.pem" -out "$temporary/cert.pem"
openssl pkcs12 -export -certpbe PBE-SHA1-3DES -keypbe PBE-SHA1-3DES -macalg sha1 \
    -inkey "$temporary/key.pem" -in "$temporary/cert.pem" -out "$directory/identity.p12" -passout pass:
openssl rand -hex 32 > "$directory/secret.hex"
openssl x509 -in "$temporary/cert.pem" -noout -fingerprint -sha256
printf 'Pairing secret: %s/secret.hex\n' "$directory"
