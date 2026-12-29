//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

// The choice of the MC system for the network the device is registered in (its PLMN), without client state so that
// tests/test_migration_choice.cpp can check it. A partner system is one for the network when the entry of the user
// profile for it has the network's PLMN code in <HPLMN> or <VPLMN> (TS 24.484 clause 4.2.2.1.2.2.2 conditions 1 and 2;
// condition 3, the S-NSSAI of an entry, is not looked at: the client does not know its allowed NSSAI).
//
// Left to the implementation by the specification: the first system of the profile when several are for the network; a
// network that is the user's own system's leads back there, and one that is nobody's changes nothing. A network must stay
// the same for a time before it counts, and leads to one attempt: neither a failed migration nor the user's own choice
// since is overruled until the network changes.
//
// Specifications: TS 24.484 V19.6.0 (Rel-19) clause 4.2.2.1.2.

#pragma once

#include <nlohmann/json.hpp>
#include <algorithm>
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

namespace mcx {

//------------------------------------------------------------------------------
// Helper: a PLMN code as its digits: "262-01" and "26201" are the same one. Empty for anything else.
inline std::string plmn_digits(std::string_view text) {
  std::string digits;
  for (const char character : text)
    if (character >= '0' && character <= '9')
      digits += character;
    else if (character != '-' || digits.size() != 3)
      return {};
  return digits.size() == 5 || digits.size() == 6 ? digits : std::string{};
}

//------------------------------------------------------------------------------
struct MigrationChoice {
  // A partner system of the user profile and the networks of its entry.
  struct System {
    std::string domain;
    std::vector<std::string> networks;
  };
  enum class Move { none, migrate, back };
  struct Decision {
    Move move = Move::none;
    std::string domain;
  };

  static constexpr std::uint64_t settle_default_ms = 30000;

  bool automatic = true;             // else the user chooses
  std::string network;               // the PLMN the device is registered in; empty: none
  std::uint64_t since_ms = 0;        // when that began
  std::string handled;               // the network that has been acted on
  std::vector<std::string> own;      // the networks of the user's own system
  std::vector<System> systems;       // the partner systems, those of the active user profile first

  //------------------------------------------------------------------------------
  static bool has(const std::vector<std::string> &networks, const std::string &network) {
    return !network.empty() && std::any_of(networks.begin(), networks.end(),
                                           [&](const std::string &one) { return plmn_digits(one) == network; });
  }

  //------------------------------------------------------------------------------
  // The device is registered in this network; "" for none.
  void registered(std::string_view plmn, std::uint64_t now_ms) {
    auto digits = plmn_digits(plmn);
    if (digits == network) return;
    network = std::move(digits);
    since_ms = now_ms;
    // Without a network in between the same one counts as unchanged: a gap in the coverage is no change.
    if (!network.empty() && network != handled) handled.clear();
  }

  //------------------------------------------------------------------------------
  void set_automatic(bool on) {
    if (on && !automatic) handled.clear();
    automatic = on;
  }

  //------------------------------------------------------------------------------
  // The network has stayed the same for the time and has not been acted on.
  [[nodiscard]] bool due(std::uint64_t now_ms, std::uint64_t settle_ms = settle_default_ms) const {
    return !network.empty() && network != handled && now_ms >= since_ms + settle_ms;
  }

  //------------------------------------------------------------------------------
  // The partner systems the user may choose from (clause 4.2.2.1.2.2.3): those for the network; all without a network.
  [[nodiscard]] std::vector<std::string> selectable() const {
    std::vector<std::string> domains;
    for (const auto &system : systems)
      if (network.empty() || has(system.networks, network)) domains.push_back(system.domain);
    return domains;
  }

  //------------------------------------------------------------------------------
  // What a due network asks for; `away`: the partner system the user is in, empty in the own one. The network has been
  // acted on then, except where the user returns only to go on to another partner system.
  Decision decide(const std::string &away) {
    const auto acted = [this] { handled = network; };
    if (has(own, network)) {
      acted();
      return {away.empty() ? Move::none : Move::back, {}};
    }
    const auto there = selectable();
    if (there.empty() || std::find(there.begin(), there.end(), away) != there.end()) {
      acted();
      return {};
    }
    if (!away.empty()) return {Move::back, {}};
    acted();
    return {Move::migrate, there.front()};
  }

  //------------------------------------------------------------------------------
  // The state goes with the user from system to system.
  [[nodiscard]] nlohmann::json store() const {
    auto list = nlohmann::json::array();
    for (const auto &system : systems) list.push_back({{"domain", system.domain}, {"networks", system.networks}});
    return {{"automatic", automatic}, {"network", network}, {"since_ms", since_ms},
            {"handled", handled},     {"own", own},         {"systems", std::move(list)}};
  }
  static MigrationChoice restore(const nlohmann::json &state) {
    MigrationChoice choice;
    choice.automatic = state.at("automatic");
    choice.network = state.at("network");
    choice.since_ms = state.at("since_ms");
    choice.handled = state.at("handled");
    choice.own = state.at("own").get<std::vector<std::string>>();
    for (const auto &system : state.at("systems"))
      choice.systems.push_back({system.at("domain"), system.at("networks").get<std::vector<std::string>>()});
    return choice;
  }
};

} // namespace mcx
