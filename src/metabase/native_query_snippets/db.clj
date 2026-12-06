(ns metabase.native-query-snippets.db
  "Application database queries for the native query snippets module. Every function here is a direct Toucan 2 call with no
  additional logic, so no other namespace in the module runs a query itself (model definitions still use `toucan2.core`)."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.collections.listing :as collections.listing]
   [metabase.collections.models.collection.root :as collection.root]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.native-query-snippets.schema :as native-query-snippets.schema]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.remote-sync.schema :as remote-sync.schema]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(mu/defn synced-snippets-filter-clause :- [:maybe [:fn vector?]]
  "The clause over the NativeQuerySnippet table aliased `alias` that the snippets remote sync syncs meet, the unarchived
  ones, and nil with `:built-in?`, since no snippet is built in."
  [alias               :- :keyword
   {:keys [built-in?]} :- ::remote-sync.schema/synced-filter-opts]
  (when-not built-in?
    [:= (u/qualified-key alias :archived) false]))

(mu/defn synced-snippet-ids-query :- [:fn map?]
  "The HoneySQL query of the ids of the snippets remote sync syncs, the unarchived ones."
  []
  ^:allow-subquery
  {:select [[:snippet.id :id]]
   :from   [[(t2/table-name :model/NativeQuerySnippet) :snippet]]
   :where  (synced-snippets-filter-clause :snippet nil)})

(mu/defn snippets-by-archived
  "The NativeQuerySnippets whose archived flag is `archived`, in case-insensitive name order."
  [archived :- :boolean]
  (t2/select :model/NativeQuerySnippet :archived archived {:order-by [[[:lower :name] :asc]]}))

(mu/defn snippet
  "The NativeQuerySnippet with `id`, or nil."
  [id :- ::lib.schema.id/native-query-snippet]
  (t2/select-one :model/NativeQuerySnippet :id id))

(mu/defn snippet-name-exists?
  "Whether a NativeQuerySnippet named `snippet-name` exists."
  [snippet-name :- :string]
  (t2/exists? :model/NativeQuerySnippet :name snippet-name))

(mu/defn unarchived-snippets-in-collections
  "The unarchived NativeQuerySnippets in the Collections with `collection-ids`."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (mdb/select-batched #(t2/select :model/NativeQuerySnippet :collection_id [:in %] :archived false) collection-ids))

(mu/defn restorable-snippets-in-collections
  "The NativeQuerySnippets in the Collections with `collection-ids` that were archived along with them."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (mdb/select-batched #(t2/select :model/NativeQuerySnippet :collection_id [:in %] :archived true :archived_directly false)
                      collection-ids))

(mu/defn snippets-in-collections
  "The NativeQuerySnippets in the Collections with `collection-ids`."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (mdb/select-batched #(t2/select :model/NativeQuerySnippet :collection_id [:in %]) collection-ids))

(mu/defn delete-snippets-in-collections!
  "Delete the NativeQuerySnippets in the Collections with `collection-ids`, returning the number deleted."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (mdb/sum-batched mdb/delete-partition-size #(t2/delete! :model/NativeQuerySnippet :collection_id [:in %]) collection-ids))

(mu/defn snippet-ids-by-names :- [:map-of :string pos-int?]
  "The ids of the NativeQuerySnippets named one of `snippet-names`, by name."
  [snippet-names :- [:sequential :string]]
  (into {}
        (map (juxt :name :id))
        (mdb/select-batched #(t2/select [:model/NativeQuerySnippet :id :name] :name [:in %]) snippet-names)))

(mu/defn snippet-names-and-entity-ids
  "The name and entity id of the NativeQuerySnippets whose name starts with one of `snippet-names`."
  [snippet-names :- [:sequential :string]]
  (into []
        (distinct)
        (mdb/select-batched #(t2/select [:model/NativeQuerySnippet :name :entity_id]
                                        {:where (into [:or] (map (fn [n] [:like :name (str n "%")])) %)})
                            snippet-names)))

(mu/defn synced-snippet-items :- [:sequential ::native-query-snippets.schema/native-query-snippet]
  "The NativeQuerySnippets with `ids`, with their Collection and its ancestors, as remote sync lists them."
  [ids :- [:sequential pos-int?]]
  (let [root (collection.root/hydrated-root-collection :snippets)]
    (-> (mdb/select-batched #(t2/select [:model/NativeQuerySnippet :id :name :collection_id] :id [:in %]) ids)
        (t2/hydrate [:collection :effective_ancestors])
        (->> (mapv #(collection.root/hydrate-root-collection % root))))))

(mu/defn dependency-snippet-items :- [:maybe :map]
  "The query of the NativeQuerySnippets the dependencies lists hold for `opts`, as `entity_id`, `name` and `location`:
  none for a sandboxed user or one who creates no query anywhere, else those in the snippet collections the user
  reads, without those in personal collections unless `:include-personal-collections?`, located by their collection."
  [{:keys [user-id include-archived include-personal-collections?] :as opts}
   :- :metabase.dependencies.items/items-opts]
  (when-not (or (perms/sandboxed-user?)
                (not (perms/user-has-highest-permission-anywhere? (perms/user-info user-id) :perms/create-queries)))
    (let [location (collections.listing/collection-location :collection :snippets)]
      {:select    [[:snippet.id :entity_id] [:snippet.name :name] [location :location]]
       :from      [[(t2/table-name :model/NativeQuerySnippet) :snippet]]
       :left-join [[(t2/table-name :model/Collection) :collection] [:= :snippet.collection_id :collection.id]]
       :where     (into [:and]
                        (remove nil?)
                        [(collections.listing/visible-in-collections-clause :snippet opts include-archived :snippets)
                         (collections.listing/archived-clause :snippet include-archived)
                         (when-not include-personal-collections?
                           (collections.listing/outside-personal-collections-clause :snippet :collection))])})))

(defenterprise snippets-collection-children-query
  "Collection children query for snippets on OSS. Returns all snippets regardless of collection, because snippet
  collections are an EE feature."
  metabase-enterprise.snippet-collections.api.native-query-snippet
  [_collection {:keys [archived?]}]
  {:select [:id :name :entity_id [[:literal "snippet"] :model]]
   :from   [[(t2/table-name :model/NativeQuerySnippet) :nqs]]
   :where  [:= :archived (boolean archived?)]})

(mu/defn collection-snippet-items :- [:maybe :map]
  "The query of the snippets in `collection` that the collection items listing of `opts` holds, nil when `opts`
  restrict the items to those created by a user, which snippets do not record."
  [collection                :- :map
   {:keys [created-by-id] :as opts} :- :map]
  (when (nil? created-by-id)
    (snippets-collection-children-query collection opts)))
