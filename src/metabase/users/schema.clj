(ns metabase.users.schema
  (:require
   [clojure.string :as str]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.models.schema :as models.schema]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def LoginAttributes
  "Login attributes, currently not collected for LDAP or Google Auth. Will ultimately be stored as JSON."
  [:and
   (ms/string-keyed-map [:ref ::lib.schema.parameter/parameter.value])
   ;; checked over the whole map rather than as part of the key schema: a key that fails the key schema is stripped
   ;; from the request, which would drop the attribute silently instead of telling the caller.
   (mu/with-api-error-message
    [:fn (fn [attributes]
           (not-any? #(str/starts-with? (name %) "@") (keys attributes)))]
    (deferred-tru "login attribute keys must not start with `@`"))])

(def LoginAttributesInput
  "Login attributes an admin sets through the API. Unlike [[LoginAttributes]], which also describes stored rows, a list
  value is refused: a sandbox can't filter on one."
  [:and
   LoginAttributes
   (mu/with-api-error-message
    [:fn (fn [attributes]
           (not-any? coll? (vals attributes)))]
    (deferred-tru "login attribute values must be single values, not lists"))])

(def UserAttributes
  "The combined attributes of a User: its login and JWT attributes plus the system (`@`-prefixed) attributes like its tenant's."
  (ms/string-keyed-map [:ref ::lib.schema.parameter/parameter.value]))

(mr/def ::user.type
  "The `:type` column of a User."
  (ms/enum-keywords-and-strings :internal :personal :api-key :permission-preview))

(def NewUser
  "Required/optionals parameters needed to create a new user (for any backend)"
  [:map {:closed true}
   [:first_name       {:optional true} [:maybe ms/NonBlankString]]
   [:last_name        {:optional true} [:maybe ms/NonBlankString]]
   [:email                             ms/Email]
   [:password         {:optional true} [:maybe ms/NonBlankString]]
   [:login_attributes {:optional true} [:maybe LoginAttributes]]
   [:jwt_attributes   {:optional true} [:maybe LoginAttributes]]
   [:sso_source       {:optional true} [:maybe ms/NonBlankString]]
   [:locale           {:optional true} [:maybe ms/KeywordOrString]]
   [:type             {:optional true} [:maybe ::user.type]]
   [:tenant_id        {:optional true} [:maybe ms/PositiveInt]]
   [:is_active        {:optional true} [:maybe :boolean]]])

(mr/def ::user-group-membership
  "Group Membership info of a User.
  In which :is_group_manager is only included if `advanced-permissions` is enabled."
  [:map {:closed true}
   [:id ms/PositiveInt]
   [:is_group_manager
    {:optional true, :description "Only relevant if `advanced-permissions` is enabled. If it is, you should always include this key."}
    :boolean]])

(def InviteTarget
  "The dashboard or question an invite points at, as `{:type :id :name}`. Drives the post-signup
  landing redirect and the scoped invite email. Not an access grant; collection permissions still apply."
  [:map {:closed true}
   [:type [:enum "dashboard" "question"]]
   [:id   ms/PositiveInt]
   [:name ms/NonBlankString]])

(mr/def ::user.settings
  "The `:settings` column of a User, decoded."
  ms/UserSettings)

(def ^:private user-properties
  "The schema of each property of an User."
  {:email                   :string
   :first_name              :string
   :last_name               :string
   :password                :string
   :password_salt           :string
   :date_joined             ms/TemporalInstant
   :last_login              ms/TemporalInstant
   :is_superuser            :boolean
   :is_active               :boolean
   :reset_token             :string
   :reset_triggered         :int
   :is_qbnewb               :boolean
   :login_attributes        LoginAttributes
   :updated_at              ms/TemporalInstant
   :sso_source              [:or :keyword :string]
   :locale                  :string
   :is_datasetnewb          :boolean
   :settings                ::user.settings
   :type                    ::user.type
   :entity_id               ms/NanoIdString
   :deactivated_at          ms/TemporalInstant
   :tenant_id               ms/PositiveInt
   :jwt_attributes          LoginAttributes
   :deactivated_with_tenant :boolean
   :is_data_analyst         :boolean
   :id                      ::lib.schema.id/user
   :common_name             :string
   :attributes              UserAttributes
   :user_group_memberships  [:sequential [:map {:closed true} [:name :string] [:entity_id :string]]]})

(mr/def ::user
  "A User as selected from the app DB: every column of `:core_user` that the model selects by default, plus `:common_name` added by the model's after-select hook."
  (models.schema/map-of
   user-properties
   {:required [:id]
    :optional [:email :first_name :last_name :password :password_salt :date_joined :last_login :is_superuser
               :is_active :reset_token :reset_triggered :is_qbnewb :login_attributes :updated_at :sso_source
               :locale :is_datasetnewb :settings :type :entity_id :deactivated_at :tenant_id :jwt_attributes
               :deactivated_with_tenant :is_data_analyst :common_name :attributes]
    :non-nil  [:user_group_memberships]}))

(mr/def ::user.update
  "What an update (or insert) of a User accepts: every column of `:core_user` except `id`, all optional."
  (models.schema/map-of
   user-properties
   {:optional [:email :first_name :last_name :password :password_salt :date_joined :last_login :is_superuser
               :is_active :reset_token :reset_triggered :is_qbnewb :login_attributes :updated_at :sso_source
               :locale :is_datasetnewb :settings :type :entity_id :deactivated_at :tenant_id :jwt_attributes
               :deactivated_with_tenant :is_data_analyst]}))

(mr/def ::user.update-row
  "What one row of an update of Users takes: the id of a User and the columns to set."
  [:merge
   ::user.update
   [:map {:closed true}
    [:id ::lib.schema.id/user]]])

(mr/def ::user.create
  "What a caller gives to create a User: its email and any other column of `:core_user` except `id`."
  (models.schema/map-of
   user-properties
   {:required [:email]
    :optional [:first_name :last_name :password :password_salt :date_joined :last_login :is_superuser :is_active
               :reset_token :reset_triggered :is_qbnewb :login_attributes :updated_at :sso_source :locale
               :is_datasetnewb :settings :type :entity_id :deactivated_at :tenant_id :jwt_attributes
               :deactivated_with_tenant :is_data_analyst]}))

(mr/def ::user-filters
  "Options accepted by `metabase.users.db/filter-clauses` (and, by extension, any db.clj function that filters
  Users on the caller's behalf).

  Keys:
    :status                  - filter by status (\"active\", \"deactivated\", \"all\")
    :query                   - text search on first_name, last_name, email
    :group-ids               - filter by permissions group membership
    :user-ids                - filter to just these user ids
    :include-deactivated     - legacy alias for status=all
    :is-data-analyst?        - filter by data analyst status (true/false)
    :can-access-data-studio? - filter by Data Studio access (analysts, superusers, or users with table metadata perms)
    :tenant-filter           - restrict `:tenant_id`: a tenant id, `:all` (no restriction), `:external` (any
                               non-nil tenant), or nil (no tenant); omit the key entirely for no restriction
    :sort                    - `:first-name` or `:last-name`, adds an ORDER BY; omit for none
    :limit                   - pagination limit
    :offset                  - pagination offset"
  [:map {:closed true}
   [:status                  {:optional true} [:maybe [:or :keyword :string]]]
   [:query                   {:optional true} [:maybe :string]]
   [:group-ids               {:optional true} [:maybe [:or [:set ms/PositiveInt] [:sequential ms/PositiveInt]]]]
   [:user-ids                {:optional true} [:maybe [:or [:set ::lib.schema.id/user] [:sequential ::lib.schema.id/user]]]]
   [:include-deactivated     {:optional true} [:maybe :boolean]]
   [:is-data-analyst?        {:optional true} [:maybe :boolean]]
   [:can-access-data-studio? {:optional true} [:maybe :boolean]]
   [:tenant-filter           {:optional true} [:maybe [:or ms/PositiveInt [:enum :all :external]]]]
   [:sort                    {:optional true} [:maybe [:enum :first-name :last-name]]]
   [:limit                   {:optional true} [:maybe ms/IntGreaterThanOrEqualToZero]]
   [:offset                  {:optional true} [:maybe ms/IntGreaterThanOrEqualToZero]]])

(mr/def ::user-parameter-value.value
  "The `:value` column of a UserParameterValue, decoded."
  [:or :string number? :boolean [:sequential [:maybe [:or :string number? :boolean]]]])

(mr/def ::user-parameter-value
  "A UserParameterValue as selected from the app DB: every column of `:user_parameter_value`."
  ::user-parameter-value.update)

(def ^:private user-parameter-value-properties
  "The schema of each property of an UserParameterValue."
  {:id           ms/PositiveInt
   :user_id      ::lib.schema.id/user
   :parameter_id :string
   :value        ::user-parameter-value.value
   :dashboard_id ::lib.schema.id/dashboard})

(mr/def ::user-parameter-value.update
  "What an update of a UserParameterValue takes: its `:id` and every other column of `:user_parameter_value`, all
  optional."
  (models.schema/map-of
   user-parameter-value-properties
   {:required [:id]
    :optional [:user_id :parameter_id :value :dashboard_id]}))
