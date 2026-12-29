(ns metabase-enterprise.metabot.api.tenant-settings
  "`/api/ee/ai-controls/tenant-settings` routes"
  (:require
   [medley.core :as m]
   [metabase-enterprise.metabot.db :as metabot.db]
   [metabase-enterprise.metabot.models.metabot-tenant-settings :as metabot-tenant-settings]
   [metabase-enterprise.metabot.tenant-settings :as tenant-settings]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.llm.provider :as llm.provider]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.tenants.core :as tenants]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]))

(def ^:private TenantSettingsResponse
  [:map {:closed true}
   [:tenant_id          ms/PositiveInt]
   [:default_model      [:maybe :string]]
   [:mini_model         [:maybe :string]]
   [:chat_system_prompt [:maybe :string]]
   [:nlq_system_prompt  [:maybe :string]]
   [:sql_system_prompt  [:maybe :string]]
   [:disabled_tools     [:maybe [:sequential :string]]]])

(defn- present-tenant-settings
  [settings]
  (select-keys settings [:tenant_id :default_model :mini_model
                         :chat_system_prompt :nlq_system_prompt :sql_system_prompt
                         :disabled_tools]))

(defn- checked-model-ref
  "The canonical form of `model-ref`. Throws a 400 when it is malformed or names a connection that does not exist."
  [model-ref]
  (metabot.settings/validate-model-ref! model-ref)
  (let [connection-key (llm.provider/model-ref->connection-key model-ref)]
    (when-not (llm.provider/connection connection-key)
      (throw (ex-info (tru "There is no AI provider connection {0}." (pr-str connection-key))
                      {:status-code 400 :value model-ref}))))
  (llm.provider/canonical-model-ref model-ref))

(defn- checked-model-refs
  "`settings` with [[checked-model-ref]] applied to the models that it sets."
  [settings]
  (reduce #(m/update-existing %1 %2 (fn [model-ref] (some-> model-ref checked-model-ref)))
          settings
          [:default_model :mini_model]))

(defn- checked-disabled-tools
  "`tool-names` without duplicates, or nil when there are none. Throws a 400 when a name is neither in the tool catalog
  nor in `stored`, the names that the tenant has now. So a tool that was removed since then never blocks a save."
  [tool-names stored]
  (let [known (into (set stored) (map :name) (profiles/tool-catalog))]
    (doseq [tool-name tool-names]
      (api/check-400 (known tool-name) (tru "Unknown Metabot tool: {0}" tool-name)))
    (not-empty (vec (distinct tool-names)))))

(defn- checked-settings
  "`settings` for the tenant with `tenant-id`, with every value that they set checked and in its stored form."
  [tenant-id settings]
  (-> (checked-model-refs settings)
      (m/update-existing :disabled_tools
                         #(checked-disabled-tools % (:disabled_tools (metabot.db/tenant-settings tenant-id))))))

(api.macros/defendpoint :get "/tools"
  :- [:sequential [:map {:closed true}
                   [:name        :string]
                   [:description :string]]]
  "Get the Metabot tools that can be disabled for a tenant, sorted by name."
  []
  (api/check-superuser)
  (profiles/tool-catalog))

(api.macros/defendpoint :get "/"
  :- [:sequential TenantSettingsResponse]
  "Get the AI settings of every tenant that has some. A null value means that the tenant has not set it."
  []
  (api/check-superuser)
  (map present-tenant-settings (metabot.db/all-tenant-settings)))

(api.macros/defendpoint :put "/:tenant-id"
  :- TenantSettingsResponse
  "Update the AI settings of a tenant. Pass null to remove a value. An absent key does not change."
  [{:keys [tenant-id]} :- [:map {:closed true} [:tenant-id ms/PositiveInt]]
   _query-params
   body :- [:map {:closed true}
            [:default_model      {:optional true} [:maybe [:string {:max 254}]]]
            [:mini_model         {:optional true} [:maybe [:string {:max 254}]]]
            [:chat_system_prompt {:optional true} [:maybe ms/NonBlankString]]
            [:nlq_system_prompt  {:optional true} [:maybe ms/NonBlankString]]
            [:sql_system_prompt  {:optional true} [:maybe ms/NonBlankString]]
            [:disabled_tools     {:optional true} [:maybe [:sequential ms/NonBlankString]]]]]
  (api/check-superuser)
  (api/check-404 (get (tenants/tenants-by-ids [tenant-id]) tenant-id))
  (u/prog1 (present-tenant-settings
            (metabot-tenant-settings/set-tenant-settings! tenant-id (checked-settings tenant-id body)))
    (tenant-settings/clear-tenant-settings-cache!)))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/ai-controls/tenant-settings` routes."
  (api.macros/ns-handler *ns* +auth))
