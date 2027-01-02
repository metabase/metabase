(ns metabase.search.schema
  "Malli schemas for the search module."
  (:require
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::index-coordinate
  [:map {:closed true}
   [:engine :keyword]
   [:lang-code :string]
   [:version :string]])

(mr/def ::rebuild-context
  [:map {:closed true}
   [:coordinate ::index-coordinate]
   [:table :keyword]
   ;; The app DB's time before the destination could be written to, see `metabase.search.appdb.index/rebuild-context`.
   [:since {:optional true} (ms/InstanceOfClass java.time.temporal.Temporal)]])

(mr/def ::document-source
  [:maybe [:or (ms/InstanceOfClass clojure.lang.IReduceInit)
           (ms/InstanceOfClass clojure.lang.Seqable)]])

(def ^:private properties
  "The schema of each property of a SearchIndexMetadata."
  {:id           ms/PositiveInt
   :engine       [:or :keyword :string]
   :version      :string
   :index_name   :string
   :status       [:or :keyword :string]
   :created_at   ms/TemporalInstant
   :updated_at   ms/TemporalInstant
   :completed_at ms/TemporalInstant
   :lang_code    :string})

(mr/def ::search-index-metadata.update
  "A SearchIndexMetadata by its `id` with the columns to change, each optional."
  (mu/map-of
   properties
   {:required [:id]
    :optional [:engine :version :index_name :status :created_at :updated_at :completed_at :lang_code]}))

(mr/def ::search-index-metadata.create
  "What creating a SearchIndexMetadata takes: the columns of an update without the `:id` and the timestamps, and the
  engine, version, language and status of an index, and its name."
  (mu/map-of
   (assoc properties
          :engine :keyword
          :status [:enum :pending :active :retired])
   {:required [:engine :version :index_name :status :lang_code]}))

(mr/def ::search-index-metadata
  "A SearchIndexMetadata as selected from the app DB: every column of `:search_index_metadata`."
  ::search-index-metadata.update)

(mr/def ::weights.overrides
  "The search weights a client overrides, by weight name, with the context they apply to."
  [:map {:closed false, :description "search weight overrides"}
   [:context       {:default :default} :keyword]
   [:search_engine {:optional true} [:maybe :string]]])
