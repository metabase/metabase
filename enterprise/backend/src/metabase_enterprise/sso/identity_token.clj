(ns metabase-enterprise.sso.identity-token
  "The marker claim of the identity tokens that HTTP actions send as `X-Metabase-Identity`. They are signed with the JWT
  SSO shared secret, which also verifies login JWTs, so JWT login refuses a token that carries it.")

(def ^:private token-use-claim "metabase/token_use")

(def ^:private token-use "http-action-identity")

(def marker-claim
  "The claim that marks a JWT as an identity token, as a map from its name to its value, for the signer to add."
  {token-use-claim token-use})

(defn identity-token?
  "Whether `claims`, as `buddy.sign.jwt/unsign` returns them (keywordized), are those of an identity token."
  [claims]
  (= token-use (get claims (keyword token-use-claim))))
