//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

// The client applies the settings of its MCPTT UE configuration document (TS 24.484 clause 8.2) and the call values of
// the service configuration documents (clauses 8.4 and 9.4) that are the client's to keep.
//
// How each setting of the UE configuration takes effect (status "ue_configuration"):
//   - <Max-Simul-Call-N10>, <Max-Simul-Call-N4>: this client takes part in one call at a time and answers 486 (Busy
//     Here) to another, so it is within every limit (both are at least 1); the document does not raise its one call.
//   - <Max-Simul-Trans-N5>: at most that many talkers of a group call are received at once (TS 22.179 clause 5.5.2
//     R-5.5.2-006); the others stay in status "talkers", not "received".
//   - <group-priority-hierarchy>: a call on a group of a higher priority than the current group call's is reported to
//     the user, or with mcptt.group_priority_switch taken in its place. No 3GPP procedure says which: the default
//     leaves the current call alone.
//   - <IPv6Preferred>: concerns a UE that has both IPv4 and IPv6; this client has IPv4 only and uses it (item 2) b)).
// The MCVideo document (clause 9.2, status "mcvideo_ue_configuration"): this client has one MCVideo call at a time and
// receives one transmission of it, within every <Max-Simul-Call-Nc10>, <Max-Simul-Call-Nc4> and <Max-Simul-Trans-Nc5>;
// a call on a group of a higher priority than the current call's is reported, and the current one stays. The MCData
// document (clause 10.2, status "mcdata_ue_configuration") is read and shown: the client does not count its
// simultaneous transactions, and it presents messages in the order they arrive.
// The MCS UE initial configuration document (clause 7.2, status "ue_initial_configuration"): the client has its servers'
// addresses before it can read the document (the activation package carries the same document). It reads it once signed
// in and at each change. The floor timers T100, T101, T103, T104 and T132 apply to the next call, where the local
// configuration does not set them. Addresses that are not those in use are reported and taken at the next activation,
// as they belong to the sign-in and the keys in use. <IPv6-Required> is shown; this client has IPv4 only.
//
// Specifications: TS 24.484 V19.6.0 (Rel-19).

#include "client.hpp"

