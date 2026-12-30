(ns ^{:instrument/args true} metabase.bookmarks.db
  "Application database queries for the bookmarks module, plus a thin (model, id, user-id) dispatch tier over them,
  so no other namespace in the module runs a query itself (model definitions still use `toucan2.core`)."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.bookmarks.schema :as bookmarks.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.permissions.core :as perms]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn card-bookmark-exists?
  "Whether the User with `user-id` has a CardBookmark for the Card with `card-id`."
  [card-id :- ::lib.schema.id/card
   user-id :- ::lib.schema.id/user]
  (t2/exists? :model/CardBookmark :card_id card-id :user_id user-id))

(mu/defn dashboard-bookmark-exists?
  "Whether the User with `user-id` has a DashboardBookmark for the Dashboard with `dashboard-id`."
  [dashboard-id :- ::lib.schema.id/dashboard
   user-id      :- ::lib.schema.id/user]
  (t2/exists? :model/DashboardBookmark :dashboard_id dashboard-id :user_id user-id))

(mu/defn collection-bookmark-exists?
  "Whether the User with `user-id` has a CollectionBookmark for the Collection with `collection-id`."
  [collection-id :- ::lib.schema.id/collection
   user-id       :- ::lib.schema.id/user]
  (t2/exists? :model/CollectionBookmark :collection_id collection-id :user_id user-id))

(mu/defn document-bookmark-exists?
  "Whether the User with `user-id` has a DocumentBookmark for the Document with `document-id`."
  [document-id :- ms/PositiveInt
   user-id     :- ::lib.schema.id/user]
  (t2/exists? :model/DocumentBookmark :document_id document-id :user_id user-id))

(mu/defn exploration-bookmark-exists?
  "Whether the User with `user-id` has an ExplorationBookmark for the Exploration with `exploration-id`."
  [exploration-id :- ms/PositiveInt
   user-id        :- ::lib.schema.id/user]
  (t2/exists? :model/ExplorationBookmark :exploration_id exploration-id :user_id user-id))

;;; Generic (model, id, user-id) tier. The REST API and the MCP `bookmark_content` tool both take the
;;; model as a runtime string, so they dispatch here rather than naming a per-model fn at the call site.

(defn- unknown-bookmark-model!
  "Throws a consistent error for a `model` string none of the generic (model, id, user-id) fns recognize."
  [model]
  (throw (ex-info (str "Unknown bookmarkable model: " (pr-str model)) {:model model})))

(mu/defn bookmark-exists? :- :boolean
  "Whether the User with `user-id` has a bookmark on (`model`, `id`). `model` is a bookmarkable model string.
  Throws for an unrecognized `model`."
  [model   :- :string
   id      :- ms/PositiveInt
   user-id :- ::lib.schema.id/user]
  (case model
    "card"        (card-bookmark-exists? id user-id)
    "dashboard"   (dashboard-bookmark-exists? id user-id)
    "collection"  (collection-bookmark-exists? id user-id)
    "document"    (document-bookmark-exists? id user-id)
    "exploration" (exploration-bookmark-exists? id user-id)
    (unknown-bookmark-model! model)))

(def ^:private model->bookmark-model+item-key
  {"card"        [:model/CardBookmark        :card_id]
   "dashboard"   [:model/DashboardBookmark   :dashboard_id]
   "collection"  [:model/CollectionBookmark  :collection_id]
   "document"    [:model/DocumentBookmark    :document_id]
   "exploration" [:model/ExplorationBookmark :exploration_id]})

(defn- bookmark-model+item-key
  "The Toucan model and the item column of the bookmarks of `type`, throwing for an unrecognized `type`."
  [type]
  (or (model->bookmark-model+item-key type) (unknown-bookmark-model! type)))

(mu/defn insert-bookmarks!
  "Give each of `rows`, a `:type` of bookmark, an `:item_id` and a `:user_id`, a bookmark and return the bookmarks,
  the existing one when there already is one, reading and inserting the rows of each type of bookmark together,
  without a read check of the item, which callers do, and throwing for an unrecognized `:type`."
  [rows :- [:sequential ::bookmarks.schema/bookmark.create]]
  (run! (comp bookmark-model+item-key :type) rows)
  (let [by-type  (group-by :type rows)
        existing (into {}
                       (mapcat (fn [[type group]]
                                 (let [[bookmark-model item-key] (bookmark-model+item-key type)]
                                   (map (fn [bookmark] [[type (get bookmark item-key) (:user_id bookmark)] bookmark])
                                        (mdb/select-batched (fn [item-ids]
                                                              (mdb/select-batched #(t2/select bookmark-model
                                                                                              item-key [:in item-ids]
                                                                                              :user_id [:in %])
                                                                                  (into [] (comp (map :user_id) (distinct)) group)))
                                                            (into [] (comp (map :item_id) (distinct)) group))))))
                       by-type)
        missing  (into {}
                       (map (juxt (juxt :type :item_id :user_id) identity))
                       (remove #(contains? existing ((juxt :type :item_id :user_id) %)) rows))
        created  (into {}
                       (mapcat (fn [[type group]]
                                 (let [[bookmark-model item-key] (bookmark-model+item-key type)
                                       group (vec group)]
                                   (map (fn [{:keys [item_id user_id]} bookmark] [[type item_id user_id] bookmark])
                                        group
                                        (mdb/insert-returning-instances!
                                         bookmark-model
                                         (mapv (fn [{:keys [item_id user_id]}] {item-key item_id :user_id user_id}) group))))))
                       (group-by :type (vals missing)))]
    (mapv #(let [k ((juxt :type :item_id :user_id) %)]
             (or (get existing k) (get created k)))
          rows)))

