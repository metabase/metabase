(ns metabase.collections.schema
  (:require
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:constant trash-collection-type
  "The value of the `:type` field for the Trash collection that holds archived items."
  "trash")

(mr/def ::CollectionContentModel [:enum "card" "dataset" "metric"])

(mr/def ::CollectionType [:enum
                          "instance-analytics"
                          "trash"
                          "remote-synced"
                          "library"
                          "library-models"
                          "library-metrics"
                          "library-dashboards"])

(mr/def ::CardType [:enum "model" "question" "metric"])

(mr/def ::CollectionItemModel [:enum
                               "card"
                               "dataset"
                               "metric"
                               "dashboard"
                               "snippet"
                               "collection"
                               "indexed-entity"
                               "indexed-entity"
                               "document"
                               "exploration"
                               "table"
                               "action"])

(mr/def ::Collection
  [:map
   [:id [:or :string ms/PositiveInt]]
   [:name :string]
   [:slug {:optional true} :string]
   [:entity_id {:optional true} ms/NanoIdString]
   [:description [:maybe :string]]
   [:can_write :boolean]
   [:can_restore :boolean]
   [:can_delete :boolean]
   [:archived :boolean]
   [:children {:optional true} [:sequential [:ref ::Collection]]]
   [:authority_level {:optional true} [:maybe :string]]
   [:type {:optional true} ::CollectionType]
   [:is_remote_synced {:optional true} :boolean]
   [:parent_id {:optional true} [:maybe [:or :string ms/PositiveInt]]]
   [:personal_owner_id {:optional true} ms/PositiveInt]
   [:is_personal {:optional true} :boolean]
   [:is_sample {:optional true} :boolean]
   [:location [:maybe :string]]
   [:effective_location {:optional true} :string]
   [:effective_ancestors {:optional true} :map]
   [:here {:optional true} [:set ::CollectionItemModel]]
   [:below {:optional true} [:sequential ::CollectionItemModel]]
   [:git_sync_enabled {:optional true} :boolean]])

(mr/def ::LastEditInfo
  [:map
   [:id [:maybe ms/PositiveInt]]
   [:email [:maybe :string]]
   [:first_name [:maybe :string]]
   [:last_name [:maybe :string]]
   [:timestamp [:maybe :string]]])

(mr/def ::CollectionItem
  [:map
   [:id ms/PositiveInt]
   [:entity_id {:optional true} ms/NanoIdString]
   [:model {:optional true} ::CollectionItemModel]
   [:name :string]
   [:description [:maybe :string]]
   [:archived :boolean]
   [:copy {:optional true} :boolean]
   [:collection_position {:optional true} [:maybe ms/PositiveInt]]
   [:fully_parameterized {:optional true} [:maybe :boolean]]
   [:based_on_upload {:optional true} [:maybe [:or ms/PositiveInt :string]]]
   [:collection {:optional true} [:maybe ::Collection]]
   [:collection_id {:optional true} [:maybe [:or ms/PositiveInt :string]]]
   [:display {:optional true} :string]
   [:personal_owner_id {:optional true} [:maybe ms/PositiveInt]]
   [:database_id {:optional true} [:maybe ms/PositiveInt]]
   [:moderated_status {:optional true} :string]
   [:type {:optional true} [:or ::CollectionType ::CardType]]
   [:here {:optional true} [:set ::CollectionItemModel]]
   [:below {:optional true} [:sequential ::CollectionItemModel]]
   [:can_write {:optional true} :boolean]
   [:can_restore {:optional true} :boolean]
   [:can_delete {:optional true} :boolean]
   [:last-edit-info {:optional true} ::LastEditInfo]
   [:location {:optional true} :string]
   [:effective_location {:optional true} :string]
   [:authority_level {:optional true} [:maybe :string]]
   [:dashboard_count {:optional true} [:maybe ms/PositiveInt]]])

(def ^:private properties
  "The schema of each property of a Collection, with the keys that hydration and serialization add."
  {:id                   ::lib.schema.id/collection
   :name                 ::collection.name
   :description          :string
   :archived             [:boolean {:default false}]
   :location             :string
   :personal_owner_id    ::lib.schema.id/user
   :slug                 :string
   :namespace            [:or ::lib.schema.common/keyword :string]
   :authority_level      [:or ::lib.schema.common/keyword :string]
   :entity_id            ms/NanoIdString
   :created_at           ms/TemporalInstant
   :type                 ::collection.type
   :is_sample            [:boolean {:default false}]
   :archive_operation_id :string
   :archived_directly    :boolean
   :is_remote_synced     [:boolean {:default false}]
   :can_write            :boolean
   :is_personal          :boolean
   :is_library_root      :boolean
   :effective_location   :string
   :effective_ancestors  [:sequential [:ref ::collection-or-root]]
   :serdes/meta          ::models.schema/external-meta
   :parent_id            ::lib.schema.id/collection})

(mr/def ::collection
  "A Collection as selected from the app DB: every column of `:collection`."
  (mu/map-of
   properties
   {:required         [:id]
    :optional         [:name :description :archived :location :personal_owner_id :slug :namespace :authority_level
                       :entity_id :created_at :type :is_sample :archive_operation_id :archived_directly
                       :is_remote_synced :is_personal :effective_location]
    :optional-not-nil [:can_write :is_library_root :effective_ancestors]}))

(mr/def ::root-collection
  "The placeholder for the Root Collection, which has no row, as `metabase.collections.models.collection.root` builds it."
  [:map {:closed true}
   [:metabase.collections.models.collection.root/is-root? [:= true]]
   [:authority_level     {:optional true} [:maybe [:or :keyword :string]]]
   [:id                  {:optional true} [:= "root"]]
   [:name                {:optional true} :string]
   [:namespace           {:optional true} [:maybe [:or :keyword :string]]]
   [:is_personal         {:optional true} :boolean]
   [:is_remote_synced    {:optional true} :boolean]
   [:can_write           {:optional true} :boolean]
   [:parent_id           {:optional true} :nil]
   [:effective_location  {:optional true} [:maybe :string]]
   [:effective_ancestors {:optional true} [:sequential [:ref ::collection]]]
   [:can_restore         {:optional true} :boolean]
   [:can_delete          {:optional true} :boolean]])

(mr/def ::effective-ancestor
  "A collection that `:effective_ancestors` lists, other than the Root Collection placeholder."
  [:map {:closed true}
   [:id                ::lib.schema.id/collection]
   [:name              :string]
   [:type              [:maybe :string]]
   [:personal_owner_id [:maybe ms/PositiveInt]]
   [:can_write         {:optional true} :boolean]
   [:authority_level   {:optional true} [:maybe [:or :keyword :string]]]
   [:is_remote_synced  {:optional true} [:maybe :boolean]]
   [:is_library_root   {:optional true} :boolean]])

(mr/def ::collection-or-root
  "A Collection row, or the Root Collection placeholder."
  [:multi {:dispatch (fn [x] (if (:metabase.collections.models.collection.root/is-root? x) :root :row))}
   [:root [:ref ::root-collection]]
   [:row  [:ref ::collection]]])

(mr/def ::collection.type
  "The `:type` column of a Collection: nil for a regular Collection, or one of these special types, or `remote-synced`,
  which a write turns into the `is_remote_synced` flag."
  [:enum {:decode/normalize lib.schema.common/normalize-string-key}
   "trash" "tenant-specific-root-collection" "instance-analytics"
   "library" "library-data" "library-metrics" "library-dashboards" "remote-synced"])

(mr/def ::collection.name
  ms/NonBlankString)

(mr/def ::collection.update
  "A Collection by its `id` with the columns to change, each optional."
  (mu/map-of
   properties
   {:required [:id]
    :optional [:name :description :archived :location :personal_owner_id :slug :namespace :authority_level
               :entity_id :created_at :type :is_sample :archive_operation_id :archived_directly :is_remote_synced]}))

(mr/def ::collection.create
  "What a caller gives to create a Collection: the columns of an update without the `:id`, and a name."
  (mu/map-of
   properties
   {:required [:name]
    :optional [:description :archived :location :personal_owner_id :slug :namespace :authority_level :entity_id
               :created_at :type :is_sample :archive_operation_id :archived_directly :is_remote_synced]}))

(def ^:private ^:const collection-slug-max-length
  "Maximum number of characters allowed in a Collection `slug`."
  510)

(defn slug
  "The slug a collection named `collection-name` is stored with."
  [collection-name]
  (u/slugify collection-name {:max-length collection-slug-max-length}))

(defn- add-slug
  "The serialized `collection` with the slug of its name when it has none, as an import gives it."
  [{collection-name :name, :as collection}]
  (cond-> collection
    (and (map? collection) (nil? (:slug collection)) (string? collection-name))
    (assoc :slug (slug collection-name))))

(mr/def ::external-collection
  "A Collection as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:map {:closed true, :decode/normalize {:leave add-slug}}]
    (mu/map-of
     properties
     {:required [:name :archived :entity_id :is_sample :is_remote_synced]
      :optional [:description :personal_owner_id :slug :namespace :authority_level :type :archive_operation_id
                 :archived_directly :serdes/meta :parent_id]})]])

(mr/def ::official-signals
  "A set of the official signals that count, of `:verified`, `:official_collection` and `:is_remote_synced`."
  [:set [:enum :verified :official_collection :is_remote_synced]])
