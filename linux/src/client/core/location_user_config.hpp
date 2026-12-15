//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

// The location user configuration data document (TS 24.484 clause 7.4) as the MC client reads it, without client
// state so that tests/test_client_rules.cpp can check it: the document's path from the <LocationUserProfileURI> of a
// user profile (clause 7.4.1.2) and its content (clauses 7.4.2.1 and 7.4.2.7).
//
// Specifications: TS 24.484 V19.6.0 (Rel-19), RFC 4745.

#pragma once

#include "client_rules.hpp"

#include <map>
#include <set>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>

namespace mcx::client_rules {

// TS 24.484 clause 7.4.2.2: the AUID of the location user configuration data document.
inline constexpr std::string_view location_user_config_auid = "org.3gpp.mcs.location-user-config";

//------------------------------------------------------------------------------
// TS 24.484 clause 7.4.1.2: "The XCAP URI used by the MCS client to access the location user configuration data
// document shall be CMSXCAPROOTURI/org.3gpp.mcs.location-user-config/users/sip:<MCSERVICEID>/location-user-config-
// <INDEX>.xml". The path of that document relative to the CMS XCAP root, from the URI a user profile refers to
// (<LocationUserProfileURI>, clauses 8.3.2.7, 9.3.2.7 and 10.3.2.7); the client reads it under its own CMS XCAP root.
// Empty for a URI that does not name such a document.
inline std::string location_document_path(std::string_view uri) {
  const auto prefix = std::string(location_user_config_auid) + "/users/";
  const auto at = uri.find(prefix);
  if (at == std::string_view::npos || (at > 0 && uri[at - 1] != '/')) return {};
  const auto path = uri.substr(at);
  const auto rest = path.substr(prefix.size());
  const auto slash = rest.find('/');
  if (slash == std::string_view::npos || slash == 0) return {};
  // TS 24.484 clause 7.4.2.8: the document name, location-user-config-<INDEX>.xml.
  constexpr std::string_view stem = "location-user-config-", suffix = ".xml";
  const auto name = rest.substr(slash + 1);
  if (name.size() <= stem.size() + suffix.size() || name.substr(0, stem.size()) != stem ||
      name.substr(name.size() - suffix.size()) != suffix)
    return {};
  const auto index = name.substr(stem.size(), name.size() - stem.size() - suffix.size());
  if (index.size() > 3 || index.find_first_not_of("0123456789") != std::string_view::npos) return {};
  return std::string(path);
}

//------------------------------------------------------------------------------
// Helper: the elements of a local name (any namespace prefix) in an XML text, not nested in one another, in document
// order: the attributes of each opening tag and its content (empty for an empty-element tag). An unterminated element
// ends the list.
struct XmlElementText {
  std::string_view attributes;
  std::string_view content;
};

inline std::vector<XmlElementText> xml_elements(std::string_view xml, std::string_view name) {
  std::vector<XmlElementText> out;
  for (auto at = xml.find('<'); at != std::string_view::npos; at = xml.find('<', at + 1)) {
    if (at + 1 >= xml.size() || xml[at + 1] == '/' || xml[at + 1] == '?' || xml[at + 1] == '!') continue;
    const auto name_end = xml.find_first_of(" \t\r\n/>", at + 1);
    if (name_end == std::string_view::npos) break;
    const auto qualified = xml.substr(at + 1, name_end - at - 1);
    const auto colon = qualified.find(':');
    if ((colon == std::string_view::npos ? qualified : qualified.substr(colon + 1)) != name) continue;
    const auto tag_end = xml.find('>', name_end);
    if (tag_end == std::string_view::npos) break;
    if (xml[tag_end - 1] == '/') {
      out.push_back({xml.substr(name_end, tag_end - 1 - name_end), {}});
      at = tag_end;
      continue;
    }
    const auto close = xml.find("</" + std::string(qualified) + ">", tag_end);
    if (close == std::string_view::npos) break;
    out.push_back({xml.substr(name_end, tag_end - name_end), xml.substr(tag_end + 1, close - tag_end - 1)});
    at = close;
  }
  return out;
}

//------------------------------------------------------------------------------
// Helper: the value of an attribute of an opening tag's attributes (empty when absent), unescaped.
inline std::string xml_attribute(std::string_view attributes, std::string_view name) {
  for (auto at = attributes.find(name); at != std::string_view::npos; at = attributes.find(name, at + 1)) {
    if (at == 0 || (attributes[at - 1] != ' ' && attributes[at - 1] != '\t' && attributes[at - 1] != '\r' &&
                    attributes[at - 1] != '\n'))
      continue;
    auto equals = attributes.find_first_not_of(" \t\r\n", at + name.size());
    if (equals == std::string_view::npos || attributes[equals] != '=') continue;
    const auto quote = attributes.find_first_not_of(" \t\r\n", equals + 1);
    if (quote == std::string_view::npos || (attributes[quote] != '"' && attributes[quote] != '\'')) continue;
    const auto end = attributes.find(attributes[quote], quote + 1);
    if (end == std::string_view::npos) return {};
    return xml_unescape(std::string(attributes.substr(quote + 1, end - quote - 1)));
  }
  return {};
}

//------------------------------------------------------------------------------
// Helper: an element's text without the white space around it, unescaped.
inline std::string xml_trimmed_text(std::string_view text) {
  const auto start = text.find_first_not_of(" \t\r\n");
  if (start == std::string_view::npos) return {};
  return xml_unescape(std::string(text.substr(start, text.find_last_not_of(" \t\r\n") - start + 1)));
}

//------------------------------------------------------------------------------
// TS 24.484 clauses 7.4.2.1 and 7.4.2.7: the content of a location user configuration data document.
//   - domain: the "domain" attribute (item 1), the domain name of the mission critical organization;
//   - service_ids: the <mc-service-id> elements (item 2), the MC service IDs for which the document is valid;
//   - default_config_uri: <default-location-config-URI> (item 3), the URI of the default location configuration of
//     the LMC (TS 24.283 clause 7.1.3.4); empty when absent;
//   - granted: the actions (item 5 b) set to "true" in a <rule> without conditions: for any MC user or group;
//   - granted_to: the actions set to "true" in a <rule> whose <conditions> are an <identity> (item 5 a), by action,
//     the identities of its <one> elements (RFC 4745 section 7.1);
//   - reporting_disabled: this implementation's <location-reporting-disabled> in the <anyExt> (item 4): the user does
//     not report its location.
struct LocationUserConfig {
  std::string domain;
  std::vector<std::string> service_ids;
  std::string default_config_uri;
  std::set<std::string> granted;
  std::map<std::string, std::vector<std::string>> granted_to;
  bool reporting_disabled = false;
};

// TS 24.484 clause 7.4.2.1 item 5 b): the actions of a <rule>.
inline constexpr std::string_view location_user_config_actions[] = {
    "allow-request-location-of-users", "allow-request-location-of-groups", "allow-to-share-location-information",
    "allow-subscription-on-location-information", "allow-change-location-configuration-of-users"};

// Helper: the local names of the child elements of an element's content, in document order.
inline std::vector<std::string_view> xml_child_names(std::string_view content) {
  std::vector<std::string_view> out;
  for (auto at = content.find('<'); at != std::string_view::npos; at = content.find('<', at + 1)) {
    if (at + 1 >= content.size() || content[at + 1] == '/' || content[at + 1] == '?' || content[at + 1] == '!')
      continue;
    const auto name_end = content.find_first_of(" \t\r\n/>", at + 1);
    if (name_end == std::string_view::npos) break;
    const auto qualified = content.substr(at + 1, name_end - at - 1);
    const auto colon = qualified.find(':');
    const auto local = colon == std::string_view::npos ? qualified : qualified.substr(colon + 1);
    out.push_back(local);
    // Past the element: its empty-element tag or its closing tag.
    const auto tag_end = content.find('>', name_end);
    if (tag_end == std::string_view::npos) break;
    if (content[tag_end - 1] == '/') {
      at = tag_end;
      continue;
    }
    const auto close = content.find("</" + std::string(qualified) + ">", tag_end);
    if (close == std::string_view::npos) break;
    at = close;
  }
  return out;
}

// Reads a location user configuration data document; throws std::invalid_argument for one without the
// <location-user-configuration-data> root, its "domain" attribute or an <mc-service-id> (clause 7.4.2.1 items 1 and 2).
inline LocationUserConfig parse_location_user_config(std::string_view xml) {
  constexpr std::string_view root_name = "location-user-configuration-data";
  const auto names = xml_child_names(xml);
  const auto roots = xml_elements(xml, root_name);
  if (names.size() != 1 || names.front() != root_name || roots.size() != 1)
    throw std::invalid_argument("not a location user configuration data document");
  const auto &root = roots.front();
  LocationUserConfig out;
  out.domain = xml_attribute(root.attributes, "domain");
  if (out.domain.empty()) throw std::invalid_argument("no domain attribute");
  for (const auto &id : xml_elements(root.content, "mc-service-id"))
    if (auto value = xml_trimmed_text(id.content); !value.empty() && out.service_ids.size() < 16)
      out.service_ids.push_back(std::move(value));
  if (out.service_ids.empty()) throw std::invalid_argument("no mc-service-id");
  if (const auto uri = xml_elements(root.content, "default-location-config-URI"); !uri.empty())
    out.default_config_uri = xml_trimmed_text(uri.front().content);
  for (const auto &ext : xml_elements(root.content, "anyExt"))
    if (!xml_elements(ext.content, "location-reporting-disabled").empty()) out.reporting_disabled = true;
  for (const auto &ruleset : xml_elements(root.content, "ruleset"))
    for (const auto &rule : xml_elements(ruleset.content, "rule")) {
      const auto conditions = xml_elements(rule.content, "conditions");
      const auto kinds =
          conditions.empty() ? std::vector<std::string_view>{} : xml_child_names(conditions.front().content);
      std::vector<std::string> identities;
      if (!kinds.empty()) {
        // RFC 4745 section 10.1: a rule applies when all its conditions hold; one with a condition other than a
        // single <identity> (section 7.1) is left out, the client does not evaluate it.
        if (kinds.size() != 1 || kinds.front() != "identity") continue;
        for (const auto &one :
             xml_elements(xml_elements(conditions.front().content, "identity").front().content, "one"))
          if (auto id = xml_attribute(one.attributes, "id"); !id.empty()) identities.push_back(std::move(id));
        if (identities.empty()) continue;
      }
      for (const auto &actions : xml_elements(rule.content, "actions"))
        for (const auto name : location_user_config_actions)
          for (const auto &action : xml_elements(actions.content, name)) {
            const auto value = xml_trimmed_text(action.content);
            if (value != "true" && value != "1") continue;
            if (kinds.empty())
              out.granted.insert(std::string(name));
            else
              for (const auto &id : identities) out.granted_to[std::string(name)].push_back(id);
          }
    }
  return out;
}

} // namespace mcx::client_rules
