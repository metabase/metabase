(ns metabase.collections.schema
  (:require
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util :as u]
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

(mr/def ::collection.row
  "Every column of a Collection, with its default if it has one. The schemas of a Collection select theirs from it
  and say which they require."
  [:map {:closed true}
   [:id                   ::lib.schema.id/collection]
   [:name                 ::collection.name]
   [:description          [:maybe :string]]
   [:archived             [:boolean {:default false}]]
   [:location             [:maybe :string]]
   [:personal_owner_id    [:maybe ::lib.schema.id/user]]
   [:slug                 [:maybe :string]]
   [:namespace            [:maybe [:or ::lib.schema.common/keyword :string]]]
   [:authority_level      [:maybe [:or ::lib.schema.common/keyword :string]]]
   [:entity_id            ms/NanoIdString]
   [:created_at           [:maybe ms/TemporalInstant]]
   [:type                 [:maybe ::collection.type]]
   [:is_sample            [:boolean {:default false}]]
   [:archive_operation_id [:maybe :string]]
   [:archived_directly    [:maybe :boolean]]
   [:is_remote_synced     [:maybe {:default false} :boolean]]])

(mr/def ::collection
  "A Collection as selected from the app DB: every column of `:collection`."
  [:merge
   [:require-only ::collection.row [:id :type :namespace :location :is_remote_synced]]
   [:map {:closed true}
    [:can_write           {:optional true} :boolean]
    [:is_personal         {:optional true} [:maybe :boolean]]
    [:is_library_root     {:optional true} :boolean]
    [:effective_location  {:optional true} [:maybe :string]]
    [:effective_ancestors {:optional true} [:sequential [:ref ::effective-ancestor]]]]])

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
   [:effective_ancestors {:optional true} [:sequential [:ref ::effective-ancestor]]]
   [:can_restore         {:optional true} :boolean]
   [:can_delete          {:optional true} :boolean]])

(mr/def ::effective-ancestor
  "A collection that `:effective_ancestors` lists: the Root Collection placeholder, or a Collection with the columns the
  path to another shows."
  [:multi {:dispatch (fn [x] (if (:metabase.collections.models.collection.root/is-root? x) :root :row))}
   [:root [:ref ::root-collection]]
   [:row  [:merge
           [:require-only
            [:select-keys ::collection.row [:id :name :type :personal_owner_id :authority_level :is_remote_synced]]
            [:id :name :type :personal_owner_id]]
           [:map {:closed true}
            [:can_write       {:optional true} :boolean]
            [:is_library_root {:optional true} :boolean]]]]])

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
  [:partial
   [:select-keys ::collection.row
    [:id :name :description :archived :location :personal_owner_id :slug :namespace :authority_level :entity_id
     :created_at :type :is_sample :archive_operation_id :archived_directly :is_remote_synced]]
   [:id]])

(mr/def ::collection.create
  "What a caller gives to create a Collection: the columns of an update without the `:id`, and a name."
  [:partial
   [:select-keys ::collection.row
    [:name :description :archived :location :personal_owner_id :slug :namespace :authority_level :entity_id
     :created_at :type :is_sample :archive_operation_id :archived_directly :is_remote_synced]]
   [:name]])

(def ^:private collection-slug-max-length
  "Maximum number of characters allowed in a Collection `slug`."
  510)

(defn name->slug
  "The slug of a Collection named `collection-name`."
  [collection-name]
  (u/slugify collection-name {:max-length collection-slug-max-length}))

(defn- add-slug
  "The external `collection` with the slug of its name when it has none."
  [{:keys [slug], collection-name :name, :as collection}]
  (cond-> collection
    (and (nil? slug) (string? collection-name)) (assoc :slug (name->slug collection-name))))

(mr/def ::external-collection
  "A Collection as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry, :decode/normalize add-slug}
   [:merge
    [:require-only
     [:select-keys ::collection.row
      [:archive_operation_id :archived :archived_directly :authority_level :description :entity_id
       :is_remote_synced :is_sample :name :namespace :slug :type :personal_owner_id]]
     [:entity_id :name :archived :is_sample :is_remote_synced]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]
     [:parent_id {:optional true} [:maybe ::lib.schema.id/collection]]]]])

(mr/def ::official-signals
  "A set of the official signals that count, of `:verified`, `:official_collection` and `:is_remote_synced`."
  [:set [:enum :verified :official_collection :is_remote_synced]])
