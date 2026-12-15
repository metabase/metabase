(ns metabase.channel.schema
  "Malli schemas for the channel module."
  (:require
   [metabase.channel.template.handlebars :as handlebars]
   [metabase.config.core :as config]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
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
   ["unset"        [:map {:closed true}]]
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
  "The `:details` column of a Channel, decoded, when the channel's `:type` is not at hand to pick the schema by. Decoding
  an `:or` keeps the first branch the value satisfies once decoded, and the request decoder strips undeclared keys, so
  the branches run from the most to the least demanding: the empty `::email-details` would swallow anything."
  (into [:or]
        (keep channel-type->details-schema)
        [:channel/metabase-test :channel/slack :channel/http :channel/email]))

(defn- details-by-type
  "A `:multi` on the `:type` of a Channel whose branches each hold the `:details` entry that `details-entry` returns
  for that type and its details schema, to merge with the other columns of a Channel."
  [details-entry]
  (into [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
                 :dispatch         (fn [channel]
                                     (let [channel-type (some-> (:type channel) keyword)]
                                       (when (and channel-type (= "channel" (namespace channel-type)))
                                         channel-type)))}]
        (for [[channel-type details-schema] channel-type->details-schema]
          [channel-type [:map {:closed true} (details-entry channel-type details-schema)]])))

(def ^:private details-without-type
  "The branch of [[details-by-type]] for a request that gives no type, which takes the details of any."
  [nil [:map {:closed true}
        [:details {:optional true} [:maybe ::channel.details]]]])

(mr/def ::channel.details-by-type
  "The `:details` of a Channel that fit its `:type`, to merge with its other columns. An email channel needs none, as
  settings configure email."
  (conj (details-by-type (fn [channel-type details-schema]
                           (if (= channel-type :channel/email)
                             [:details {:optional true} [:maybe details-schema]]
                             [:details details-schema])))
        details-without-type))

(mr/def ::channel.changed-details-by-type
  "[[::channel.details-by-type]] for an update, which need not give the details."
  (conj (details-by-type (fn [_channel-type details-schema]
                           [:details {:optional true} [:maybe details-schema]]))
        details-without-type))

(mr/def ::channel.row
  "Every column of a Channel, with its default if it has one. The schemas of a Channel select theirs from it and say
  which they require."
  [:map {:closed true}
   [:id          ms/PositiveInt]
   [:name        :string]
   [:description [:maybe :string]]
   [:type        ::channel.type]
   [:details     [:maybe ::channel.details]]
   [:active      [:boolean {:default true}]]
   [:created_at  ms/TemporalInstant]
   [:updated_at  ms/TemporalInstant]])

(mr/def ::channel
  "A Channel as selected from the app DB: every column of `:channel`, with the `:details` that fit its `:type`."
  [:merge
   [:require-only
    [:select-keys ::channel.row [:id :name :description :type :active :created_at :updated_at]]
    [:id :name :type :created_at :updated_at]]
   ::channel.details-by-type])

(mr/def ::channel.update
  "What an update of a Channel takes: its `:id` and the columns to change, every column of `:channel`."
  [:partial
   [:select-keys ::channel.row [:id :name :description :type :details :active :created_at :updated_at]]
   [:id]])

(mr/def ::channel.create
  "What a caller gives to create a Channel."
  [:partial
   [:select-keys ::channel.row [:name :type :description :details :active]]
   [:name :type]])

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

(mr/def ::channel-template.row
  "Every column of a ChannelTemplate. The schemas of a ChannelTemplate select theirs from it and say which they
  require."
  [:map {:closed true}
   [:id           ms/PositiveInt]
   [:name         [:maybe :string]]
   [:channel_type [:or :keyword :string]]
   [:details      [:maybe ::channel-template.details]]
   [:created_at   [:maybe ms/TemporalInstant]]
   [:updated_at   [:maybe ms/TemporalInstant]]])

(mr/def ::channel-template
  "A ChannelTemplate as selected from the app DB: every column of `:channel_template`."
  [:require-only ::channel-template.row [:id]])

(mr/def ::channel-template.update
  "What an update (or insert) of a ChannelTemplate accepts: every column of `:channel_template` except `id`, all optional."
  [:partial
   [:select-keys ::channel-template.row [:name :channel_type :details :created_at :updated_at]]
   []])

(mr/def ::channel-template.create
  "What a caller gives to create a ChannelTemplate."
  [:partial
   [:select-keys ::channel-template.row [:channel_type :name :details]]
   [:channel_type]])

(mr/def ::external-channel
  "A Channel as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::channel.row [:name :description :type :active]]
     [:name :type :active]]
    (details-by-type (fn [channel-type details-schema]
                       (if (= channel-type :channel/email)
                         [:details [:and {:default {}} details-schema]]
                         [:details details-schema])))
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

(mr/def ::bug-report.object
  "A JSON object of diagnostic information in a bug report, forwarded as it arrived."
  [:map {:closed false, :description "bug report diagnostic information"}])
