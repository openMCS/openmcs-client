//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

// Unit tests of the settings the client applies from its MCPTT UE configuration document and from the service
// configuration documents (src/client/core/ue_configuration.cpp).
//
// Specifications: TS 24.484 V19.6.0 (Rel-19), TS 24.379 V19.7.0 (Rel-19), RFC 5874, RFC 5875.

#include "client_harness.hpp"
#include "test_crl.hpp"

#include <openssl/pem.h>
#include <openssl/ssl.h>
#include <openssl/x509v3.h>
#include <poll.h>
#include <unistd.h>

#include <arpa/inet.h>
#include <map>
#include <netinet/in.h>
#include <sys/socket.h>

namespace {

using harness::check;
using mcx::Client;
using mcx::McpttInfo;
using mcx::SipMessage;

const std::string alice = "sip:alice.mcptt@mcx.test";
const std::string operations = "sip:operations@mcx.test", fire = "sip:fire@mcx.test";

//------------------------------------------------------------------------------
// A UE configuration document (TS 24.484 clause 8.2.2.3) with the N5 given; fire has the higher priority.
std::string ue_document(const std::string &transmissions) {
  return "<mcptt-UE-configuration xmlns=\"urn:3gpp:mcptt:mcpttUEConfig:1.0\" domain=\"mcx.test\"><common><private-call>"
         "<Max-Simul-Call-N10>2</Max-Simul-Call-N10></private-call><MCPTT-Group-Call><Max-Simul-Call-N4>3"
         "</Max-Simul-Call-N4><Max-Simul-Trans-N5>" +
         transmissions +
         "</Max-Simul-Trans-N5><Prioritized-MCPTT-Group><MCPTT-Group-Priority><MCPTT-Group-ID>" + operations +
         "</MCPTT-Group-ID><group-priority-hierarchy>2</group-priority-hierarchy></MCPTT-Group-Priority>"
         "<MCPTT-Group-Priority><MCPTT-Group-ID>" +
         fire +
         "</MCPTT-Group-ID><group-priority-hierarchy>6</group-priority-hierarchy></MCPTT-Group-Priority>"
         "</Prioritized-MCPTT-Group></MCPTT-Group-Call></common><on-network><IPv6Preferred>true</IPv6Preferred>"
         "<Relay-Service>false</Relay-Service></on-network></mcptt-UE-configuration>";
}

//------------------------------------------------------------------------------
// A CMS stand-in (HTTPS on the loopback, cms.test:8443): the documents it serves by path, with their entity tags (none
// found: 404), and the paths of the GETs it received.
struct CmsStandIn {
  struct Document {
    std::string etag, body;
  };

  std::string ca_file, crl_file;
  int port = 0;

  CmsStandIn() {
    const auto dir = std::filesystem::temp_directory_path() / ("mcx-cms-" + std::to_string(getpid()));
    std::filesystem::create_directories(dir);
    ca_file = (dir / "cms.crt").string();
    crl_file = (dir / "cms.crl").string();
    key_ = EVP_EC_gen("P-256");
    cert_ = X509_new();
    X509_set_version(cert_, 2);
    ASN1_INTEGER_set(X509_get_serialNumber(cert_), 1);
    X509_gmtime_adj(X509_getm_notBefore(cert_), -3600);
    X509_gmtime_adj(X509_getm_notAfter(cert_), 86400);
    X509_set_pubkey(cert_, key_);
    auto *name = X509_get_subject_name(cert_);
    X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_ASC, reinterpret_cast<const unsigned char *>("cms.test"), -1, -1,
                               0);
    X509_set_issuer_name(cert_, name);
    X509V3_CTX v3;
    X509V3_set_ctx_nodb(&v3);
    X509V3_set_ctx(&v3, cert_, cert_, nullptr, nullptr, 0);
    for (const auto &[nid, value] :
         {std::pair{NID_basic_constraints, "critical,CA:TRUE"}, std::pair{NID_subject_alt_name, "DNS:cms.test"},
          std::pair{NID_key_usage, test_crl::key_usage},
          std::pair{NID_crl_distribution_points, test_crl::distribution_point}}) {
      auto *extension = X509V3_EXT_conf_nid(nullptr, &v3, nid, value);
      X509_add_ext(cert_, extension, -1);
      X509_EXTENSION_free(extension);
    }
    X509_sign(cert_, key_, EVP_sha256());
    auto *file = std::fopen(ca_file.c_str(), "w");
    PEM_write_X509(file, cert_);
    std::fclose(file);
    test_crl::write(crl_file, cert_, key_);
    ctx_ = SSL_CTX_new(TLS_server_method());
    SSL_CTX_use_certificate(ctx_, cert_);
    SSL_CTX_use_PrivateKey(ctx_, key_);
    fd_ = socket(AF_INET, SOCK_STREAM, 0);
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    bind(fd_, reinterpret_cast<sockaddr *>(&address), sizeof(address));
    socklen_t length = sizeof(address);
    getsockname(fd_, reinterpret_cast<sockaddr *>(&address), &length);
    port = ntohs(address.sin_port);
    listen(fd_, 8);
    thread_ = std::thread([this] { serve(); });
  }

