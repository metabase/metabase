(ns metabase-enterprise.http-request.settings
  (:require
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.startup.core :as startup]
   [metabase.util.http :as u.http]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.malli.registry :as mr]))

(defsetting http-request-allowed-networks
  (str "Controls which types of hosts HTTP requests made on behalf of data apps may reach.\n"
       "Options:\n"
       "- external-only (default - only external hosts)\n"
       "- allow-private (external + private networks but NOT localhost)\n"
       "- allow-all (no restrictions including localhost).\n")
  :type       :keyword
  :visibility :internal
  :default    :external-only
  :export?    false
  :setter     :none
  :doc        (str "Set this when an HTTP action must reach a host on your private network "
                   "(`allow-private`) or on this machine (`allow-all`). Default is `external-only`.")
  :getter     (fn []
                (let [[env-var-name raw-value] (setting/env-var-source :http-request-allowed-networks)]
                  (or (u.http/env-network-policy env-var-name raw-value)
                      :external-only))))

;; Reading it throws when the environment names a policy that does not exist: a typo stops the boot rather than
;; surfacing at the first request.
(defmethod startup/def-startup-validation! ::http-request-allowed-networks [_]
  (http-request-allowed-networks))

(defsetting http-request-identity-allowed-origins
  (deferred-tru "Origins (scheme://host[:port]) that may receive the signed identity header of an HTTP action.")
  :type       :json
  :default    []
  :visibility :admin
  :feature    :data-apps
  :encryption :no
  :export?    false
  :audit      :getter
  :setter     (fn [origins]
                (doseq [origin origins]
                  (when-not (mr/validate ::http-request.schema/origin origin)
                    (throw (ex-info (tru "Invalid origin: {0}. Expected scheme://host[:port] with scheme http or https."
                                         (pr-str origin))
                                    {:status-code 400 :origin origin}))))
                (setting/set-value-of-type! :json :http-request-identity-allowed-origins (vec origins))))
