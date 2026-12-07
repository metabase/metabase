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
   [metabase.llm.provider :as llm.provider]
   [metabase.llm.settings :as llm.settings]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.request.core :as request]
   [metabase.settings.core :as setting]
   [metabase.system.core :as system]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.registry :as mr]
   [metabase.util.secret :as u.secret]))

(def ^:private ticket-lifetime-seconds 120)

(def ^:private tickets
  (global-system/mutable-component-handle ::tickets (constantly {})))

(def ^:private provider-order ["anthropic" "openai" "openrouter" "mistral"])

(defn- prune-expired-tickets [entries now-ms]
  (into {} (filter (fn [[_ {:keys [expires-at-ms]}]] (>= expires-at-ms now-ms))) entries))

(defn- mint-ticket! [user-id]
  (let [ticket (str (random-uuid))
        now-ms (t/to-millis-from-epoch (t/instant))]
    (mc/swap! tickets
              #(assoc (prune-expired-tickets % now-ms) ticket
                      {:user-id user-id, :expires-at-ms (+ now-ms (u/seconds->ms ticket-lifetime-seconds))}))
    ticket))

(defn- consume-ticket! [ticket]
  (let [now-ms (t/to-millis-from-epoch (t/instant))
        [before] (mc/swap-vals! tickets #(prune-expired-tickets (dissoc % ticket) now-ms))
        entry (get before ticket)]
    (when (and entry (>= (:expires-at-ms entry) now-ms))
      entry)))

(defn- check-handoff-enabled []
  (api/check (rde.settings/metabase-code-handoff-enabled) 403
             (tru "Metabase Code handoff is disabled in Admin Settings.")))

(defn- nonblank [value]
  (when-not (str/blank? value) value))

(defn- site-url []
  (some-> (system/site-url) (str/replace #"/+$" "")))

(defn- llm-credential [provider model api-key]
  (when (and (some #{provider} provider-order) (nonblank model) (nonblank api-key))
    {:provider provider, :model model, :api_key api-key}))

(defn- llm-config []
  (let [{:keys [type model credentials]} (llm.provider/resolve-model-ref (setting/get :llm-metabot-provider))]
    (or (llm-credential type model (:api-key credentials))
        (let [by-type (group-by :type (llm.provider/connections))]
          (some (fn [provider]
                  (let [model (if (= provider "openai")
                                (llm.settings/llm-openai-model)
                                (llm.provider/default-model provider))]
                    (some #(llm-credential provider model (get-in % [:config :api-key])) (get by-type provider))))
                provider-order)))))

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

(mr/def ::llm-provider
  "The selected LLM provider and model for the Metabase Code handoff."
  [:map [:provider :string] [:model :string]])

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
      [:llm_provider [:maybe ::llm-provider]]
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
   :llm_provider      (some-> (llm-config) (dissoc :api_key))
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
  []
  (api/check-superuser)
  (check-handoff-enabled)
  (let [url (site-url)]
    (api/check-400 (nonblank url) (tru "Set the site URL before connecting to Metabase Code."))
    (private-response {:ticket     (mint-ticket! api/*current-user-id*)
                       :site_url   url
                       :expires_in ticket-lifetime-seconds})))

(mr/def ::onboarding-bundle
  "The configuration and credentials exchanged with Metabase Code."
  [:map
   [:instance [:map [:url [:maybe :string]] [:site_name :string] [:user_email :string] [:api_key :string]]]
   [:licence_token [:maybe :string]]
   [:llm [:maybe [:merge ::llm-provider [:map [:api_key :string]]]]]
   [:git_sync [:merge ::git-sync [:map [:type :string] [:token [:maybe :string]]]]]
   [:databases [:sequential [:merge ::database-summary
                             [:map [:details [:maybe :map]] [:write_details [:maybe :map]]]]]]])

(api.macros/defendpoint :post "/exchange"
  :- [:or {:openapi/response-schema ::onboarding-bundle}
      [:map [:status [:= 200]] [:body ::onboarding-bundle]]
      [:map [:status [:= 401]] [:body [:map [:error :string] [:message :string]]]]]
  "Exchange a single-use connection ticket for the Metabase Code onboarding bundle."
  [_route-params _query-params {:keys [ticket]} :- [:maybe [:map [:ticket {:optional true} [:maybe :string]]]]]
  (check-handoff-enabled)
  (if-let [{:keys [user-id]} (consume-ticket! ticket)]
    (let [email  (api/check-403 (rde.db/active-admin-email user-id))
          bundle {:instance      {:url (site-url), :site_name (appearance/site-name), :user_email email}
                  :licence_token (nonblank (premium-features/premium-embedding-token))
                  :llm           (llm-config)
                  :git_sync      (assoc (git-sync-config)
                                        :type (name (or (setting/get :remote-sync-type) :read-only))
                                        :token (nonblank (setting/get :remote-sync-token)))
                  :databases     (mapv database-config (rde.db/databases))}]
      (private-response (assoc-in bundle [:instance :api_key] (create-admin-api-key! user-id))))
    {:status 401
     :body   {:error   "invalid_or_expired_ticket"
              :message "This connection ticket is invalid or expired. Try connecting again."}}))

(defn- +auth-except-exchange [handler]
  (let [authenticated-handler (+auth handler)]
    (fn [{:keys [request-method path-info] :as request} respond raise]
      (if (and (= request-method :post) (= path-info "/exchange"))
        (handler request respond raise)
        (authenticated-handler request respond raise)))))

(def ^{:arglists '([request respond raise])} routes
  "Ring routes for `/api/ee/rde`."
  (api.macros/ns-handler *ns* +auth-except-exchange))