  ~CmsStandIn() {
    stop_ = true;
    thread_.join();
    close(fd_);
    SSL_CTX_free(ctx_);
    X509_free(cert_);
    EVP_PKEY_free(key_);
  }

  void put(const std::string &path, std::string etag, std::string body) {
    std::lock_guard lock(mutex_);
    documents_[path] = {std::move(etag), std::move(body)};
  }

  void remove(const std::string &path) {
    std::lock_guard lock(mutex_);
    documents_.erase(path);
  }

  // The paths of the GETs received since the last call.
  std::vector<std::string> gets() {
    std::lock_guard lock(mutex_);
    return std::exchange(gets_, {});
  }

private:
  EVP_PKEY *key_ = nullptr;
  X509 *cert_ = nullptr;
  SSL_CTX *ctx_ = nullptr;
  int fd_ = -1;
  std::atomic<bool> stop_{false};
  std::thread thread_;
  std::mutex mutex_;
  std::map<std::string, Document> documents_;
  std::vector<std::string> gets_;

  void serve() {
    while (!stop_) {
      pollfd ready{fd_, POLLIN, 0};
      if (poll(&ready, 1, 50) <= 0) continue;
      const int connection = accept(fd_, nullptr, nullptr);
      if (connection < 0) continue;
      auto *ssl = SSL_new(ctx_);
      SSL_set_fd(ssl, connection);
      if (SSL_accept(ssl) == 1) {
        char buffer[4096];
        std::string text;
        while (text.find("\r\n\r\n") == std::string::npos) {
          const int n = SSL_read(ssl, buffer, sizeof(buffer));
          if (n <= 0) break;
          text.append(buffer, static_cast<std::size_t>(n));
        }
        const auto start = text.find(' ') + 1;
        const auto path = mcx::client_rules::percent_decode(text.substr(start, text.find(' ', start) - start));
        std::string reply = "HTTP/1.1 404 Not Found\r\nConnection: close\r\nContent-Length: 0\r\n\r\n";
        {
          std::lock_guard lock(mutex_);
          gets_.push_back(path);
          if (const auto found = documents_.find(path); found != documents_.end())
            reply = "HTTP/1.1 200 OK\r\nContent-Type: application/xml\r\nETag: " + found->second.etag +
                    "\r\nConnection: close\r\nContent-Length: " + std::to_string(found->second.body.size()) +
                    "\r\n\r\n" + found->second.body;
        }
        SSL_write(ssl, reply.data(), static_cast<int>(reply.size()));
      }
      SSL_shutdown(ssl);
      SSL_free(ssl);
      close(connection);
    }
  }
};

CmsStandIn &cms() {
  static CmsStandIn instance;
  return instance;
}

//------------------------------------------------------------------------------
// Helper: the client, authorised and affiliated, in an active call of the type given.
std::unique_ptr<Client> in_call(const std::string &type, bool switch_calls = false) {
  auto c = harness::client([switch_calls](mcx::Json &cfg) {
    cfg["server_address"] = "127.0.0.1";
    cfg["mcptt"]["group_priority_switch"] = switch_calls;
    cfg["mcptt"]["allowed_groups"] = {operations, fire};
  });
  c->authorized_ = c->affiliated_ = c->registered_ = true;
  c->expires_ = std::time(nullptr) + 3600;
  c->dialog_ = "fake-dialog-in";
  c->call_type_ = type;
  c->remote_ = c->local_;
  c->status_["call_state"] = "active";
  return c;
}