(mu/defn delete-bookmarks!
  "Delete the bookmark of each of `rows`, a `:type` of bookmark, an `:item_id` and a `:user_id`, with one statement
  for each type of bookmark and partition of rows, doing nothing for one that has none and throwing for an
  unrecognized `:type`."
  [rows :- [:sequential ::bookmarks.schema/bookmark.create]]
  (run! (comp bookmark-model+item-key :type) rows)
  (doseq [[type group] (group-by :type rows)
          :let [[bookmark-model item-key] (bookmark-model+item-key type)]]
    (run! #(t2/delete! bookmark-model
                       {:where (into [:or]
                                     (map (fn [{:keys [item_id user_id]}]
                                            [:and [:= item-key item_id] [:= :user_id user_id]]))
                                     %)})
          (partition-all mdb/delete-partition-size (distinct group)))))

(mu/defn delete-bookmark-orderings-for-user!
  "Delete the BookmarkOrderings of the User with `user-id`."
  [user-id :- ::lib.schema.id/user]
  (t2/delete! :model/BookmarkOrdering :user_id user-id))

(mu/defn insert-bookmark-orderings!
  "Insert the BookmarkOrdering `rows`."
  [rows :- [:sequential ::bookmarks.schema/bookmark-ordering.create]]
  (t2/insert! :model/BookmarkOrdering rows))

(defn- bookmarks-union-query
  [user-id]
  (let [as-null      (when (= (mdb/db-type) :postgres) [:cast nil :integer])
        base-queries [^:allow-subquery {:select [:card_id
                                                 [as-null :dashboard_id]
                                                 [as-null :collection_id]
                                                 [as-null :document_id]
                                                 [as-null :exploration_id]
                                                 [:card_id :item_id]
                                                 [[:literal "card"] :type]
                                                 :created_at]
                                        :from   [(t2/table-name :model/CardBookmark)]
                                        :where  [:= :user_id user-id]}
                      ^:allow-subquery {:select [[as-null :card_id]
                                                 :dashboard_id
                                                 [as-null :collection_id]
                                                 [as-null :document_id]
                                                 [as-null :exploration_id]
                                                 [:dashboard_id :item_id]
                                                 [[:literal "dashboard"] :type]
                                                 :created_at]
                                        :from   [(t2/table-name :model/DashboardBookmark)]
                                        :where  [:= :user_id user-id]}
                      ^:allow-subquery {:select [[as-null :card_id]
                                                 [as-null :dashboard_id]
                                                 :collection_id
                                                 [as-null :document_id]
                                                 [as-null :exploration_id]
                                                 [:collection_id :item_id]
                                                 [[:literal "collection"] :type]
                                                 :created_at]
                                        :from   [(t2/table-name :model/CollectionBookmark)]
                                        :where  [:= :user_id user-id]}
                      ^:allow-subquery {:select [[as-null :card_id]
                                                 [as-null :dashboard_id]
                                                 [as-null :collection_id]
                                                 :document_id
                                                 [as-null :exploration_id]
                                                 [:document_id :item_id]
                                                 [[:literal "document"] :type]
                                                 :created_at]
                                        :from   [(t2/table-name :model/DocumentBookmark)]
                                        :where  [:= :user_id user-id]}]]
    ^:allow-subquery
    {:union-all (conj base-queries
                      ^:allow-subquery {:select [[as-null :card_id]
                                                 [as-null :dashboard_id]
                                                 [as-null :collection_id]
                                                 [as-null :document_id]
                                                 :exploration_id
                                                 [:exploration_id :item_id]
                                                 [[:literal "exploration"] :type]
                                                 :created_at]
                                        :from   [(t2/table-name :model/ExplorationBookmark)]
                                        :where  [:= :user_id user-id]})}))

