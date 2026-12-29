(ns metabase-enterprise.sso.integrations.sso-utils
  "Functions shared by the various SSO implementations"
  (:require
   [clojure.string :as str]
   [metabase-enterprise.sso.settings :as ee-sso-settings]
   [metabase.api.common :as api]
   [metabase.appearance.core :as appearance]
   [metabase.premium-features.core :as premium-features]
   [metabase.settings.core :as setting]
   [metabase.sso.settings :as sso-settings]
   [metabase.system.core :as system]
   [metabase.util :as u]
   [metabase.util.i18n :refer [trs tru]]
   [metabase.util.log :as log])
  (:import
   (java.net URI URISyntaxException)))

(set! *warn-on-reflection* true)

(defn sp-cert-keystore-details
  "The configured SAML keystore as a certificate store map usable by the saml20-clj library, or nil if a part of it
  isn't set. All parts come from one configuration."
  []
  (setting/with-grouped-read
    ;; Without the SAML feature the settings read as their defaults, and only the password has one.
    (premium-features/do-with-current-features
     (fn []
       (when-let [path (ee-sso-settings/saml-keystore-path)]
         (when-let [password (ee-sso-settings/saml-keystore-password)]
           (when-let [key-name (ee-sso-settings/saml-keystore-alias)]
             {:filename path
              :password password
              :alias    key-name})))))))

(defn maybe-throw-user-provisioning
  "Throw an error if `user-provisioning-enabled?` is falsey, indicating new user creation is not allowed."
  [user-provisioning-type]
  (when (not user-provisioning-type)
    (throw (ex-info (trs "Sorry, but you''ll need a {0} account to view this page. Please contact your administrator."
                         (u/slugify (appearance/site-name))) {:status-code 401}))))

(defmulti check-user-provisioning
  "If `user-provisioning-enabled?` is false, then we should throw an error when attempting to create a new user."
  {:arglists '([model])}
  keyword)

(defmethod check-user-provisioning :saml
  [_]
  (maybe-throw-user-provisioning (ee-sso-settings/saml-user-provisioning-enabled?)))

(defmethod check-user-provisioning :ldap
  [_]
  (maybe-throw-user-provisioning (ee-sso-settings/ldap-user-provisioning-enabled?)))

(defmethod check-user-provisioning :jwt
  [_]
  (maybe-throw-user-provisioning (ee-sso-settings/jwt-user-provisioning-enabled?)))

(defmethod check-user-provisioning :slack-connect
  [_]
  (maybe-throw-user-provisioning (sso-settings/slack-connect-user-provisioning-enabled)))

(defmethod check-user-provisioning :oidc
  [_]
  (maybe-throw-user-provisioning (ee-sso-settings/oidc-user-provisioning-enabled?)))

(defn relative-uri?
  "Checks that given `uri` is not an absolute (so no scheme and no host)."
  [uri]
  (let [^URI uri (if (string? uri)
                   (try
                     (URI. uri)
                     (catch URISyntaxException _
                       nil))
                   uri)]
    (or (nil? uri)
        (and (nil? (.getHost uri))
             (nil? (.getScheme uri))))))

(defn check-sso-redirect
  "Check if open redirect is being exploited in SSO. If so, or if the redirect-url is invalid, throw a 400."
  [redirect-url]
  (try
    (let [redirect (some-> redirect-url (URI.))
          our-host (some-> (system/site-url) (URI.) (.getHost))]
      (api/check-400 (or (nil? redirect-url)
                         (relative-uri? redirect)
                         (and our-host (= (.getHost redirect) our-host))))
      redirect-url)
    (catch Exception e
      (log/errorf "Invalid redirect URL: %s" (ex-message e))
      ;; Keep the ex-data to `:status-code` only, so the exceptions middleware returns the message as the body.
      (throw (ex-info (tru "Invalid redirect URL")
                      {:status-code 400})))))

(defn group-names->strings
  "Coerce a group-names value (a single string or a collection) into a sequence of the string names it contains.
  Non-string entries are ignored."
  [group-names]
  (into [] (filter string?) (cond-> group-names (string? group-names) vector)))

(defn group-names->ids
  "Translate a user's group names to a set of Metabase group IDs using the given group mappings."
  [group-names group-mappings]
  (->> (group-names->strings group-names)
       (map keyword)
       (mapcat group-mappings)
       set))

(defn all-mapped-group-ids
  "Returns the set of all Metabase group IDs that have configured mappings."
  [group-mappings]
  (-> group-mappings vals flatten set))

(defn stringify-valid-attributes
  "Remove all invalid attributes from passed user attributes, make sure all the remaining keys and values are strings.
  Multi-value attributes (vectors, lists, lazy seqs — produced by SAML/JWT for repeated attributes) are joined into a
  comma-separated string so that downstream code receives a usable string value."
  [attrs]
  (->> attrs
       (keep (fn [[key value]]
               (cond
                 (or (map? value) (nil? value))
                 (log/warnf "Dropping attribute '%s' with non-stringable value" (name key))

                 (str/starts-with? (name key) "@")
                 (log/warnf "Dropping attribute '%s', keys beginning with `@` are reserved" (name key))

                 (sequential? value)
                 [(u/qualified-name key) (str/join "," (map str value))]

                 :else
                 [(u/qualified-name key) (str value)])))
       (into {})))
