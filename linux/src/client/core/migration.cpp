//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

// Migration of the user to a partner MCPTT system and the way back (commands "migrate <domain>" and "return"): the
// partner IdMS's tokens without a password, the client's configuration in the partner system, the registration for
// migration service authorisation, and the deauthorisation.
//
// Specifications: TS 24.379 V19.7.0 (Rel-19), TS 24.484 V19.7.0 (Rel-19), TS 33.180 V19.4.0 (Rel-19), TS 23.280
// V19.10.1 (Rel-19).

#include "client.hpp"

namespace mcx {

//------------------------------------------------------------------------------
// Helper: the partner systems of the user profile (TS 24.484 <MigratablePartnerMCPTTSystemInfo>); a profile that cannot
// be read for them leaves none.
void Client::take_migratable_partners(const std::string &profile) {
  try {
    migratable_ = parse_migratable_partners(profile);
  } catch (const std::exception &error) {
    migratable_.clear();
    event("profile_warning", {{"reason", std::string("MigratablePartnerMCPTTSystemInfo: ") + error.what()}});
  }
  auto domains = Json::array();
  for (const auto &partner : migratable_) domains.push_back(partner.domain);
  status_["migratable_systems"] = std::move(domains);
}

//------------------------------------------------------------------------------
// The configuration of this client in a partner system: the addresses of its UE initial configuration (TS 24.484 clause
// 7.2.2.7), the user's identities there from the ID token, and what no document gives (the SIP core's address, the SIP
// credential, the certificates) from partners.<domain>, a JSON merge patch (RFC 7396). The user's own configuration is
// kept in it for the return, with the refresh token instead of a new sign-in. MCPTT only (TS 24.379 clause 7A).
Json Client::partner_configuration(const MigratablePartner &partner, const Json &tokens) const {
  auto home = cfg_;
  if (!refresh_token_.empty()) home["oauth"]["session"] = {{"refresh_token", refresh_token_}, {"nonce", auth_nonce_}};
  auto next = cfg_;
  for (const auto *name : {"mcdata", "mcvideo", "msgstore", "partners", "endpoints", "gms", "address_map"}) next.erase(name);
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
// Command "migrate <domain>": TS 33.180 clause 5.1.4.2: a security token of the user's own IdMS for the partner's, and
// with it the partner's tokens; only with them does the user leave this system. From the user's own system only: a user
// who moves on to another partner system returns first.
void Client::migrate_command(const std::string &domain) {
  if (migrating()) throw std::runtime_error("the user has migrated: return first");
  if (leaving_for_ || migration_job_.busy()) throw std::runtime_error("a migration is going on");
  const auto partner = std::ranges::find(migratable_, domain, &MigratablePartner::domain);
  if (partner == migratable_.end()) throw std::runtime_error("the user profile does not allow migration to " + domain);
  if (partner->issuer.empty() || partner->client_id.empty() || !partner->configuration.servers.contains("mcptt"))
    throw std::runtime_error("the partner system's configuration is incomplete");
  struct Outcome {
    Json tokens;
    std::string error;
  };
  // The scope of MCPTT alone, which is all the client uses there (partner_configuration).
  Json there{{"issuer", partner->issuer},
             {"client_id", partner->client_id},
             {"scope", client_rules::oidc_scope(false, false, cfg_.contains("security"), false)}};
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
// Command "return", and a partner system that does not admit the user: back to the user's own system, whose service
// authorisation ends the migration (TS 24.379 clause 7A.6.2).
void Client::return_command(const std::string &reason) {
  if (!migrating()) throw std::runtime_error("the user has not migrated");
  if (leaving_for_) return;
  event("migration_return", {{"partner", cfg_["mcptt"]["migration"]["domain"]}, {"reason", reason}});
  auto home = cfg_.at("home");
  if (reason != "command") home["migration_error"] = reason;
  leave_for(std::move(home));
}

//------------------------------------------------------------------------------
// Helper: log off here (the calls end with it), and go on in another system once that is done, or after five seconds.
void Client::leave_for(Json next) {
  leaving_to_migrate_ = next["mcptt"].contains("migration");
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
  log_off_when_left(100);
}

//------------------------------------------------------------------------------
// Helper: logs off once the call has ended, or after `waits` looks 20 ms apart.
void Client::log_off_when_left(unsigned waits) {
  if (logged_off_ || !leaving_for_) return;
  if (dialog_.empty() || waits == 0) return log_off_command();
  schedule_after(20, [this, waits] { log_off_when_left(waits - 1); });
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

} // namespace mcx
