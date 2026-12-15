(ns metabase-enterprise.tenants.schema
  "Malli schemas for the tenants module."
  (:require
   [clojure.string :as str]
   [malli.util :as mut]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.models.schema :as models.schema]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::tenant.name
  "The `:name` of a Tenant: a non-blank string."
  ms/NonBlankString)

(mr/def ::tenant.slug
  (mu/with-api-error-message
   [:re #"^[-_a-z0-9]{1,255}$"]
   (deferred-tru "invalid slug")))

(mr/def ::tenant.attributes
  (mu/with-api-error-message
   [:and
    (ms/string-keyed-map [:ref ::lib.schema.parameter/parameter.value])
    [:fn (fn [m] (not-any? #(str/starts-with? (name %) "@") (keys m)))]]
   (deferred-tru "attribute keys must be strings and must not start with `@`.")))

(def ^:private properties
  "The schema of each property of a Tenant."
  {:id                   ms/PositiveInt
   :name                 ::tenant.name
   :is_active            :boolean
   :attributes           ::tenant.attributes
   :slug                 ::tenant.slug
   :updated_at           ms/TemporalInstant
   :created_at           ms/TemporalInstant
   :tenant_collection_id ::lib.schema.id/collection})

(mr/def ::tenant
  "A Tenant as selected from the app DB: every column of `:tenant`."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:is_active :attributes :updated_at :created_at :tenant_collection_id]
    :non-nil  [:name :slug]}))

(mr/def ::tenant.update
  "What an update of a Tenant takes: its `:id` and a new name, attributes, or active flag."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:is_active :attributes]
    :non-nil  [:name]}))

(mr/def ::tenant.create
  "What creating a Tenant takes: the attributes of an update, and its name and slug."
  (models.schema/map-of
   properties
   {:required [:name :slug]
    :optional [:attributes]}))
