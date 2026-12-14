//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

// The client's validation of the ID token of its sign-in and of a refresh (verify_id_token, which oidc_login and
// oidc_refresh of openmcs-server's HTTP library call for the client).
//
// Specifications: TS 33.180 V19.4.0 (Rel-19); OpenID Connect Core 1.0, RFC 7515, RFC 7517, RFC 7519.

#include "mcx/http.hpp"

#include <openssl/bn.h>
#include <openssl/core_names.h>
#include <openssl/evp.h>
#include <openssl/rsa.h>

#include <cstdio>
#include <ctime>
#include <memory>
#include <stdexcept>
#include <string>
#include <string_view>

using nlohmann::json;

namespace {

// An OpenSSL object owned with its free function.
template <typename Object, void (*Free)(Object *)> using OpenSsl = std::unique_ptr<Object, decltype(Free)>;

//------------------------------------------------------------------------------
// RFC 4648 section 5: base64url without padding, as used by JWS and JWK.
std::string base64url(std::string_view bytes) {
  std::string result(4 * ((bytes.size() + 2) / 3), '\0');
  const auto size = EVP_EncodeBlock(reinterpret_cast<unsigned char *>(result.data()),
                                    reinterpret_cast<const unsigned char *>(bytes.data()), bytes.size());
  if (size < 0) throw std::runtime_error("base64 encoding failed");
  result.resize(static_cast<std::size_t>(size));
  while (!result.empty() && result.back() == '=') result.pop_back();
  for (auto &character : result) {
    if (character == '+')
      character = '-';
    else if (character == '/')
      character = '_';
  }
  return result;
}

//------------------------------------------------------------------------------
// RFC 7518 section 6.3.1: an RSA public key number as the base64url of its big-endian bytes.
std::string number(const BIGNUM *value) {
  std::string bytes(static_cast<std::size_t>(BN_num_bytes(value)), '\0');
  if (BN_bn2bin(value, reinterpret_cast<unsigned char *>(bytes.data())) != static_cast<int>(bytes.size()))
    throw std::runtime_error("RSA number encoding failed");
  return base64url(bytes);
}

//------------------------------------------------------------------------------
// A 2048-bit RSA key standing in for the IdM server's token signing key.
class SigningKey {
public:
  //------------------------------------------------------------------------------
  // Generates the RSA key.
  SigningKey() {
    OpenSsl<EVP_PKEY_CTX, EVP_PKEY_CTX_free> context(EVP_PKEY_CTX_new_from_name(nullptr, "RSA", nullptr),
                                                     EVP_PKEY_CTX_free);
    EVP_PKEY *generated = nullptr;
    if (!context || EVP_PKEY_keygen_init(context.get()) != 1 ||
        EVP_PKEY_CTX_set_rsa_keygen_bits(context.get(), 2048) != 1 || EVP_PKEY_generate(context.get(), &generated) != 1)
      throw std::runtime_error("RSA test key generation failed");
    key_.reset(generated);
  }

  //------------------------------------------------------------------------------
  // RFC 7517 section 5: the JWK Set with the public key, with the given "use" and "alg".
  json jwks(std::string use = "sig", std::string algorithm = "RS256") const {
    BIGNUM *raw_n = nullptr, *raw_e = nullptr;
    if (EVP_PKEY_get_bn_param(key_.get(), OSSL_PKEY_PARAM_RSA_N, &raw_n) != 1 ||
        EVP_PKEY_get_bn_param(key_.get(), OSSL_PKEY_PARAM_RSA_E, &raw_e) != 1) {
      BN_free(raw_n);
      BN_free(raw_e);
      throw std::runtime_error("RSA public key extraction failed");
    }
    OpenSsl<BIGNUM, BN_free> modulus(raw_n, BN_free), exponent(raw_e, BN_free);
    return {{"keys",
             {{{"kty", "RSA"},
               {"kid", "test-key"},
               {"use", std::move(use)},
               {"alg", std::move(algorithm)},
               {"n", number(modulus.get())},
               {"e", number(exponent.get())}}}}};
  }

