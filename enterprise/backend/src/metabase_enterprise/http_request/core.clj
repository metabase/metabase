(ns metabase-enterprise.http-request.core
  (:require
   [metabase-enterprise.http-request.db :as http-request.db]
   [metabase-enterprise.http-request.mask]
   [metabase-enterprise.http-request.render]
   [metabase-enterprise.http-request.response]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase-enterprise.http-request.send]
   [metabase-enterprise.http-request.settings]
   [metabase.premium-features.core :refer [defenterprise-schema]]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [potemkin :as p]))

(p/import-vars
 [metabase-enterprise.http-request.mask
  mask]
 [metabase-enterprise.http-request.render
  host-placeholders-ok?
  path-parameter-names
  render-request
  request-template-errors
  template-names]
 [metabase-enterprise.http-request.response
  map-response]
 [metabase-enterprise.http-request.send
  allowed-origin?
  origin
  origin-string
  request-headers
  send!]
 [metabase-enterprise.http-request.settings
  http-request-allowed-networks
  http-request-identity-allowed-origins])

(defenterprise-schema sign-identity :- :string
  "A JWT for the `X-Metabase-Identity` header of a request: who `user` is, bound to the request's method, URL and
  origin, the data app and action that send it, and the request id, valid for 60 seconds and signed with the JWT SSO
  shared secret. It carries a marker claim that JWT login refuses, since the same secret verifies logins.

  Throws a 400 `not-configured` without JWT authentication, when the shared secret isn't set, or when the URL's origin
  isn't among `http-request-identity-allowed-origins`."
  metabase-enterprise.http-request.identity
  [_identity-request :- ::http-request.schema/identity-request]
  (throw (ex-info (tru "Sending the user''s identity requires JWT authentication, which this instance doesn''t have.")
                  {:status-code 400 :error-code "not-configured"})))

(defmulti usages
  "The names of the secrets and env values that `consumer`, the keyword of a module whose items send HTTP requests,
  uses, each with the items that use it: `{:secrets {name [{:id :name}]} :env {name [{:id :name}]}}`. Each consumer
  implements it for its own keyword; nothing stores the references, so a name may be used and not set."
  {:arglists '([consumer])}
  identity)

(defn all-usages
  "What every consumer of [[usages]] answers, merged: each name with the items of every consumer that use it."
  []
  (transduce (map usages)
             (partial merge-with (partial merge-with into))
             {}
             (keys (methods usages))))

(def ^:private Names
  [:or [:set :string] [:sequential :string]])

(mu/defn secret-values :- [:map-of :string [:map {:closed true}
                                            [:value         :string]
                                            [:allowed_hosts [:sequential :string]]]]
  "The value and allowed hosts of each secret named exactly one of `names`, by name. Only the sender of HTTP requests
  reads them."
  [names :- Names]
  (let [names (set names)]
    (into {}
          (keep (fn [{secret-name :name :keys [value allowed_hosts]}]
                  (when (names secret-name)
                    [secret-name {:value value :allowed_hosts allowed_hosts}])))
          (http-request.db/secrets-with-values (vec names)))))

(mu/defn env-values :- [:map-of :string :string]
  "The value of each env value named exactly one of `names`, by name."
  [names :- Names]
  (let [names (set names)]
    (into {}
          (keep (fn [{env-name :name :keys [value]}]
                  (when (names env-name)
                    [env-name value])))
          (http-request.db/envs-with-values (vec names)))))
