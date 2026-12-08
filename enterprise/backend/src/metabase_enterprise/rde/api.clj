(ns metabase-enterprise.rde.api
  "Admin-approved onboarding handoff to Metabase Code."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase-enterprise.rde.db :as rde.db]
   [metabase-enterprise.rde.settings :as rde.settings]
   [metabase.api-keys.models.api-key :as api-key]
   [metabase.api-keys.schema :as-alias api-key.schema]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.appearance.core :as appearance]
   [metabase.driver.util :as driver.u]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as global-system]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.request.core :as request]
   [metabase.settings.core :as setting]
   [metabase.system.core :as system]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr]
   [metabase.util.secret :as u.secret])
  (:import
   (java.net URI)
   (java.nio.charset StandardCharsets)
   (java.security KeyFactory MessageDigest SecureRandom)
   (java.security.interfaces RSAPublicKey)
   (java.security.spec MGF1ParameterSpec X509EncodedKeySpec)
   (java.util Arrays Base64)
   (javax.crypto Cipher)
   (javax.crypto.spec GCMParameterSpec OAEPParameterSpec PSource$PSpecified SecretKeySpec)))

(set! *warn-on-reflection* true)

(def ^:private ticket-lifetime-seconds 120)

(def ^:private tickets
  (global-system/mutable-component-handle ::tickets (constantly {})))

(defn- utf8 [^String value]
  (.getBytes value StandardCharsets/UTF_8))

(defn- base64url [^bytes value]
  (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) value))

(defn- decode-base64url [^String value]
  (.decode (Base64/getUrlDecoder) value))

