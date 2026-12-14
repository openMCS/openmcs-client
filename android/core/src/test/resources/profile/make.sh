#!/usr/bin/env bash
#
# OpenMCS Licence Information : AGPL-3.0-or-later
#

# Makes the test-only certificates of CertificateProfileTest (TS 33.310 clauses 6.1.1, 6.1.3a and 6.1.4a), valid for 100
# years: ca.crt; good.crt and good-rsa.crt in the profile; the others each with one fault, which their name gives.
# Run in this directory; the keys are not kept.
set -euo pipefail
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 36500 -subj '/O=OpenMCS test/CN=profile test CA' \
  -addext basicConstraints=critical,CA:TRUE,pathlen:0 -addext keyUsage=critical,keyCertSign,cRLSign -keyout "$work/ca.key" -out ca.crt
usage='keyUsage=critical,digitalSignature'
point='crlDistributionPoints=URI:http://crl.test/ca.crl'
make() { # make NAME USAGE POINT DIGEST KEY-OPTIONS...
  local name=$1 usage=$2 point=$3 digest=$4
  shift 4
  openssl genpkey "$@" -out "$work/$name.key" 2>/dev/null
  openssl req -new -key "$work/$name.key" -subj '/O=OpenMCS test/CN=profile.test' -out "$work/$name.csr"
  printf '%s\n' 'subjectAltName=DNS:profile.test' 'extendedKeyUsage=serverAuth' "$usage" "$point" > "$work/$name.ext"
  openssl x509 -req "-$digest" -in "$work/$name.csr" -CA ca.crt -CAkey "$work/ca.key" -set_serial "0x$(openssl rand -hex 8)" \
    -days 36500 -extfile "$work/$name.ext" -out "$name.crt" 2>/dev/null
}
ec() { echo "-algorithm EC -pkeyopt ec_paramgen_curve:$1"; }
rsa() { echo "-algorithm RSA -pkeyopt rsa_keygen_bits:$1 -pkeyopt rsa_keygen_pubexp:$2"; }
make good "$usage" "$point" sha256 $(ec P-256)
make good-rsa "$usage" "$point" sha256 $(rsa 2048 65537)
make no-point "$usage" '' sha256 $(ec P-256)
make no-usage '' "$point" sha256 $(ec P-256)
make usage-not-critical 'keyUsage=digitalSignature' "$point" sha256 $(ec P-256)
make other-usage 'keyUsage=critical,keyAgreement' "$point" sha256 $(ec P-256)
make exponent-3 "$usage" "$point" sha256 $(rsa 2048 3)
make rsa-1024 "$usage" "$point" sha256 $(rsa 1024 65537)
make p-224 "$usage" "$point" sha256 $(ec P-224)
make sha1 "$usage" "$point" sha1 $(ec P-256)
# RSA-PSS names its hash in the parameters of the signature: an RSA CA that signs with SHA-256, and with SHA-1.
openssl req -x509 -newkey rsa:2048 -nodes -days 36500 -subj '/O=OpenMCS test/CN=profile test RSA CA' \
  -addext basicConstraints=critical,CA:TRUE,pathlen:0 -addext keyUsage=critical,keyCertSign,cRLSign -keyout "$work/rsa.key" -out "$work/rsa.crt" 2>/dev/null
pss() { # pss NAME DIGEST
  openssl genpkey $(ec P-256) -out "$work/$1.key"
  openssl req -new -key "$work/$1.key" -subj '/O=OpenMCS test/CN=profile.test' -out "$work/$1.csr"
  printf '%s\n' 'subjectAltName=DNS:profile.test' 'extendedKeyUsage=serverAuth' "$usage" "$point" > "$work/$1.ext"
  openssl x509 -req "-$2" -sigopt rsa_padding_mode:pss -in "$work/$1.csr" -CA "$work/rsa.crt" -CAkey "$work/rsa.key" \
    -set_serial "0x$(openssl rand -hex 8)" -days 36500 -extfile "$work/$1.ext" -out "$1.crt" 2>/dev/null
}
pss good-pss sha256
pss sha1-pss sha1
