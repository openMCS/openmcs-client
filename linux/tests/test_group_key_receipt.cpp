//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

// The receipt of a GMK by the client (KeyClient::open_group, which the client's GKTP NOTIFY handlers of
// src/client/mcptt/incoming_calls.cpp and src/client/mcvideo/service.cpp call): what TS 33.180 clause 5.7.2 has the
// client check and keep. Every result is printed with the sentence of the clause it is for; access_key_conformance.py
// of openmcs-server reads those lines. The sentence on the GMS identity in the user profile is not tested: the client
// takes that identity from its configuration.
//
// Only the HTTPS exchange with the KMS is replaced; documents, keys and signatures are made by production code.
//
// Specifications: TS 33.180 V19.4.0 (Rel-19), TS 24.481 V19.3.0 (Rel-19).

#include "mcx/key_client.hpp"
#include "mcx/key_documents.hpp"
#include "mcx/security.hpp"

#include <unistd.h>

#include <chrono>
#include <cstdio>
#include <filesystem>
#include <stdexcept>
#include <string>

namespace {
using mcx::keying::KeyMessage;
constexpr std::uint64_t ntp_epoch = 2208988800ULL;
const std::string kms_uri = "https://kms.example.org", gms_uri = "https://gms.example.org";
const std::string alice = "sip:alice@example.org", bob = "sip:bob@example.org", group = "sip:group@example.org";
int failures = 0;

//------------------------------------------------------------------------------
// The current time in NTP seconds (since 1900).
std::uint64_t now() {
  return std::chrono::duration_cast<std::chrono::seconds>(std::chrono::system_clock::now().time_since_epoch()).count() +
         ntp_epoch;
}

// The KMS of the test; main replaces its certificate.
auto authority = mcx::keying::create_authority({kms_uri, 2592000, 0});

//------------------------------------------------------------------------------
// Helper: prints and counts one result, for the sentence [name] of clause 5.7.2.
void result(const char *name, bool ok, const char *what) {
  std::printf("req 33.180:5.7.2/p4+2/2)%s %s: %s\n", name, ok ? "pass" : "fail", what);
  if (!ok) ++failures;
}

//------------------------------------------------------------------------------
// Helper: whether the action throws.
template <class Action> bool refused(Action action) {
  try {
    action();
  } catch (const std::exception &) {
    return true;
  }
  return false;
}

//------------------------------------------------------------------------------
// A GMK with the GMK-ID [id] for [user], of the test's group, active for a minute.
KeyMessage gmk(std::uint32_t id, std::uint8_t seed, const std::string &user) {
  KeyMessage key;
  key.key.fill(seed);
  key.random.assign(16, std::uint8_t(seed + 1));
  key.csb_id = mcx::derive_guk_id(key.key, id, user); // the GUK-ID goes out (clause 5.2.3, annex F.1.3)
  key.ntp_seconds = now();
  const auto unix = now() - ntp_epoch;
  key.properties = mcx::keying::KeyProperties{0, 1, unix - 10, unix + 60, "operations", {group}};
  return key;
}

//------------------------------------------------------------------------------
// The GKTP document with [key] for [user], signed by [signer].
std::string document(const mcx::keying::IdentityKeys &signer, const KeyMessage &key, const std::string &user,
                     bool spoilt = false) {
  const mcx::keying::KeyParameterWireProfile profile{10, 1, 121, 120};
  auto data = mcx::keying::create_mikey(authority.public_parameters, signer, user, key, &profile);
  if (spoilt) data.back() ^= 1; // the last octet is of the signature (annex E.1.2)
  return mcx::keying::gktp_document_xml(group, "1", data, now());
}
} // namespace

namespace mcx {
//------------------------------------------------------------------------------
// Stub: no connection.
HttpClient::HttpClient(std::string, HttpTimeouts, HttpAddressMap, HttpTrust, std::string) {}

//------------------------------------------------------------------------------
// Stub: the text unchanged.
std::string url_encode(std::string_view text) { return std::string(text); }

//------------------------------------------------------------------------------
// Stub KMS (TS 33.180 annexes D.2.3 to D.2.5) for the user the Authorization header names.
HttpResponse HttpClient::request(std::string_view, const std::string &url, const std::string &,
                                 const std::map<std::string, std::string> &headers, const std::string &,
                                 const std::string &) const {
  const auto user = headers.at("Authorization").substr(7);
  const auto &home = authority.public_parameters;
  const auto xml = url.ends_with("/init")        ? keying::kms_init_xml(home, user, url, now())
                   : url.ends_with("/certcache") ? keying::kms_certcache_xml(home, user, url, now())
                                                 : keying::kms_keyprov_xml(home, keying::issue(authority, user, now()), url, now());
  return {200, xml, {{"content-type", "application/xml"}}};
}
} // namespace mcx

