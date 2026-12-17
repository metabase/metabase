(ns ^{:instrument/args true} metabase-enterprise.search.semantic.db
  "Application database queries for the semantic-search module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for model definitions and hydration methods."
  (:require
   [malli.util :as mut]
   [metabase-enterprise.search.semantic.appdb-scoring :as appdb-scoring]
   [metabase-enterprise.search.semantic.schema :as semantic-search.schema]
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.search.config :as search.config]
   [metabase.search.scoring :as search.scoring]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn library-root-collections
  "The ID and type of the top-level Collections whose type is one of `types`."
  [types :- [:sequential :string]]
  (t2/select [:model/Collection :id :type] :type [:in types] :location "/"))

(mu/defn descendant-collection-ids
  "The IDs of the Collections under the top-level Collection with `root-id`."
  [root-id :- ms/PositiveInt]
  (t2/select-pks-set :model/Collection :location [:like (str "/" root-id "/%")]))

(mu/defn collection-and-descendant-ids
  "The IDs of the Collection with `collection-id` and of every Collection below it, at any depth. A Collection's
  descendants have a `location` that contains `/<collection-id>/`."
  [collection-id :- ms/PositiveInt]
  (conj (t2/select-pks-set :model/Collection :location [:like (str "%/" collection-id "/%")])
        collection-id))

(mu/defn published-final-table-ids-reducible
  "Reducible `:id` rows of the active Tables that are published at the `final` data layer."
  []
  (t2/reducible-select [:model/Table :t.id]
                       {:from       [[(t2/table-name :model/Table) :t]]
                        :inner-join [[(t2/table-name :model/TableUserSettings) :s] [:= :s.table_id :t.id]]
                        :where      [:and
                                     [:= :t.active true]
                                     [:= :s.is_published true]
                                     [:= :t.data_layer "final"]]}))

(mu/defn official-collection-ids
  "The IDs of the official Collections."
  []
  (t2/select-pks-set :model/Collection :authority_level :official))

(mu/defn remote-synced-collection-ids
  "The IDs of the remote-synced Collections."
  []
  (t2/select-pks-set :model/Collection :is_remote_synced true))

(mu/defn unarchived-dashboard-ids-in-collections-reducible
  "Reducible `:id` rows of the unarchived Dashboards in the Collections with `collection-ids`."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (mdb/select-batched-reducible #(t2/reducible-select [:model/Dashboard :id]
                                                      {:where [:and [:= :archived false]
                                                               [:in :collection_id %]]}) collection-ids))

(mu/defn collection-owners-and-locations
  "The ID, owner, and location of the Collections with `collection-ids`."
  [collection-ids :- [:set ::lib.schema.id/collection]]
  (mdb/select-batched #(t2/select [:model/Collection :id :personal_owner_id :location] :id [:in %]) collection-ids))

(mu/defn personal-collection-owners
  "The ID and owner of the personal Collections among `collection-ids`."
  [collection-ids :- [:set ::lib.schema.id/collection]]
  (mdb/select-batched #(t2/select [:model/Collection :id :personal_owner_id]
                                  :id [:in %]
                                  :personal_owner_id [:not= nil])
                      collection-ids))

(mu/defn collection-locations
  "The ID and location of the raw collection rows with `collection-ids`."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (mdb/select-batched #(t2/select [(t2/table-name :model/Collection) :id :location] :id [:in %]) collection-ids))

(mu/defn instances
  "The instances of `modelable` with `ids`.
  A modelable is a model, or a vector of a model and the columns to select."
  [modelable :- [:or :keyword [:cat :keyword [:+ :keyword]]]
   ids       :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select modelable :id [:in %]) ids))

(defn- search-doc-select
  [{:keys [id model]}]
  ;; these have to be real SQL literals rather than plain strings: a string compiles to a `?` parameter, and H2 cannot
  ;; work out the type of a parameter in the select list of a CTE (`Unknown data type: "?, ?"`)
  ^:allow-subquery
  {:select [[[:literal (str id)]] [[:literal model]]]})

(defn- search-index-select
  "A `search_index` CTE selecting the `:id` and `:model` of each of `search-results` (each `{:id :model}`)."
  [search-results]
  {:with   [[[:search_index ^:allow-subquery {:columns [:model_id :model]}]
             ;; We could use :values here, except MySQL uses a slightly different syntax and I can't seem to get
             ;; honeysql to generate a valid WITH ... VALUES statement for MySQL, so fallback to UNION + SELECT
             ;; which works with all supported appdbs. https://dev.mysql.com/doc/refman/8.4/en/values.html
             ^:allow-subquery
             {:union (map search-doc-select search-results)}]]
   :select [[[:cast :search_index.model_id (if (= :mysql (mdb/db-type)) :unsigned :integer)] :id]
            [:search_index.model :model]]
   :from   [:search_index]})

(mu/defn appdb-scored-rows
  "The `:id`/`:model` rows of `search-results` augmented with the app-DB scorers of `search-ctx` (see
  `metabase-enterprise.search.semantic.appdb-scoring/appdb-scorers`), joining the bookmark tables when `:bookmarked`
  is among them."
  [search-results :- [:sequential [:map {:closed true}
                                   [:id [:or :string ms/PositiveInt]]
                                   [:model :string]]]
   search-ctx     :- [:map {:closed true}
                      [:current-user-id {:optional true} [:maybe ms/PositiveInt]]
                      [:context         {:optional true} [:maybe :keyword]]
                      [:weights         {:optional true} [:maybe ::search.config/weights]]
                      [:limit-int       {:optional true} [:maybe ms/Int]]]]
  (let [scorers (appdb-scoring/appdb-scorers search-ctx)]
    (t2/query (cond-> (search.scoring/with-scores search-ctx scorers (search-index-select search-results))
                (:bookmarked scorers) (search.scoring/join-bookmarks (:current-user-id search-ctx))))))

(mu/defn insert-token-tracking!
  "Insert the SemanticSearchTokenTracking `row`."
  [row :- (mut/select-keys ::semantic-search.schema/semantic-search-token-tracking.update [:model_name :request_type :total_tokens])]
  (t2/insert! :model/SemanticSearchTokenTracking row))

(mu/defn delete-token-tracking-for-cleanup!
  "Delete the SemanticSearchTokenTracking rows created before `cutoff`."
  [cutoff :- ms/TemporalInstant]
  (t2/delete! :model/SemanticSearchTokenTracking {:where [:< :created_at cutoff]}))
