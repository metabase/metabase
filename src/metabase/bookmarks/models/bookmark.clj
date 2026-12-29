(ns metabase.bookmarks.models.bookmark
  (:require
   [clojure.string :as str]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.bookmarks.db :as bookmarks.db]
   [metabase.bookmarks.schema :as bookmarks.schema]
   [metabase.collections.models.collection :as collection]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.permissions.core :as perms]
   [metabase.queries.schema :as queries.schema]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/CardBookmark        [_model] :card_bookmark)
(methodical/defmethod t2/table-name :model/DashboardBookmark   [_model] :dashboard_bookmark)
(methodical/defmethod t2/table-name :model/CollectionBookmark  [_model] :collection_bookmark)
(methodical/defmethod t2/table-name :model/BookmarkOrdering    [_model] :bookmark_ordering)
(methodical/defmethod t2/table-name :model/DocumentBookmark    [_model] :document_bookmark)
(methodical/defmethod t2/table-name :model/ExplorationBookmark [_model] :exploration_bookmark)

(derive :model/CardBookmark :metabase/model)
(derive :model/CardBookmark :hook/worktree-id)
(derive :model/DashboardBookmark :metabase/model)
(derive :model/DashboardBookmark :hook/worktree-id)
(derive :model/CollectionBookmark :metabase/model)
(derive :model/CollectionBookmark :hook/worktree-id)
(derive :model/BookmarkOrdering :metabase/model)
(derive :model/BookmarkOrdering :hook/worktree-id)
(derive :model/DocumentBookmark :metabase/model)
(derive :model/DocumentBookmark :hook/worktree-id)
(derive :model/ExplorationBookmark :metabase/model)
(derive :model/ExplorationBookmark :hook/worktree-id)

;;; ---------------------------------------------------- Bookmarks ---------------------------------------------------

(defn- unqualify-key
  [k]
  (-> (str/split (name k) #"\.") peek keyword))

(def BookmarkResult
  "Shape of a bookmark returned for user. Id is a string because it is a concatenation of the model and the model's
  id. This is required for the frontend entity loading system and does not refer to any particular bookmark id,
  although the compound key can be inferred from it."
  [:map {:closed true}
   [:id                                  :string]
   [:type [:enum "card" "collection" "dashboard" "document" "exploration"]]
   [:item_id                             ms/PositiveInt]
   [:name                                ms/NonBlankString]
   [:authority_level    {:optional true} [:maybe :string]]
   [:is_remote_synced   {:optional true} :boolean]
   [:collection_type    {:optional true} :string]
   [:card_type          {:optional true} [:maybe ::queries.schema/card.type]]
   [:description        {:optional true} [:maybe :string]]
   [:display            {:optional true} [:maybe :string]]])

(mu/defn- normalize-bookmark-result :- BookmarkResult
  "Normalizes bookmark results. Bookmarks are left joined against the card, collection, dashboard, document,
  and exploration tables, but only points to one of them. Normalizes it so it has just the desired fields."
  [result :- ::bookmarks.db/bookmark-row]
  (let [result            (cond-> (into {} (remove (comp nil? second) result))
                            ;; If not a collection then remove collection properties
                            ;; to avoid shadowing the "real" properties.
                            (not= (:type result) "collection")
                            (dissoc :collection.description :collection.name :collection.collection_type)
                            ;; If not a document then remove document properties
                            ;; to avoid shadowing the "real" properties.
                            (not= (:type result) "document")
                            (dissoc :document.name)
                            ;; If not an exploration then remove exploration properties
                            ;; to avoid shadowing the "real" properties.
                            (not= (:type result) "exploration")
                            (dissoc :exploration.name :exploration.description))
        normalized-result (zipmap (map unqualify-key (keys result)) (vals result))
        id-str            (str (:type normalized-result) "-" (:item_id normalized-result))
        normalized-result (cond-> normalized-result
                            (:card_type normalized-result) (update :card_type keyword))]
    (-> normalized-result
        (select-keys [:item_id :type :name :card_type :description :display
                      :authority_level :is_remote_synced :collection_type])
        (assoc :id id-str))))

(mu/defn bookmarks-for-user :- [:sequential BookmarkResult]
  "Get all bookmarks for a user. Each bookmark will have a string id made of the model and model-id, a type, and
  item_id, name, and description from the underlying bookmarked item.

  Bookmarks whose target `user-id` can no longer read are filtered out."
  [user-id :- ::lib.schema.id/user]
  (let [user-scope {:current-user-id  user-id
                    :is-superuser?    (perms/is-superuser? user-id)
                    :is-data-analyst? (boolean (perms/is-data-analyst? user-id))}]
    (->> (bookmarks.db/bookmark-rows-for-user user-id user-scope)
         (map normalize-bookmark-result))))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn create-bookmarks! :- [:sequential :map]
  "Give each of `rows`, the bookmark `:type` of an item, its `:item_id` and a `:user_id`, a bookmark on the item and
  return the bookmarks, the existing one when there is one; a Collection that takes no bookmarks is a 400."
  [rows :- [:sequential ::bookmarks.schema/bookmark.create]]
  (let [ids         (into [] (comp (filter #(= "collection" (:type %))) (map :item_id) (distinct)) rows)
        collections (collection/collections-for-content-checks ids)]
    (doseq [id ids]
      (collection/check-allowed-content :model/CollectionBookmark (or (get collections id) id))))
  (bookmarks.db/insert-bookmarks! rows))

(mu/defn delete-bookmarks! :- :nil
  "Delete the bookmark of each of `rows`, the bookmark `:type` of an item, its `:item_id` and a `:user_id`, doing
  nothing for one that has none."
  [rows :- [:sequential ::bookmarks.schema/bookmark.create]]
  (bookmarks.db/delete-bookmarks! rows)
  nil)

(defn save-ordering!
  "Saves a bookmark ordering of shape `[{:type, :item_id}]`
   Deletes all existing orderings for user so should be given a total ordering."
  [user-id orderings]
  (bookmarks.db/delete-bookmark-orderings-for-user! user-id)
  (bookmarks.db/insert-bookmark-orderings! (->> orderings
                                                (map #(select-keys % [:type :item_id]))
                                                (map-indexed #(assoc %2 :user_id user-id :ordering %1)))))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/CardBookmark [_model]
  {:skip? false})

(defmethod serialization.spec/spec :model/CardBookmark [_model]
  nil)

(defmethod app-db-copy/spec :model/DashboardBookmark [_model]
  {:skip? false})

(defmethod serialization.spec/spec :model/DashboardBookmark [_model]
  nil)

(defmethod app-db-copy/spec :model/CollectionBookmark [_model]
  {:skip? false})

(defmethod serialization.spec/spec :model/CollectionBookmark [_model]
  nil)

(defmethod app-db-copy/spec :model/BookmarkOrdering [_model]
  {:skip? false})

(defmethod serialization.spec/spec :model/BookmarkOrdering [_model]
  nil)

(defmethod app-db-copy/spec :model/DocumentBookmark [_model]
  {:skip? false})

(defmethod serialization.spec/spec :model/DocumentBookmark [_model]
  nil)

(defmethod app-db-copy/spec :model/ExplorationBookmark [_model]
  {:skip? false})

(defmethod serialization.spec/spec :model/ExplorationBookmark [_model]
  nil)