namespace mcx {

//------------------------------------------------------------------------------
// TS 24.484 clause 8.2.2.7: keep the settings of the UE configuration document; one that cannot be read changes
// nothing.
bool Client::take_ue_configuration(const std::string &document) {
  try {
    ue_settings_ = parse_ue_configuration(document);
  } catch (const std::exception &error) {
    event("ue_configuration_invalid", {{"reason", error.what()}});
    return false;
  }
  limit_talkers();
  talkers_status();
  return true;
}

//------------------------------------------------------------------------------
// TS 24.484 clauses 9.2.2.7 and 10.2.2.7: keep the settings of the MCVideo or MCData UE configuration document; one
// that cannot be read, or that is another service's, changes nothing.
bool Client::take_service_ue_configuration(const std::string &service, const std::string &document) {
  try {
    auto settings = parse_service_ue_configuration(document);
    if (settings.service != service) throw std::runtime_error("the document of another MC service");
    service_ue_settings_[service] = std::move(settings);
  } catch (const std::exception &error) {
    event("ue_configuration_invalid", {{"service", service}, {"reason", error.what()}});
    return false;
  }
  return true;
}

//------------------------------------------------------------------------------
// TS 24.484 clause 7.2.1.1: the MCS UE initial configuration document of this UE, users/sip:<MCSUEID>/<MCSUEID>.
std::string Client::initial_configuration_document_path() const {
  const auto &mcptt = cfg_.at("mcptt");
  const auto ue = mcptt.contains("ue_instance_id") ? mcptt.at("ue_instance_id").get<std::string>() : client_id();
  return "org.3gpp.mcptt.ue-init-config/users/" + xcap_segment("sip:" + ue) + "/" + xcap_segment(ue);
}

//------------------------------------------------------------------------------
// TS 24.484 clauses 6.3.3.2.2 and 7.2.1.1: retrieve the MCS UE initial configuration document. One that cannot be
// had or read changes nothing.
void Client::read_initial_configuration() {
  const auto path = "/" + initial_configuration_document_path();
  Json state{{"document", path.substr(1)}, {"status", 0}};
  try {
    const auto response = http_.request("GET", cms_xcap_root() + path, {}, {{"Authorization", bearer()}});
    state["status"] = response.status;
    if (response.status != 200) throw std::runtime_error("status " + std::to_string(response.status));
    state["etag"] = response.headers.contains("etag") ? response.headers.at("etag") : std::string{};
    initial_settings_ = parse_initial_configuration(response.body);
    event("document_retrieved", {{"resource", path}, {"bytes", response.body.size()}});
  } catch (const std::exception &error) {
    event("ue_initial_configuration_unavailable", {{"reason", error.what()}});
  }
  state["settings"] = initial_configuration_settings();
  const auto &differs = state["settings"]["other_addresses"];
  if (!differs.empty() && differs != status_.value("/ue_initial_configuration/settings/other_addresses"_json_pointer, Json()))
    event("ue_initial_configuration_addresses", {{"other_addresses", differs}});
  status_["ue_initial_configuration"] = state;
}

//------------------------------------------------------------------------------
// Status: the settings of the MCS UE initial configuration document, and "other_addresses": the addresses in it that are
// not those this client uses.
Json Client::initial_configuration_settings() const {
  Json differs = Json::object();
  const auto compare = [&](const char *element, const std::string &used) {
    const auto found = initial_settings_.addresses.find(element);
    if (found != initial_settings_.addresses.end() && !used.empty() && found->second != used) differs[element] = found->second;
  };
  compare("GMS-XCAP-root-URI", gms_xcap_root());
  compare("CMS-XCAP-root-URI", cms_xcap_root());
  const auto setting = [&](const char *section, const char *name) {
    return cfg_.value(section, Json::object()).value(name, std::string{});
  };
  compare("GMS-URI", setting("gms", "subscription_psi"));
  compare("kms", setting("security", "kms_uri"));
  Json out{{"domain", initial_settings_.domain},       {"timers", initial_settings_.timers},
           {"addresses", initial_settings_.addresses}, {"servers", initial_settings_.servers},
           {"ipv6_required", initial_settings_.ipv6_required}, {"other_addresses", differs}};
  if (initial_settings_.default_profile)
    out["default_user_profile"] = {{"user", initial_settings_.default_user}, {"index", *initial_settings_.default_profile}};
  return out;
}

//------------------------------------------------------------------------------
// Status: the settings in use.
Json Client::ue_configuration_settings() const {
  const auto limit = [](const std::optional<unsigned> &value) { return value ? Json(*value) : Json(nullptr); };
  return {{"max_private_calls", limit(ue_settings_.max_private_calls)},
          {"max_group_calls", limit(ue_settings_.max_group_calls)},
          {"max_transmissions", limit(ue_settings_.max_transmissions)},
          {"group_priorities", ue_settings_.group_priorities},
          {"ipv6_preferred", ue_settings_.ipv6_preferred},
          {"calls_at_once", 1},
          {"ip_version", 4}};
}

//------------------------------------------------------------------------------
// TS 24.484 clause 8.2.2.7 <Max-Simul-Trans-N5>: mark the talkers this client receives: those it receives already, then
// the others from the newest, so that an overriding talker is heard. With a limit of 1 in a dual floor the newest
// replaces the overridden one. The user's own transmission is not received and does not count.
void Client::limit_talkers() {
  const auto limit = ue_settings_.max_transmissions.value_or(0);
  const auto others = std::count_if(talkers_.begin(), talkers_.end(),
                                    [&](const Talker &talker) { return talker.ssrc != audio_ssrc_; });
  if (!limit || static_cast<std::size_t>(others) <= limit) {
    for (auto &talker : talkers_) talker.received = true;
    return;
  }
  const bool dual = status_.value("dual_floor", false);
  unsigned kept = 0;
  const auto keep = [&](Talker &talker) {
    talker.received = kept < limit;
    if (talker.received)
      ++kept;
    else {
      talker.codec.reset();
      talker.frames.clear();
    }
  };
  std::vector<Talker *> order;
  for (auto talker = talkers_.rbegin(); talker != talkers_.rend(); ++talker)
    if (talker->ssrc != audio_ssrc_) order.push_back(&*talker);
  if (!dual)
    std::stable_partition(order.begin(), order.end(), [](const Talker *talker) { return talker->codec != nullptr; });
  for (auto *talker : order) keep(*talker);
}

//------------------------------------------------------------------------------
// TS 24.484 clause 8.2.2.7 <group-priority-hierarchy>: an invitation to a call on an affiliated group while this
// client is in a group call. True when the new group has the higher priority and the current call was left for it
// (mcptt.group_priority_switch): not while the user talks or asks for the floor, nor out of an emergency or imminent
// peril call, which have their own priority (TS 24.379 clause 10.1.1.2.1.2).
bool Client::yield_to_priority_group(const SipMessage &message, const McpttInfo &info) {
  if (dialog_.empty() || message.dialog_id == dialog_ || !message.remote_media || info.request_uri != user() ||
      (info.session_type != "prearranged" && info.session_type != "chat") ||
      (call_type_ != "prearranged" && call_type_ != "chat" && call_type_ != "broadcast"))
    return false;
  const auto current = call_group_.empty() ? group() : call_group_;
  const auto &priorities = ue_settings_.group_priorities;
  const auto from = priorities.find(current), to = priorities.find(info.calling_group);
  if (from == priorities.end() || to == priorities.end() || to->second <= from->second ||
      !(info.calling_group == group() || monitored_affiliated(info.calling_group)))
    return false;
  const bool leave = cfg_.at("mcptt").value("group_priority_switch", false) && !talking_ && !requesting_ &&
                     !emergency_ && !imminent_ && !call_over_pre_session() &&
                     status_.value("call_state", "") == "active";
  event("higher_priority_group_call", {{"group", info.calling_group},
                                       {"priority", to->second},
                                       {"current_group", current},
                                       {"current_priority", from->second},
                                       {"taken", leave}});
  if (!leave) return false;
  const auto left = dialog_;
  sip_.bye(left);
  call_state(left, SipCallState::disconnected, 200);
  return true;
}

//------------------------------------------------------------------------------
// TS 24.484 clause 9.2.2.7 <group-priority-hierarchy>: an MCVideo group call this client is too busy to take: told to
// the user when its group has a higher priority than the current call's (true).
bool Client::note_priority_video_call(const std::string &from, const std::string &to) {
  const auto settings = service_ue_settings_.find("mcvideo");
  if (settings == service_ue_settings_.end()) return false;
  const auto list = settings->second.priorities.find("Prioritized-MCVIDEO-Group");
  if (list == settings->second.priorities.end()) return false;
  const auto current = list->second.find(from), offered = list->second.find(to);
  if (current == list->second.end() || offered == list->second.end()) return false;
  if (offered->second <= current->second) return false;
  event("mcvideo_higher_priority_group_call", {{"group", to},
                                               {"priority", offered->second},
                                               {"current_group", from},
                                               {"current_priority", current->second}});
  return true;
}

//------------------------------------------------------------------------------
// TS 24.379 clause 11.1.4.1 NOTE: "For private call without floor control, ending the private call is initiated only
// by the MCPTT client": this client ends it after the <max-duration-without-floor-control> of the MCPTT service
// configuration (TS 24.484 clause 8.4.2.7).
void Client::private_duration_tick(std::uint64_t now) {
  const bool counted = !dialog_.empty() && call_type_ == "private" && no_floor() && remote_ &&
                       status_.value("call_state", "") == "active";
  if (!counted) {
    private_call_since_ = 0;
    return;
  }
  if (!private_call_since_) private_call_since_ = now;
  const auto settings = service_calls_.find("mcptt");
  const auto limit =
      settings == service_calls_.end() ? 0 : settings->second.private_max_without_floor_ms.value_or(0);
  if (!limit || now - private_call_since_ < limit) return;
  private_call_since_ = 0;
  event("private_call_max_duration", {{"dialog", dialog_}, {"limit_ms", limit}});
  hangup_command();
}

} // namespace mcx
