(ns metabase-enterprise.http-actions.schema
  "The schemas of the definitions of HTTP actions, which [[metabase-enterprise.http-actions.impl/validate!]] checks
  every write against, and of a test run of one."
  (:require
   [malli.core :as mc]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.actions.schema :as actions.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]))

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
   [::mc/default [:map
                  [:type [:enum "string" "integer" "number" "boolean" "date" "datetime" "enum"]]]]])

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
   [:default     {:optional true} [:or :string number? :boolean]]
   [:min         {:optional true} number?]
   [:max         {:optional true} number?]
   [:max_length  {:optional true} pos-int?]
   [:values      {:optional true} [:sequential {:min 1} :string]]])

(mr/def ::http-action-provider
  "The definition of an action of type `http_action_provider`: the template it uses, as `provider/template`, the values
  of the template's config, the secret and env value each of the template's slots reads when it isn't the one the slot
  names, how it narrows the template's parameters, and its timeout and identity overrides."
  [:map {:closed true}
   [:template      [:re {:error/message "must be provider/template"} #"^[A-Za-z0-9_-]+/[A-Za-z0-9_-]+(?![\s\S])"]]
   [:config        {:optional true} [:map-of ::http-action.key [:or :string number? :boolean]]]
   [:secrets       {:optional true} [:map-of ::http-action.key ::http-request.schema/name]]
   [:env           {:optional true} [:map-of ::http-action.key ::http-request.schema/name]]
   [:parameters    {:optional true} [:map-of ::http-action.key ::http-action-provider.parameter]]
   [:timeout_ms    {:optional true} [:int {:min 1 :max 30000}]]
   [:sign_identity {:optional true} :boolean]])

(mr/def ::http-action.draft
  "An HTTP action that isn't saved, as its editor tests it: its type and the definition of that type."
  [:map {:closed true}
   [:type                 ::actions.schema/type]
   [:http_action          {:optional true} [:maybe ::lib.schema.common/open-json.object]]
   [:http_action_provider {:optional true} [:maybe ::lib.schema.common/open-json.object]]])

(mr/def ::http-action.test-run
  "What a test run of an HTTP action shows: the request as sent and, when one arrived, the raw response, and either the
  `result` fields or, when the request failed once rendered, the `error`."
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
                                [:message    :string]
                                [:error-code :string]]]])
