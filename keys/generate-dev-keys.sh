#!/usr/bin/env bash
# Generates a DEV-ONLY secp256k1 CA + EGS (device) certificate that mimics the shape of a
# ZATCA CSID chain. Never use these in production: production certificates come from ZATCA.
set -euo pipefail
cd "$(dirname "$0")"
OUT=dev
mkdir -p "$OUT"

# Dev "sub-CA" (stands in for ZATCA's issuing CA; its signature on the EGS cert = QR tag 9)
openssl ecparam -name secp256k1 -genkey -noout -out "$OUT/ca-key.pem"
openssl req -new -x509 -key "$OUT/ca-key.pem" -sha256 -days 3650 -out "$OUT/ca-cert.pem" \
  -subj "/DC=local/DC=gov/DC=extgazt/CN=DEV-EINVOICE-SUBCA-1"

# EGS unit key (SEC1 "EC PRIVATE KEY", same format the ZATCA SDK produces)
openssl ecparam -name secp256k1 -genkey -noout -out "$OUT/private-key.pem"
openssl req -new -key "$OUT/private-key.pem" -sha256 -out "$OUT/egs.csr" \
  -subj "/C=SA/OU=Riyadh Branch/O=Dev Trading Company/CN=EGS1-886431145"
openssl x509 -req -in "$OUT/egs.csr" -CA "$OUT/ca-cert.pem" -CAkey "$OUT/ca-key.pem" \
  -set_serial 0x1A2B3C4D5E6F708192 -sha256 -days 730 -out "$OUT/cert.pem"
rm -f "$OUT/egs.csr" "$OUT/ca-key.pem"
echo "Wrote $OUT/cert.pem, $OUT/private-key.pem, $OUT/ca-cert.pem"
