(ns metabase-enterprise.metabot.schema
  "Malli schemas for the metabot module."
  (:require
   [metabase.metabot.scope :as scope]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::metabot-limit.max-usage
  "The `:max_usage` of a Metabot usage limit: a non-negative integer, or nil for no limit."
  [:maybe [:int {:min 0}]])

(def ^:private metabot-group-limit-properties
  "The schema of each property of a MetabotGroupLimit."
  {:group_id  ms/PositiveInt
   :max_usage ::metabot-limit.max-usage
   :id        ms/PositiveInt})

(mr/def ::metabot-group-limit
  "A MetabotGroupLimit as selected from the app DB: every column of `:metabot_group_limit`."
  (mu/map-of
   metabot-group-limit-properties
   {:required         [:id]
    :optional         [:group_id]
    :optional-not-nil [:max_usage]}))

(mr/def ::metabot-group-limit.update
  "What an update (or insert) of a MetabotGroupLimit accepts: every column of `:metabot_group_limit` except `id`, all optional."
  (mu/map-of
   metabot-group-limit-properties
   {:optional         [:group_id]
    :optional-not-nil [:max_usage]}))

(def ^:private metabot-instance-limit-properties
  "The schema of each property of a MetabotInstanceLimit."
  {:tenant_id ms/PositiveInt
   :max_usage ::metabot-limit.max-usage
   :id        ms/PositiveInt})

(mr/def ::metabot-instance-limit
  "A MetabotInstanceLimit as selected from the app DB: every column of `:metabot_instance_limit`."
  (mu/map-of
   metabot-instance-limit-properties
   {:required         [:id]
    :optional         [:tenant_id]
    :optional-not-nil [:max_usage]}))

(mr/def ::metabot-instance-limit.update
  "What an update (or insert) of a MetabotInstanceLimit accepts: every column of `:metabot_instance_limit` except `id`, all optional."
  (mu/map-of
   metabot-instance-limit-properties
   {:optional         [:tenant_id]
    :optional-not-nil [:max_usage]}))

(def ^:private metabot-tenant-settings-properties
  "The schema of each property of a MetabotTenantSettings."
  {:id                 ms/PositiveInt
   :tenant_id          ms/PositiveInt
   :default_model      [:and ms/NonBlankString [:string {:max 254}]]
   :mini_model         [:and ms/NonBlankString [:string {:max 254}]]
   :chat_system_prompt ms/NonBlankString
   :nlq_system_prompt  ms/NonBlankString
   :sql_system_prompt  ms/NonBlankString
   :disabled_tools     [:sequential ms/NonBlankString]})

(mr/def ::metabot-tenant-settings
  "A MetabotTenantSettings as selected from the app DB: every column of `:metabot_tenant_settings`."
  (mu/map-of
   metabot-tenant-settings-properties
   {:required [:id :tenant_id]
    :optional [:default_model :mini_model :chat_system_prompt :nlq_system_prompt :sql_system_prompt
               :disabled_tools]}))

(mr/def ::metabot-tenant-settings.update
  "What an update of a MetabotTenantSettings accepts: the model, prompt and tool columns, all optional. Nil empties a
  column."
  (mu/map-of
   metabot-tenant-settings-properties
   {:optional [:default_model :mini_model :chat_system_prompt :nlq_system_prompt :sql_system_prompt
               :disabled_tools]}))

(mr/def ::metabot-permissions.perm-type
  "The `:perm_type` of a MetabotPermissions: one of the Metabot permission types."
  (into [:enum {:decode/normalize keyword}] (sort scope/perm-types)))

(mr/def ::metabot-permissions.perm-value
  "The `:perm_value` of a MetabotPermissions: a value some Metabot permission type takes."
  (into [:enum {:decode/normalize keyword}] (distinct (mapcat (comp :values val) scope/metabot-permissions))))

(defn check-perm-value-fits-type
  "Returns `row`, a MetabotPermissions or a part of one, or throws a 400 when it holds both `:perm_type` and `:perm_value`
  and the value is not one of the values of the type."
  [{:keys [perm_type perm_value] :as row}]
  (when (and (map? row)
             (contains? row :perm_type)
             (contains? row :perm_value)
             (not (some #{(some-> perm_value keyword)}
                        (get-in scope/metabot-permissions [(some-> perm_type keyword) :values]))))
    (throw (ex-info (tru "Invalid perm_value {0} for perm_type {1}." (some-> perm_value name) (some-> perm_type name))
                    {:status-code 400})))
  row)

(def ^:private metabot-permissions-properties
  "The schema of each property of a MetabotPermissions."
  {:group_id   ms/PositiveInt
   :perm_type  ::metabot-permissions.perm-type
   :perm_value ::metabot-permissions.perm-value
   :id         ms/PositiveInt})

(mr/def ::metabot-permissions
  "A MetabotPermissions as selected from the app DB: every column of `:metabot_permissions`."
  [:merge
   [:map {:closed true, :decode/normalize {:leave check-perm-value-fits-type}}]
   (mu/map-of
    metabot-permissions-properties
    {:required         [:id]
     :optional         [:group_id]
     :optional-not-nil [:perm_type :perm_value]})])

(mr/def ::metabot-permissions.update
  "What an update (or insert) of a MetabotPermissions accepts: every column of `:metabot_permissions` except `id`, all
  optional, whose `:perm_value` is one of the values of its `:perm_type`."
  [:merge
   [:map {:closed true, :decode/normalize {:leave check-perm-value-fits-type}}]
   (mu/map-of
    metabot-permissions-properties
    {:optional         [:group_id]
     :optional-not-nil [:perm_type :perm_value]})])
