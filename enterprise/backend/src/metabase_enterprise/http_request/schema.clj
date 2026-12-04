(ns metabase-enterprise.http-request.schema
  "Malli schemas for the http-request module."
  (:require
   [malli.util :as mut]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::name
  "The name a template refers to a secret or an env value by, as `{{secrets.<name>}}` or `{{env.<name>}}`."
  [:and
   [:string {:max 254}]
   ;; `\A` and `\z` rather than `^` and `$`: malli finds the pattern, and `$` also matches before a trailing newline
   [:re {:error/message "must start with a letter and hold only letters, digits and underscores"}
    #"\A[A-Za-z][A-Za-z0-9_]*\z"]])

(mr/def ::origin
  "An origin, `scheme://host[:port]`, with scheme http or https and no path."
  [:re {:error/message "must be an origin, scheme://host[:port], with scheme http or https and no path"}
   #"(?i)\Ahttps?://[^/\s:?#@]+(?::\d{1,5})?\z"])

(mr/def ::allowed-hosts
  "The origins a secret may be sent to, at least one."
  [:sequential {:min 1} ::origin])

(mr/def ::secret.update
  "An HttpRequestSecret by its `id` with the columns to change, each optional."
  [:map {:closed true}
   [:id            ms/PositiveInt]
   [:name          {:optional true} ::name]
   [:value         {:optional true} ms/NonBlankString]
   [:allowed_hosts {:optional true} ::allowed-hosts]
   [:creator_id    {:optional true} [:maybe ::lib.schema.id/user]]
   [:created_at    {:optional true} ms/TemporalInstant]
   [:updated_at    {:optional true} ms/TemporalInstant]])

(mr/def ::secret.create
  "What creating an HttpRequestSecret takes: the columns of an update without the `id` and the timestamps, and its name,
  value and allowed hosts."
  [:merge
   (reduce mut/dissoc ::secret.update [:id :created_at :updated_at])
   [:map {:closed true}
    [:name          ::name]
    [:value         ms/NonBlankString]
    [:allowed_hosts ::allowed-hosts]]])

(mr/def ::secret
  "An HttpRequestSecret as selected from the app DB: every column but the value, which only
  [[metabase-enterprise.http-request.core/secret-values]] reads."
  (mut/dissoc ::secret.update :value))

(mr/def ::env.update
  "An HttpRequestEnv by its `id` with the columns to change, each optional."
  [:map {:closed true}
   [:id         ms/PositiveInt]
   [:name       {:optional true} ::name]
   [:value      {:optional true} :string]
   [:creator_id {:optional true} [:maybe ::lib.schema.id/user]]
   [:created_at {:optional true} ms/TemporalInstant]
   [:updated_at {:optional true} ms/TemporalInstant]])

(mr/def ::env.create
  "What creating an HttpRequestEnv takes: the columns of an update without the `id` and the timestamps, and its name and
  value."
  [:merge
   (reduce mut/dissoc ::env.update [:id :created_at :updated_at])
   [:map {:closed true}
    [:name  ::name]
    [:value :string]]])

(mr/def ::env
  "An HttpRequestEnv as selected from the app DB: every column of `:http_request_env`."
  ::env.update)

(mr/def ::identity-request
  "What [[metabase.http-request.core/sign-identity]] signs: the user, and the request their identity goes with."
  [:map {:closed true}
   [:user       [:map {:closed true}
                 [:id         ::lib.schema.id/user]
                 [:email      ms/NonBlankString]
                 [:first_name {:optional true} [:maybe :string]]
                 [:last_name  {:optional true} [:maybe :string]]
                 [:groups     {:description "the names of the user's Metabase groups"} [:sequential :string]]]]
   [:method     :keyword]
   [:url        :string]
   [:app        {:optional true :description "the slug of the data app that sends the request"} [:maybe :string]]
   [:action     {:optional true :description "the entity id of the action"} [:maybe :string]]
   [:request-id :string]])
