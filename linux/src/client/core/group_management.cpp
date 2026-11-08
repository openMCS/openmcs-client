//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

// Group management client (TS 24.481 clauses 6.3.2 to 6.3.15) and configuration management client
// (TS 24.484 clauses 6.3.2, 6.3.3, 6.3.4, 6.3.13.2.2, 7.4.1.2). Member functions of Client (declared in client.hpp).
//
// Specifications: TS 24.481 V19.3.0 (Rel-19), TS 24.484 V19.6.0 (Rel-19), RFC 5875.

#include "client.hpp"

namespace mcx {

//------------------------------------------------------------------------------
// TS 24.484 clause 7.2.2.7 item 7: the group management server XCAP Root URI (<GMS-XCAP-root-URI>, endpoints.gms),
// used as given; the documents are below it (RFC 4825 section 6).
std::string Client::gms_xcap_root() const { return cfg_.at("endpoints").at("gms").get<std::string>(); }

//------------------------------------------------------------------------------
// TS 24.484 clause 7.2.2.7 item 8: the configuration management server XCAP Root URI (<CMS-XCAP-root-URI>,
// endpoints.cms), used as given.
std::string Client::cms_xcap_root() const { return cfg_.at("endpoints").at("cms").get<std::string>(); }

//------------------------------------------------------------------------------
// Helper: the group documents on the group management server (AUID org.openmobilealliance.groups).
std::string Client::groups_xcap() const { return gms_xcap_root() + "/org.openmobilealliance.groups"; }

//------------------------------------------------------------------------------
// Helper: one XCAP request to the group management server; the answer is kept in status_["xcap_last"].
HttpResponse Client::xcap_request(const std::string &method, const std::string &url, const std::string &content_type,
                                  const std::string &body) {
  std::map<std::string, std::string> headers{{"Authorization", bearer()}};
  if (!content_type.empty()) headers["Content-Type"] = content_type;
  const auto response = http_.request(method, url, body, headers);
  // "seq" tells one answer from the next, for a caller reading the status.
  status_["xcap_last"] = {{"method", method},
                          {"url", url},
                          {"status", response.status},
                          {"body", response.body.substr(0, 1000)},
                          {"etag", response.headers.contains("etag") ? response.headers.at("etag") : ""},
                          {"seq", ++xcap_seq_}};
  event("xcap_request", {{"method", method}, {"status", response.status}});
  return response;
}

//------------------------------------------------------------------------------
// TS 24.481 clause 6.3.16.2 with clause 7.3.4.2: the group document without its members: an HTTP POST at the document
// addressed by the group ID, with a GMOP document whose <request> has a <get-excluding-memberlist>. A 2xx with a group
// document (clause 7.2.6) is the group's document, whose settings the client keeps as those of a whole one.
void Client::fetch_group_without_members(const std::string &group) {
  const auto response = xcap_request("POST", groups_xcap() + "/global/byGroupID/" + xcap_segment(group),
                                     "application/vnd.3gpp.GMOP+xml",
                                     "<?xml version=\"1.0\" encoding=\"UTF-8\"?><document "
                                     "xmlns=\"urn:3gpp:ns:mcpttGMOP:1.0\"><request><get-excluding-memberlist/></request>"
                                     "</document>");
  if (response.status < 200 || response.status > 299) return;
  const auto type = response.headers.find("content-type");
  if (type == response.headers.end() || !type->second.starts_with("application/vnd.oma.poc.groups+xml")) {
    event("group_document_unreadable", {{"group", group}, {"reason", "another media type"}});
    return;
  }
  note_group_document(group, response.body);
  event("group_document_without_members", {{"group", group}, {"bytes", response.body.size()}});
}

//------------------------------------------------------------------------------
// Helper: the URL of a user profile document of this user (TS 24.484 clauses 8.3.1A, 9.3.1A and 10.3.1A).
std::string Client::user_profile_url(const std::string &service, const std::string &id, unsigned index) const {
  return cms_xcap_root() + "/org.3gpp." + service + ".user-profile/users/" + xcap_segment(id) + "/" + service +
         "-user-profile-" + std::to_string(index) + ".xml";
}

//------------------------------------------------------------------------------
// Helper: the URL of a configuration document of this user by the word of "config-fetch": profile, mcvideo-profile,
// mcdata-profile (TS 24.484 clauses 8.3.1A, 9.3.1A, 10.3.1A), ue-init-config (clause 7.2.1.1), ue-config, mcvideo-ue-config,
// mcdata-ue-config (clauses 8.2.1A, 9.2.1A, 10.2.1A), service-config,
// mcvideo-service-config, mcdata-service-config (clauses 8.4, 9.4, 10.4).
std::string Client::configuration_document_url(const std::string &document) const {
  const auto root = cms_xcap_root() + "/";
  const auto profile = [this](const std::string &service, const std::string &id, unsigned index) {
    return user_profile_url(service, id, index);
  };
  if (document == "profile") return root + profile_document_path();
  if (document == "mcvideo-profile" && mcvideo_enabled())
    return profile("mcvideo", mcvideo_user(), mcvideo_profile_index_.value_or(configured_profile_index()));
  if (document == "mcdata-profile" && mcdata_enabled())
    return profile("mcdata", mcdata_user(), mcdata_profile_index_.value_or(configured_profile_index()));
  if (document == "ue-init-config") return root + initial_configuration_document_path();
  if (document == "ue-config") return root + ue_configuration_document_path();
  if (document == "mcvideo-ue-config" && mcvideo_enabled()) return root + ue_configuration_document_path("mcvideo");
  if (document == "mcdata-ue-config" && mcdata_enabled()) return root + ue_configuration_document_path("mcdata");
  if (document == "service-config") return root + service_configuration_document_path;
  if (document == "mcvideo-service-config")
    return root + "org.3gpp.mcvideo.service-config/global/mcvideo-service-config.xml";
  if (document == "mcdata-service-config")
    return root + "org.3gpp.mcdata.service-config/global/mcdata-service-config.xml";
  throw std::runtime_error("config-fetch: unknown document " + document);
}

//------------------------------------------------------------------------------
// TS 24.484 clauses 6.3.8.2.2 and 6.3.11.2.2 (with TS 24.481 clauses 6.3.8.2.1 and 6.3.11.2.1): "config-fetch
// <document> <node selector>" fetches an element or, when the last step is "@<name>", an attribute of a configuration
// document (RFC 4825 sections 7.3 and 7.6): a GET whose Request-URI is the document's under the CMS XCAP root, "/~~/"
// and the node selector. The value is kept in the status "configuration_nodes".
void Client::configuration_fetch_command(const std::string &cmd) {
  std::istringstream words(cmd);
  std::string verb, document, selector;
  words >> verb >> document;
  std::getline(words >> std::ws, selector);
  if (selector.empty()) throw std::runtime_error("config-fetch <document> <node selector>");
  const auto step = selector.rfind('/');
  const bool attribute = selector.compare(step == std::string::npos ? 0 : step + 1, 1, "@") == 0;
  const auto response = xcap_request("GET", configuration_document_url(document) + "/~~/" + url_encode(selector));
  // RFC 4825 sections 8.2.2 and 15.2: application/xcap-el+xml for an element, application/xcap-att+xml for an attribute.
  const auto type = response.headers.find("content-type");
  const bool good = response.status == 200 && type != response.headers.end() &&
                    type->second.starts_with(attribute ? "application/xcap-att+xml" : "application/xcap-el+xml");
  status_["configuration_nodes"][document + " " + selector] = {
      {"status", response.status}, {"kind", attribute ? "attribute" : "element"}, {"value", good ? response.body : ""}};
  event("configuration_node", {{"document", document},
                               {"selector", selector},
                               {"kind", attribute ? "attribute" : "element"},
                               {"status", response.status},
                               {"valid", good}});
}

//------------------------------------------------------------------------------
// Helper: TS 24.481 clauses 7.2.2 and 7.2.8: the <supported-services> of an MCVideo group document: a <service> with
// the "enabler" attribute the MCVideo ICSI (TS 24.281) and a <group-media> with an <mcvideo-video-media> element (the
// test view: TS 37.579-1 tables 5.5.7.4-1 and 5.5.7.4-2, condition MCVIDEO).
static std::string mcvideo_supported_services() {
  return std::string("<oxe:supported-services xmlns:oxe=\"urn:oma:xml:xdm:extensions\"><oxe:service enabler=\"") +
         mcvideo_service.icsi +
         "\"><oxe:group-media><mcpttgi:mcvideo-video-media xmlns:mcpttgi=\"urn:3gpp:ns:mcpttGroupInfo:1.0\"/>"
         "</oxe:group-media></oxe:service></oxe:supported-services>";
}

//------------------------------------------------------------------------------
// Helper: TS 24.481 clause 7.2.2: the <supported-services> of an MCData group document: a <service> with the
// "enabler" attribute the ICSI of the short data service (TS 24.282), one of the three values that clause allows.
static std::string mcdata_supported_services() {
  return std::string("<oxe:supported-services xmlns:oxe=\"urn:oma:xml:xdm:extensions\"><oxe:service enabler=\"") +
         mcdata::icsi + ".sds\"/></oxe:supported-services>";
}

//------------------------------------------------------------------------------
// Helper: a group document (TS 24.481 clause 7.2) of the group with its members. An MCVideo group document (TS 24.481
// clause 7.2.8) has the MCVideo <supported-services> (clause 7.2.2 item e)), and each <entry> "shall include an
// <mcvideo-mcvideo-id> element" with the member's MCVideo ID in its "uri" attribute (clause 7.2.2); the members are
// MCVideo IDs then. In an MCData group document each <entry> "shall include an <mcdata-mcdata-id> element" (clause
// 7.2.2, the members MCData IDs). The MCPTT document stays as it was.
std::string Client::group_document_xml(const std::string &group, const std::vector<std::string> &members,
                                       GroupDocService service) {
  const bool mcvideo = service == GroupDocService::Mcvideo, mcdata = service == GroupDocService::Mcdata;
  std::string out =
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?><group xmlns=\"urn:oma:xml:poc:list-service\"><list-service uri=\"" +
      xml_escape(group) + "\"><list>";
  for (const auto &member : members) {
    out += "<entry uri=\"" + xml_escape(member) + "\"";
    if (mcvideo || mcdata)
      out += std::string("><mcpttgi:") + (mcvideo ? "mcvideo-mcvideo-id" : "mcdata-mcdata-id") +
             " xmlns:mcpttgi=\"urn:3gpp:ns:mcpttGroupInfo:1.0\" uri=\"" + xml_escape(member) + "\"/></entry>";
    else
      out += "/>";
  }
  // TS 24.481 clause 7.2.12.1: the members may read the member list. The <ruleset> is the first element after those
  // of the list-service namespace (OMA-TS-XDM_Group-V1_1_1 clause 5.1.6), the <supported-services> follows it.
  return out +
         "</list><cp:ruleset xmlns:cp=\"urn:ietf:params:xml:ns:common-policy\"><cp:rule "
         "id=\"members\"><cp:conditions>"
         "<is-list-member/></cp:conditions><cp:actions><on-network-allow-getting-member-list "
         "xmlns=\"urn:3gpp:ns:mcpttGroupInfo:1.0\">true</on-network-allow-getting-member-list></cp:actions></cp:rule>"
         "</cp:ruleset>" +
         (mcvideo ? mcvideo_supported_services() : mcdata ? mcdata_supported_services() : std::string()) +
         "</list-service></group>";
}

//------------------------------------------------------------------------------
// TS 24.484 clauses 6.3.3.2.2 and 6.3.4.2: the configuration management client retrieves a user's profile document
// and updates it.
//   "profile-revoke <MCPTT ID> <action> [<profile index>]": an administrator removes an action from a user's MCPTT
//   user profile document, mcptt-user-profile-<index>.xml (clause 8.3.1A; index 1 by default), and replaces it.
//   "mcvideo-profile-set <MCVideo ID> <action> true|false [<profile index>]": an administrator sets an action of a
//   user's MCVideo user profile document, mcvideo-user-profile-<index>.xml (clause 9.3.1A), and replaces it.
void Client::profile_command(const std::string &cmd) {
  std::istringstream words(cmd);
  std::string verb, id, action, value = "false";
  unsigned index = 1;
  words >> verb >> id >> action;
  const bool video = verb == "mcvideo-profile-set";
  if (video) words >> value;
  if (!(words >> index)) index = 1;
  if ((verb != "profile-revoke" && !video) || id.empty() || action.empty() || index < 1 || index > 255 ||
      (value != "true" && value != "false"))
    throw std::runtime_error(video ? "mcvideo-profile-set <MCVideo ID> <action> true|false [<profile index>]"
                                   : "profile-revoke <MCPTT ID> <action> [<profile index>]");
  const std::string service = video ? "mcvideo" : "mcptt";
  const auto url = cms_xcap_root() + "/org.3gpp." + service + ".user-profile/users/" + xcap_segment(id) + "/" +
                   service + "-user-profile-" + std::to_string(index) + ".xml";
  const auto current = http_.request("GET", url, {}, {{"Authorization", bearer()}});
  if (current.status != 200) {
    status_["xcap_last"] = {{"method", "GET"},
                            {"url", url},
                            {"status", current.status},
                            {"body", current.body.substr(0, 1000)},
                            {"etag", ""}};
    event("xcap_request", {{"method", "GET"}, {"status", current.status}});
    return;
  }
  // TS 24.484 clauses 8.3.2.1 and 9.3.2.1 item 11: a right is a boolean element of the ruleset actions; revoking it
  // sets it to false, granting it to true.
  auto body = current.body;
  const std::string from = value == "true" ? "false" : "true";
  bool changed = false, already = false;
  for (std::size_t at = 0; !changed && (at = body.find("<" + action, at)) != std::string::npos; ++at) {
    const auto after = at + 1 + action.size();
    if (after >= body.size() || (body[after] != '>' && body[after] != ' ')) continue;
    const auto open_end = body.find('>', after);
    if (open_end == std::string::npos || body[open_end - 1] == '/') continue;
    const auto close = body.find("</" + action + ">", open_end);
    if (close == std::string::npos) continue;
    auto text = body.substr(open_end + 1, close - open_end - 1);
    text.erase(0, text.find_first_not_of(" \t\r\n"));
    text.erase(text.find_last_not_of(" \t\r\n") + 1);
    const auto normal = text == "1" ? std::string("true") : text == "0" ? std::string("false") : text;
    if (normal == value) already = true;
    if (normal != from) continue;
    body.replace(open_end + 1, close - open_end - 1, value);
    changed = true;
  }
  if (!changed && already) {
    event("xcap_request", {{"method", "none"}, {"status", 200}, {"unchanged", action}});
    return;
  }
  if (!changed) throw std::runtime_error("the profile has no " + action + " to set to " + value);

  // The MIME type of the user profile document (TS 24.484 clauses 8.3.2.5 and 9.3.2.5).
  std::map<std::string, std::string> headers{
      {"Authorization", bearer()}, {"Content-Type", "application/vnd.3gpp." + service + "-user-profile+xml"}};
  if (current.headers.contains("etag")) headers["If-Match"] = current.headers.at("etag");
  const auto response = http_.request("PUT", url, body, headers);
  status_["xcap_last"] = {{"method", "PUT"},
                          {"url", url},
                          {"status", response.status},
                          {"body", response.body.substr(0, 1000)},
                          {"etag", response.headers.contains("etag") ? response.headers.at("etag") : ""}};
  event("xcap_request", {{"method", "PUT"}, {"status", response.status}});
}

//------------------------------------------------------------------------------
// Helper: TS 24.484 clause 6.3.2.2: the XML document of a user profile to create at another profile index, made from
// a user profile document of the same application usage: the "user-profile-index" attribute of its root element set to
// the index (clauses 8.3.2.1, 9.3.2.1 and 10.3.2.1, whose document name, <service>-user-profile-<index>.xml of clauses
// 8.3.1A, 9.3.1A and 10.3.1A, carries the same index). Empty when the root element has no such attribute.
std::string Client::created_profile_xml(const std::string &source, unsigned index) {
  // The root element: the first start tag after the XML declaration, processing instructions and comments.
  std::size_t open = 0;
  while ((open = source.find('<', open)) != std::string::npos &&
         (source.compare(open, 2, "<?") == 0 || source.compare(open, 2, "<!") == 0))
    ++open;
  if (open == std::string::npos) return {};
  const auto close = source.find('>', open);
  if (close == std::string::npos) return {};
  const std::string name = "user-profile-index";
  const auto skip = [&](std::size_t at) { return source.find_first_not_of(" \t\r\n", at); };
  for (std::size_t at = open; (at = source.find(name, at)) < close; ++at) {
    if (source.find_first_of(" \t\r\n", at - 1) != at - 1) continue;
    auto quote = skip(at + name.size());
    if (quote >= close || source[quote] != '=') continue;
    quote = skip(quote + 1);
    if (quote >= close || (source[quote] != '"' && source[quote] != '\'')) continue;
    const auto end = source.find(source[quote], quote + 1);
    if (end >= close) return {};
    auto out = source;
    out.replace(quote + 1, end - quote - 1, std::to_string(index));
    return out;
  }
  return {};
}

//------------------------------------------------------------------------------
// TS 24.484 clause 6.3.2.2 with RFC 4825 sections 7.1 and 7.11: the answer of the CMS to the creation of a
// configuration document, kept in the status "configuration_created" (and "xcap_last"): "created" on the 201 (Created)
// of RFC 4825 section 7.1; "exists" on a 412 (Precondition Failed), the If-None-Match "*" of the creation finding a
// document there already (RFC 4825 section 7.11: the request does not replace it); "replaced" on a 200; "refused"
// otherwise, the body (an <xcap-error> of RFC 4825 section 11 on a 409) kept.
void Client::note_configuration_created(const std::string &url, const HttpResponse &response) {
  const std::string result = response.status == 201   ? "created"
                             : response.status == 412 ? "exists"
                             : response.status == 200 ? "replaced"
                                                      : "refused";
  const std::string etag = response.headers.contains("etag") ? response.headers.at("etag") : "";
  status_["xcap_last"] = {
      {"method", "PUT"}, {"url", url},        {"status", response.status}, {"body", response.body.substr(0, 1000)},
      {"etag", etag},    {"seq", ++xcap_seq_}};
  status_["configuration_created"] = {{"url", url},
                                      {"status", response.status},
                                      {"result", result},
                                      {"etag", etag},
                                      {"body", response.body.substr(0, 1000)}};
  event("xcap_request", {{"method", "PUT"}, {"status", response.status}});
  event("configuration_document_created", {{"url", url}, {"status", response.status}, {"result", result}});
}

//------------------------------------------------------------------------------
// TS 24.484 clause 6.3.2.2: the configuration management client creates a configuration document.
//   "profile-create mcptt|mcvideo|mcdata <ID> <index> [<from index>]": an administrator creates the user profile
//   document <service>-user-profile-<index>.xml of a user (clauses 8.3.1A, 9.3.1A, 10.3.1A) from the user's profile
//   document at <from index> (1 by default), read first (clause 6.3.3.2.2), with the new index in it.
// The XML document of the application usage is sent as RFC 4825 section 7.1 "Create or Replace a Document" says: an
// HTTP PUT whose Request-URI is the CMSXCAPRootURI (TS 24.484 clause 7.2.2.7 item 8, endpoints.cms), the "auid" of the
// application usage (org.3gpp.<service>.user-profile, clauses 8.3.1A, 9.3.1A, 10.3.1A) and the document's path, with
// the MIME type of the application usage (clauses 8.3.2.5, 9.3.2.5, 10.3.2.5). It carries If-None-Match "*" (RFC 4825
// section 7.11) so that a document already there is not replaced: the operation creates only.
void Client::profile_create_command(const std::string &cmd) {
  std::istringstream words(cmd);
  std::string verb, service, id;
  unsigned index = 0, from = 1;
  const bool named = static_cast<bool>(words >> verb >> service >> id >> index);
  if (named && !(words >> from)) from = 1;
  if (!named || verb != "profile-create" || (service != "mcptt" && service != "mcvideo" && service != "mcdata") ||
      index > 255 || from > 255 || index == from)
    throw std::runtime_error("profile-create mcptt|mcvideo|mcdata <ID> <index> [<from index>]");
  const auto document = [&](unsigned i) {
    return cms_xcap_root() + "/org.3gpp." + service + ".user-profile/users/" + xcap_segment(id) + "/" + service +
           "-user-profile-" + std::to_string(i) + ".xml";
  };
  const auto source = xcap_request("GET", document(from));
  if (source.status != 200)
    throw std::runtime_error("the user profile document " + std::to_string(from) +
                             " could not be read: " + std::to_string(source.status));
  const auto body = created_profile_xml(source.body, index);
  if (body.empty()) throw std::runtime_error("the profile has no user-profile-index to set");
  const auto url = document(index);
  const auto response = http_.request("PUT", url, body,
                                      {{"Authorization", bearer()},
                                       {"Content-Type", "application/vnd.3gpp." + service + "-user-profile+xml"},
                                       {"If-None-Match", "*"}});
  note_configuration_created(url, response);
}

//------------------------------------------------------------------------------
// TS 24.481 clause 6.3.14.2 with clause 7.3.4.3: the GMOP group regroup creation request of a temporary group: its
// group document lists the constituent groups (comma-separated in groups) in <on-network-temporary>.
//
// For MCVideo (an MCVideo group document, TS 24.481 clauses 7.2.2 and 7.2.8): the MCVideo <supported-services>, and the
// protection flags are the MCVideo ones, <mcvideo-protect-media> and <mcvideo-protect-transmission-control> (clause
// 7.2.2, "MCVideo group document additionally" items c) and d)), in place of the MCPTT <protect-media> and
// <protect-floor-control-signalling>. The <on-network-temporary> and <constituent-MCPTT-group-IDs> elements are of
// every MCS group document (clause 7.2.2 NOTE 2: "mcptt" in a name is historical).
std::string Client::temporary_group_request_xml(const std::string &group_id, const std::string &groups, bool chat,
                                                bool protect, GroupDocService service) {
  // MCData (TS 24.481 clause 7.2.2, "MCData group document additionally" items a) and b)): <mcdata-protect-media> and
  // <mcdata-protect-transmission-control>, and the MCData <supported-services>.
  const bool mcvideo = service == GroupDocService::Mcvideo, mcdata = service == GroupDocService::Mcdata;
  std::string ids;
  for (std::size_t start = 0; start <= groups.size();) {
    const auto end = std::min(groups.find(',', start), groups.size());
    if (end > start)
      ids += "<mcpttgi:constituent-MCPTT-group-ID>" + xml_escape(groups.substr(start, end - start)) +
             "</mcpttgi:constituent-MCPTT-group-ID>";
    start = end + 1;
  }
  const std::string flag = protect ? "true" : "false";

  // The group document of the temporary group, in a GMOP group regroup creation
  // request (TS 24.481 clause 7.3.4.3): its <on-network-temporary> lists the constituent groups.
  std::string group =
      "<group xmlns=\"urn:oma:xml:poc:list-service\" xmlns:mcpttgi=\"urn:3gpp:ns:mcpttGroupInfo:1.0\">"
      "<list-service uri=\"" +
      xml_escape(group_id) +
      "\">" +
      (mcvideo || mcdata
           ? std::string("<mcpttgi:") + (mcvideo ? "mcvideo" : "mcdata") + "-protect-media>" + flag + "</mcpttgi:" +
                 (mcvideo ? "mcvideo" : "mcdata") + "-protect-media><mcpttgi:" + (mcvideo ? "mcvideo" : "mcdata") +
                 "-protect-transmission-control>" + flag + "</mcpttgi:" + (mcvideo ? "mcvideo" : "mcdata") +
                 "-protect-transmission-control>"
               : "<mcpttgi:protect-media>" + flag + "</mcpttgi:protect-media>" +
                     "<mcpttgi:protect-floor-control-signalling>" + flag +
                     "</mcpttgi:protect-floor-control-signalling>") +
      "<mcpttgi:on-network-temporary><mcpttgi:constituent-MCPTT-group-IDs>" + ids +
      "</mcpttgi:constituent-MCPTT-group-IDs></mcpttgi:on-network-temporary>";
  if (mcvideo) group += mcvideo_supported_services();
  // TS 24.282 clause 11.1 2), 10) and 9.2.2.2.1 3)a): an MCData temporary group in which the members may send SDS:
  // <mcdata-allow-short-data-service> and the <mcdata-allow-transmit-data-in-this-group> action for every member
  // (TS 24.481 clause 7.2.2 with RFC 4745 <is-list-member>); the GMS forms the group of this document (clause
  // 6.3.14.3.1).
  // (the <ruleset> first in <list-service>, TS 24.481 clause 7.2.7)
  if (mcdata) {
    const auto open = group.find("<list-service");
    const auto at = group.find('>', open) + 1;
    group.insert(at, "<cp:ruleset xmlns:cp=\"urn:ietf:params:xml:ns:common-policy\"><cp:rule id=\"members\">"
                     "<cp:conditions><is-list-member/></cp:conditions><cp:actions>"
                     "<mcpttgi:mcdata-allow-transmit-data-in-this-group>true"
                     "</mcpttgi:mcdata-allow-transmit-data-in-this-group></cp:actions></cp:rule></cp:ruleset>");
    group += "<mcpttgi:mcdata-allow-short-data-service>true</mcpttgi:mcdata-allow-short-data-service>";
  }
  if (mcdata) group += mcdata_supported_services();
  // The group's type, in the project's configuration extension of the document.
  if (chat)
    group += "<configuration xmlns=\"urn:openmcx:ns:groupConfiguration:1.0\">{\"type\":\"chat\"}</configuration>";
  group += "</list-service></group>";
  return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><document xmlns=\"urn:3gpp:ns:mcpttGMOP:1.0\"><request>"
         "<group-regroup-creation>" +
         group + "</group-regroup-creation></request></document>";
}

//------------------------------------------------------------------------------
// TS 24.481 clause 6.3.13.2.1: subscribe to the group documents of the groups (xcap-diff, RFC 5875); the dialog.
std::string Client::group_documents_subscribe(const std::vector<std::string> &args) {
  McpttInfo info;
  info.access_token = token_;
  info.client_id = client_id();
  auto parts = info_parts(info);
  std::vector<std::string> entries;
  for (const auto &group_id : args)
    entries.push_back("org.openmobilealliance.groups/global/byGroupID/" + xcap_segment(group_id));
  parts.push_back({resource_lists_mime, xcap_resource_list(entries)});
  hide_group_subscription(parts); // step d), with identity hiding
  const auto boundary = "mcx-" + random_id();
  // A refused SUBSCRIBE (403 when no group of the list may be followed, clause 6.3.13.3.2.2) creates no subscription
  // (RFC 6665 section 4.1.2.1), so it is not kept for a later re-SUBSCRIBE.
  auto created = std::make_shared<std::string>();
  const auto dialog = sip_.subscribe(
      gms_subscription_psi(), "xcap-diff", group_documents_expires_s(),
      {{"P-Preferred-Service", mcptt_icsi}, {"Accept", "application/xcap-diff+xml"}},
      [this, args, created](const SipResponse &response) {
        if (response.status_code < 200) return;
        status_["group_subscription_result"] = {{"groups", args}, {"status", response.status_code}};
        if (response.status_code >= 300) schedule([this, created] { group_doc_subscriptions_.erase(*created); });
      },
      "multipart/mixed; boundary=" + boundary, multipart_body(parts, boundary));
  *created = dialog;
  hold_group_subscription_csk(dialog);
  group_doc_subscriptions_[dialog] = args;
  return dialog;
}

//------------------------------------------------------------------------------
// TS 24.481 clause 6.3.13.2.1 p2 d) "if identity hiding is required" (gms.identity_hiding): "2) shall include an
// application/mikey MIME body with the CSK as specified in 3GPP TS 24.379" (TS 24.379 clause 7.2.2 step 3: the
// MIKEY-SAKKE I_MESSAGE of TS 33.180 clause 5.4), a CSK of this subscription, to the MCPTT server, whose identity opens
// it for the GMS subscription proxy function (TS 24.481 clause 6.3.13.3.2.2), as for the configuration subscription
// (subscribe_configuration); "1)" the mcptt-info and resource-lists bodies are protected under it as they are sent
// (protect_hidden_subscription, gm_pending_ until the dialog is known). No CSK can be made without the identity keys
// of the MCPTT ID (TS 33.180 clause 5.3.3): throws then, and the SUBSCRIBE is not sent, never with the access token and
// the group IDs in the clear. Nothing without identity hiding.
void Client::hide_group_subscription(std::vector<BodyPart> &parts) {
  gm_pending_.reset();
  if (!gms_identity_hiding()) return;
  if (!keys_) throw std::runtime_error("group subscription with identity hiding: no identity keys of the MCPTT ID");
  auto [key, upload] = keys_->make_csk(service());
  parts.push_back({"application/mikey", upload});
  keylog_csk(key, user());
  gm_pending_ = HiddenSubscription{std::move(key), std::move(upload)};
}

//------------------------------------------------------------------------------
// The CSK of the initial SUBSCRIBE just sent (hide_group_subscription) held for its dialog; those of dialogs that are
// no group document or GKTP subscription any more go.
void Client::hold_group_subscription_csk(const std::string &dialog) {
  if (!gm_pending_) return;
  std::erase_if(gm_hidden_, [this](const auto &entry) {
    return !group_doc_subscriptions_.contains(entry.first) && !key_subscriptions_.contains(entry.first);
  });
  const auto id = gm_pending_->csk.csb_id;
  gm_hidden_[dialog] = std::move(*gm_pending_);
  gm_pending_.reset();
  event("group_subscription_identity_hiding", {{"csk_id", id}});
}

//------------------------------------------------------------------------------
// The CSK of a group document or GKTP subscription with identity hiding whose CSK-ID is id; none otherwise.
const keying::KeyMessage *Client::group_subscription_csk(std::uint32_t id) const {
  for (const auto &[dialog, hidden] : gm_hidden_)
    if (hidden.csk.csb_id == id) return &hidden.csk;
  return nullptr;
}

//------------------------------------------------------------------------------
// TS 24.481 clause 6.3.13.2.1 with TS 24.484 clause 8.3.2: at service authorisation the GMC subscribes to the group
// documents of the user's groups, the selected group and the groups monitored besides it, in a SUBSCRIBE of its own
// next to the GKTP subscription (TS 37.579-1 table 5.3.2.7.1-1 steps 1c1 to 1c4); the NOTIFY is followed by the GET
// of each document (group_document_notify, steps 3 to 6). Once made, the subscription stays through a new
// authorisation; a refused one (no group may be followed) is not made again.
void Client::subscribe_own_group_documents() {
  if (!cfg_.at("mcptt").value("subscribe_group_documents", true) || !startup_group_subscription_.empty()) return;
  std::vector<std::string> groups;
  if (!group().empty()) groups.push_back(group());
  for (const auto &monitored : monitored_groups_)
    if (!monitored.empty() && std::find(groups.begin(), groups.end(), monitored) == groups.end())
      groups.push_back(monitored);
  if (groups.empty()) return;
  startup_group_subscription_ = group_documents_subscribe(groups);
  event("group_documents_subscribed", {{"groups", groups}});
}

//------------------------------------------------------------------------------
// TS 24.481 clause 6.3.13.2.1: re-subscribe to a modified list: a re-SUBSCRIBE in each group document subscription with
// one <entry> for each document to be subscribed to (the whole list, RFC 5875), the groups followed once answered 200.
void Client::group_documents_resubscribe(const std::vector<std::string> &args) {
  std::vector<std::string> entries;
  for (const auto &group_id : args)
    entries.push_back("org.openmobilealliance.groups/global/byGroupID/" + xcap_segment(group_id));
  // A subscription whose dialog is gone is dropped; the others are still re-subscribed.
  std::vector<std::string> failed;
  for (const auto &entry : group_doc_subscriptions_) {
    const auto dialog = entry.first;
    try {
      sip_.request_in_dialog(dialog, "SUBSCRIBE", resource_lists_mime, xcap_resource_list(entries),
                             {{"Event", "xcap-diff"},
                              {"Accept", "application/xcap-diff+xml"},
                              {"Expires", std::to_string(group_documents_expires_s())}},
                             [this, dialog, args](const SipResponse &response) {
                               if (response.status_code < 200) return;
                               status_["group_subscription_result"] = {{"groups", args},
                                                                       {"status", response.status_code}};
                               if (response.status_code == 200)
                                 schedule([this, dialog, args] { group_doc_subscriptions_[dialog] = args; });
                             });
    } catch (const std::exception &error) {
      event("group_resubscribe_failed", {{"reason", error.what()}});
      failed.push_back(dialog);
    }
  }
  for (const auto &dialog : failed) group_doc_subscriptions_.erase(dialog);
}

//------------------------------------------------------------------------------
// TS 24.481 clause 6.3.13.2.1: end every group document subscription with a re-SUBSCRIBE with Expires 0.
void Client::group_documents_unsubscribe() {
  // The final NOTIFY (Subscription-State terminated) removes a subscription (group_document_notify); one whose
  // re-SUBSCRIBE fails or is refused is removed at once.
  std::vector<std::string> failed;
  for (const auto &entry : group_doc_subscriptions_) {
    const auto dialog = entry.first;
    try {
      sip_.request_in_dialog(dialog, "SUBSCRIBE", {}, {}, {{"Event", "xcap-diff"},
                                                           {"Accept", "application/xcap-diff+xml"},
                                                           {"Expires", "0"}},
                             [this, dialog](const SipResponse &response) {
                               if (response.status_code >= 300)
                                 schedule([this, dialog] { group_doc_subscriptions_.erase(dialog); });
                             });
    } catch (const std::exception &error) {
      event("group_unsubscribe_failed", {{"reason", error.what()}});
      failed.push_back(dialog);
    }
  }
  for (const auto &dialog : failed) group_doc_subscriptions_.erase(dialog);
}

//------------------------------------------------------------------------------
// TS 24.481 clause 6.3: the group management client procedures, as test commands:
// group-create <document> <group ID> <member>... [mcvideo|mcdata]   group-delete <document>
// group-member add|remove <group ID> <member>
// group-fetch <group ID>                           (the document without its members, clause 6.3.16.2)
// group-subscribe <group ID>...                    group-unsubscribe
// group-resubscribe <group ID>...
// temporary-create ... [mcvideo|mcdata]           temporary-delete <document>
void Client::group_management_command(const std::string &cmd) {
  std::istringstream in(cmd);
  std::string verb;
  in >> verb;
  std::vector<std::string> args;
  for (std::string word; in >> word;) args.push_back(word);
  const auto own_tree = groups_xcap() + "/users/" + xcap_segment(user()) + "/";
  // The word "mcvideo" or "mcdata" (never a SIP URI) asks for an MCVideo group document (TS 24.481 clause 7.2.8) or an
  // MCData one (clause 7.2.2).
  auto service = GroupDocService::Mcptt;
  for (const auto &[word, kind] : {std::pair{"mcvideo", GroupDocService::Mcvideo}, {"mcdata", GroupDocService::Mcdata}})
    if (const auto found = std::find(args.begin(), args.end(), word); found != args.end()) {
      service = kind;
      args.erase(found);
    }
  if (verb == "group-create") { // TS 24.481 clause 6.3.2.2.2
    // group-create <document> <group ID> <member>... [mcvideo]
    if (args.size() < 2) throw std::runtime_error("group-create <document> <group ID> <member>... [mcvideo]");
    xcap_request("PUT", own_tree + xcap_segment(args[0]), "application/vnd.oma.poc.groups+xml",
                 group_document_xml(args[1], {args.begin() + 2, args.end()}, service));
  } else if (verb == "temporary-create") { // TS 24.481 clause 6.3.14.2
    // temporary-create <document> <temporary group ID> <group>,<group>... [chat] [protected] [mcvideo]
    if (args.size() < 3)
      throw std::runtime_error(
          "temporary-create <document> <temporary group ID> <group>,<group>... [chat] [protected] [mcvideo]");
    const bool chat = std::find(args.begin() + 3, args.end(), "chat") != args.end();
    const bool protect = std::find(args.begin() + 3, args.end(), "protected") != args.end();
    xcap_request("POST", own_tree + xcap_segment(args[0]), "application/vnd.3gpp.GMOP+xml",
                 temporary_group_request_xml(args[1], args[2], chat, protect, service));
  } else if (verb == "temporary-delete") { // TS 24.481 clause 6.3.15.2
    if (args.size() != 1) throw std::runtime_error("temporary-delete <document>");
    xcap_request("DELETE", own_tree + xcap_segment(args[0]));
  } else if (verb == "group-delete") { // TS 24.481 clause 6.3.5.2.2
    if (args.size() != 1) throw std::runtime_error("group-delete <document>");
    xcap_request("DELETE", own_tree + xcap_segment(args[0]));
  } else if (verb == "group-member") { // TS 24.481 clauses 6.3.6.2.2 and 6.3.7.2.2
    if (args.size() != 3 || (args[0] != "add" && args[0] != "remove"))
      throw std::runtime_error("group-member add|remove <group ID> <member>");
    const auto url = groups_xcap() + "/global/byGroupID/" + xcap_segment(args[1]) + "/~~/" +
                     url_encode("group/list-service/list/entry[@uri=\"" + args[2] + "\"]");
    if (args[0] == "add")
      xcap_request("PUT", url, "application/xcap-el+xml",
                   "<entry xmlns=\"urn:oma:xml:poc:list-service\" uri=\"" + xml_escape(args[2]) + "\"/>");
    else
      xcap_request("DELETE", url);
  } else if (verb == "group-fetch") { // TS 24.481 clause 6.3.16.2
    if (args.size() != 1) throw std::runtime_error("group-fetch <group ID>");
    fetch_group_without_members(args[0]);
  } else if (verb == "group-subscribe") { // TS 24.481 clause 6.3.13.2.1
    if (args.empty()) throw std::runtime_error("group-subscribe <group ID>...");
    group_documents_subscribe(args);
  } else if (verb == "group-resubscribe") { // TS 24.481 clause 6.3.13.2.1, re-SUBSCRIBE with a modified list
    if (args.empty()) throw std::runtime_error("group-resubscribe <group ID>...");
    group_documents_resubscribe(args);
  } else if (verb == "group-unsubscribe") { // TS 24.481 clause 6.3.13.2.1, re-SUBSCRIBE with Expires 0
    group_documents_unsubscribe();
  } else
    throw std::runtime_error("unknown group management command");
}

//------------------------------------------------------------------------------
// Helper: keep the groups and the private call targets' KMS URIs of the MCPTT user profile (TS 24.484 clause 8.3.2),
// and show them in the status file.
void Client::take_profile_groups(const std::string &profile) {
  profile_groups_ = client_rules::parse_profile_groups(profile);
  remote_selection_targets_ = client_rules::parse_profile_uri_entries(profile, "RemoteGroupSelectionURIList");
  // TS 24.379 clause 6.2.8.3.9 1): the <PrivateCallKMSURI> of the private call targets (TS 24.484 clause 8.3.2.7); a
  // profile that cannot be read for them leaves none (the KMS of the initial configuration, 1)b)).
  try {
    private_call_kms_ = parse_profile_private_call_kms(profile);
  } catch (const std::exception &error) {
    private_call_kms_.clear();
    event("profile_warning", {{"reason", std::string("PrivateCallKMSURI: ") + error.what()}});
  }
  status_["profile_private_call_kms"] = private_call_kms_;
  take_profile_rules(profile); // TS 24.379 clauses 9A.2.1.4 and 9.2.1.7.2 (mcptt/location_rules.cpp)
  note_location_profile_uri("mcptt", profile); // TS 24.484 clause 8.3.2.7 <LocationUserProfileURI>
  take_migratable_partners(profile, "mcptt");
  profile_body_ = profile;
  status_["profile_groups"] = profile_groups_;
}

//------------------------------------------------------------------------------
// TS 24.484 clause 6.3.13.2.2 item b: the configuration management client subscribes to several documents at once
// through the subscription proxy function of the CMS (SIP SUBSCRIBE, event package xcap-diff of RFC 5875), one
// <entry> for each, relative to the CMS XCAP root (test view TS 37.579-1 table 5.3.2.6.1-1 step 1 and table
// 5.5.3.3.1A-1): the MCPTT UE configuration document (clause 8.2.1A), the MCPTT user profile document (clause
// 8.3.1A) and the MCPTT service configuration document (clause 8.4.1); item c, the access token in the mcptt-info.
void Client::subscribe_configuration() {
  McpttInfo info;
  info.access_token = token_;
  info.client_id = client_id();
  auto parts = info_parts(info);
  const auto documents = configuration_documents();
  parts.push_back({resource_lists_mime, xcap_resource_list(documents)});
  // Item d) 2): with identity hiding, "an application/mikey MIME body with the CSK as specified in 3GPP TS 24.379"
  // (TS 24.379 clause 7.2.2 step 3: the MIKEY-SAKKE I_MESSAGE of TS 33.180 clause 5.4), a CSK of this subscription,
  // to the MCPTT server whose PSI fronts the CMS (cms_subscription_psi) and whose identity opens it; item d) 1): the
  // mcptt-info and resource-lists bodies are protected under it as they are sent (protect_hidden_subscription). No CSK
  // can be made without the identity keys of the MCPTT ID (TS 33.180 clause 5.3.3): the subscription is not sent then,
  // never with the access token and the documents in the clear; the sign-in attempt fails and is tried again.
  if (config_subscription_csk_) config_subscription_csk_replaced_ = config_subscription_csk_;
  config_subscription_csk_.reset();
  config_subscription_upload_.clear();
  if (config_identity_hiding()) {
    try {
      if (!keys_) throw std::runtime_error("no identity keys of the MCPTT ID");
      auto [key, upload] = keys_->make_csk(service());
      config_subscription_csk_ = key;
      config_subscription_upload_ = std::move(upload);
    } catch (const std::exception &error) {
      const auto reason = std::string("configuration subscription with identity hiding: ") + error.what();
      failure(reason);
      if (awaiting_mcptt_configuration_) schedule([this, reason] { sign_in_failed(reason); });
      return;
    }
    parts.push_back({"application/mikey", config_subscription_upload_});
    status_["configuration"]["identity_hiding_csk_id"] = config_subscription_csk_->csb_id;
  }
  const auto boundary = "mcx-" + random_id();
  config_subscription_ = sip_.subscribe(
      cms_subscription_psi(), "xcap-diff", configuration_documents_expires_s(),
      {{"P-Preferred-Service", mcptt_icsi}, {"Accept", "application/xcap-diff+xml"}},
      [this](const SipResponse &response) {
        if (response.status_code < 200) return;
        status_["configuration"]["subscription_status"] = response.status_code;
        if (response.status_code < 300) return configuration_subscription_granted(response);
        schedule([this, code = response.status_code] {
          config_subscription_.clear();
          config_expires_at_ = 0;
          // A sign-in waiting for the MCPTT service configuration document tries again later.
          if (awaiting_mcptt_configuration_) sign_in_failed("configuration subscription: " + std::to_string(code));
        });
      },
      "multipart/mixed; boundary=" + boundary, multipart_body(parts, boundary));
  status_["configuration"]["subscribed_documents"] = documents;
  event("configuration_subscribed",
        {{"documents", documents}, {"identity_hiding", config_subscription_csk_.has_value()}});
}

//------------------------------------------------------------------------------
// Helper: the documents of the configuration subscription (clause 6.3.13.2.2 p1 b) 1) and p3 b) 1)), relative to the
// CMS XCAP root: the MCPTT UE configuration, the user profile in use and the MCPTT service configuration documents.
std::vector<std::string> Client::configuration_documents() const {
  std::vector<std::string> documents{ue_configuration_document_path(), profile_document_path(),
                                     service_configuration_document_path};
  // The MCS UE initial configuration document (clause 7.2.2.12).
  documents.push_back(initial_configuration_document_path());
  // The UE configuration documents of the other MC services of this client (clauses 9.2.2.12 and 10.2.2.12).
  for (const auto &service : ue_configuration_services())
    if (service != "mcptt") documents.push_back(ue_configuration_document_path(service));
  // The location user configuration data document of the active user profiles (clauses 7.4.1.2 and 7.4.2.12), once
  // a profile read refers to one.
  if (const auto location = location_configuration_document_path(); !location.empty()) documents.push_back(location);
  return documents;
}

//------------------------------------------------------------------------------
// TS 24.484 clause 6.3.13.2.2 p3: "In order to re-subscribe to notification of changes of a modified list of one or
// more configuration management documents; a CMC shall send a SIP re-SUBSCRIBE request" (RFC 6665 section 4.1.2.2: in
// the dialog of the subscription), b) 1) with "an application/resource-lists+xml MIME body" of "one <entry> element for
// each document", its "uri" a relative path (RFC 5875), d) the g.3gpp.icsi-ref media feature tag with the MCPTT ICSI in
// the Contact (the dialog's, from the SIP engine's media feature tags), and c) with identity hiding the resource list
// protected "using the CSK included in the initial SIP SUBSCRIBE request" (protect_hidden_subscription: the dialog's
// CSK, config_subscription_csk_, kept). The CMS answers with a NOTIFY of the full state of the new list (RFC 5875
// section 4.7, configuration_notified). A re-SUBSCRIBE answered with a code that terminates the subscription (RFC 6665
// section 4.1.2.2), or that cannot be sent, leaves no dialog: a new initial SUBSCRIBE names the list. Any other
// failure leaves the old subscription with the old list; it is ended and replaced (replace_configuration_subscription).
void Client::resubscribe_configuration() {
  if (config_subscription_.empty()) return subscribe_configuration();
  const auto id = config_subscription_;
  const auto documents = configuration_documents();
  try {
    sip_.request_in_dialog(id, "SUBSCRIBE", resource_lists_mime, xcap_resource_list(documents),
                           {{"Event", "xcap-diff"},
                            {"Accept", "application/xcap-diff+xml"},
                            {"Expires", std::to_string(configuration_documents_expires_s())},
                            {"P-Preferred-Service", mcptt_icsi}},
                           [this, id](const SipResponse &response) {
                             if (response.status_code < 200 || config_subscription_ != id) return;
                             status_["configuration"]["subscription_status"] = response.status_code;
                             const auto code = response.status_code;
                             if (code < 300) {
                               configuration_subscription_granted(response);
                               return event("configuration_resubscribed");
                             }
                             event("configuration_resubscription_failed", {{"reason", std::to_string(code)}});
                             if (code == 404 || code == 405 || code == 410 || code == 416 ||
                                 (code >= 480 && code <= 485) || code == 489 || code == 501 || code == 604)
                               return schedule([this, code] {
                                 configuration_subscription_ended(std::to_string(code));
                                 subscribe_configuration();
                               });
                             schedule([this] { replace_configuration_subscription(); });
                           });
  } catch (const std::exception &error) {
    configuration_subscription_ended(error.what());
    return subscribe_configuration();
  }
  status_["configuration"]["subscribed_documents"] = documents;
  event("configuration_resubscribing", {{"documents", documents}});
}

//------------------------------------------------------------------------------
// RFC 6665 section 4.1.2.3: the configuration subscription ends (Expires 0, its final NOTIFY answered by
// ending_subscriptions_) and a new initial SUBSCRIBE (clause 6.3.13.2.2 p1) names the current list, when a
// re-SUBSCRIBE with the modified list was refused without ending it.
void Client::replace_configuration_subscription() {
  if (!config_subscription_.empty()) {
    try {
      sip_.request_in_dialog(config_subscription_, "SUBSCRIBE", {}, {},
                             {{"Event", "xcap-diff"},
                              {"Accept", "application/xcap-diff+xml"},
                              {"Expires", "0"},
                              {"P-Preferred-Service", mcptt_icsi}},
                             [](const SipResponse &) {});
      ending_subscriptions_.insert(config_subscription_);
    } catch (const std::exception &error) {
      event("configuration_subscription_ended", {{"reason", error.what()}});
    }
  }
  config_subscription_.clear();
  config_expires_at_ = 0;
  subscribe_configuration();
}

//------------------------------------------------------------------------------
// RFC 6665 section 4.1.2.2 (TS 24.484 clause 6.3.13.2.2): the configuration subscription refreshed by a SUBSCRIBE in
// its dialog with the same Expires as the initial one, on a later sign-in attempt (start_authorization). The CMS
// answers with a NOTIFY (RFC 6665 section 4.2.2), which configuration_notified() handles. On a 404, 405, 410, 416,
// 480-485, 489, 501 or 604 the subscriber "MUST consider the subscription terminated", as when the refresh cannot be
// sent; the next sign-in attempt subscribes anew. On any other error "the original subscription is still considered
// valid for the duration of the most recently known "Expires" value" (configuration_subscription_tick).
void Client::refresh_configuration_subscription() {
  if (config_subscription_.empty()) return;
  const auto id = config_subscription_;
  try {
    sip_.request_in_dialog(id, "SUBSCRIBE", {}, {},
                           {{"Event", "xcap-diff"}, {"Accept", "application/xcap-diff+xml"},
                            {"Expires", std::to_string(configuration_documents_expires_s())},
                            {"P-Preferred-Service", mcptt_icsi}},
                           [this, id](const SipResponse &response) {
                             if (response.status_code < 200 || config_subscription_ != id) return;
                             status_["configuration"]["subscription_status"] = response.status_code;
                             const auto code = response.status_code;
                             if (code < 300) {
                               configuration_subscription_granted(response);
                               return event("configuration_subscription_refreshed");
                             }
                             const auto reason = std::to_string(code);
                             if (code == 404 || code == 405 || code == 410 || code == 416 ||
                                 (code >= 480 && code <= 485) || code == 489 || code == 501 || code == 604)
                               return schedule([this, reason] { configuration_subscription_ended(reason); });
                             event("configuration_subscription_refresh_failed",
                                   {{"reason", reason}, {"expires_at", config_expires_at_}});
                           });
  } catch (const std::exception &error) {
    configuration_subscription_ended(error.what());
  }
}

//------------------------------------------------------------------------------
// RFC 6665 section 4.1.2.1: the Expires of the 2xx "indicates the actual duration for which the subscription will
// remain active" (without one, the duration asked for).
void Client::configuration_subscription_granted(const SipResponse &response) {
  std::int64_t granted = configuration_documents_expires_s();
  try {
    if (const auto value = get_header(response.headers, "Expires"); !value.empty())
      granted = std::stoll(std::string(value));
  } catch (const std::exception &) {}
  config_expires_at_ = granted > 0 ? std::time(nullptr) + granted : 0;
  status_["configuration"]["subscription_expires_at"] = config_expires_at_;
}

//------------------------------------------------------------------------------
// The configuration subscription is over: a refresh answered with one of the codes of RFC 6665 section 4.1.2.2, its
// expiry (section 4.1.2.1), or a NOTIFY with Subscription-State "terminated" (section 4.1.3: the subscriber "MUST
// consider the subscription terminated"). Nothing is sent; a later sign-in attempt subscribes anew
// (start_authorization).
void Client::configuration_subscription_ended(const std::string &reason) {
  config_subscription_.clear();
  config_expires_at_ = 0;
  event("configuration_subscription_ended", {{"reason", reason}});
}

//------------------------------------------------------------------------------
// From tick(): the end of the duration the last 2xx granted (RFC 6665 section 4.1.2.1).
void Client::configuration_subscription_tick() {
  if (!config_subscription_.empty() && config_expires_at_ && std::time(nullptr) >= config_expires_at_)
    configuration_subscription_ended("expired");
}

//------------------------------------------------------------------------------
// TS 24.484 clauses 8.2.1A, 9.2.1A and 10.2.1A: the UE configuration document of this UE for an MC service,
// users/sip:<MC service ID>/<MCSUEID> (the UE instance ID of mcptt.ue_instance_id, else the MCPTT client ID).
std::string Client::ue_configuration_document_path(const std::string &service) const {
  const auto &mcptt = cfg_.at("mcptt");
  const auto ue = mcptt.contains("ue_instance_id") ? mcptt.at("ue_instance_id").get<std::string>() : client_id();
  const auto id = service == "mcvideo" ? mcvideo_user() : service == "mcdata" ? mcdata_user() : user();
  return "org.3gpp." + service + ".ue-config/users/" + xcap_segment(id) + "/" + xcap_segment(ue);
}

//------------------------------------------------------------------------------
// Helper: the MC services of this client, each with a UE configuration document.
std::vector<std::string> Client::ue_configuration_services() const {
  std::vector<std::string> services{"mcptt"};
  if (mcvideo_enabled()) services.push_back("mcvideo");
  if (mcdata_enabled()) services.push_back("mcdata");
  return services;
}

//------------------------------------------------------------------------------
// TS 24.484 clauses 6.3.3.2.2, 8.2.1A, 9.2.1A and 10.2.1A: retrieve the UE configuration document of an MC service
// (MCPTT: test view TS 37.579-1 table 5.3.2.6.1-1 step 5). A CMS that has none for this UE (404) or that cannot be
// reached leaves the client as it is: the preconfigured values, or those of the document read last, stay in use.
// Status "ue_configuration" (MCPTT), "mcvideo_ue_configuration" and "mcdata_ue_configuration".
void Client::read_ue_configuration(const std::string &service) {
  const bool mcptt = service == "mcptt";
  const auto path = "/" + ue_configuration_document_path(service);
  Json state{{"document", path.substr(1)}};
  try {
    const auto response = http_.request("GET", cms_xcap_root() + path, {}, {{"Authorization", bearer()}});
    state["status"] = response.status;
    if (response.status == 200) {
      state["etag"] = response.headers.contains("etag") ? response.headers.at("etag") : std::string{};
      state["bytes"] = response.body.size();
      state["valid"] =
          mcptt ? take_ue_configuration(response.body) : take_service_ue_configuration(service, response.body);
      event("document_retrieved", {{"resource", path}, {"bytes", response.body.size()}});
    } else {
      event("ue_configuration_unavailable", {{"service", service}, {"status", response.status}});
    }
  } catch (const std::exception &error) {
    state["status"] = 0;
    event("ue_configuration_unavailable", {{"service", service}, {"reason", error.what()}});
  }
  if (mcptt) {
    state["settings"] = ue_configuration_settings();
  } else if (const auto found = service_ue_settings_.find(service); found != service_ue_settings_.end()) {
    const auto &[name, limits, priorities, ipv6] = found->second;
    state["settings"] = {{"limits", limits}, {"group_priorities", priorities}, {"ipv6_preferred", ipv6}};
  }
  status_[mcptt ? "ue_configuration" : service + "_ue_configuration"] = state;
}

//------------------------------------------------------------------------------
// TS 24.484 clause 7.4.1.1: "The active MC service user profile contains a reference to the location user
// configuration data document": the <LocationUserProfileURI> in the <anyExt> of the <Common> element of a user profile
// read (clauses 8.3.2.1, 9.3.2.1 and 10.3.2.1, semantics in clauses 8.3.2.7, 9.3.2.7 and 10.3.2.7); none when absent.
void Client::note_location_profile_uri(const std::string &service, const std::string &profile) {
  auto uri = client_rules::xml_trimmed_text(client_rules::xml_element_content(profile, "LocationUserProfileURI"));
  if (uri.empty())
    location_profile_uris_.erase(service);
  else
    location_profile_uris_[service] = std::move(uri);
}

//------------------------------------------------------------------------------
// TS 24.484 clause 7.4.1.1: "Only one location user configuration data document is active and used at one time in an
// MC UE", and the active profiles of the MC services refer to the same one (item 1)): the document of the MCPTT user
// profile, else that of the MCVideo or the MCData one. Clause 7.4.1.2: its path relative to the CMS XCAP root,
// org.3gpp.mcs.location-user-config/users/sip:<MCSERVICEID>/location-user-config-<INDEX>.xml; empty when no active
// profile refers to such a document.
std::string Client::location_configuration_document_path() const {
  for (const char *service : {"mcptt", "mcvideo", "mcdata"})
    if (const auto found = location_profile_uris_.find(service); found != location_profile_uris_.end())
      if (auto path = client_rules::location_document_path(found->second); !path.empty()) return path;
  return {};
}

//------------------------------------------------------------------------------
// TS 24.484 clauses 6.3.3.2.2 and 7.4.1.2: the MCS client retrieves the location user configuration data document of
// its active user profiles at CMSXCAPROOTURI/org.3gpp.mcs.location-user-config/users/sip:<MCSERVICEID>/
// location-user-config-<INDEX>.xml, with its access token (clause 6.3.3.2.2), after the profiles and on each NOTIFY of
// the configuration subscription (clause 7.4.2.12). Its content (clause 7.4.2.7) goes to the status
// "location_configuration". The client acts on none of it: the rights of the rules (clause 7.4.2.1 item 5) are
// checked by the servers that receive the requests (TS 24.379 clauses 13.3.2.3 and 13.3.3.3, TS 24.283), and the
// location reporting configuration comes from the participating function (TS 24.379 clause 13.3.2) or the location
// management server (TS 24.545 clause 6.2.2). A document that cannot be read (404: deleted, clause 6.3.5) is no longer
// held; an unreachable CMS leaves the one read last.
void Client::read_location_configuration() {
  const auto path = location_configuration_document_path();
  Json state{{"document", path}, {"profile_uris", location_profile_uris_}};
  if (path != location_document_) {
    location_document_ = path;
    location_etag_.clear();
    location_user_config_.reset();
  }
  if (path.empty()) {
    if (!location_profile_uris_.empty()) event("location_configuration_unavailable", {{"reason", "no usable URI"}});
    status_["location_configuration"] = state;
    return;
  }
  try {
    const auto response = http_.request("GET", cms_xcap_root() + "/" + path, {}, {{"Authorization", bearer()}});
    state["status"] = response.status;
    if (response.status == 200) {
      event("document_retrieved", {{"resource", "/" + path}, {"bytes", response.body.size()}});
      const auto etag = response.headers.contains("etag") ? response.headers.at("etag") : std::string{};
      if (!location_etag_.empty() && etag != location_etag_) event("location_configuration_changed", {{"etag", etag}});
      location_etag_ = etag;
      try {
        location_user_config_ = client_rules::parse_location_user_config(response.body);
      } catch (const std::exception &error) {
        location_user_config_.reset();
        state["error"] = error.what();
      }
    } else {
      if (response.status == 404) {
        location_etag_.clear();
        location_user_config_.reset();
      }
      event("location_configuration_unavailable", {{"status", response.status}});
    }
  } catch (const std::exception &error) {
    state["status"] = 0;
    event("location_configuration_unavailable", {{"reason", error.what()}});
  }
  state["etag"] = location_etag_;
  state["valid"] = location_user_config_.has_value();
  if (location_user_config_) {
    const auto &config = *location_user_config_;
    state["domain"] = config.domain;
    state["mc_service_ids"] = config.service_ids;
    state["default_location_config_uri"] = config.default_config_uri;
    state["granted"] = config.granted;
    state["granted_to"] = config.granted_to;
    state["reporting_disabled"] = config.reporting_disabled;
  }
  status_["location_configuration"] = state;
}

//------------------------------------------------------------------------------
// TS 24.484 clause 8.3.1A on a NOTIFY of the configuration subscription (configuration_notified): the MCPTT user profile
// in use read again; its actions are taken when its entity tag changed. A profile the user selected that is gone (404)
// gives way to the one of the activation.
void Client::read_notified_profile() {
  HttpResponse response;
  try {
    response = http_.request("GET", cms_xcap_root() + "/" + profile_document_path(), {}, {{"Authorization", bearer()}});
  } catch (const std::exception &error) {
    return event("user_profile_unavailable", {{"service", "mcptt"}, {"reason", error.what()}});
  }
  if (!status_["configuration"].is_object()) status_["configuration"] = Json::object();
  if (response.status == 200) {
    event("document_retrieved", {{"resource", "/" + profile_document_path()}, {"bytes", response.body.size()}});
    const auto etag = response.headers.contains("etag") ? response.headers.at("etag") : std::string{};
    if (etag != status_["configuration"].value("etag", std::string{})) {
      if (status_["configuration"].contains("etag")) ++config_refreshes_;
      profile_actions_ = parse_profile_actions(response.body);
      take_profile_groups(response.body);
      profile_loaded_ = true;
      status_["configuration"]["etag"] = etag;
      event("configuration_refreshed", {{"etag", etag}, {"actions", profile_actions_.size()}});
    }
  } else if (response.status == 404 && selected_profile_index_) {
    // The profile the user selected was deleted: back to the one of the activation.
    event("user_profile_unavailable", {{"service", "mcptt"}, {"index", *selected_profile_index_}, {"status", 404}});
    selected_profile_index_.reset();
    schedule([this] {
      if (dialog_.empty()) select_profile_command("profile " + std::to_string(configured_profile_index()));
    });
  }
}

//------------------------------------------------------------------------------
// TS 24.484 clause 6.3.13.2.2 p2 2): the CMC "shall handle the SIP NOTIFY request according to IETF RFC 5875": the
// xcap-diff body (RFC 5875 section 4.6, RFC 5874 section 4) names the documents of the subscription that changed (the
// first NOTIFY of a subscription, and the one after a re-SUBSCRIBE, all of them: RFC 5875 section 4.7, the full
// state), and the subscriber retrieves those (TS 24.484 clause 6.3.3.2.2; test view TS 37.579-1 table 5.3.2.6.1-1
// steps 5, 7 and 9 after step 3, whose NOTIFY names the UE configuration, the user profile and the service
// configuration), not the others:
// - org.3gpp.mcptt.ue-init-config: the MCS UE initial configuration (read_initial_configuration);
// - org.3gpp.<service>.ue-config: that service's UE configuration (read_ue_configuration);
// - org.3gpp.mcptt.user-profile: the MCPTT user profile in use (read_notified_profile), org.3gpp.mcvideo.user-profile
//   and org.3gpp.mcdata.user-profile the MCVideo and MCData ones (the subscription does not name them);
// - org.3gpp.<service>.service-config: that service's service configuration (read_service_configurations);
// - org.3gpp.mcs.location-user-config: the location user configuration data document (read_location_configuration),
//   which is also read when a profile read now refers to another one.
// RFC 5874 section 4: a document whose "new-etag" is the entity tag of the document this client holds has not changed
// since it was read: not read again (the initial configuration, the UE configurations, the MCPTT user profile, the
// service configurations and the location document, whose entity tags the client keeps). One without "new-etag" was
// removed: read, and its 404 handled as each reader does (the MCPTT user profile the user selected: back to the one of
// the activation). A NOTIFY without an xcap-diff body, one that is not an xcap-diff document, or one that names no
// document of this subscription, has all of them read again. With identity hiding the selectors arrive decrypted
// (clause 6.3.13.2.2 p2 1), protect_incoming).
void Client::configuration_notified(const std::string &xcap_diff) {
  ++config_notifies_;
  const auto root = cms_xcap_root() + "/";
  std::vector<std::pair<client_rules::ConfigurationDocument, std::string>> named;
  const auto diff = client_rules::parse_xcap_diff(xcap_diff);
  if (diff)
    for (const auto &document : *diff)
      if (auto found = client_rules::configuration_document(document.sel, root); found.kind != "other")
        named.emplace_back(std::move(found), document.new_etag);
  Json read = Json::array(), unchanged = Json::array();
  if (named.empty()) {
    event("configuration_notify_read_all", {{"reason", xcap_diff.empty() ? "no xcap-diff body"
                                                       : !diff           ? "not an xcap-diff document"
                                                                         : "no document of the subscription named"}});
    read_initial_configuration();
    for (const auto &service : ue_configuration_services()) read_ue_configuration(service);
    read_notified_profile();
    read_service_configurations({"mcptt"});
    read_location_configuration();
    read.push_back("all");
  } else {
    const auto services = ue_configuration_services();
    const auto served = [&services](const std::string &service) {
      return std::find(services.begin(), services.end(), service) != services.end();
    };
    // RFC 5874 section 4: the document this client holds, at that path and with that entity tag.
    const auto held = [](const std::string &path, const std::string &own_path, const std::string &new_etag,
                         const std::string &own_etag) {
      return !new_etag.empty() && new_etag == own_etag && path == client_rules::percent_decode(own_path);
    };
    const auto etag_of = [this](const char *state) {
      return status_.value(state, Json::object()).value("etag", std::string{});
    };
    bool location = false;
    for (const auto &[document, new_etag] : named) {
      const auto &[kind, service, path] = document;
      bool same = false;
      if (kind == "initial") {
        same = held(path, initial_configuration_document_path(), new_etag, etag_of("ue_initial_configuration"));
        if (!same) read_initial_configuration();
      } else if (kind == "ue-config" && served(service)) {
        same = held(path, ue_configuration_document_path(service), new_etag,
                    etag_of(service == "mcptt" ? "ue_configuration" : (service + "_ue_configuration").c_str()));
        if (!same) read_ue_configuration(service);
      } else if (kind == "user-profile" && service == "mcptt") {
        same = held(path, profile_document_path(), new_etag, etag_of("configuration"));
        if (!same) read_notified_profile();
      } else if (kind == "user-profile" && served(service)) {
        try {
          service == "mcvideo" ? read_mcvideo_profile() : read_mcdata_profile();
        } catch (const std::exception &error) {
          event("user_profile_unavailable", {{"service", service}, {"reason", error.what()}});
        }
      } else if (kind == "service-config" && served(service)) {
        const auto own = service_configuration_etags_.find(service);
        same = own != service_configuration_etags_.end() &&
               held(path, service_configuration_path(service), new_etag, own->second);
        if (!same) read_service_configurations({service});
      } else if (kind == "location") {
        same = held(path, location_document_, new_etag, location_etag_) &&
               location_document_ == location_configuration_document_path();
        location = !same;
      } else {
        continue;
      }
      (same ? unchanged : read).push_back(path);
    }
    // TS 24.484 clause 7.4.1.1: a profile read now may refer to another location user configuration data document.
    if (location || location_configuration_document_path() != location_document_) read_location_configuration();
  }
  status_["configuration"]["notified"] = {{"read", read}, {"unchanged", unchanged}};
  event("configuration_notify_handled", {{"read", read}, {"unchanged", unchanged}});
  status_["configuration"]["notifies"] = config_notifies_;
  status_["configuration"]["refreshes"] = config_refreshes_;
  // The sign-in waiting for this document (start_authorization): its keys, then the service authorisation; a document
  // that could not be read fails this attempt (sign_in_failed: another one later).
  if (awaiting_mcptt_configuration_ && !protection_of("mcptt"))
    return sign_in_failed("the mcptt service configuration document could not be read");
  if (awaiting_mcptt_configuration_) {
    awaiting_mcptt_configuration_ = false;
    try {
      provision_for_protection();
    } catch (const std::exception &error) {
      return sign_in_failed(error.what());
    }
    if (registered_) authorize();
  }
  // A profile read now refers to a location user configuration data document the subscription does not name (the
  // first profile read on this NOTIFY, or one changed to another document): a subscription naming it follows.
  const auto subscribed = status_["configuration"].value("subscribed_documents", Json::array());
  if (const auto location = location_configuration_document_path();
      !location.empty() && std::find(subscribed.begin(), subscribed.end(), location) == subscribed.end())
    schedule([this] { follow_selected_profile(); });
}

//------------------------------------------------------------------------------
// TS 24.481 clause 6.3.13.2.1: the GMC handles the NOTIFY of a group document subscription by RFC 5875: the changed
// documents are read again.
std::optional<SipResponse> Client::group_document_notify(const SipMessage &message) {
  const auto found = group_doc_subscriptions_.find(message.dialog_id);
  if (found == group_doc_subscriptions_.end()) return std::nullopt;
  SipResponse response;
  response.status_code = 200;
  // TS 24.481 clause 6.3.13.2.1 / TS 24.484 clause 6.3.13.2.2: the NOTIFY is handled "according to IETF RFC 5875";
  // it is accepted by its subscription's dialog (RFC 6665 section 4.1.3) over the SA or TLS session the UE requires
  // (TS 24.229 clause 5.1.2A.2). No P-Asserted-Identity is checked: no text asks the notifier for one (TS 24.229
  // table A.63 item 17B: n/a for an AS acting as terminating UA) and nothing in the network inserts one.
  const auto body = message.parts.empty() ? message.body : message.parts.front().body;
  const auto attribute = [&](const std::string &element, const char *name) {
    const auto at = element.find(std::string(name) + "=\"");
    if (at == std::string::npos) return std::string{};
    const auto start = at + std::strlen(name) + 2;
    return element.substr(start, element.find('"', start) - start);
  };
  for (std::size_t at = body.find("<document"); at != std::string::npos; at = body.find("<document", at + 1)) {
    const auto element = body.substr(at, body.find("/>", at) - at);
    auto sel = attribute(element, "sel");
    // The group ID, percent-encoded as the last step of the selector (a bad escape is kept as it is).
    const auto group = client_rules::percent_decode(std::string_view(sel).substr(sel.rfind('/') + 1));
    auto &entry = group_documents_[group];
    if (!entry.is_object()) entry = Json::object();
    entry["notifications"] = entry.value("notifications", 0) + 1;
    auto etag = attribute(element, "new-etag");
    for (std::size_t quote; (quote = etag.find("&quot;")) != std::string::npos;) etag.replace(quote, 6, "\"");
    entry["etag"] = etag;
    entry["removed"] = entry["etag"].get<std::string>().empty();
    if (entry["removed"].get<bool>())
      schedule([this, group] { group_access_lost(group); });
    else {
      schedule([this, group] {
        // TS 24.481 clause 6.3.3.2.2: retrieve the changed group document.
        const auto response = http_.request("GET", groups_xcap() + "/global/byGroupID/" + xcap_segment(group), {},
                                            {{"Authorization", bearer()}});
        auto &document = group_documents_[group];
        document["fetch_status"] = response.status;
        if (response.status == 200) note_group_document(group, response.body); // TS 24.379 clause 10.1.1.2.1.1
        if (response.status == 200) group_access_given(group);
        // TS 33.180 clause 5.7.3: no member any more, or no such group.
        if (response.status == 403 || response.status == 404) group_access_lost(group);
        if (response.status == 200)
          event("document_retrieved",
                {{"resource", "/org.openmobilealliance.groups/global/byGroupID/" + xcap_segment(group)},
                 {"bytes", response.body.size()}});
        Json members = Json::array();
        for (std::size_t at = response.body.find("<entry"); at != std::string::npos;
             at = response.body.find("<entry", at + 1)) {
          const auto uri = response.body.find("uri=\"", at);
          if (uri != std::string::npos)
            members.push_back(response.body.substr(uri + 5, response.body.find('"', uri + 5) - uri - 5));
        }
        document["members"] = members;
        // TS 24.481 clause 6.3.14.3 with TS 24.380 clause 13.3.3 item 2. A): the temporary MCPTT group formed from
        // this group, whose GMK keys this group's calls once held (call_key_group_of).
        if (response.status == 200) {
          std::string temporary;
          try {
            const auto tgis = group_regrouped_tgis(response.body);
            if (!tgis.empty()) temporary = tgis.front();
          } catch (const std::exception &) {
          }
          const auto known = mcptt_temporary_of_.find(group);
          const bool changed = temporary.empty() ? known != mcptt_temporary_of_.end()
                                                 : known == mcptt_temporary_of_.end() || known->second != temporary;
          if (changed) {
            if (temporary.empty())
              mcptt_temporary_of_.erase(group);
            else
              mcptt_temporary_of_[group] = temporary;
            status_["temporary_groups"] = mcptt_temporary_of_;
            update_key_subscriptions();
          }
        }
        // TS 24.481 clause 6.3.14.3 and TS 33.180 clause 5.7: a temporary group formed from this group
        // (<on-network-regrouped>): its GMK is needed for MCData group communications on it
        if (response.status == 200 && mcdata_enabled()) {
          try {
            bool added = false;
            for (const auto &tgi : group_regrouped_tgis(response.body))
              added |= mcdata_temporary_groups_.insert(tgi).second;
            if (added) {
              status_["mcdata_temporary_groups"] = mcdata_temporary_groups_;
              update_key_subscriptions();
            }
          } catch (const std::exception &error) {
            event("group_document_unreadable", {{"group", group}, {"reason", error.what()}});
          }
        }
        // TS 24.481 clause 7.2.4.2: the text of <protect-floor-control-signalling> (whichever prefix or namespace
        // declaration), false when absent.
        std::string value;
        if (const auto name = response.body.find("protect-floor-control-signalling"); name != std::string::npos)
          if (const auto open = response.body.find('>', name); open != std::string::npos)
            value = response.body.substr(open + 1, response.body.find('<', open) - open - 1);
        document["protect_floor"] = value == "true" || value == "1";
      });
    }
  }
  if (get_header(message.headers, "Subscription-State").starts_with("terminated"))
    group_doc_subscriptions_.erase(found);
  event("group_document_notified", {{"documents", group_documents_.size()}});
  return response;
}

} // namespace mcx
