(ns metabase-enterprise.http-request.schema
  "Malli schemas for the http-request module."
  (:require
   [malli.core :as mc]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::origin
  "An origin, `scheme://host[:port]`, with scheme http or https and no path."
  [:re {:error/message "must be an origin, scheme://host[:port], with scheme http or https and no path"}
   #"(?i)\Ahttps?://[^/\s:?#@]+(?::\d{1,5})?\z"])

(mr/def ::template-key
  "A key of a map of an HTTP request template, as JSON decodes it."
  [:or :keyword :string])

(mr/def ::body
  "The body of an HTTP request template, by `type`: `json` with any JSON value but null as its `content`, `form` with a
  map of name to template, `text` with one template, or `none`."
  [:multi {:dispatch (fn [body] (some-> (when (map? body) (:type body)) u/qualified-name))}
   ["json" [:map {:closed true}
            [:type    [:= "json"]]
            [:content [:and [:fn {:error/message "a json body needs content"} some?] ::lib.schema.common/open-json]]]]
   ["form" [:map {:closed true}
            [:type    [:= "form"]]
            [:content [:map-of ::template-key :string]]]]
   ["text" [:map {:closed true}
            [:type    [:= "text"]]
            [:content :string]]]
   ["none" [:map {:closed true}
            [:type [:= "none"]]]]
   [::mc/default [:fn {:error/message "a body needs a type: json, form, text or none" :json-schema {:not {}}}
                  (constantly false)]]])

(mr/def ::request-template
  "The request an HTTP action runs, its own merged with its service's: its method and URL, and its optional headers,
  query, body, timeout in milliseconds and whether it sends the user's identity. The `url`, header and query values,
  and the strings of the body are templates, which the renderer fills in."
  [:map {:closed true}
   [:method        [:enum "GET" "POST" "PUT" "PATCH" "DELETE"]]
   [:url           ms/NonBlankString]
   [:headers       {:optional true} [:map-of ::template-key :string]]
   [:query         {:optional true} [:map-of ::template-key :string]]
   [:body          {:optional true} ::body]
   [:timeout_ms    {:optional true} [:int {:min 1 :max 30000}]]
   [:sign_identity {:optional true} :boolean]])

(mr/def ::render-context
  "The values a request template's placeholders take, by namespace (`:params`, `:user`, ...) and name: text, a number,
  a boolean or a list of them, or nil for none."
  [:map-of :keyword [:map-of :string [:maybe [:or :string number? :boolean
                                              [:sequential [:or :string number? :boolean]]]]]])

(mr/def ::identity-request
  "What [[metabase-enterprise.http-request.core/sign-identity]] signs: the user, and the request their identity goes with."
  [:map {:closed true}
   [:user       [:map {:closed true}
                 [:id         ::lib.schema.id/user]
                 [:email      ms/NonBlankString]
                 [:first_name {:optional true} [:maybe :string]]
                 [:last_name  {:optional true} [:maybe :string]]
                 [:groups     {:description "the names of the user's Metabase groups"} [:sequential :string]]
                 [:tenant_id  {:optional true :description "the id of the user's Tenant"} [:maybe ms/PositiveInt]]]]
   [:method     :keyword]
   [:url        :string]
   [:app        {:optional true :description "the slug of the data app that sends the request"} [:maybe :string]]
   [:action     {:optional true :description "the entity id of the action"} [:maybe :string]]
   [:request-id :string]])
