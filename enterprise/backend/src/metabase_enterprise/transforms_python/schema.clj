(ns metabase-enterprise.transforms-python.schema
  "Malli schemas for the transforms-python module."
  (:require
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::python-library.request-path
  (mu/with-api-error-message
   [:enum "common" "common.py"]
   (deferred-tru "Invalid library path. Only ''common'' is currently supported.")))

(def ^:private properties
  "The schema of each property of a PythonLibrary, with the keys that hydration and serialization add."
  {:id          ms/PositiveInt
   :path        :string
   :source      [:string {:decode/normalize lib.schema.common/normalize-string-key}]
   :created_at  ms/TemporalInstant
   :updated_at  ms/TemporalInstant
   :entity_id   ms/NanoIdString
   :is_default  :boolean
   :serdes/meta ::models.schema/external-meta})

(mr/def ::python-library.update
  "What an update of a PythonLibrary takes: its `:id` and the columns to change, every column of `:python_library`."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:path :source :created_at :updated_at :entity_id :is_default]}))

(mr/def ::python-library
  "A PythonLibrary as selected from the app DB: every column of `:python_library`."
  ::python-library.update)

(mr/def ::python-library.create
  "What creating a PythonLibrary takes: its path and source, and the entity id and default flag of a built-in one."
  (models.schema/map-of
   properties
   {:required [:path :source]
    :optional [:entity_id :is_default]}))

(mr/def ::external-python-library
  "A PythonLibrary as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   (models.schema/map-of
    properties
    {:required [:path :entity_id]
     :optional [:source :serdes/meta]})])
