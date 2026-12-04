(ns metabase-enterprise.http-actions.schema
  "The schemas of the definitions of HTTP actions, which [[metabase-enterprise.http-actions.impl/validate!]] checks
  every write against, and of a test run of one."
  (:require
   [malli.core :as mc]
   [malli.util :as mut]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.actions.schema :as actions.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::http-action.identifier
  "The name of an HTTP action or of one of its parameters, which the SDK's TypeScript types use as a key."
  ::http-request.schema/name)

(mr/def ::http-action.key
  "A key of a map of an HTTP action that names a parameter or a template's slot, as JSON decodes it."
  [:and
   ::http-request.schema/template-key
   [:fn {:error/message "must start with a letter and hold only letters, digits and underscores"}
    #(boolean (re-matches #"[A-Za-z][A-Za-z0-9_]*" (u/qualified-name %)))]])

(defn- http-action-parameter
  "The schema of a typed parameter of an HTTP action of `type-name`, with the `entries` that type adds."
  [type-name & entries]
  (into [:map {:closed true}
         [:slug        ::http-action.identifier]
         [:type        [:= type-name]]
         [:name        {:optional true} :string]
         [:description {:optional true} [:maybe :string]]
         [:required    {:optional true} :boolean]
         [:hidden      {:optional true} :boolean]]
        entries))

(def ^:private http-action-list-items-entries
  "The entries of the items of a list parameter, by item type: that type's limits, which `items` takes in place of the
  parameter's own, and no slug or name, which the list has."
  {"string"   [[:max_length {:optional true} pos-int?]]
   "integer"  [[:min {:optional true} :int]
               [:max {:optional true} :int]]
   "number"   [[:min {:optional true} number?]
               [:max {:optional true} number?]]
   "date"     []
   "datetime" []
   "enum"     [[:values [:sequential {:min 1} :string]]]})

(mr/def ::http-action.list-items
  "What each item of a list parameter is: a `type` and that type's limits. There are no lists of lists, and no
  booleans."
  (into [:multi {:dispatch (fn [items] (some-> (when (map? items) (:type items)) u/qualified-name))}]
        (concat
         (for [[type-name entries] http-action-list-items-entries]
           [type-name (into [:map {:closed true} [:type [:= type-name]]] entries)])
         [[::mc/default [:map
                         [:type (into [:enum] (keys http-action-list-items-entries))]]]])))

(mr/def ::http-action.list-default
  "The default of a list parameter. Its items' type is a sibling's, `items.type`, which the schema can't read, so the
  value check types the items; every item type is a string or a number in JSON."
  [:sequential [:any {:json-schema {:anyOf [{:type "string"} {:type "number"}]}}]])

(mr/def ::http-action.parameter
  "A typed parameter of an HTTP action, which the server checks a value against before the call. `hidden` with a
  `default` makes a fixed value the caller can't set."
  [:multi {:dispatch (fn [parameter] (some-> (when (map? parameter) (:type parameter)) u/qualified-name))}
   ["string"   (http-action-parameter "string"
                                      [:default {:optional true} :string]
                                      [:max_length {:optional true} pos-int?])]
   ["integer"  (http-action-parameter "integer"
                                      [:default {:optional true} :int]
                                      [:min {:optional true} :int]
                                      [:max {:optional true} :int])]
   ["number"   (http-action-parameter "number"
                                      [:default {:optional true} number?]
                                      [:min {:optional true} number?]
                                      [:max {:optional true} number?])]
   ["boolean"  (http-action-parameter "boolean"
                                      [:default {:optional true} :boolean])]
   ["date"     (http-action-parameter "date"
                                      [:default {:optional true} :string])]
   ["datetime" (http-action-parameter "datetime"
                                      [:default {:optional true} :string])]
   ["enum"     (http-action-parameter "enum"
                                      [:values [:sequential {:min 1} :string]]
                                      [:default {:optional true} :string])]
   ["list"     (http-action-parameter "list"
                                      [:items [:ref ::http-action.list-items]]
                                      [:min_items {:optional true} [:int {:min 0 :max 1000}]]
                                      [:max_items {:optional true} [:int {:min 0 :max 1000}]]
                                      [:default {:optional true} [:ref ::http-action.list-default]])]
   [::mc/default [:map
                  [:type [:enum "string" "integer" "number" "boolean" "date" "datetime" "enum" "list"]]]]])

(mr/def ::http-action
  "The definition of an action of type `http_action`: its typed parameters, the names of the secrets and env values it
  uses, the request it sends and how it reads the response."
  [:map {:closed true}
   [:parameters {:optional true} [:sequential ::http-action.parameter]]
   [:secrets    {:optional true} [:sequential ::http-request.schema/name]]
   [:env        {:optional true} [:sequential ::http-request.schema/name]]
   [:request    ::http-request.schema/request-template]
   [:response   {:optional true} ::http-request.schema/response]])

(mr/def ::http-action-provider.parameter
  "How an action of type `http_action_provider` narrows a parameter of its template."
  [:map {:closed true}
   [:name        {:optional true} :string]
   [:description {:optional true} [:maybe :string]]
   [:required    {:optional true} :boolean]
   [:hidden      {:optional true} :boolean]
   [:default     {:optional true} [:or :string number? :boolean [:ref ::http-action.list-default]]]
   [:min         {:optional true} number?]
   [:max         {:optional true} number?]
   [:max_length  {:optional true} pos-int?]
   [:values      {:optional true} [:sequential {:min 1} :string]]
   [:min_items   {:optional true} [:int {:min 0 :max 1000}]]
   [:max_items   {:optional true} [:int {:min 0 :max 1000}]]
   [:items       {:optional true} [:map {:closed true}
                                   [:min        {:optional true} number?]
                                   [:max        {:optional true} number?]
                                   [:max_length {:optional true} pos-int?]
                                   [:values     {:optional true} [:sequential {:min 1} :string]]]]])

(mr/def ::http-action-provider
  "The definition of an action of type `http_action_provider`: the template it uses, as `provider/template`, the values
  of the template's config, the secret and env value each of the template's slots reads when it isn't the one the slot
  names, how it narrows the template's parameters, its timeout and identity overrides, and how it narrows the
  template's cache: `false` to keep no result, or a TTL that lowers the template's."
  [:map {:closed true}
   [:template      [:re {:error/message "must be provider/template"} #"^[A-Za-z0-9_-]+/[A-Za-z0-9_-]+(?![\s\S])"]]
   [:config        {:optional true} [:map-of ::http-action.key [:or :string number? :boolean]]]
   [:secrets       {:optional true} [:map-of ::http-action.key ::http-request.schema/name]]
   [:env           {:optional true} [:map-of ::http-action.key ::http-request.schema/name]]
   [:parameters    {:optional true} [:map-of ::http-action.key ::http-action-provider.parameter]]
   [:timeout_ms    {:optional true} [:int {:min 1 :max 30000}]]
   [:sign_identity {:optional true} :boolean]
   [:cache         {:optional true} [:or [:= false] ::http-request.schema/cache]]])

(mr/def ::provider.id
  "The id of a provider or of one of its templates, which an action of type `http_action_provider` names as
  `provider/template`."
  [:re {:error/message "must start with a lowercase letter and hold only lowercase letters, digits and underscores"}
   #"^[a-z][a-z0-9_]*(?![\s\S])"])

(mr/def ::provider.secret-slot
  "A secret slot of a provider: the name of the secret it reads unless an action binds it to another, its label and
  description, and the origins it may be sent to, which the editor fills in when an admin creates the secret."
  [:map {:closed true}
   [:slot          ::http-request.schema/name]
   [:name          ms/NonBlankString]
   [:description   ms/NonBlankString]
   [:allowed_hosts ::http-request.schema/allowed-hosts]])

(mr/def ::provider.env-slot
  "An env slot of a provider: the name of the env value it reads unless an action binds it to another, its label and
  description, and the root URL it reads when the instance hasn't set that value."
  [:map {:closed true}
   [:slot        ::http-request.schema/name]
   [:name        ms/NonBlankString]
   [:description ms/NonBlankString]
   [:default     {:optional true} ::http-request.schema/root-url]])

(mr/def ::provider.config
  "An entry of the config of a template: a typed parameter, labelled by its `name`, whose value an action that uses the
  template fixes."
  [:and
   ::http-action.parameter
   [:fn {:error/message "a config value is written into text once, so it can't be a list"}
    #(not= "list" (some-> % :type u/qualified-name))]
   [:map [:name ms/NonBlankString]]])

(mr/def ::provider.template
  "A template of a provider: what an action of type `http_action_provider` that names it sends. Its request and
  response are those of an `http_action`, its `{{secrets.*}}` and `{{env.*}}` placeholders name its provider's slots,
  and its `{{config.*}}` placeholders its config entries. The timeout and identity of its request are its own keys,
  which an action may override."
  [:map {:closed true}
   [:id            ::provider.id]
   [:name          ms/NonBlankString]
   [:description   ms/NonBlankString]
   [:config        {:optional true} [:sequential ::provider.config]]
   [:parameters    {:optional true} [:sequential ::http-action.parameter]]
   [:request       (reduce mut/dissoc ::http-request.schema/request-template [:timeout_ms :sign_identity])]
   [:response      ::http-request.schema/response]
   [:timeout_ms    {:optional true} [:int {:min 1 :max 30000}]]
   [:sign_identity {:optional true} :boolean]])

(mr/def ::provider
  "A provider of the templates that actions of type `http_action_provider` use, which Metabase ships: a service, the
  secret and env slots its templates read, and the templates."
  [:map {:closed true}
   [:id        ::provider.id]
   [:name      ms/NonBlankString]
   [:icon      ms/NonBlankString]
   [:secrets   {:optional true} [:sequential ::provider.secret-slot]]
   [:env       {:optional true} [:sequential ::provider.env-slot]]
   [:templates [:sequential {:min 1} ::provider.template]]])

(mr/def ::http-action.draft
  "An HTTP action that isn't saved, as its editor tests it: its type and the definition of that type."
  [:map {:closed true}
   [:type                 ::actions.schema/type]
   [:http_action          {:optional true} [:maybe ::lib.schema.common/open-json.object]]
   [:http_action_provider {:optional true} [:maybe ::lib.schema.common/open-json.object]]])

(mr/def ::http-action.resolved
  "What an HTTP action of type `http_action_provider` resolves to: the `http_action` definition, and the default of each
  env value it relies on that its provider gives, by the env name."
  [:map {:closed true}
   [:http_action  ::http-action]
   [:env_defaults [:map-of :string :string]]])

(mr/def ::http-action.test-run
  "What a test run of an HTTP action shows: the request as sent and, when one arrived, the raw response, and either the
  `result` fields or, when the request failed once rendered, the `error`, which names the `failure_when` condition
  that made a success status fail by its index and path."
  [:map {:closed true}
   [:request  [:map {:closed true}
               [:method  :string]
               [:url     :string]
               [:headers [:map-of :string :string]]
               [:body    [:maybe :string]]]]
   [:response {:optional true} [:map {:closed true}
                                [:status    :int]
                                [:headers   [:map-of :string :any]]
                                [:body      :string]
                                [:truncated :boolean]]]
   [:result   {:optional true} [:map-of :keyword :any]]
   [:error    {:optional true} [:map {:closed true}
                                [:message           :string]
                                [:error-code        :string]
                                [:failure-condition {:optional true} [:map {:closed true}
                                                                      [:index :int]
                                                                      [:path  :string]]]]]])