(mr/def ::bookmark-row
  "A bookmark row left joined against the Card, Dashboard, Collection, Document, and Exploration tables."
  [:map {:closed true}
   [:created_at                (ms/InstanceOfClass java.time.temporal.Temporal)]
   [:type                      [:enum "card" "collection" "dashboard" "document" "exploration"]]
   [:item_id                   ms/PositiveInt]
   [:report_card.name          [:maybe :string]]
   [:report_card.card_type     [:maybe :string]]
   [:report_card.display       [:maybe :string]]
   [:report_card.description   [:maybe :string]]
   [:report_card.archived      [:maybe :boolean]]
   [:report_dashboard.name        [:maybe :string]]
   [:report_dashboard.description [:maybe :string]]
   [:report_dashboard.archived    [:maybe :boolean]]
   [:collection.name              [:maybe :string]]
   [:collection.authority_level   [:maybe :string]]
   [:collection.is_remote_synced  [:maybe :boolean]]
   [:collection.description       [:maybe :string]]
   [:collection.collection_type   [:maybe :string]]
   [:collection.archived          [:maybe :boolean]]
   [:document.name     [:maybe :string]]
   [:document.archived [:maybe :boolean]]
   [:exploration.name        [:maybe :string]]
   [:exploration.description [:maybe :string]]
   [:exploration.archived    [:maybe :boolean]]])

(mu/defn bookmark-rows-for-user :- [:sequential ::bookmark-row]
  "The bookmarks of the User with `user-id`, joined against the Card, Dashboard, Collection, Document, and Exploration
  tables, excluding archived items, and filtered to items the target `user-scope` (a map of `:current-user-id`,
  `:is-superuser?` and `:is-data-analyst?`) can still read (re-checked at read time rather than trusted from when the
  bookmark was created, see SEC-669)."
  [user-id    :- ::lib.schema.id/user
   user-scope :- [:map {:closed true}
                  [:current-user-id  ::lib.schema.id/user]
                  [:is-superuser?    :boolean]
                  [:is-data-analyst? :boolean]]]
  (let [select-fields    [[:bookmark.created_at :created_at]
                          [:bookmark.type              :type]
                          [:bookmark.item_id           :item_id]
                          [:card.name                  :report_card.name]
                          [:card.type                  :report_card.card_type]
                          [:card.display               :report_card.display]
                          [:card.description           :report_card.description]
                          [:card.archived              :report_card.archived]
                          [:dashboard.name             :report_dashboard.name]
                          [:dashboard.description      :report_dashboard.description]
                          [:dashboard.archived         :report_dashboard.archived]
                          [:collection.name              :collection.name]
                          [:collection.authority_level   :collection.authority_level]
                          [:collection.is_remote_synced  :collection.is_remote_synced]
                          [:collection.description       :collection.description]
                          [:collection.type              :collection.collection_type]
                          [:collection.archived          :collection.archived]
                          [:document.name :document.name]
                          [:document.archived :document.archived]
                          [:exploration.name        :exploration.name]
                          [:exploration.description :exploration.description]
                          [:exploration.archived    :exploration.archived]]
        left-joins       [[(t2/table-name :model/Card) :card]               [:= :bookmark.card_id :card.id]
                          [(t2/table-name :model/Dashboard) :dashboard]     [:= :bookmark.dashboard_id :dashboard.id]
                          [(t2/table-name :model/Collection) :collection]   [:or
                                                                             [:= :collection.id :bookmark.collection_id]
                                                                             [:= :collection.id :dashboard.collection_id]]
                          [(t2/table-name :model/BookmarkOrdering) :bookmark_ordering] [:and
                                                                                        [:= :bookmark_ordering.user_id user-id]
                                                                                        [:= :bookmark_ordering.type :bookmark.type]
                                                                                        [:= :bookmark_ordering.item_id :bookmark.item_id]]
                          [(t2/table-name :model/Document) :document]       [:= :bookmark.document_id :document.id]
                          [(t2/table-name :model/Exploration) :exploration] [:= :bookmark.exploration_id :exploration.id]]
        where-conditions (into [:and]
                               (for [table [:card :dashboard :collection :document :exploration]
                                     :let  [field (keyword (str (name table) "." "archived"))]]
                                 [:or [:= field false] [:= field nil]]))
        visible?         (fn [collection-id-field]
                           (perms/visible-collections-filter-clause collection-id-field
                                                                    {:user-id          (:current-user-id user-scope)
                                                                     :is-superuser?    (boolean (:is-superuser? user-scope))
                                                                     :is-data-analyst? (:is-data-analyst? user-scope)}
                                                                    {:include-archived-items :all :root-namespace nil}))
        readable-conditions [:or
                             [:and [:= :bookmark.type [:literal "card"]]       (visible? :card.collection_id)]
                             [:and [:= :bookmark.type [:literal "dashboard"]]  (visible? :dashboard.collection_id)]
                             [:and [:= :bookmark.type [:literal "collection"]] (visible? :collection.id)]
                             [:and [:= :bookmark.type [:literal "document"]]   (visible? :document.collection_id)]
                             [:and [:= :bookmark.type [:literal "exploration"]] (visible? :exploration.collection_id)]]]
    (mdb/query
     {:select select-fields
      :from [[(bookmarks-union-query user-id) :bookmark]]
      :left-join left-joins
      :where [:and where-conditions readable-conditions]
      :order-by  [[:bookmark_ordering.ordering (case (mdb/db-type)
                                                 ;; NULLS LAST is not supported by MySQL, but this is default
                                                 ;; behavior for MySQL anyway
                                                 (:postgres :h2) :asc-nulls-last
                                                 :mysql          :asc)]
                  [:created_at :desc]]})))
