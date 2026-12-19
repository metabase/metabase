(ns metabase.channel.schema
  "Malli schemas for the channel module."
  (:require
   [malli.core :as mc]
   [metabase.channel.template.handlebars :as handlebars]
   [metabase.config.core :as config]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::http-details
  "The connection `:details` of a `:channel/http` channel."
  [:map {:closed true}
   [:url                           ms/Url]
   [:auth-method                   [:enum "none" "header" "query-param" "request-body"]]
   [:auth-info    {:optional true} (ms/string-keyed-map :string)]
   [:fe-form-type {:optional true} [:enum "api-key" "bearer" "basic" "none"]]
   [:method       {:optional true} [:enum "get" "post" "put"]]])

(mr/def ::slack-details
  "The connection `:details` of a `:channel/slack` channel."
  [:map {:closed true}
   [:channel :string]])

(mr/def ::email-details
  "The connection `:details` of a `:channel/email` channel: an optional SMTP host and port, as email is otherwise configured by settings."
  [:map {:closed true}
   [:host {:optional true} [:maybe :string]]
   [:port {:optional true} [:maybe :int]]])

(mr/def ::test-details
  "The `:details` of the test-only `:channel/metabase-test` channel, which exists so a test can drive a connection test
  down each of its branches. `metabase.notification.test-util`'s `can-connect?` reads `:return-type` and then either
  returns `:return-value` or throws with it as `ex-data`, so what `:return-value` may be depends on which:

  - `\"return-value\"` -- the boolean `can-connect?` returns. `true` is the success branch (`{:ok true}`); `false` is
    the failure one, echoed back as the 400's `{:connection-result false}`.
  - `\"throw\"` -- the `ex-data` of the thrown exception, which the endpoint hands back as the 400's `:data`. The
    field-keyed error map a connection check reports a bad detail with, as in `{:errors {:email \"Invalid email\"}}`."
  [:multi {:dispatch #(get % :return-type "unset")}
   ["unset"        [:= {} {}]]
   ["return-value" [:map {:closed true}
                    [:return-type  [:= "return-value"]]
                    [:return-value :boolean]]]
   ["throw"        [:map {:closed true}
                    [:return-type  [:= "throw"]]
                    [:return-value [:map {:closed true}
                                    [:errors [:map {:closed true}
                                              [:email {:optional true} :string]]]]]]]])

(def channel-type->details-schema
  "The details schema of each channel type. The test channel is only a channel in the test JVM."
  (cond-> {:channel/http  ::http-details
           :channel/slack ::slack-details
           :channel/email ::email-details}
    config/is-test? (assoc :channel/metabase-test ::test-details)))

(mr/def ::channel.type
  "The `:type` column of a Channel: one of the registered channel types, as a keyword or its string."
  [:fn {:decode/normalize keyword
        :decode/string    keyword
        :json-schema      {:type "string"}
        :error/message    "must be a registered channel type"}
   #(and (or (keyword? %) (string? %)) (contains? channel-type->details-schema (keyword %)))])

(mr/def ::channel.details
  "The decoded `:details` of a Channel of any type. The strictest branches come first, since decoding keeps the first
  one that matches."
  (into [:or]
        (keep channel-type->details-schema)
        [:channel/slack :channel/http :channel/metabase-test :channel/email]))

(def ^:private properties
  "The schema of each property of a Channel, with the key that serialization adds."
  {:id          ms/PositiveInt
   :name        :string
   :description :string
   :type        ::channel.type
   :details     ::channel.details
   :active      [:boolean {:default true}]
   :created_at  ms/TemporalInstant
   :updated_at  ms/TemporalInstant
   :serdes/meta ::models.schema/external-meta})

(mr/def ::channel
  "A Channel as selected from the app DB: every column of `:channel`."
  (mu/map-of
   properties
   {:required         [:id :name :type :created_at :updated_at]
    :optional         [:description :details]
    :optional-not-nil [:active]}))

(mr/def ::channel.update
  "What an update of a Channel takes: its `:id` and the columns to change, every column of `:channel`."
  (mu/map-of
   properties
   {:required [:id]
    :optional [:name :description :type :details :active :created_at :updated_at]}))

(mr/def ::channel.create
  "What a caller gives to create a Channel."
  (mu/map-of
   properties
   {:required [:name :type]
    :optional [:description :details :active]}))

(def channel-template-details-types
  "The `:type`s an email template's details can have: a Handlebars template written inline, or one shipped as a resource."
  #{:email/handlebars-text
    :email/handlebars-resource})

(mr/def ::channel-template.email-details
  "The `:details` of a `:channel/email` ChannelTemplate."
  [:merge
   [:map {:closed true}
    [:type                            (apply ms/enum-keywords-and-strings channel-template-details-types)]
    [:subject                         string?]
    [:recipient-type {:optional true} (ms/enum-keywords-and-strings :cc :bcc)]]
   [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
            :dispatch         (comp keyword :type)}
    [:email/handlebars-resource
     [:map {:closed true}
      [:path [:and
              string?
              [:fn {:error/message "invalid template path"}
               handlebars/valid-template-name?]]]]]
    [:email/handlebars-text
     [:map {:closed true}
      [:body string?]]]]])

(mr/def ::channel-template.email-details.user-provided
  "Email template details as the API accepts them. Only an inline Handlebars template is allowed; a resource template is
  for internal use."
  [:map {:closed true}
   [:type    (ms/enum-keywords-and-strings :email/handlebars-text)]
   [:subject string?]
   [:recipient-type {:optional true} (ms/enum-keywords-and-strings :cc :bcc)]
   [:body    string?]])

(mr/def ::channel-template.details
  "The `:details` column of a ChannelTemplate, decoded. Only email templates exist."
  ::channel-template.email-details)

(def ^:private channel-template-properties
  "The schema of each property of a ChannelTemplate."
  {:name         :string
   :channel_type [:or :keyword :string]
   :details      ::channel-template.details
   :created_at   ms/TemporalInstant
   :updated_at   ms/TemporalInstant
   :id           ms/PositiveInt})

(mr/def ::channel-template
  "A ChannelTemplate as selected from the app DB: every column of `:channel_template`."
  (mu/map-of
   channel-template-properties
   {:required [:id]
    :optional [:name :channel_type :details :created_at :updated_at]}))

(mr/def ::channel-template.update
  "What an update (or insert) of a ChannelTemplate accepts: every column of `:channel_template` except `id`, all optional."
  (mu/map-of
   channel-template-properties
   {:optional [:name :channel_type :details :created_at :updated_at]}))

(mr/def ::channel-template.create
  "What a caller gives to create a ChannelTemplate."
  (mu/map-of
   channel-template-properties
   {:required [:channel_type]
    :optional [:name :details]}))

(mr/def ::external-channel
  "A Channel as serialization writes it, with portable references in place of ids. Its `:details` are those of its
  `:type`, so decoding strips the keys that type does not declare rather than matching another type's details."
  [:schema {:registry lib.schema.id/external-registry}
   (let [channel (fn [details-schema]
                   (mu/map-of
                    (assoc properties :details details-schema)
                    {:required [:name :type :details :active]
                     :optional [:description :serdes/meta]}))]
     (-> [:multi {:dispatch #(let [channel-type (:type %)]
                               (cond-> channel-type (string? channel-type) keyword))}]
         (into (for [[channel-type details-schema] channel-type->details-schema]
                 [channel-type (channel details-schema)]))
         (conj [::mc/default (channel ::channel.details)])))])

(mr/def ::bug-report.object
  "A JSON object of diagnostic information in a bug report, forwarded as it arrived."
  [:map {:closed false, :description "bug report diagnostic information"}])
