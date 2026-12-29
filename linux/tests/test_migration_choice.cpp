//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

// The choice of the MC system for the registered network (src/client/core/migration_choice.hpp).

#include "migration_choice.hpp"

#include <iostream>

namespace {

using Move = mcx::MigrationChoice::Move;
int failures = 0;

//------------------------------------------------------------------------------
void check(bool ok, const char *what) {
  if (ok) return;
  std::cerr << "FAILED: " << what << '\n';
  ++failures;
}

//------------------------------------------------------------------------------
// Own system in 001-01, partners b in 001-02 and 262-03, c in 262-03.
mcx::MigrationChoice choice() {
  mcx::MigrationChoice out;
  out.own = {"001-01"};
  out.systems = {{"b", {"001-02", "262-03"}}, {"c", {"26203"}}};
  return out;
}

//------------------------------------------------------------------------------
void test_codes() {
  check(mcx::plmn_digits("001-01") == "00101" && mcx::plmn_digits("310410") == "310410", "PLMN codes");
  check(mcx::plmn_digits("0010").empty() && mcx::plmn_digits("00-101").empty() && mcx::plmn_digits("x").empty(), "no PLMN");
}

//------------------------------------------------------------------------------
void test_settling() {
  auto it = choice();
  check(!it.due(1'000'000), "no network, nothing to do");
  it.registered("001-02", 1000);
  check(!it.due(30999) && it.due(31000), "30 s in the same network");
  it.registered("001-01", 20000);
  it.registered("001-02", 25000);
  check(!it.due(54999) && it.due(55000), "a change starts the time again");
}

//------------------------------------------------------------------------------
void test_moves() {
  auto it = choice();
  it.registered("00101", 0);
  check(it.decide("").move == Move::none && !it.due(1'000'000), "in the own network and system");
  it.registered("00102", 0);
  const auto there = it.decide("");
  check(there.move == Move::migrate && there.domain == "b", "to the partner system of the network");
  check(!it.due(1'000'000), "one attempt: a failed one is not repeated");
  it.registered("", 0);
  it.registered("00102", 0);
  check(!it.due(1'000'000), "a gap in the coverage is no change");
  it.registered("99999", 0);
  check(it.decide("b").move == Move::none, "nobody's network changes nothing");
  it.registered("00102", 0);
  check(it.decide("b").move == Move::none, "in the system of the network already");
  it.registered("00101", 0);
  check(it.decide("b").move == Move::back && !it.due(1'000'000), "back in the own network");
  it.registered("26203", 0);
  check(it.decide("").domain == "b", "the first of several systems");
  it.registered("26203", 0);
  it.handled.clear();
  check(it.decide("c").move == Move::none, "any system of the network will do for a user who is there");
}

//------------------------------------------------------------------------------
// From one partner system to another by way of the own one.
void test_onward() {
  auto it = choice();
  it.systems = {{"b", {"00102"}}, {"c", {"26203"}}};
  it.registered("26203", 0);
  check(it.decide("b").move == Move::back && it.due(30000), "return first");
  it = mcx::MigrationChoice::restore(it.store());
  check(it.due(30000) && it.decide("").domain == "c", "then on to the other");
}

//------------------------------------------------------------------------------
void test_list() {
  auto it = choice();
  using List = std::vector<std::string>;
  check(it.selectable() == List{"b", "c"}, "all without a network");
  it.registered("00102", 0);
  check(it.selectable() == List{"b"}, "those of the network");
  it.registered("99999", 0);
  check(it.selectable().empty(), "none for the network");
  it.registered("00102", 0);
  it.set_automatic(false);
  it.handled = it.network;
  it.set_automatic(true);
  check(it.due(30000), "automatic again: the network counts anew");
}

} // namespace

//------------------------------------------------------------------------------
int main() {
  test_codes();
  test_settling();
  test_moves();
  test_onward();
  test_list();
  if (!failures) std::cout << "migration choice: all passed\n";
  return failures ? 1 : 0;
}
