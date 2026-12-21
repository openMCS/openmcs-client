//
// OpenMCS Licence Information : AGPL-3.0-or-later
//
// TS 24.379 clause 4.8 and clause 6.6.2.3.3: the MCPTT XML protection profile (bodies.hpp mcptt_xml_profile) encrypts
// the functional alias elements <functional-alias-URI> and <called-functional-alias-URI> of an <mcpttinfo>, as the
// Android client does (XmlProtection.kt); the document decrypts back to the clear one.
#include "bodies.hpp"

#include <cstdlib>
#include <iostream>
#include <string>

namespace {
int failures = 0;

void check(bool ok, const std::string &what) {
  if (!ok) {
    std::cerr << "FAILED: " << what << "\n";
    ++failures;
  }
}
} // namespace

int main() {
  const mcx::xmlsec::Key csk{{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16}, 0x2a000001,
                             "sip:alice@mcx.test"};
  const std::string alias = "sip:dispatcher-alias@mcx.test", called = "sip:medic-alias@mcx.test";
  const std::string xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                          "<mcpttinfo xmlns=\"urn:3gpp:ns:mcpttInfo:1.0\"><mcptt-Params>"
                          "<session-type>private</session-type>"
                          "<functional-alias-URI type=\"Normal\"><mcpttURI>" + alias + "</mcpttURI></functional-alias-URI>"
                          "<called-functional-alias-URI type=\"Normal\"><mcpttURI>" + called +
                          "</mcpttURI></called-functional-alias-URI>"
                          "</mcptt-Params></mcpttinfo>";
  const auto &profile = mcx::bodies::mcptt_xml_profile();
  check(profile.elements.count("functional-alias-URI") == 1, "req 24.379:4.8 <functional-alias-URI> in the profile");
  check(profile.elements.count("called-functional-alias-URI") == 1,
        "req 24.379:4.8 <called-functional-alias-URI> in the profile");
  const auto encrypted = mcx::xmlsec::encrypt(xml, csk, profile);
  check(encrypted.find(alias) == std::string::npos, "the calling functional alias is not in clear");
  check(encrypted.find(called) == std::string::npos, "the called functional alias is not in clear");
  check(encrypted.find("EncryptedData") != std::string::npos, "<EncryptedData> in their place");
  check(encrypted.find("<session-type>private</session-type>") != std::string::npos, "other elements left in clear");
  const auto decrypted = mcx::xmlsec::decrypt(encrypted, csk);
  check(decrypted.find(alias) != std::string::npos && decrypted.find(called) != std::string::npos,
        "both aliases decrypt back");
  if (failures) return EXIT_FAILURE;
  std::cout << "MCPTT XML profile tests passed\n";
  return EXIT_SUCCESS;
}