//------------------------------------------------------------------------------
// TS 24.484 clause 8.2.2.7: the settings are read and shown; a document that is not one changes nothing.
void document_read() {
  auto c = in_call("prearranged");
  check(c->take_ue_configuration(ue_document("5")), "the document is taken");
  const auto settings = c->ue_configuration_settings();
  check(settings.at("max_private_calls") == 2 && settings.at("max_group_calls") == 3 &&
            settings.at("max_transmissions") == 5 && settings.at("ipv6_preferred") == true &&
            settings.at("group_priorities").at(fire) == 6,
        "N10, N4, N5, IPv6Preferred and the group priorities");
  check(!c->take_ue_configuration("<other/>") && c->ue_settings_.max_transmissions == 5u,
        "another document changes nothing");
  check(!c->take_ue_configuration(ue_document("0")), "a limit of 0 is not a positiveInteger");
}

//------------------------------------------------------------------------------
// TS 24.484 clauses 7.2.1.1 and 7.2.2.7: the URI of the MCS UE initial configuration document; its floor timers apply
// where the configuration sets none; addresses other than those in use are shown.
void initial_document() {
  auto c = in_call("prearranged");
  c->cfg_["mcptt"]["ue_instance_id"] = "urn:uuid:1";
  check(c->initial_configuration_document_path() ==
            "org.3gpp.mcptt.ue-init-config/users/" + mcx::xcap_segment("sip:urn:uuid:1") + "/" +
                mcx::xcap_segment("urn:uuid:1"),
        "the URI of the initial configuration");
  c->cfg_["mcptt"]["floor_release_retry_ms"] = 700;
  c->initial_settings_.timers = {{"T100", 3}, {"T101", 5}, {"T103", 0}, {"T104", 0}, {"T132", 9}};
  const auto options = c->participant_timer_options();
  check(options.release_retry_ms == 700 && options.request_retry_ms == 5000 && options.media_idle_ms == 0 &&
            options.queue_retry_ms == 1000 && options.queued_grant_action_ms == 9000,
        "the timers of the document, the configuration first");
  c->cfg_["endpoints"] = {{"gms", "https://gms/xcap-root"}, {"cms", "https://cms/xcap-root"}};
  c->initial_settings_.addresses = {{"CMS-XCAP-root-URI", "https://elsewhere/xcap-root"},
                                    {"GMS-XCAP-root-URI", c->gms_xcap_root()}};
  check(c->initial_configuration_settings().at("other_addresses") ==
            mcx::Json{{"CMS-XCAP-root-URI", "https://elsewhere/xcap-root"}},
        "the addresses that are not in use");
}

//------------------------------------------------------------------------------
// TS 24.484 clauses 9.2.1A, 9.2.2.7 and 10.2.1A: the MCVideo document of this UE is read and kept apart; one of another
// service changes nothing; a busy client reports a call on a group of a higher priority.
void service_documents() {
  auto c = in_call("prearranged");
  const auto entry = [](const std::string &group, const std::string &priority) {
    return "<MCVIDEO-Group-Priority><MCVIDEO-Group-ID>" + group + "</MCVIDEO-Group-ID><group-priority-hierarchy>" +
           priority + "</group-priority-hierarchy></MCVIDEO-Group-Priority>";
  };
  const std::string video =
      "<mcvideo-UE-configuration xmlns=\"urn:3gpp:mcvideo:mcvideoUEConfig:1.0\" domain=\"mcx.test\"><common>"
      "<MCVIDEO-Private-Call><Max-Simul-Call-Nc10>2</Max-Simul-Call-Nc10></MCVIDEO-Private-Call><MCVIDEO-Group-Call>"
      "<Max-Simul-Call-Nc4>3</Max-Simul-Call-Nc4><Max-Simul-Trans-Nc5>4</Max-Simul-Trans-Nc5>"
      "<Prioritized-MCVIDEO-Group>" + entry(operations, "2") + entry(fire, "6") +
      "</Prioritized-MCVIDEO-Group></MCVIDEO-Group-Call></common><on-network><IPv6Preferred>false</IPv6Preferred>"
      "<Relay-Service>false</Relay-Service></on-network></mcvideo-UE-configuration>";
  check(c->take_service_ue_configuration("mcvideo", video) &&
            c->service_ue_settings_.at("mcvideo").limits.at("Max-Simul-Trans-Nc5") == 4,
        "the MCVideo document is taken");
  check(!c->take_service_ue_configuration("mcdata", video) && !c->service_ue_settings_.contains("mcdata"),
        "the document of another service is not");
  check(!c->note_priority_video_call(fire, operations), "a lower priority is not reported");
  check(c->note_priority_video_call(operations, fire), "a higher one is");
}

