//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

// Unit tests of the configuration management client's creation of a configuration document (TS 24.484 clause
// 6.3.2.2, src/client/core/group_management.cpp): the XML document it makes and how it takes the CMS's answer.
//
// Specifications: TS 24.484 V19.6.0 (Rel-19), RFC 4825.

#include "client_harness.hpp"

namespace {

using harness::check;
using mcx::Client;

const std::string profile =
    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!-- the profile -->\n<mcptt-user-profile "
    "xmlns=\"urn:3gpp:mcptt:user-profile:1.0\" XUI-URI=\"sip:bob.mcptt@mcx.test\" user-profile-index=\"1\" "
    "Default=\"true\"><Name>bob</Name><user-profile-index>9</user-profile-index></mcptt-user-profile>";

//------------------------------------------------------------------------------
// TS 24.484 clause 6.3.2.2 p1: "a CMC shall create an XML document of one of the appropriate application usages": the
// user profile at another index has that index in its "user-profile-index" attribute (clause 8.3.2.1, the document name
// mcptt-user-profile-<index>.xml of clause 8.3.1A), the rest of the document unchanged.
void document_made() {
  const auto made = Client::created_profile_xml(profile, 3);
  auto want = profile;
  want.replace(want.find("user-profile-index=\"1\""), 22, "user-profile-index=\"3\"");
  check(made == want, "6.3.2.2 p1: the root element's user-profile-index set, nothing else changed");
  check(Client::created_profile_xml("<a xmlns=\"x\" user-profile-index = '7'/>", 12) ==
            "<a xmlns=\"x\" user-profile-index = '12'/>",
        "6.3.2.2 p1: an attribute in single quotes, with white space around the equals sign");
  check(Client::created_profile_xml("<a xuser-profile-index=\"1\"><b user-profile-index=\"1\"/></a>", 2).empty(),
        "6.3.2.2 p1: no document without the attribute on the root element (another attribute, a child's one)");
  check(Client::created_profile_xml("not XML", 2).empty(), "6.3.2.2 p1: no document from text without an element");
}

//------------------------------------------------------------------------------
// TS 24.484 clause 6.3.2.2 with RFC 4825 sections 7.1 and 7.11: the CMS's answer to the PUT, in the status.
void answers_taken() {
  auto c = harness::client();
  const std::string url = "https://cms.mcx.test/org.3gpp.mcptt.user-profile/users/sip%3Abob.mcptt%40mcx.test/"
                          "mcptt-user-profile-3.xml";
  mcx::HttpResponse created;
  created.status = 201;
  created.headers["etag"] = "\"e1\"";
  c->note_configuration_created(url, created);
  const auto &first = c->status_["configuration_created"];
  check(first.value("result", "") == "created" && first.value("status", 0) == 201 && first.value("url", "") == url &&
            first.value("etag", "") == "\"e1\"",
        "RFC 4825 section 7.1: a 201 (Created) is a created document, its URL and entity tag kept");
  check(c->status_["xcap_last"].value("method", "") == "PUT" && c->status_["xcap_last"].value("status", 0) == 201,
        "the answer is the last XCAP request's");

  mcx::HttpResponse exists;
  exists.status = 412;
  c->note_configuration_created(url, exists);
  check(c->status_["configuration_created"].value("result", "") == "exists",
        "RFC 4825 section 7.11: a 412 to If-None-Match \"*\": a document is there, not replaced");

  mcx::HttpResponse refused;
  refused.status = 409;
  refused.body = "<xcap-error xmlns=\"urn:ietf:params:xml:ns:xcap-error\"><schema-validation-error/></xcap-error>";
  c->note_configuration_created(url, refused);
  const auto &last = c->status_["configuration_created"];
  check(last.value("result", "") == "refused" &&
            last.value("body", "").find("schema-validation-error") != std::string::npos,
        "RFC 4825 section 11: a 409 is a refusal, its <xcap-error> kept");
}

//------------------------------------------------------------------------------
// The command: "profile-create mcptt|mcvideo|mcdata <ID> <index> [<from index>]".
void command_checked() {
  auto c = harness::client([](mcx::Json &cfg) { cfg["endpoints"]["cms"] = "https://127.0.0.1:1"; });
  const auto refused = [&](const std::string &cmd) {
    try {
      c->profile_create_command(cmd);
    } catch (const std::runtime_error &e) {
      return std::string(e.what()).starts_with("profile-create ");
    }
    return false;
  };
  check(refused("profile-create mcptt sip:bob.mcptt@mcx.test"), "the index is required");
  check(refused("profile-create mcppt sip:bob.mcptt@mcx.test 2"), "the service is one of the three");
  check(refused("profile-create mcptt sip:bob.mcptt@mcx.test 1"), "the new index is not the one read");
  check(refused("profile-create mcptt sip:bob.mcptt@mcx.test 256"), "the index is an unsigned byte");
}

} // namespace

int main() {
  document_made();
  answers_taken();
  command_checked();
  return harness::finish("configuration_creation");
}
