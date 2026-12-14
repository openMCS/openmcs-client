//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

// Test helper: what a stand-in HTTPS server's self-signed certificate needs for the client to take it: the extensions of
// the certificate profile (TS 33.310 clause 6.1.3a) and a CRL file, as nothing serves its CRL distribution point.
//
// Specifications: TS 33.310 V19.5.0 (Rel-19) clauses 6.1.3a and 6.1a; RFC 5280.
#pragma once
#include <openssl/pem.h>
#include <openssl/x509.h>
#include <openssl/x509v3.h>

#include <cstdio>
#include <string>

namespace test_crl {

inline constexpr const char *key_usage = "critical,digitalSignature,keyCertSign,cRLSign";
inline constexpr const char *distribution_point = "URI:http://127.0.0.1:9/test.crl";

//------------------------------------------------------------------------------
// Writes to path the current, empty, version 2 CRL of the self-signed certificate cert with key.
inline void write(const std::string &path, X509 *cert, EVP_PKEY *key) {
  X509_CRL *crl = X509_CRL_new();
  X509_CRL_set_version(crl, X509_CRL_VERSION_2);
  X509_CRL_set_issuer_name(crl, X509_get_subject_name(cert));
  ASN1_TIME *time = X509_gmtime_adj(nullptr, -3600);
  X509_CRL_set1_lastUpdate(crl, time);
  X509_gmtime_adj(time, 86400);
  X509_CRL_set1_nextUpdate(crl, time);
  ASN1_TIME_free(time);
  ASN1_INTEGER *number = ASN1_INTEGER_new();
  ASN1_INTEGER_set(number, 1);
  X509_CRL_add1_ext_i2d(crl, NID_crl_number, number, 0, 0);
  ASN1_INTEGER_free(number);
  X509_CRL_sign(crl, key, EVP_sha256());
  std::FILE *file = std::fopen(path.c_str(), "w");
  PEM_write_X509_CRL(file, crl);
  std::fclose(file);
  X509_CRL_free(crl);
}

} // namespace test_crl
