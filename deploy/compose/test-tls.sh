#!/usr/bin/env bash
set -euo pipefail
cd "$1"
umask 077
openssl req -new -x509 -nodes -newkey ec -pkeyopt ec_paramgen_curve:P-256 -days 1 \
  -subj /CN=Compose-Test -keyout ca.key -out ca.crt \
  -addext basicConstraints=critical,CA:TRUE -addext keyUsage=critical,keyCertSign
openssl req -new -nodes -newkey ec -pkeyopt ec_paramgen_curve:P-256 \
  -subj /CN=localhost -keyout tls.key -out tls.csr
printf '%s\n' 'subjectAltName=DNS:localhost,IP:127.0.0.1' 'authorityKeyIdentifier=keyid:always' > extensions
openssl x509 -req -days 1 -in tls.csr -CA ca.crt -CAkey ca.key -CAcreateserial \
  -extfile extensions -out tls.crt
# The disposable leaf pair is readable by UID 1000 inside a private temporary directory.
chmod 444 tls.crt tls.key