(defn- recipient-key [encoded]
  (api/check-400 (and (string? encoded) (<= (count encoded) 1024)
                      (re-matches #"[A-Za-z0-9_-]+" encoded))
                 (tru "Start a new connection from Metabase Code."))
  (let [key (try
              (.generatePublic (KeyFactory/getInstance "RSA") (X509EncodedKeySpec. (decode-base64url encoded)))
              (catch Exception _ nil))]
    (api/check-400 (and (instance? RSAPublicKey key)
                        (= 2048 (.bitLength (.getModulus ^RSAPublicKey key))))
                   (tru "Metabase Code must provide a 2048-bit RSA public key."))
    key))

(defn- secure-site-url [url]
  (let [uri (try (URI. url) (catch Exception _ nil))]
    (api/check-400 (and uri (.getHost uri)
                        (nil? (.getUserInfo uri)) (nil? (.getQuery uri)) (nil? (.getFragment uri))
                        (or (= "https" (.getScheme uri))
                            (and (= "http" (.getScheme uri))
                                 (contains? #{"127.0.0.1" "localhost" "[::1]"} (.getHost uri)))))
                   (tru "Metabase Code requires an HTTPS site URL. HTTP is allowed only for local development.")))
  url)

(defn- proof-matches? [{:keys [code-challenge]} verifier]
  (and (string? verifier) (re-matches #"[A-Za-z0-9_-]{43,128}" verifier)
       (MessageDigest/isEqual (utf8 code-challenge)
                              (utf8 (base64url (.digest (MessageDigest/getInstance "SHA-256") (utf8 verifier)))))))

(defn- prune-expired-tickets [entries now-ms]
  (into {} (filter (fn [[_ {:keys [expires-at-ms]}]] (>= expires-at-ms now-ms))) entries))

(defn- mint-ticket! [user-id binding]
  (let [ticket (str (random-uuid))
        now-ms (t/to-millis-from-epoch (t/instant))]
    (mc/swap! tickets
              #(assoc (prune-expired-tickets % now-ms) ticket
                      (assoc binding :user-id user-id :expires-at-ms (+ now-ms (u/seconds->ms ticket-lifetime-seconds)))))
    ticket))

(defn- consume-ticket! [ticket verifier]
  (let [now-ms (t/to-millis-from-epoch (t/instant))
        [before after] (mc/swap-vals! tickets
                                      (fn [entries]
                                        (let [entries (prune-expired-tickets entries now-ms)]
                                          (if (some-> (get entries ticket) (proof-matches? verifier))
                                            (dissoc entries ticket)
                                            entries))))
        entry (get before ticket)]
    (when (and entry (not (contains? after ticket)) (>= (:expires-at-ms entry) now-ms)
               (proof-matches? entry verifier))
      entry)))

(defn- encrypt-bundle [ticket {:keys [public-key state site-url]} bundle]
  (let [random        (SecureRandom.)
        key           (byte-array 32)
        iv            (byte-array 12)
        _             (.nextBytes random key)
        _             (.nextBytes random iv)
        cipher        (Cipher/getInstance "AES/GCM/NoPadding")
        _             (.init cipher Cipher/ENCRYPT_MODE (SecretKeySpec. key "AES") (GCMParameterSpec. 128 iv))
        _             (.updateAAD cipher (utf8 (str ticket "\n" state "\n" site-url)))
        ciphertext    (.doFinal cipher (utf8 (json/encode bundle)))
        rsa           (Cipher/getInstance "RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
        _             (.init rsa Cipher/ENCRYPT_MODE ^RSAPublicKey public-key
                             (OAEPParameterSpec. "SHA-256" "MGF1" MGF1ParameterSpec/SHA256 PSource$PSpecified/DEFAULT))]
    {:version       1
     :encrypted_key (base64url (.doFinal rsa key))
     :iv            (base64url iv)
     :ciphertext    (base64url (Arrays/copyOfRange ciphertext 0 (- (alength ciphertext) 16)))
     :tag           (base64url (Arrays/copyOfRange ciphertext (- (alength ciphertext) 16) (alength ciphertext)))}))

(defn- check-handoff-enabled []
  (api/check (rde.settings/metabase-code-handoff-enabled) 403
             (tru "Metabase Code handoff is disabled in Admin Settings.")))

(defn- nonblank [value]
  (when-not (str/blank? value) value))

(defn- site-url []
  (some-> (system/site-url) (str/replace #"/+$" "")))

(defn- check-secure-request [http-request]
  (let [url (secure-site-url (site-url))]
    (when (= "https" (.getScheme (URI. url)))
      (api/check (= :https (request/https-state http-request)) 403
                 (tru "Metabase Code requires an HTTPS connection.")))))

(defn- git-sync-config []
  {:enabled (boolean (setting/get :remote-sync-enabled))
   :url     (setting/get :remote-sync-url)
   :branch  (setting/get :remote-sync-branch)})

(defn- database-summary [{:keys [id engine settings router_database_id] db-name :name :as db}]
  {:id         id
   :name       db-name
   :engine     (name engine)
   :workspaces (boolean (and (premium-features/enable-workspaces?)
                             (true? (or (:database-enable-workspaces settings)
                                        (get settings "database-enable-workspaces")))
                             (nil? router_database_id)
                             (driver.u/supports? (keyword engine) :workspace db)))})

(defn- database-config [{:keys [details write_data_details] :as db}]
  ;; A plain map preserves the decrypted credentials through JSON serialization.
  (assoc (database-summary db)
         :details details
         :write_details (when (seq write_data_details) (merge details write_data_details))))

(def ^:private api-key-name-prefix "Metabase Code (")

(defn- create-admin-api-key! [user-id]
  (request/do-with-current-user
   {:metabase-user-id user-id :is-superuser? true}
   (fn []
     (-> (api-key/create-api-key-with-new-user!
          {:key-name (str api-key-name-prefix (random-uuid) ")")
           :group-id (u/the-id (perms/admin-group))})
         :unmasked_key
         u.secret/expose))))

(mr/def ::database-summary
  "Database metadata included in the Metabase Code handoff."
  [:map [:id pos-int?] [:name :string] [:engine :string] [:workspaces :boolean]])

(mr/def ::git-sync
  "Git integration settings shown in the Metabase Code handoff."
  [:map [:enabled :boolean] [:url [:maybe :string]] [:branch [:maybe :string]]])

(api.macros/defendpoint :get "/summary"
  :- [:map
      [:site_url [:maybe :string]]
      [:site_name :string]
      [:user_email :string]
      [:handoff_enabled :boolean]
      [:has_licence_token :boolean]
      [:git_sync [:merge ::git-sync [:map [:has_token :boolean]]]]
      [:databases [:sequential ::database-summary]]
      [:api_keys [:sequential [:map
                               [:id pos-int?]
                               [:name :string]
                               [:masked_key :string]
                               [:created_at ::api-key.schema/timestamp]]]]]
  "Preview the assets shared with Metabase Code and list the keys minted by previous handoffs."
  []
  (api/check-superuser)
  {:site_url          (site-url)
   :site_name         (appearance/site-name)
   :user_email        (:email @api/*current-user*)
   :handoff_enabled   (rde.settings/metabase-code-handoff-enabled)
   :has_licence_token (some? (nonblank (premium-features/premium-embedding-token)))
   :git_sync          (assoc (git-sync-config) :has_token (some? (nonblank (setting/get :remote-sync-token))))
   :databases         (mapv database-summary (rde.db/databases))
   :api_keys          (rde.db/handoff-api-keys api-key-name-prefix)})

(defn- private-response [body]
  {:status 200, :headers {"Cache-Control" "no-store"}, :body body})

(mr/def ::ticket-response
  "A single-use Metabase Code connection ticket."
  [:map [:ticket :string] [:site_url :string] [:expires_in pos-int?]])

(api.macros/defendpoint :post "/ticket"
  :- [:map {:openapi/response-schema ::ticket-response} [:status [:= 200]] [:body ::ticket-response]]
  "Mint a single-use Metabase Code connection ticket for the current administrator."
  [_route-params _query-params
   {:keys [public_key code_challenge state]} :- [:map
                                                 [:public_key :string]
                                                 [:code_challenge [:re #"[A-Za-z0-9_-]{43}"]]
                                                 [:state [:string {:min 1 :max 256}]]]
   http-request]
  (api/check-superuser)
  (check-handoff-enabled)
  (check-secure-request http-request)
  (let [url (secure-site-url (site-url))
        key (recipient-key public_key)]
    (api/check-400 (nonblank url) (tru "Set the site URL before connecting to Metabase Code."))
    (private-response {:ticket     (mint-ticket! api/*current-user-id* {:public-key key :code-challenge code_challenge :state state :site-url url})
                       :site_url   url
                       :expires_in ticket-lifetime-seconds})))

(mr/def ::onboarding-bundle
  "The configuration and credentials exchanged with Metabase Code."
  [:map
   [:instance [:map [:url [:maybe :string]] [:site_name :string] [:user_email :string] [:api_key :string]]]
   [:licence_token [:maybe :string]]
   [:git_sync [:merge ::git-sync [:map [:type :string] [:token [:maybe :string]]]]]
   [:databases [:sequential [:merge ::database-summary
                             [:map [:details [:maybe :map]] [:write_details [:maybe :map]]]]]]])

(mr/def ::encrypted-bundle
  "The recipient-bound authenticated encrypted onboarding bundle."
  [:map [:version [:= 1]] [:encrypted_key :string] [:iv :string] [:ciphertext :string] [:tag :string]])

(api.macros/defendpoint :post "/exchange"
  :- [:or {:openapi/response-schema ::encrypted-bundle}
      [:map [:status [:= 200]] [:body ::encrypted-bundle]]
      [:map [:status [:= 401]] [:body [:map [:error :string] [:message :string]]]]]
  "Redeem an administrator-approved ticket using the requesting app's proof key."
  [_route-params _query-params
   {:keys [ticket code_verifier]} :- [:maybe [:map
                                              [:ticket {:optional true} [:maybe :string]]
                                              [:code_verifier {:optional true} [:maybe :string]]]]
   http-request]
  (check-handoff-enabled)
  (check-secure-request http-request)
  (if-let [{:keys [user-id site-url] :as binding} (consume-ticket! ticket code_verifier)]
    (let [email  (api/check-403 (rde.db/active-admin-email user-id))
          _      (api/check-400 (= site-url (secure-site-url (metabase-enterprise.rde.api/site-url)))
                                (tru "The site URL changed. Start a new connection from Metabase Code."))
          bundle {:instance      {:url site-url, :site_name (appearance/site-name), :user_email email}
                  :licence_token (nonblank (premium-features/premium-embedding-token))
                  :git_sync      (assoc (git-sync-config)
                                        :type (name (or (setting/get :remote-sync-type) :read-only))
                                        :token (nonblank (setting/get :remote-sync-token)))
                  :databases     (mapv database-config (rde.db/databases))}]
      (private-response (encrypt-bundle ticket binding (assoc-in bundle [:instance :api_key] (create-admin-api-key! user-id)))))
    {:status 401
     :body   {:error   "invalid_or_expired_ticket"
              :message "This connection ticket is invalid or expired. Try connecting again."}}))

(defn- +auth-except-exchange [handler]
  (let [authenticated-handler (+auth handler)]
    (fn [{:keys [request-method path-info] :as request} respond raise]
      (let [respond (fn [response]
                      (respond (assoc-in response [:headers "Cache-Control"] "no-store")))]
        (if (and (= request-method :post) (= path-info "/exchange"))
          (handler request respond raise)
          (authenticated-handler request respond raise))))))

(def ^{:arglists '([request respond raise])} routes
  "Ring routes for `/api/ee/rde`."
  (api.macros/ns-handler *ns* +auth-except-exchange))