//------------------------------------------------------------------------------
// <Max-Simul-Trans-N5>: the talkers received at once; the ones received already go on, a place that becomes free is
// taken, and in a dual floor the overriding talker is the one heard.
void transmissions_limited() {
  auto c = in_call("prearranged");
  const auto talk = [&](std::uint32_t ssrc, bool decoded) {
    Client::Talker talker;
    talker.user = "sip:user" + std::to_string(ssrc) + "@mcx.test";
    talker.ssrc = ssrc;
    if (decoded) talker.codec = std::make_unique<mcx::AmrWbCodec>();
    c->talkers_.push_back(std::move(talker));
  };
  const auto received = [&] {
    std::set<std::uint32_t> out;
    for (const auto &talker : c->talkers_)
      if (talker.received) out.insert(talker.ssrc);
    return out;
  };
  using Set = std::set<std::uint32_t>;
  c->audio_ssrc_ = 99;
  talk(1, true);
  talk(2, false);
  talk(3, false);
  c->limit_talkers();
  check(received() == Set{1, 2, 3}, "no document: every talker is received");
  c->take_ue_configuration(ue_document("2"));
  check(received() == Set{1, 3}, "N5 2: the talker already received and the newest");
  c->talkers_.erase(c->talkers_.begin());
  c->limit_talkers();
  check(received() == Set{2, 3}, "a free place is taken");
  talk(99, false);
  c->limit_talkers();
  check(received() == Set{2, 3, 99}, "the user's own transmission does not count");
  c->talkers_.clear();
  talk(1, true);
  talk(2, false);
  c->status_["dual_floor"] = true;
  c->take_ue_configuration(ue_document("1"));
  check(received() == Set{2} && !c->talkers_[0].codec, "N5 1 in a dual floor: the overriding talker");
}

//------------------------------------------------------------------------------
// <group-priority-hierarchy>: a call on a group of a higher priority is taken in place of the current one only with
// mcptt.group_priority_switch, and not out of a transmission or an emergency call, or for a lower priority.
void group_priority() {
  const auto yields = [](bool switch_calls, const std::string &current, const std::string &invited, auto adjust) {
    auto c = in_call("prearranged", switch_calls);
    c->take_ue_configuration(ue_document("5"));
    c->monitored_groups_ = {fire};
    c->affiliation_statuses_ = {{operations, "affiliated"}, {fire, "affiliated"}};
    if (current != operations) c->call_group_ = current;
    adjust(*c);
    McpttInfo info;
    info.session_type = "prearranged";
    info.request_uri = alice;
    info.calling_group = invited;
    SipMessage message;
    message.dialog_id = "fake-dialog-2";
    message.remote_media = c->local_;
    const bool left = c->yield_to_priority_group(message, info);
    check(left == c->dialog_.empty(), "the current call ends exactly when it is left");
    return left;
  };
  const auto same = [](Client &) {};
  check(yields(true, operations, fire, same), "the higher priority group's call is taken");
  check(!yields(false, operations, fire, same), "the default only tells the user");
  check(!yields(true, fire, operations, same), "not for a lower priority");
  check(!yields(true, operations, fire, [](Client &c) { c.talking_ = true; }), "not while the user talks");
  check(!yields(true, operations, fire, [](Client &c) { c.emergency_ = true; }), "not out of an emergency call");
}