  //------------------------------------------------------------------------------
  // RFC 7519: the claims as a JWT signed with RS256, under the given JOSE header (RFC 7515 section 4).
  std::string token(const json &claims,
                    const json &jose = json{{"alg", "RS256"}, {"typ", "JWT"}, {"kid", "test-key"}}) const {
    const auto header = jose.dump();
    const auto unsigned_token = base64url(header) + "." + base64url(claims.dump());
    OpenSsl<EVP_MD_CTX, EVP_MD_CTX_free> context(EVP_MD_CTX_new(), EVP_MD_CTX_free);
    std::size_t signature_size = 0;
    if (!context || EVP_DigestSignInit(context.get(), nullptr, EVP_sha256(), nullptr, key_.get()) != 1 ||
        EVP_DigestSign(context.get(), nullptr, &signature_size,
                       reinterpret_cast<const unsigned char *>(unsigned_token.data()), unsigned_token.size()) != 1)
      throw std::runtime_error("JWT test signature sizing failed");
    std::string signature(signature_size, '\0');
    if (EVP_DigestSign(context.get(), reinterpret_cast<unsigned char *>(signature.data()), &signature_size,
                       reinterpret_cast<const unsigned char *>(unsigned_token.data()), unsigned_token.size()) != 1)
      throw std::runtime_error("JWT test signing failed");
    signature.resize(signature_size);
    return unsigned_token + "." + base64url(signature);
  }

private:
  OpenSsl<EVP_PKEY, EVP_PKEY_free> key_{nullptr, EVP_PKEY_free};
};

const std::string issuer = "https://idms.example.test", client = "mcptt-client", nonce = "n-0S6_WzA2Mj";
int failures = 0;

//------------------------------------------------------------------------------
// Helper: whether the token is accepted for the test's issuer, client and nonce, and that it is as [wanted].
void expect(bool wanted, const char *what, const std::string &token, const json &keys, bool refreshed = false) {
  bool accepted = true;
  try {
    (void)mcx::verify_id_token(token, keys, issuer, client, nonce, refreshed);
  } catch (const std::exception &) {
    accepted = false;
  }
  if (accepted == wanted) return;
  ++failures;
  std::fprintf(stderr, "FAILED: %s was %s\n", what, accepted ? "accepted" : "refused");
}
} // namespace

int main() {
  try {
    const SigningKey key, stranger;
    const auto keys = key.jwks();
    const auto now = std::time(nullptr);
    const json good = {{"iss", issuer}, {"aud", client},          {"sub", "6f1c2a9e"}, {"mcptt_id", "sip:alice@mcx.test"},
                       {"iat", now},    {"exp", now + 300}, {"nonce", nonce}};
    const auto with = [&](const char *name, const json &value) {
      auto claims = good;
      if (value.is_null())
        claims.erase(name);
      else
        claims[name] = value;
      return key.token(claims);
    };

    // TS 33.180 clause B.11.1 p1: "The MCX client shall validate the ID token as per section 3.1.3.7 of the OpenID
    // Connect 1.0 specification": the steps of that section that apply to a token without encryption (1), of the code
    // flow, RS256 signed (8), without a max_age or an acr asked for (12, 13).
    expect(true, "the right token", key.token(good), keys);
    expect(false, "step 2: another issuer", with("iss", "https://attacker.example.test"), keys);
    expect(false, "step 2: no issuer", with("iss", nullptr), keys);
    expect(false, "step 3: another audience", with("aud", "other-client"), keys);
    expect(true, "step 3: the client alone in a list", with("aud", json::array({client})), keys);
    expect(false, "steps 3 to 5: a further audience", with("aud", json::array({client, "other-client"})), keys);
    auto spoilt = key.token(good);
    spoilt[spoilt.rfind('.') + 1] = spoilt[spoilt.rfind('.') + 1] == 'A' ? 'B' : 'A';
    expect(false, "step 6: a spoilt signature", spoilt, keys);
    expect(false, "step 6: the signature of another key", stranger.token(good), keys);
    expect(false, "step 7: alg none", base64url(R"({"alg":"none"})") + "." + base64url(good.dump()) + ".", keys);
    expect(false, "step 7: an alg not registered for the client", key.token(good, {{"alg", "RS512"}, {"kid", "test-key"}}), keys);
    expect(false, "step 9: past exp", with("exp", now - 1), keys);
    expect(false, "step 9: no exp", with("exp", nullptr), keys);
    expect(false, "step 10: issued too far from the current time", with("iat", now + 600), keys);
    expect(false, "step 11: another nonce", with("nonce", "other"), keys);
    expect(false, "step 11: no nonce", with("nonce", nullptr), keys);
    // OpenID Connect Core 1.0 section 12.2: the ID token of a refresh "SHOULD NOT have a nonce Claim".
    expect(true, "a refresh without nonce", with("nonce", nullptr), keys, true);
    expect(false, "a refresh with another nonce", with("nonce", "other"), keys, true);
  } catch (const std::exception &error) {
    std::fprintf(stderr, "FAILED: %s\n", error.what());
    return 1;
  }
  if (failures) return 1;
  std::puts("id_token: all checks passed");
  return 0;
}