int main() {
  try {
    // TS 33.180 clause 5.11.1 p4: "Identity based key material, e.g. KMS Key Set(s), shall be stored in a protected
    // state": it stays in the process. Everything below runs in an empty directory, which is empty at the end.
    const auto directory = std::filesystem::temp_directory_path() / ("mcx-receipt-" + std::to_string(getpid()));
    std::filesystem::create_directory(directory);
    std::filesystem::current_path(directory);
    const nlohmann::json config = {
        {"kms_uri", kms_uri},
        {"key_parameter_profile",
         {{"message_type", 10}, {"algorithm", 1}, {"key_parameters_iei", 121}, {"encrypted_payload_iei", 120}}}};
    mcx::HttpClient http("unused");
    mcx::KeyClient client(http, config, bob);
    client.provision(bob);
    const auto gms = mcx::keying::issue(authority, gms_uri, now());
    const auto other = mcx::keying::issue(authority, "https://other.example.org", now());
    const auto first = gmk(123, 1, bob);

    const auto open = [&](const std::string &xml) { return client.open_group(gms_uri, group, xml); };
    result("", refused([&] { open(document(gms, first, bob, true)); }), "a spoilt signature is refused");
    result("", refused([&] { open(document(other, first, bob)); }), "the signature of another server is refused");
    const auto held = open(document(gms, first, bob));
    result("", held.key == first.key && held.csb_id == 123, "the GMK, and the GMK-ID out of the GUK-ID");
    result("", mcx::derive_guk_id(held.key, held.csb_id, bob) == first.csb_id, "the GUK-ID");
    auto twin = gmk(123, 7, bob);
    result("", refused([&] { open(document(gms, twin, bob)); }), "another GMK under the GMK-ID of one held is refused");

    result("#2", held.properties && held.properties->groups == std::vector<std::string>{group} &&
                     held.properties->activation_unix_seconds == first.properties->activation_unix_seconds &&
                     held.properties->text == "operations",
           "the group identity, activation time and text out of the encrypted parameters");
    result("#2", refused([&] { open(document(gms, gmk(124, 3, alice), alice)); }),
           "a message that cannot be decrypted (for another user) is refused");
    // The same parameters under a profile whose IEI the client does not know: they cannot be read.
    const mcx::keying::KeyParameterWireProfile unknown{10, 1, 99, 98};
    const auto unread = mcx::keying::create_mikey(authority.public_parameters, gms, bob, gmk(125, 4, bob), &unknown);
    result("#2", refused([&] { open(mcx::keying::gktp_document_xml(group, "1", unread, now())); }),
           "parameters that cannot be read are refused");

    const auto again = open(document(gms, first, bob));
    result("#5", again.key == held.key && again.csb_id == held.csb_id && again.properties == held.properties,
           "the GMK, GMK-ID and parameters are stored: a repeated message gives the stored ones");
    // TS 33.180 clause 5.3.5 p2: a certificate of the same KMS replaces the one held: after the next provisioning a
    // GMK under the new certificate is taken, one under the replaced certificate refused.
    const auto after = [&](std::uint32_t id, std::uint8_t seed, unsigned later) {
      auto key = gmk(id, seed, bob); // each activation after that of the GMK before: the epoch advances
      key.properties->activation_unix_seconds = first.properties->activation_unix_seconds + later;
      return key;
    };
    const auto replaced = authority;
    authority = mcx::keying::create_authority({kms_uri, 2592000, 0});
    const auto renewed = mcx::keying::issue(authority, gms_uri, now());
    const auto under_new = document(renewed, after(130, 5, 2), bob);
    const bool early = refused([&] { open(under_new); });
    client.provision(bob);
    const bool taken = open(under_new).csb_id == 130;
    const auto current = authority;
    authority = replaced;
    const auto under_old = document(gms, after(131, 6, 4), bob);
    authority = current;
    if (!early || !taken || !refused([&] { open(under_old); })) {
      std::fprintf(stderr, "FAILED: TS 33.180 5.3.5 p2: the new KMS certificate does not replace the one held\n");
      ++failures;
    }
    // TS 33.180 clause 5.11.2, last paragraph: after the end of the access a GMK held before is taken anew when the GMS
    // gives it again; the identity keys, which are not in its list, still open it.
    client.access_ended();
    if (open(under_new).csb_id != 130) {
      std::fprintf(stderr, "FAILED: TS 33.180 5.11.2: the GMK is not taken again after the end of the access\n");
      ++failures;
    }
    {
      // After the GMK epochs above, which this one advances. TS 24.481 clauses 7.7.2 and 7.7.8 with TS 33.180 clause
      // 7.3.3.2: the GKTP document of a constituent group carries the temporary group's GMK in an
      // <on-network-regrouped-GKTPs>; it is opened for the temporary group (its MC Group ID), not for the constituent
      // group. TS 33.180 annexes H.1 and H.2: an MKFC (<MKFC-GKTPs>) is taken from the GMS of this MC system only, with
      // its MKFC-ID (no user salt), as an MKFC (Key Type 4).
      const mcx::keying::KeyParameterWireProfile profile{10, 1, 121, 120};
      const std::string temporary = "sip:temporary@example.org";
      auto own = after(132, 10, 6);
      auto regrouped = gmk(140, 11, bob);
      regrouped.properties->groups = {temporary};
      KeyMessage mkfc;
      mkfc.key.fill(12);
      mkfc.random.assign(16, 13);
      mkfc.csb_id = (4U << 28) | 5U; // the MKFC-ID: the GUK-ID with a zero user salt (annex H.2)
      mkfc.ntp_seconds = now();
      const auto unix = now() - ntp_epoch;
      mkfc.properties = mcx::keying::KeyProperties{4, 1, unix - 10, unix + 60, "", {group}};
      const auto mikey = [&](const mcx::keying::IdentityKeys &signer, const KeyMessage &key) {
        return mcx::keying::create_mikey(authority.public_parameters, signer, bob, key, &profile);
      };
      mcx::keying::GktpDocument written;
      written.gmk = mcx::keying::GktpSet{{{"1", mikey(renewed, own), now()}},
                                         {{temporary, {{"2", mikey(renewed, regrouped), now()}}}}};
      written.mkfc = mcx::keying::GktpSet{{{"3", mikey(renewed, mkfc), now()}}, {}};
      const auto xml = mcx::keying::gktp_document_xml(group, written);
      const auto all = mcx::keying::parse_gktp_document_all(xml, group);
      const auto &regrouped_message = all.gmk->regrouped.at(0).gktps.at(0).mikey;
      const auto &mkfc_message = all.mkfc->gktps.at(0).mikey;
      const bool own_taken = open(xml).csb_id == 132;
      const auto temporary_key =
          client.open_group_message(gms_uri, all.gmk->regrouped[0].temporary_group, regrouped_message);
      const bool regrouped_taken = temporary_key.csb_id == 140 && temporary_key.key == regrouped.key &&
                                   temporary_key.properties->groups == std::vector<std::string>{temporary};
      const bool regrouped_bound = refused([&] { client.open_group_message(gms_uri, group, regrouped_message); });
      const auto mkfc_key = client.open_mkfc(gms_uri, group, mkfc_message);
      const bool mkfc_taken = mkfc_key.csb_id == mkfc.csb_id && mkfc_key.key == mkfc.key;
      const bool mkfc_other_system =
          refused([&] { client.open_mkfc("https://other.example.org", group, mkfc_message); });
      const bool mkfc_other_group = refused([&] { client.open_mkfc(gms_uri, temporary, mkfc_message); });
      const bool gmk_not_mkfc = refused([&] { client.open_mkfc(gms_uri, temporary, regrouped_message); });
      const bool mkfc_not_gmk = refused([&] { client.open_group_message(gms_uri, group, mkfc_message); });
      std::printf("req 24.481:7.7.2/p6/b) %s: the regrouped GMK opened for the temporary group\n",
                  own_taken && regrouped_taken && regrouped_bound ? "pass" : "fail");
      std::printf("req 24.481:7.7.2/p5/b) %s: the MKFC opened from the GMS of this MC system only\n",
                  mkfc_taken && mkfc_other_system && mkfc_other_group && gmk_not_mkfc && mkfc_not_gmk ? "pass"
                                                                                                      : "fail");
      if (!own_taken || !regrouped_taken || !regrouped_bound || !mkfc_taken || !mkfc_other_system ||
          !mkfc_other_group || !gmk_not_mkfc || !mkfc_not_gmk) {
        std::fprintf(stderr, "FAILED: TS 24.481 7.7.2: regrouped GMK or MKFC receipt (%d %d %d %d %d %d %d %d)\n",
                     own_taken, regrouped_taken, regrouped_bound, mkfc_taken, mkfc_other_system, mkfc_other_group,
                     gmk_not_mkfc, mkfc_not_gmk);
        ++failures;
      }
    }
    if (!std::filesystem::is_empty(directory)) {
      std::fprintf(stderr, "FAILED: TS 33.180 5.11.1: key material was written to a file\n");
      ++failures;
    }
    std::filesystem::current_path(std::filesystem::temp_directory_path());
    std::filesystem::remove_all(directory);
  } catch (const std::exception &error) {
    std::fprintf(stderr, "FAILED: %s\n", error.what());
    return 1;
  }
  return failures ? 1 : 0;
}
