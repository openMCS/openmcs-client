//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

// The keys and tokens of the client: where they are kept, and their end with the user's access (Client::access_ended and
// take_token_grant, src/client/core/tokens.cpp), when the access token expired and IdMS did not give another.
//
// Specifications: TS 33.180 V19.4.0 (Rel-19).

#include "client_harness.hpp"

#include <sys/stat.h>

#include <new>

using namespace harness;

namespace {
//------------------------------------------------------------------------------
// A key with the purpose tag [purpose] (TS 33.180 annex G): 0 GMK, 1 PCK, 2 CSK.
mcx::keying::KeyMessage key(std::uint32_t purpose) {
  mcx::keying::KeyMessage k;
  k.key.fill(0x5a);
  k.csb_id = purpose << 28 | 7;
  k.properties = mcx::keying::KeyProperties{0, 1, 1, 0, "", {"sip:operations@mcx.test"}};
  return k;
}

//------------------------------------------------------------------------------
// Gives [c] an access token that expires in [left] seconds, the authorisations, and one key of each kind.
void signed_in(mcx::Client &c, std::int64_t left) {
  c.token_ = "access";
  c.expires_ = std::time(nullptr) + left;
  c.refresh_loaded_ = true;
  c.signed_in_ = c.registered_ = c.authorized_ = c.mcvideo_authorized_ = c.mcdata_authorized_ = true;
  c.csk_ = c.mcvideo_csk_ = c.mcdata_csk_ = c.csk_replaced_ = key(2);
  c.group_keys_[7] = key(0);
  c.mcvideo_group_keys_["sip:operations@mcx.test"] = key(0);
  c.mcdata_pcks_[1u << 28 | 7] = {key(1), "sip:bob.mcdata@mcx.test", 0, ""};
  c.mcdata_media_key_ = key(1);
  c.private_keys_["dialog"] = 1u << 28 | 7;
}

//------------------------------------------------------------------------------
// Whether [c] holds none of the keys of signed_in.
bool no_keys(const mcx::Client &c) {
  return !c.csk_ && !c.mcvideo_csk_ && !c.mcdata_csk_ && !c.csk_replaced_ && c.group_keys_.empty() &&
         c.mcvideo_group_keys_.empty() && c.mcdata_pcks_.empty() && !c.mcdata_media_key_ && c.private_keys_.empty();
}

//------------------------------------------------------------------------------
// TS 33.180 clause 5.11.2 p4: "When an access token expires because the IdMS cannot or will not refresh the existing
// access token for technical or authentication reasons, the following [...] keys shall be securely deleted from the UE;
// CSK(s), GMK(s), MuSiK, MKFC, MSCCK, KFC, DPPK, PCK, and identity based tokens".
void keys_go_with_the_access_token() {
  auto c = client([](mcx::Json &cfg) { cfg["oauth"] = {{"issuer", "https://idms.example.test"}}; });
  signed_in(*c, 60);
  c->tick();
  check(!no_keys(*c) && !c->token_.empty() && c->authorized_, "5.11.2 p4: the keys stay while the access token is valid");

  c->expires_ = std::time(nullptr) - 1;
  c->tick();
  check(no_keys(*c), "5.11.2 p4: the CSKs, GMKs and PCKs go when the access token expires");
  check(c->token_.empty(), "5.11.2 p4: the access token goes");
  check(!c->authorized_ && !c->mcvideo_authorized_ && !c->mcdata_authorized_, "no service is authorised any more");
  check(!c->signed_in_, "the user is signed out");
}

//------------------------------------------------------------------------------
// TS 33.180 clause 5.11.2 p4, "identity based tokens (i.e. access tokens, refresh tokens [...])": a refresh token that
// IdMS refuses is deleted, with its file; one that could not be tried is kept, and the client signs in again with it.
void refused_refresh_token_goes() {
  const auto file = std::filesystem::temp_directory_path() / ("mcx-refresh-" + std::to_string(getpid()) + ".json");
  std::ofstream(file) << "{\"refresh_token\":\"refresh\",\"nonce\":\"n\"}";
  auto c = client([&](mcx::Json &cfg) {
    cfg["oauth"] = {{"issuer", "https://idms.example.test"}, {"refresh_token_file", file.string()}};
  });
  c->load_refresh_state();
  check(c->refresh_token_ == "refresh", "the refresh token is read from its file");

  mcx::Client::TokenGrant unreachable;
  unreachable.error = std::make_exception_ptr(std::runtime_error("IdMS unreachable"));
  try { c->take_token_grant(unreachable); } catch (const std::runtime_error &) {}
  check(c->refresh_token_ == "refresh" && std::filesystem::exists(file), "kept while IdMS cannot be reached");

  mcx::Client::TokenGrant refused;
  refused.refresh_cleared = true;
  refused.error = std::make_exception_ptr(std::runtime_error("refused"));
  try { c->take_token_grant(refused); } catch (const std::runtime_error &) {}
  check(c->refresh_token_.empty() && !std::filesystem::exists(file), "5.11.2 p4: a refused refresh token goes, its file too");
  std::filesystem::remove(file);
}

//------------------------------------------------------------------------------
// TS 33.180 clause 5.11.1 p5: "Identity based tokens, such as the ID token, access token(s), refresh token(s), and
// security token(s) shall be stored in a protected state": the refresh token in a file of the owner only, whatever the
// umask; the others in the process only.
// TS 33.180 clause 5.11.1 p3: "CSK(s), GMK(s) and MuSiK(s) shall be stored in a protected state": in the process only:
// what the client writes for others to read (status.json) holds none of them.
void kept_in_a_protected_state() {
  const auto file = std::filesystem::temp_directory_path() / ("mcx-kept-" + std::to_string(getpid()) + ".json");
  auto c = client([&](mcx::Json &cfg) {
    cfg["oauth"] = {{"issuer", "https://idms.example.test"}, {"refresh_token_file", file.string()}};
  });
  const auto umask_before = ::umask(0);
  c->keep_refresh_state({{"refresh_token", "refresh-secret"}, {"nonce", "n"}});
  ::umask(umask_before);
  using std::filesystem::perms;
  check(std::filesystem::status(file).permissions() == (perms::owner_read | perms::owner_write),
        "5.11.1 p5: the refresh token is in a file only its owner reads");
  std::filesystem::remove(file);

  signed_in(*c, 60);
  c->token_ = "access-secret";
  c->tick();
  c->save_status(mcx::monotonic_ms());
  const auto written = c->status_.dump();
  check(written.find("access-secret") == std::string::npos && written.find("refresh-secret") == std::string::npos,
        "5.11.1 p5: no token in the status");
  check(written.find("5a5a5a5a") == std::string::npos && written.find("WlpaWlpa") == std::string::npos &&
            written.find("90,90,90,90") == std::string::npos,
        "5.11.1 p3: no CSK or GMK in the status, in hexadecimal, base64 or as octets");
}

//------------------------------------------------------------------------------
// TS 33.180 clause 5.11.1 p6: the MKFC, MSCCK and PCK "and any derived keys [...] shall be securely deleted when these
// keys are no longer operationally needed": a key message wipes its key where it was held, in whatever it was kept.
void key_is_wiped_where_it_was() {
  using Key = mcx::keying::KeyMessage;
  alignas(Key) unsigned char held[sizeof(Key)]{};
  auto *const k = new (held) Key(key(1));
  const auto offset = reinterpret_cast<unsigned char *>(k->key.data()) - held;
  const volatile unsigned char *const octets = held + offset;
  bool there = true, gone = true;
  for (std::size_t i = 0; i < k->key.size(); ++i) there = there && octets[i] == 0x5a;
  k->~Key();
  for (std::size_t i = 0; i < std::tuple_size_v<decltype(Key::key)>; ++i) gone = gone && octets[i] == 0;
  check(there && gone, "5.11.1 p6: a key no longer needed is wiped");
}
} // namespace

int main() {
  kept_in_a_protected_state();
  key_is_wiped_where_it_was();
  keys_go_with_the_access_token();
  refused_refresh_token_goes();
  if (failures) return 1;
  std::puts("access ended: all checks passed");
  return 0;
}
