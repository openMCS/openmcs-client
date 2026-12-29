//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

// Migration of the user to a partner system and the way back (commands "migrate <domain>" and "return"): the partner
// IdMS's tokens without a password, the client's configuration in the partner system, the registration for migration
// service authorisation, and the deauthorisation. The user migrates with MCPTT, MCVideo and MCData at once, or without MCVideo
// or MCData when that service is not permitted. While away the user has the message store of the partner system (TS 23.282
// clause 7.13.6.2).
//
// Specifications: TS 24.379 V19.7.0 (Rel-19), TS 24.281 V19.6.0 (Rel-19), TS 24.282 V19.7.0 (Rel-19), TS 23.282 V19.10.0
// (Rel-19), TS 24.484 V19.7.0 (Rel-19), TS 33.180 V19.4.0 (Rel-19), TS 23.280 V19.10.1 (Rel-19).

#include "client.hpp"

namespace mcx {

// A client asks for the user's other user profiles by their index (TS 24.484 clause 8.3.1A): no document lists them.
static constexpr unsigned last_profile_index_asked = 8;

//------------------------------------------------------------------------------
// Helper: the partner systems of a service's user profile (TS 24.484 <MigratablePartnerMCPTTSystemInfo>,
// <MigratablePartnerMCVideoSystemInfo> and <MigratablePartnerMCDataSystemInfo>); a profile that cannot be read for them leaves none.
void Client::take_migratable_partners(const std::string &profile, const std::string &service) {
  auto &partners = service == "mcvideo" ? mcvideo_migratable_ : service == "mcdata" ? mcdata_migratable_ : migratable_;
  try {
    partners = parse_migratable_partners(profile);
  } catch (const std::exception &error) {
    partners.clear();
    event("profile_warning", {{"service", service}, {"reason", std::string("migratable partner systems: ") + error.what()}});
  }
  auto domains = Json::array();
  for (const auto &partner : partners) domains.push_back(partner.domain);
  status_[service == "mcptt" ? "migratable_systems" : service + "_migratable_systems"] = std::move(domains);
  if (service == "mcptt") {
    choice_systems();
    show_migration_choice();
  }
}

//------------------------------------------------------------------------------
// The configuration of this client in a partner system: the addresses of its UE initial configuration (TS 24.484 clause
// 7.2.2.7), the user's identities there from the ID token, and what no document gives (the SIP core's address, the SIP
// credential, the certificates) from partners.<domain>, a JSON merge patch (RFC 7396). The user's own configuration is
// kept in it for the return, with the refresh token instead of a new sign-in. MCVideo and MCData are in it when the
// service's user profile permits this partner and the user has an ID of the service there; else migration.without_mcvideo
// or migration.without_mcdata is the reason. The addresses of the partner's message store and notification server are in no
// document either (<MessageStoreHostname> of the MCData user profile has no path): partners.<domain> has them; the content
// server is in the MCData user profile the partner system gives the user.
Json Client::partner_configuration(const MigratablePartner &partner, const Json &tokens) const {
  auto home = cfg_;
  if (!refresh_token_.empty()) home["oauth"]["session"] = {{"refresh_token", refresh_token_}, {"nonce", auth_nonce_}};
  auto next = cfg_;
  for (const auto *name : {"partners", "endpoints", "gms", "address_map"}) next.erase(name);
  const auto &claims = tokens.at("claims");
  const auto &addresses = partner.configuration.addresses;
  const auto root = [&addresses](const char *name) { return addresses.at(name); };
  next["oauth"] = {{"issuer", partner.issuer},
                   {"client_id", partner.client_id},
                   {"redirect_uri", cfg_.at("oauth").at("redirect_uri")},
                   {"session", tokens}};
  next["sip"]["identity"] = claims.at("sip_uri");
  next["mcptt"]["user_id"] = claims.at("mcptt_id");
  if (claims.contains("client_id")) next["mcptt"]["client_id"] = claims.at("client_id");
  next["mcptt"]["service_uri"] = partner.configuration.servers.at("mcptt");
  next["mcptt"].erase("profile_index");
  next["mcptt"]["group_from_profile"] = true;
  next["mcptt"]["migration"] = {{"domain", partner.domain}, {"primary_id", user()}, {"profile_index", profile_index_}};
  const auto with = [&](const std::string &name, const char *shown, const std::vector<MigratablePartner> &permitted,
                        const std::string &own_id, unsigned profile_index) {
    const auto found = std::ranges::find(permitted, partner.domain, &MigratablePartner::domain);
    std::string missing;
    if (found == permitted.end() || !found->configuration.servers.contains(name))
      missing = std::string("the ") + shown + " user profile does not allow it";
    else if (claims.value(name + "_id", "").empty())
      missing = std::string("no ") + shown + " ID in the partner system";
    if (!missing.empty()) {
      next.erase(name);
      next["mcptt"]["migration"]["without_" + name] = missing;
      return;
    }
    auto &service = next[name];
    service["migration"] = {{"primary_id", own_id}, {"profile_index", profile_index}};
    service["user_id"] = claims.at(name + "_id");
    service["service_uri"] = found->configuration.servers.at(name);
    service["group_from_profile"] = true;
    service["group_id"] = "";
    service.erase("pre_established_uri");
  };
  if (mcvideo_enabled())
    with("mcvideo", "MCVideo", mcvideo_migratable_, mcvideo_user(), mcvideo_profile_index_.value_or(configured_profile_index()));
  if (mcdata_enabled())
    with("mcdata", "MCData", mcdata_migratable_, mcdata_user(), mcdata_profile_index_.value_or(configured_profile_index()));
  next["endpoints"] = {{"cms", root("CMS-XCAP-root-URI")}, {"gms", root("GMS-XCAP-root-URI")}};
  next["gms"]["subscription_psi"] = root("GMS-URI");
  if (next.contains("security")) {
    next["security"]["kms_uri"] = root("kms");
    next["security"]["gms_uri"] = root("gms") + "/org.openmobilealliance.groups";
  }
  if (next.contains("http")) next["http"].erase("proxy");
  if (!root("http-proxy").empty()) next["http"]["proxy"] = root("http-proxy");
  if (const auto all = cfg_.find("partners"); all != cfg_.end() && all->contains(partner.domain))
    next.merge_patch(all->at(partner.domain));
  next["home"] = std::move(home);
  return next;
}

//------------------------------------------------------------------------------
// TS 24.484 clause 4.2.2.1.2.3: the user profile that permits migration to the chosen partner system: the active one, else
// the first of the user's others, which is selected; its index goes into the request for migration. The same for the MCVideo
// and MCData user profiles; without one the user migrates without the service.
void Client::select_profiles_for(const std::string &domain) {
  const auto names = [&domain](const std::vector<MigratablePartner> &partners) {
    return std::ranges::find(partners, domain, &MigratablePartner::domain) != partners.end();
  };
  const auto selected = [&](const std::string &service, const std::vector<MigratablePartner> &active, unsigned index) {
    if (names(active)) return std::optional<unsigned>{};
    for (const auto &profile : profiles_with_partners(service, index))
      if (names(profile.partners)) return std::optional{profile.index};
    return std::optional<unsigned>{};
  };
  if (const auto index = selected("mcptt", migratable_, profile_index_))
    select_profile_command("profile " + std::to_string(*index));
  if (!names(migratable_)) return;
  if (mcvideo_enabled())
    if (const auto index = selected("mcvideo", mcvideo_migratable_, mcvideo_profile_index_.value_or(configured_profile_index())))
      select_profile_command("mcvideo-profile " + std::to_string(*index));
  if (mcdata_enabled())
    if (const auto index = selected("mcdata", mcdata_migratable_, mcdata_profile_index_.value_or(configured_profile_index()))) {
      std::istringstream words(std::to_string(*index));
      mcdata_settings_command("mcdata-profile", words);
    }
}

//------------------------------------------------------------------------------
// Helper: the user's profiles of a service that name partner systems, except the one of this index.
std::vector<Client::ProfilePartners> Client::profiles_with_partners(const std::string &service, unsigned except) {
  std::vector<ProfilePartners> found;
  const auto id = service == "mcvideo" ? mcvideo_user() : service == "mcdata" ? mcdata_user() : user();
  for (unsigned index = 1; index <= last_profile_index_asked; ++index) {
    if (index == except) continue;
    try {
      const auto response = http_.request("GET", user_profile_url(service, id, index), {}, {{"Authorization", bearer()}});
      if (response.status != 200) continue;
      if (auto partners = parse_migratable_partners(response.body); !partners.empty())
        found.push_back({index, std::move(partners)});
    } catch (const std::exception &error) {
      event("user_profile_unavailable", {{"service", service}, {"index", index}, {"reason", error.what()}});
    }
  }
  return found;
}

//------------------------------------------------------------------------------
// The file that keeps the setting over a restart.
std::filesystem::path Client::migration_choice_file() const {
  return std::filesystem::path(cfg_.value("status_file", std::string("."))).parent_path() / "migration-choice";
}

//------------------------------------------------------------------------------
// The state of the choice at the start: that of the system the user comes from, else the setting kept.
void Client::start_migration_choice() {
  if (cfg_.contains("migration_choice_state")) {
    choice_ = MigrationChoice::restore(cfg_["migration_choice_state"]);
    cfg_.erase("migration_choice_state");
  } else {
    std::string kept;
    std::ifstream(migration_choice_file()) >> kept;
    choice_.automatic = kept != "manual";
  }
  show_migration_choice();
}

//------------------------------------------------------------------------------
// Helper: the setting, the network and the partner systems the user may choose from (TS 24.484 clause 4.2.2.1.2.2.3).
void Client::show_migration_choice() {
  status_["migration_choice"] = {{"mode", choice_.automatic ? "auto" : "manual"},
                                 {"network", choice_.network},
                                 {"systems", choice_.selectable()}};
}

//------------------------------------------------------------------------------
// Helper: the partner systems of the active MCPTT user profile, then those of the others, for the choice. In a partner
// system they stay those of the user's own.
void Client::choice_systems() {
  if (migrating()) return;
  choice_.systems.clear();
  const auto add = [this](const std::vector<MigratablePartner> &partners) {
    for (const auto &partner : partners) {
      const auto known = std::ranges::find(choice_.systems, partner.domain, &MigrationChoice::System::domain);
      if (known == choice_.systems.end())
        choice_.systems.push_back({partner.domain, partner.configuration.networks});
      else if (!MigrationChoice::has(known->networks, choice_.network))
        known->networks.insert(known->networks.end(), partner.configuration.networks.begin(),
                               partner.configuration.networks.end());
    }
  };
  add(migratable_);
  for (const auto &profile : other_profiles_) add(profile.partners);
}

//------------------------------------------------------------------------------
// Command "migration-choice auto|manual": who chooses the partner system, the client by the network or the user.
void Client::migration_choice_command(const std::string &cmd) {
  if (cmd != "auto" && cmd != "manual") throw std::runtime_error("migration-choice auto|manual");
  choice_.set_automatic(cmd == "auto");
  std::ofstream file(migration_choice_file(), std::ios::trunc);
  if (!(file << cmd << '\n')) event("migration_choice_not_kept", {{"file", migration_choice_file().string()}});
  event("migration_choice", {{"mode", cmd}});
  show_migration_choice();
}

//------------------------------------------------------------------------------
// Command "network <PLMN>|none": the network the device is registered in, which this client cannot see by itself.
void Client::network_command(const std::string &cmd) {
  if (cmd != "none" && plmn_digits(cmd).empty()) throw std::runtime_error("network <MCC and MNC>|none");
  choice_.registered(cmd == "none" ? std::string{} : cmd, monotonic_ms());
  event("network_registered", {{"plmn", choice_.network}});
  show_migration_choice();
}

//------------------------------------------------------------------------------
// Helper: no call, no MCData communication and no emergency of this user that a change of the system would end.
bool Client::idle_for_migration() const {
  const bool emergency = emergency_state_ || mpea_ == 2 || mpea_ == 3 || mcvideo_emergency_state_ || mcdata_emergency_;
  return dialog_.empty() && !mcvideo_call_ && mcvideo_closing_.empty() && mcdata_media_dialog_.empty() &&
         !mcdata_media_session_ && mcdata_closing_.empty() && !(mcdata_pre_ && !mcdata_pre_->communication.empty()) &&
         !emergency;
}

//------------------------------------------------------------------------------
// TS 24.484 clause 4.2.2.1.2.1 ("due to the change in the registered PLMN"): once the network has stayed the same for
// mcptt.network_settle_ms (30 s) and the user is idle, the client goes to the partner system for it, or returns.
void Client::migration_choice_tick(std::uint64_t now) {
  const auto settle = cfg_.at("mcptt").value("network_settle_ms", MigrationChoice::settle_default_ms);
  if (!choice_.due(now, settle) || !authorized_ || logged_off_ || leaving_for_ || migration_job_.busy()) return;
  if (!idle_for_migration()) return;
  if (!migrating()) {
    choice_.own = initial_settings_.networks;
    if (choice_.own.empty()) return; // the own system's networks are not known (yet)
    if (!MigrationChoice::has(choice_.own, choice_.network) && choice_.selectable().empty()) {
      other_profiles_ = profiles_with_partners("mcptt", profile_index_);
      choice_systems();
    }
  }
  if (!choice_.automatic) {
    choice_.handled = choice_.network;
    return show_migration_choice();
  }
  const auto decision = choice_.decide(migrating() ? cfg_["mcptt"]["migration"]["domain"].get<std::string>() : "");
  show_migration_choice();
  if (decision.move == MigrationChoice::Move::none) return;
  event("migration_chosen", {{"network", choice_.network}, {"partner", decision.domain}});
  try {
    if (decision.move == MigrationChoice::Move::back)
      return_command("network");
    else
      migrate_command(decision.domain);
  } catch (const std::exception &error) {
    failure("migration for the network " + choice_.network + ": " + error.what());
    event("migration_failed", {{"partner", decision.domain}, {"reason", error.what()}});
  }
}

//------------------------------------------------------------------------------
// Command "migrate <domain>": TS 33.180 clause 5.1.4.2: a security token of the user's own IdMS for the partner's, and
// with it the partner's tokens; only with them does the user leave this system. From the user's own system only: a user
// who moves on to another partner system returns first.
void Client::migrate_command(const std::string &domain) {
  if (migrating()) throw std::runtime_error("the user has migrated: return first");
  if (leaving_for_ || migration_job_.busy()) throw std::runtime_error("a migration is going on");
  select_profiles_for(domain);
  const auto partner = std::ranges::find(migratable_, domain, &MigratablePartner::domain);
  if (partner == migratable_.end()) throw std::runtime_error("the user profile does not allow migration to " + domain);
  if (partner->issuer.empty() || partner->client_id.empty() || !partner->configuration.servers.contains("mcptt"))
    throw std::runtime_error("the partner system's configuration is incomplete");
  struct Outcome {
    Json tokens;
    std::string error;
  };
  // The scope of the services the client uses there (partner_configuration).
  const auto permitted = [&domain](const std::vector<MigratablePartner> &partners) {
    return std::ranges::find(partners, domain, &MigratablePartner::domain) != partners.end();
  };
  const bool video = mcvideo_enabled() && permitted(mcvideo_migratable_);
  const bool data = mcdata_enabled() && permitted(mcdata_migratable_);
  Json there{{"issuer", partner->issuer},
             {"client_id", partner->client_id},
             {"scope", client_rules::oidc_scope(data, video, cfg_.contains("security"), false)}};
  event("migration_started", {{"partner", domain}});
  migration_job_.start(
      [&idms = idms_http_, own = oauth_settings(cfg_), there, token = access_token()] {
        Outcome out;
        try {
          const auto issuer = there.at("issuer").get<std::string>();
          out.tokens = oidc_partner_tokens(idms, there, oidc_security_token(idms, own, token, issuer + "/token"));
        } catch (const std::exception &error) {
          out.error = error.what();
        }
        return out;
      },
      [this, partner = *partner](Outcome out) {
        try {
          if (!out.error.empty()) throw std::runtime_error(out.error);
          auto next = partner_configuration(partner, out.tokens);
          event("partner_tokens", {{"partner", partner.domain}, {"user_id", next["mcptt"]["user_id"]}});
          leave_for(std::move(next));
        } catch (const std::exception &error) {
          failure("migration to " + partner.domain + ": " + error.what());
          event("migration_failed", {{"partner", partner.domain}, {"reason", error.what()}});
        }
      });
}

//------------------------------------------------------------------------------
// Command "return", the return to the network of the user's own system, and a partner system that does not admit the user: back to the user's own system, whose service
// authorisation ends the migration (TS 24.379 clause 7A.6.2).
void Client::return_command(const std::string &reason) {
  if (!migrating()) throw std::runtime_error("the user has not migrated");
  if (leaving_for_) return;
  event("migration_return", {{"partner", cfg_["mcptt"]["migration"]["domain"]}, {"reason", reason}});
  auto home = cfg_.at("home");
  if (reason != "command" && reason != "network") home["migration_error"] = reason;
  leave_for(std::move(home));
}

//------------------------------------------------------------------------------
// Helper: log off here (the calls end with it), and go on in another system once that is done, or after five seconds.
void Client::leave_for(Json next) {
  leaving_to_migrate_ = next["mcptt"].contains("migration");
  next["migration_choice_state"] = choice_.store();
  leaving_for_ = std::move(next);
  if (logged_off_) return leave_when_logged_off();
  schedule_after(5000, [this] { leave_when_logged_off(); });
  // The call first: the BYE goes along the call's route and the PUBLISH that logs off along another, so the server may
  // get the PUBLISH first; it then no longer knows who leaves the call, nor why.
  if (!dialog_.empty()) {
    release();
    if (call_over_pre_session())
      pre_session_leave();
    else
      sip_.bye(dialog_, {}, migration_reason());
  }
  mcvideo_leave_to_migrate();
  mcdata_leave_to_migrate();
  log_off_when_left(100);
}

//------------------------------------------------------------------------------
// Helper: logs off once the calls have ended, or after `waits` looks 20 ms apart.
void Client::log_off_when_left(unsigned waits) {
  if (logged_off_ || !leaving_for_) return;
  const bool data_left = mcdata_closing_.empty() && !(mcdata_pre_ && !mcdata_pre_->communication.empty());
  if ((dialog_.empty() && !mcvideo_call_ && mcvideo_closing_.empty() && data_left) || waits == 0)
    return log_off_command();
  schedule_after(20, [this, waits] { log_off_when_left(waits - 1); });
}

//------------------------------------------------------------------------------
// Helper: the MCVideo call of a user who goes to another system is left, not released for the others (TS 24.281 clause
// 6.2.4.1 step 4, and clause 6.2.5.2 over the pre-established session).
void Client::mcvideo_leave_to_migrate() {
  if (!mcvideo_call_) return;
  if (mcvideo_call_->over_pre) return mcvideo_pre_release_call("hangup", false);
  const auto dialog = mcvideo_call_->dialog;
  mcvideo_end_call("hangup");
  if (!dialog.empty()) sip_.bye(dialog, {}, migration_reason());
}

//------------------------------------------------------------------------------
// TS 24.379 clauses 6.2.4.1 step 4 and 6.2.4.2 step 9: the Reason header field (RFC 3326) of the BYE, or of the REFER
// over the pre-established session, with which a migrating user leaves a call; none otherwise.
std::vector<SipHeader> Client::migration_reason() const {
  if (!leaving_to_migrate_) return {};
  return {{"Reason", "SIP;cause=200;text=\"User migration\""}};
}

//------------------------------------------------------------------------------
// Helper: the log-off is done: this run ends, and the client goes on with the next configuration.
void Client::leave_when_logged_off() {
  if (!leaving_for_) return;
  next_system_ = std::move(leaving_for_);
  leaving_for_.reset();
}

//------------------------------------------------------------------------------
// TS 24.379 clause 7A.2.1: the SIP REGISTER for migration service authorisation, with the partner IdMS's access token,
// the MCPTT ID in the user's own system and the index of the profile selected there, and the CSK when protection is
// used; then the service authorisation (clause 7.2.2), which waits in the server for the user's own system.
void Client::register_for_migration() {
  if (logged_off_) return;
  new_csk_upload();
  const auto &migration = cfg_["mcptt"]["migration"];
  McpttInfo info;
  info.access_token = token_;
  info.request_uri = migration["primary_id"];
  info.service["selected-user-profile-index"] = std::to_string(migration["profile_index"].get<unsigned>());
  auto parts = info_parts(info);
  if (!csk_upload_.empty()) parts.push_back({"application/mikey", csk_upload_});
  const auto boundary = "mcx-" + random_id();
  event("migration_registration", {{"primary_id", info.request_uri}});
  queue_register("multipart/mixed; boundary=" + boundary, multipart_body(parts, boundary),
                 [this](const SipResponse &response) {
                   if (response.status_code == 200) return authorize();
                   return_command("registration: " + std::to_string(response.status_code));
                 });
}

//------------------------------------------------------------------------------
// TS 24.379 clause 7A.2.3: the user's own system no longer counts the user as migrated (signed in there, on another
// device for example): the client is deauthorised here, and logs off.
SipResponse Client::migration_deauthorized(const SipMessage &, const McpttInfo &info) {
  SipResponse response;
  response.status_code = 200;
  if (!migrating() || info.partner_mcvideo_id != user() ||
      info.primary_mcvideo_id != cfg_["mcptt"]["migration"]["primary_id"].get<std::string>()) {
    response.status_code = 403;
    return response;
  }
  event("migration_deauthorized", {{"primary_id", info.primary_mcvideo_id}});
  status_["migration_deauthorized"] = true;
  if (!logged_off_) schedule([this] { if (!logged_off_) log_off_command(); });
  return response;
}

//------------------------------------------------------------------------------
// The MCVideo service authorisation, after that of MCPTT. In a partner system the first one follows a REGISTER for
// migration of its own (TS 24.281 clause 7A.2.1), as does each attempt until one succeeds.
void Client::mcvideo_service_start() {
  if (!mcvideo_migrating() || mcvideo_authorized_) return mcvideo_authorize();
  if (!cfg_["mcvideo"]["migration"].value("ended", false)) mcvideo_register_for_migration();
}

//------------------------------------------------------------------------------
// TS 24.281 clause 7A.2.1, as register_for_migration. The SIP registration is the one of MCPTT, renewed with the body
// for the MCVideo server.
void Client::mcvideo_register_for_migration() {
  if (!mcvideo_enabled() || logged_off_) return;
  const auto &migration = cfg_["mcvideo"]["migration"];
  McpttInfo info;
  info.access_token = token_;
  info.request_uri = migration["primary_id"];
  info.service["selected-user-profile-index"] = std::to_string(migration["profile_index"].get<unsigned>());
  std::vector<BodyPart> parts{{mcvideo_service.info_mime, service_info_xml(info, mcvideo_service)}};
  if (mcvideo_csk_upload_.empty() && mcvideo_keys_ && mcvideo_csk_) {
    auto [csk, upload] = mcvideo_keys_->make_csk(mcvideo_service_uri());
    mcvideo_protection_.set_floor(csk, mcvideo_floor_streams());
    mcvideo_csk_upload_ = std::move(upload);
    mcvideo_csk_ = csk;
    status_["mcvideo_csk_id"] = csk.csb_id;
  }
  if (!mcvideo_csk_upload_.empty()) parts.push_back({"application/mikey", mcvideo_csk_upload_});
  const auto [type, body] = message_body(parts, "mcvideo-" + random_id());
  event("mcvideo_migration_registration", {{"primary_id", info.request_uri}});
  queue_register(type, body, [this](const SipResponse &response) {
    mcvideo_csk_upload_.clear(); // an I_MESSAGE is accepted once: the PUBLISH has a new CSK
    if (response.status_code == 200) return mcvideo_authorize();
    mcvideo_migration_failed("registration: " + std::to_string(response.status_code));
  });
}

//------------------------------------------------------------------------------
// The user is in the partner system without MCVideo, and is told why.
void Client::mcvideo_migration_failed(const std::string &reason) {
  status_["migration_without_mcvideo"] = reason;
  failure("migration without MCVideo: " + reason);
  event("migration_without_mcvideo", {{"reason", reason}});
}

//------------------------------------------------------------------------------
// TS 24.281 clause 7A.2.3: the user's own system no longer counts the user as migrated with MCVideo: the MCVideo service
// ends here. That of MCPTT ends with its own notification (migration_deauthorized).
SipResponse Client::mcvideo_migration_deauthorized(const McpttInfo &info) {
  SipResponse response;
  response.status_code = 200;
  if (!mcvideo_migrating() || info.partner_mcvideo_id != mcvideo_user() ||
      info.primary_mcvideo_id != cfg_["mcvideo"]["migration"]["primary_id"].get<std::string>()) {
    response.status_code = 403;
    return response;
  }
  event("mcvideo_migration_deauthorized", {{"primary_id", info.primary_mcvideo_id}});
  cfg_["mcvideo"]["migration"]["ended"] = true;
  status_["mcvideo_migration_deauthorized"] = true;
  schedule([this] {
    if (logged_off_) return;
    mcvideo_leave_to_migrate();
    mcvideo_authorized_ = mcvideo_affiliated_ = false;
    mcvideo_auth_etag_.clear();
    mcvideo_affiliation_etag_.clear();
  });
  return response;
}

//------------------------------------------------------------------------------
// The MCData communication over the media plane and the IP connection of a user who goes to another system are left, with
// the Reason of a call: TS 24.282 clauses 24.2.4.1.1 step 3 and 24.2.4.2.1 step 9 have it for an ad hoc group session.
void Client::mcdata_leave_to_migrate() {
  if (!mcdata_enabled()) return;
  if (!mcdata_media_pre_) mcdata_closing_ = mcdata_media_dialog_;
  if (mcdata_media_pre_ || !mcdata_media_dialog_.empty()) mcdata_media_close(migration_reason());
  if (!ipcon_dialog_.empty()) ipcon_close(migration_reason());
}

//------------------------------------------------------------------------------
// The MCData service authorisation, after that of MCPTT; as mcvideo_service_start (TS 24.282 clause 7A.2.1).
void Client::mcdata_service_start() {
  if (!mcdata_migrating() || mcdata_authorized_) return mcdata_authorize();
  if (!cfg_["mcdata"]["migration"].value("ended", false)) mcdata_register_for_migration();
}

//------------------------------------------------------------------------------
// TS 24.282 clause 7A.2.1, as register_for_migration.
void Client::mcdata_register_for_migration() {
  if (!mcdata_enabled() || logged_off_) return;
  const auto &migration = cfg_["mcdata"]["migration"];
  mcdata::Info info;
  info.access_token = token_;
  info.request_uri = migration["primary_id"];
  info.selected_profile_index = migration["profile_index"].get<unsigned>();
  if (mcdata_csk_upload_.empty() && mcdata_keys_ && mcdata_needs_csk() && mcdata_csk_) {
    auto [csk, upload] = mcdata_keys_->make_csk(mcdata_service());
    mcdata_csk_ = csk;
    mcdata_csk_upload_ = std::move(upload);
  }
  std::vector<BodyPart> parts{{mcdata::info_mime, mcdata::info_xml(info)}};
  if (!mcdata_csk_upload_.empty()) {
    parts = mcdata_encrypt_xml(std::move(parts), mcdata_xml_key(true));
    parts.push_back({"application/mikey", mcdata_csk_upload_});
  }
  const auto [type, body] = message_body(mcdata_seal_signalling(std::move(parts)), "mcdata-" + random_id());
  event("mcdata_migration_registration", {{"primary_id", info.request_uri}});
  queue_register(type, body, [this](const SipResponse &response) {
    mcdata_csk_upload_.clear(); // an I_MESSAGE is accepted once: the PUBLISH has a new CSK
    if (response.status_code == 200) return mcdata_authorize();
    mcdata_migration_failed("registration: " + std::to_string(response.status_code));
  });
}

//------------------------------------------------------------------------------
// The user is in the partner system without MCData, and is told why.
void Client::mcdata_migration_failed(const std::string &reason) {
  status_["migration_without_mcdata"] = reason;
  failure("migration without MCData: " + reason);
  event("migration_without_mcdata", {{"reason", reason}});
}

//------------------------------------------------------------------------------
// TS 24.282 clause 7A.2.3: the user's own system no longer counts the user as migrated with MCData: the MCData service ends
// here, as mcvideo_migration_deauthorized. Nothing for any other message.
std::optional<SipResponse> Client::mcdata_migration_deauthorized(const std::vector<BodyPart> &parts) {
  const auto found = std::ranges::find(parts, mcdata::info_mime, &BodyPart::content_type);
  if (found == parts.end()) return std::nullopt;
  const auto info = mcdata::parse_info(found->body);
  if (info.request_type != "migration-service-deauthorization-notification") return std::nullopt;
  SipResponse response;
  response.status_code = 200;
  if (!mcdata_migrating() || info.partner_id != mcdata_user() ||
      info.primary_id != cfg_["mcdata"]["migration"]["primary_id"].get<std::string>()) {
    response.status_code = 403;
    return response;
  }
  event("mcdata_migration_deauthorized", {{"primary_id", info.primary_id}});
  cfg_["mcdata"]["migration"]["ended"] = true;
  status_["mcdata_migration_deauthorized"] = true;
  schedule([this] {
    if (logged_off_) return;
    mcdata_leave_to_migrate();
    mcdata_authorized_ = mcdata_affiliated_ = false;
    mcdata_auth_etag_.clear();
    mcdata_affiliation_etag_.clear();
  });
  return response;
}

} // namespace mcx
