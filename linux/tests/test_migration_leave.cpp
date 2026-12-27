//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

// The user leaves a call to migrate to a partner system: the BYE says why, and the log-off follows the end of the call.
//
// Specifications: TS 24.379 V19.7.0 (Rel-19) clauses 6.2.4.1 and 7.2.1A.

#include "client_harness.hpp"

using harness::check;

namespace {

//------------------------------------------------------------------------------
// The Reason header field of the last BYE, empty without one.
std::string reason() {
  const auto *bye = mcx::fake_sip::last("BYE");
  if (bye)
    for (const auto &header : bye->headers)
      if (header.name == "Reason") return header.value;
  return {};
}

//------------------------------------------------------------------------------
// A client in a call that leaves for [next].
std::unique_ptr<mcx::Client> leaving(const mcx::Json &next) {
  auto client = harness::client();
  client->dialog_ = "call-1";
  client->leave_for(next);
  return client;
}

} // namespace

int main() {
  {
    const auto client = leaving({{"mcptt", {{"migration", {{"domain", "b.test"}}}}}});
    check(mcx::fake_sip::count("BYE") == 1 && reason() == "SIP;cause=200;text=\"User migration\"",
          "6.2.4.1 step 4): the BYE of a user who migrates has the Reason \"User migration\"");
    check(!client->logged_off_, "7.2.1A: no log-off while the call lasts");
    client->dialog_.clear();
    client->log_off_when_left(1);
    check(client->logged_off_ && mcx::fake_sip::count("BYE") == 1, "7.2.1A: the log-off once the call has ended");
  }
  {
    const auto client = leaving({{"mcptt", mcx::Json::object()}});
    check(mcx::fake_sip::count("BYE") == 1 && reason().empty(), "the return to the user's own system is no migration");
    client->log_off_when_left(0);
    check(client->logged_off_, "the log-off after the wait, though the call has not ended");
  }
  return harness::finish("test_migration_leave");
}
