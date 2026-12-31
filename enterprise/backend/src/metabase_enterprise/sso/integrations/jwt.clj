(ns metabase-enterprise.sso.integrations.jwt
  "Implementation of the JWT backend for sso"
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase-enterprise.sso.api.interface :as sso.i]
   [metabase-enterprise.sso.integrations.sso-utils :as sso-utils]
   [metabase-enterprise.sso.settings :as sso-settings]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.embedding.settings :as embed.settings]
   [metabase.embedding.util :as embed.util]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.request.core :as request]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [ring.util.response :as response]))

(set! *warn-on-reflection* true)

(mu/defn with-jwt-throttling :- :map
  "Return a 429 response when the JWT verifier has throttled the request."
  [thunk :- fn?]
  (try
    (thunk)
    (catch clojure.lang.ExceptionInfo e
      (if-let [seconds (:jwt/retry-after (ex-data e))]
        {:status  429
         :headers {"Retry-After" (str seconds)}
         :body    {:message (ex-message e)}}
        (throw e)))))

(defn- session-data
  [jwt {{redirect :return_to} :params, :as request}]
  (let [redirect-url (sso-utils/check-sso-redirect (or redirect "/"))
        login-result (when jwt
                       (auth-identity/login! :provider/jwt
                                             (assoc request
                                                    :token jwt
                                                    :redirect-url redirect-url
                                                    :device-info (request/device-info request))))]
    (cond
      (nil? login-result)
      {:redirect-url redirect-url}
      ;; Login succeeded
      (:success? login-result)
      (select-keys login-result [:session :redirect-url :jwt-data])

      :else
      (throw (ex-info (or (str (:message login-result)) "JWT authentication failed")
                      {:status-code 401})))))

(defn jwt->session
  "Given a JWT, return a valid session token for the associated user (creating the user if necessary)."
  [jwt request]
  (-> (session-data jwt (assoc request :token-exchange? true)) :session :key))

(defenterprise jwt-bearer-grant-enabled?
  "Return whether JWT authentication is enabled and configured.

  The JWT bearer grant (RFC 7523) requires this."
  :feature :sso-jwt
  []
  (sso-settings/jwt-enabled-and-configured))

(defn- throw-react-sdk-embedding-disabled
  []
  (throw
   (ex-info (tru "Embedding SDK for React is disabled. Enable it in the embedding settings.")
            {:status        "error-embedding-sdk-disabled"
             :status-code   402
             :response/keys #{:status}})))

(defn- throw-simple-embedding-disabled
  []
  (throw
   (ex-info (tru "You need to turn on modular embedding in the embedding settings.")
            {:status        "error-embedding-simple-disabled"
             :status-code   402
             :response/keys #{:status}})))

(defn ^:private generate-response-token
  [session jwt-data]
  (response/response
   {:status :ok
    :id     (:key session)
    :exp    (:exp jwt-data)
    :iat    (:iat jwt-data)}))

(defn ^:private redirect-to-idp
  [idp redirect]
  (let [return-to-param (if (str/includes? idp "?") "&return_to=" "?return_to=")]
    (response/redirect
     (str idp
          (when redirect
            (str return-to-param redirect))))))

(defn- handle-jwt-sso-request
  [request]
  (premium-features/assert-has-feature :sso-jwt (tru "JWT-based authentication"))
  (let [jwt (sso.i/request-jwt request)
        result (session-data jwt request)
        is-react-sdk? (embed.util/has-react-sdk-header? request)
        is-embedded-analytics-js? (embed.util/has-embedded-analytics-js-header? request)
        is-modular-embedding? (or is-react-sdk? is-embedded-analytics-js?)
        redirect (get-in request [:params :redirect])]
    (cond
      ;; Embedding feature checks
      (and is-react-sdk? (not (embed.settings/enable-embedding-sdk)))
      (throw-react-sdk-embedding-disabled)

      (and is-embedded-analytics-js? (not (embed.settings/enable-embedding-modular)))
      (throw-simple-embedding-disabled)

      (and is-modular-embedding? jwt)
      (generate-response-token (:session result) (:jwt-data result))

      ;; JWT provided - use auth-identity/login!
      jwt
      (request/set-session-cookies request
                                   (response/redirect (:redirect-url result))
                                   (:session result)
                                   (t/zoned-date-time (t/zone-id "GMT")))

      ;; No JWT - return IdP URL for modular embedding or redirect
      is-modular-embedding?
      (response/response {:url (sso-settings/jwt-identity-provider-uri)
                          :method "jwt"})

      :else
      (redirect-to-idp (sso-settings/jwt-identity-provider-uri) redirect))))

(defmethod sso.i/sso-get :jwt
  [request]
  (with-jwt-throttling #(handle-jwt-sso-request request)))

(defmethod sso.i/sso-post :jwt
  [request]
  (with-jwt-throttling #(handle-jwt-sso-request request)))
