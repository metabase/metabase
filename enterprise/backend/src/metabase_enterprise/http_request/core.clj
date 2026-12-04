(ns metabase-enterprise.http-request.core
  (:require
   [metabase-enterprise.http-request.db :as http-request.db]
   [metabase-enterprise.http-request.settings]
   [metabase.util.malli :as mu]
   [potemkin :as p]))

(p/import-vars
 [metabase-enterprise.http-request.settings
  http-request-allowed-networks
  http-request-identity-allowed-origins])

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