//------------------------------------------------------------------------------
// TS 24.379 clause 11.1.4.1 NOTE with TS 24.484 clause 8.4.2.7: the client ends a private call without floor control
// after <max-duration-without-floor-control>; one with floor control is the server's to end.
void private_duration() {
  for (const bool floor : {false, true}) {
    auto c = in_call("private");
    c->local_.control = floor ? mcx::MediaControl::floor : mcx::MediaControl::none;
    c->service_calls_["mcptt"].private_max_without_floor_ms = 5000;
    c->private_duration_tick(1000);
    c->private_duration_tick(5999);
    check(mcx::fake_sip::sent().empty(), "before the limit");
    c->private_duration_tick(6000);
    check(mcx::fake_sip::sent().empty() == floor, "at the limit only the call without floor control ends");
  }
}

//------------------------------------------------------------------------------
// TS 24.484 clause 6.3.13.2.2 p3: another user profile in use modifies the list of documents of the configuration
// subscription: a re-SUBSCRIBE in its dialog (not an end and a new initial SUBSCRIBE), b) 1) with an
// application/resource-lists+xml body of one relative <entry> per document, the selected profile's document among
// them. A re-SUBSCRIBE answered with a code that ends the subscription (RFC 6665 section 4.1.2.2: 481) leaves no
// dialog: a new initial SUBSCRIBE follows; another refusal ends the old one (Expires 0) before the new one.
void resubscription() {
  const auto subscribes = [](bool in_dialog) {
    std::vector<const mcx::fake_sip::Sent *> found;
    for (const auto &sent : mcx::fake_sip::sent())
      if (sent.method == "SUBSCRIBE" && sent.target.empty() == in_dialog) found.push_back(&sent);
    return found;
  };
  const auto run = [](Client &c) {
    auto tasks = std::move(c.pending_);
    for (auto &task : tasks) task();
  };
  auto c = harness::client();
  c->subscribe_configuration();
  const auto dialog = c->config_subscription_;
  harness::answer_last("SUBSCRIBE", harness::response(200, {{"Expires", "3600"}}));
  c->profile_index_ = 2;
  c->follow_selected_profile();
  const auto in_dialog = subscribes(true);
  const auto *re = in_dialog.empty() ? nullptr : in_dialog.back();
  const auto entries = re ? mcx::parse_xcap_resource_list(re->body) : std::vector<std::string>{};
  check(subscribes(false).size() == 1 && in_dialog.size() == 1 && re->dialog == dialog &&
            re->content_type == "application/resource-lists+xml" &&
            std::string(mcx::get_header(re->headers, "Expires")) != "0" &&
            std::string(mcx::get_header(re->headers, "Event")) == "xcap-diff",
        "6.3.13.2.2 p3: a re-SUBSCRIBE in the dialog of the subscription, not an end and a new initial SUBSCRIBE");
  check(std::find(entries.begin(), entries.end(),
                  "org.3gpp.mcptt.user-profile/users/" + alice + "/mcptt-user-profile-2.xml") != entries.end() &&
            std::none_of(
                entries.begin(), entries.end(),
                [](const std::string &entry) { return entry.find("mcptt-user-profile-1") != std::string::npos; }) &&
            std::all_of(entries.begin(), entries.end(), [](const std::string &entry) { return entry.front() != '/'; }),
        "p3 b) 1): the modified list, one relative <entry> per document, the selected profile's");
  harness::answer_last("SUBSCRIBE", harness::response(200, {{"Expires", "3600"}}));
  run(*c);
  check(c->config_subscription_ == dialog && c->config_expires_at_ > 0, "p3: the subscription goes on in its dialog");

  // 481: no subscription in that dialog any more; a new initial SUBSCRIBE names the list.
  c->follow_selected_profile();
  harness::answer_last("SUBSCRIBE", harness::response(481));
  run(*c);
  const auto initial = subscribes(false);
  check(initial.size() == 2 && c->config_subscription_ == initial.back()->dialog && c->config_subscription_ != dialog,
        "RFC 6665 4.1.2.2: a re-SUBSCRIBE answered 481 leaves a new initial SUBSCRIBE");
  // 500: the old subscription still stands with the old list: ended (Expires 0), then a new initial SUBSCRIBE.
  harness::answer_last("SUBSCRIBE", harness::response(200, {{"Expires", "3600"}}));
  const auto second = c->config_subscription_;
  c->follow_selected_profile();
  harness::answer_last("SUBSCRIBE", harness::response(500));
  run(*c);
  const auto *ended = mcx::fake_sip::last("SUBSCRIBE");
  check(subscribes(false).size() == 3 && c->ending_subscriptions_.contains(second) &&
            std::any_of(mcx::fake_sip::sent().begin(), mcx::fake_sip::sent().end(),
                        [&second](const mcx::fake_sip::Sent &sent) {
                          return sent.dialog == second && mcx::get_header(sent.headers, "Expires") == "0";
                        }) &&
            ended && !ended->target.empty(),
        "RFC 6665 4.1.2.2: another refusal: the old subscription ended, a new initial SUBSCRIBE");
}

