//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

// Unit tests of the settings the client applies from its MCPTT UE configuration document and from the service
// configuration documents (src/client/core/ue_configuration.cpp).
//
// Specifications: TS 24.484 V19.6.0 (Rel-19), TS 24.379 V19.7.0 (Rel-19).

#include "client_harness.hpp"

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
  return harness::finish("ue_configuration");
}
