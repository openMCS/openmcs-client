//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

// The ICE description this client offers for the MSRP media of its MCData pre-established session.
//
// Specifications: TS 24.282 V19.7.0 (Rel-19), RFC 8839, RFC 8445, RFC 6544.

#pragma once

#include "mcx/ice_tcp.hpp"
#include "mcx/protocol.hpp"

#include <cstdint>
#include <string>

namespace mcx::client_rules {

//------------------------------------------------------------------------------
// TS 24.282 clauses 18.3.2.1 step 1 and 18.3.1.1 with RFC 8839 and RFC 6544 section 4.5: the ICE description of the
// "m=message" section of the pre-established session's SDP: new credentials and the client's host candidates: TCP
// active (port 9: the client connects) and TCP passive, its MSRP listener, the default (the MCData UE gathers
// candidates only on the interface it obtains MCData service on, the clause's NOTE).
inline IceDescription msrp_ice(const std::string &address, std::uint16_t port) {
  const auto own = new_ice_credentials();
  IceDescription ice;
  ice.ufrag = own.ufrag;
  ice.pwd = own.pwd;
  const auto candidate = [&address](const char *foundation, bool active, std::uint16_t at) {
    IceCandidate out;
    out.foundation = foundation;
    out.transport = "TCP";
    out.priority = ice_tcp_priority(active);
    out.address = address;
    out.port = at;
    out.tcp_type = active ? "active" : "passive";
    return out;
  };
  ice.message = {candidate("1", true, 9), candidate("2", false, port)};
  return ice;
}

} // namespace mcx::client_rules