//------------------------------------------------------------------------------
// TS 24.581 clause 11.1.1 with TS 24.484 clause 9.4.2.7: T100 to T104 of the service configuration; the client's own
// configuration overrides them.
void transmission_timers() {
  auto c = harness::client();
  c->cfg_["mcvideo"] = {{"transmission_timers", {{"t101", 700}}}};
  check(c->mcvideo_timer_options().t100_request_ms == 1000, "T100 without a document");
  c->service_calls_["mcvideo"].transmission_timers = {{"t2", 1}, {"t100", 3000}, {"t101", 4000}};
  const auto options = c->mcvideo_timer_options();
  check(options.t100_request_ms == 3000 && options.t101_end_request_ms == 700 && options.t102_queue_position_ms == 1000,
        "T100 of the document, T101 of the configuration, T102 the default");
}

//------------------------------------------------------------------------------
// TS 24.484 clause 6.3.13.2.2 p2 2): the NOTIFY of the configuration subscription handled "according to IETF RFC 5875":
// the documents its xcap-diff body names (RFC 5874 section 4) are read again, not the others; one whose "new-etag" is
// the entity tag the client holds is not; one removed (no "new-etag"): read, and the user profile the user selected
// gone (404) gives way to the activation's. A body that is not an xcap-diff document, or one that names no document of
// the subscription, has all of them read (TS 37.579-1 table 5.3.2.6.1-1 steps 5, 7 and 9).
void notified_documents() {
  auto &server = cms();
  auto c = harness::client([&server](mcx::Json &cfg) {
    cfg["endpoints"] = {{"gms", "https://cms.test:8443/xcap-root"}, {"cms", "https://cms.test:8443/xcap-root"}};
    cfg["tls"]["ca_file"] = server.ca_file;
    cfg["tls"]["crl_file"] = server.crl_file;
    cfg["address_map"] = mcx::HttpAddressMap{{"cms.test:8443", "127.0.0.1:" + std::to_string(server.port)}};
  });
  c->token_ = "token";
  c->expires_ = std::time(nullptr) + 3600;
  const std::string root = "/xcap-root/";
  const auto profile = [](unsigned index) {
    return "org.3gpp.mcptt.user-profile/users/" + alice + "/mcptt-user-profile-" + std::to_string(index) + ".xml";
  };
  const std::string service = "org.3gpp.mcptt.service-config/global/service-config.xml";
  const auto ue = mcx::client_rules::percent_decode(c->ue_configuration_document_path());
  const auto initial = mcx::client_rules::percent_decode(c->initial_configuration_document_path());
  for (unsigned index : {1u, 2u})
    server.put(root + profile(index), "\"p" + std::to_string(index) + "\"",
               "<mcptt-user-profile xmlns=\"urn:3gpp:mcptt:user-profile:1.0\" XUI-URI=\"" + alice +
                   "\" user-profile-index=\"" + std::to_string(index) + "\"/>");
  // A service configuration without <on-network>; the same text with another entity tag stands for a changed one.
  const std::string service_document = "<service-configuration-info xmlns=\"urn:3gpp:ns:mcpttServiceConfig:1.0\">"
                                       "<service-configuration-params/></service-configuration-info>";
  server.put(root + service, "\"s1\"", service_document);
  server.put(root + ue, "\"u1\"", ue_document("2"));
  server.put(root + initial, "\"i1\"", "<mcptt-UE-initial-configuration/>");
  const auto diff = [](const std::vector<std::string> &documents) {
    std::string body =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><xcap-diff xmlns=\"urn:ietf:params:xml:ns:xcap-diff\" "
        "xcap-root=\"https://cms.test:8443/xcap-root/\">";
    for (const auto &document : documents) body += document;
    return body + "</xcap-diff>";
  };
  const auto read = [&](const std::string &body) {
    server.gets();
    c->configuration_notified(body);
    auto gets = server.gets();
    for (auto &path : gets) path = path.substr(root.size());
    std::sort(gets.begin(), gets.end());
    return gets;
  };
  using Paths = std::vector<std::string>;

  // The first NOTIFY: the full state. Every document named is read; none is held yet.
  const auto all = Paths{initial, ue, profile(1), service};
  auto sorted = all;
  std::sort(sorted.begin(), sorted.end());
  std::vector<std::string> full;
  for (const auto &path : all) full.push_back("<document sel=\"" + path + "\" new-etag=\"&quot;x&quot;\"/>");
  check(read(diff(full)) == sorted && c->config_notifies_ == 1 && c->status_["configuration"]["etag"] == "\"p1\"",
        "RFC 5875: the documents of the full state read");
  check(c->service_configuration_etags_["mcptt"] == "\"s1\"", "the service configuration's entity tag held");
  // Only the service configuration changed: it alone is read, not the user profile nor the UE configurations.
  server.put(root + service, "\"s2\"", service_document);
  check(read(diff({"<document sel=\"" + service +
                   "\" previous-etag=\"&quot;s1&quot;\" new-etag=\"&quot;s2&quot;\"/>"})) == Paths{service} &&
            c->service_configuration_etags_["mcptt"] == "\"s2\"" && c->protection_of("mcptt"),
        "6.3.13.2.2 p2 2): a NOTIFY naming the changed service configuration: only it is read");
  // RFC 5874: the entity tags the client holds: not read again; another one: read.
  check(read(diff({"<document sel=\"" + profile(1) + "\" new-etag=\"&quot;p1&quot;\"/>",
                   "<document sel=\"" + ue + "\" new-etag=\"&quot;u1&quot;\"/>",
                   "<document sel=\"" + service + "\" new-etag=\"&quot;s2&quot;\"/>"})) == Paths{} &&
            c->status_["configuration"]["notified"]["unchanged"].size() == 3,
        "RFC 5874: the documents named with the entity tags the client holds are not read again");
  check(read(diff({"<x:document xmlns:x=\"urn:ietf:params:xml:ns:xcap-diff\" sel=\"" + profile(1) +
                   "\" previous-etag=\"&quot;p1&quot;\" new-etag=\"&quot;p9&quot;\"/>"})) == Paths{profile(1)},
        "RFC 5874: a changed entity tag: read");
  // The selected profile removed (a "previous-etag" and no "new-etag"): read, 404, back to the activation's.
  c->profile_index_ = 2;
  c->selected_profile_index_ = 2;
  c->status_["configuration"]["etag"] = "\"p2\"";
  server.remove(root + profile(2));
  c->pending_.clear();
  check(read(diff({"<document sel=\"" + profile(2) + "\" previous-etag=\"&quot;p2&quot;\"/>"})) == Paths{profile(2)} &&
            !c->selected_profile_index_ && !c->pending_.empty(),
        "a removed user profile: read, and the selected one gone gives way to the activation's");
  c->pending_.clear();
  c->profile_index_ = 1;
  // No xcap-diff body, one that is not an xcap-diff document, or one that names no document of the subscription: all read.
  for (const auto &body :
       {std::string{}, std::string("<other/>"), diff({}),
        diff({"<document sel=\"org.openmobilealliance.groups/global/byGroupID/x\" new-etag=\"1\"/>"})})
    check(read(body) == sorted, "a NOTIFY naming no document of the subscription: all of them read");
  check(c->config_notifies_ == 9, "each NOTIFY counted");
}

} // namespace

int main() {
  document_read();
  initial_document();
  service_documents();
  transmissions_limited();
  group_priority();
  private_duration();
  transmission_timers();
  resubscription();
  notified_documents();
  return harness::finish("ue_configuration");
}
