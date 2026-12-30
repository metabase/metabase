(ns metabase.search.query-count-test
  "The number of app-DB queries a search runs does not grow with the number of results it returns."
  (:require
   [clojure.test :refer :all]
   [metabase.actions.models :as action]
   [metabase.collections.models.collection :as collection]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.documents.models.document :as document]
   [metabase.explorations.models.exploration :as exploration]
   [metabase.indexed-entities.models.model-index :as model-index]
   [metabase.lib.core :as lib]
   [metabase.measures.models.measure :as measure]
   [metabase.permissions.core :as perms]
   [metabase.queries.models.card :as card]
   [metabase.search.config :as search.config]
   [metabase.search.core :as search]
   [metabase.search.engine :as search.engine]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.spec :as search.spec]
   [metabase.search.test-util :as search.tu]
   [metabase.segments.models.segment :as segment]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(use-fixtures :once
  (fixtures/initialize :db :test-users :test-users-personal-collections)
  ;; The first call of `(mt/id)` creates the `test-data` Database and caches its id, so make that call before any test.
  ;; Otherwise the first call happens inside a test's `with-model-cleanup`, which deletes every Database created in it.
  ;; That delete is raw SQL, which does not reset the cache, so later tests would get the id of a deleted Database.
  (fn [thunk] (mt/id) (thunk)))

(use-fixtures :each (fn [thunk] (binding [search.ingestion/*force-sync* true]
                                  (search.tu/with-appdb-search-if-available-otherwise-legacy (thunk)))))

(def ^:private batch-size
  "How many rows the batch search finds, against the single row of the solo search."
  10)

(def ^:private create-rows
  "The write function [[insert-rows]] creates the rows of each model with."
  {:model/Card        #(card/create-cards! %)
   :model/Document    document/create-documents!
   :model/Exploration exploration/create-explorations!
   :model/Action      action/create-actions!})

(defn- insert-rows
  "Returns a row factory, `(fn [collection names row-attrs])`, that creates a `model` row per name. A row takes the
  `with-temp` defaults of `model`, then `(collection-attrs collection)`, then `row-attrs`, such as `{:archived true}`."
  ([model] (insert-rows model (constantly {})))
  ([model collection-attrs]
   (fn [collection names row-attrs]
     ((create-rows model)
      (vec (for [n names]
             (merge (cond-> (dissoc (mt/with-temp-defaults model) :created_at :updated_at)
                      (= :model/Card model) (assoc :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")))
                    (collection-attrs collection)
                    row-attrs
                    {:name n})))))))

(defn- insert-model!
  "Inserts a model (a Card of type `:model`) in `collection`, for the rows that belong to one, and returns it."
  [collection]
  (first (card/create-cards! [(assoc (mt/with-temp-defaults :model/Card)
                                     :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                     :collection_id (:id collection)
                                     :type :model)])))

(defn- in-collection
  "A `collection-attrs` function for [[insert-rows]] that puts the rows in the collection, on top of `attrs`."
  [attrs]
  (fn [collection] (assoc attrs :collection_id (:id collection))))

(def ^:private search-row-factories
  "Per search model, a function of the collection to put rows in, the names of the rows to make and the extra
  attributes of those rows. A factory that cannot use the attributes names that argument `_row-attrs`."
  {"collection"     (fn [c names row-attrs]
                      (collection/create-collections!
                       (vec (for [n names]
                              (merge (mt/with-temp-defaults :model/Collection)
                                     {:location (collection/children-location c)}
                                     row-attrs
                                     {:name n})))))
   "dashboard"      (fn [c names row-attrs]
                      (dashboard/create-dashboards!
                       (vec (for [n names]
                              (merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at)
                                     {:collection_id (:id c)}
                                     row-attrs
                                     {:name n})))))
   "card"           (insert-rows :model/Card (in-collection {:type :question}))
   "dataset"        (insert-rows :model/Card (in-collection {:type :model}))
   "metric"         (insert-rows :model/Card (in-collection {:type :metric}))
   "document"       (insert-rows :model/Document (in-collection {}))
   "exploration"    (insert-rows :model/Exploration)
   "segment"        (fn [_collection names row-attrs]
                      (segment/create-segments!
                       (vec (for [n names]
                              (merge (dissoc (mt/with-temp-defaults :model/Segment) :created_at :updated_at :entity_id)
                                     row-attrs
                                     {:name n})))))
   "measure"        (fn [_collection names row-attrs]
                      (measure/create-measures!
                       (vec (for [n names]
                              (merge (dissoc (mt/with-temp-defaults :model/Measure) :created_at :updated_at :entity_id)
                                     row-attrs
                                     {:name n})))))
   "table"          (fn [_collection names row-attrs]
                      (table/create-tables!
                       (vec (for [n names]
                              (merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at)
                                     {:db_id (mt/id)}
                                     row-attrs
                                     {:name n})))))
   "database"       (fn [_collection names row-attrs]
                      (database/create-databases!
                       (vec (for [n names]
                              (merge (mt/with-temp-defaults :model/Database) row-attrs {:name n})))))
   "action"         (fn [collection names row-attrs]
                      (let [model   (insert-model! collection)
                            action! (insert-rows :model/Action (fn [_] {:model_id      (:id model)
                                                                        :type          :query
                                                                        :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")}))]
                        (action! collection names row-attrs)))
   "data-app"       (fn [_collection names _row-attrs]
                      (doseq [n names]
                        (let [defaults (mt/with-temp-defaults :model/DataApp)
                              create!  (requiring-resolve 'metabase-enterprise.data-apps.models.data-app/create-data-apps!)
                              app      (first (create! [(assoc defaults :name n)]))]
                          (perms/grant-collection-read-permissions! (perms/all-users-group)
                                                                    (:resource_collection_id app)))))
   "indexed-entity" (fn [collection names _row-attrs]
                      (let [model (insert-model! collection)
                            index (first (model-index/create-model-indexes! [(mt/$ids {:model-id   (:id model)
                                                                                       :pk-ref     $venues.id
                                                                                       :value-ref  $venues.name
                                                                                       :creator-id (mt/user->id :rasta)})]))
                            values  (fn [] (t2/reducible-select :model/ModelIndexValue :model_index_id (:id index)))]
                        (doseq [[i n] (map-indexed vector names)]
                          (t2/insert! :model/ModelIndexValue {:model_index_id (:id index), :model_pk i, :name n}))
                        (run! search/update! (values))))})

(def ^:private archived-write-check-models
  "The search models whose archived results run a write check on their rows that rasta passes.
  Left out are the models rasta cannot write when archived (Actions, Segments, Measures), so that searching them as
  rasta returns nothing to count, and the models whose rows [[search-row-factories]] do not make archived (Collections,
  Tables, Databases, DataApps, indexed entities)."
  #{"card" "dataset" "metric" "dashboard" "document" "exploration"})

(defn- rasta-visible-models
  "The search models rasta can see, which is all but those only superusers see: those never reach a permission check
  for rasta."
  []
  (->> (search.spec/specifications)
       (remove (comp #{:superuser} :visibility val))
       (map key)
       sort))

(defn- search-count
  "Searches as rasta for `query` among the `model` results, and returns the number of rows found and of app-DB queries."
  [model query archived?]
  (t2/with-call-count [call-count]
    {:rows    (:total (mt/user-http-request :rasta :get 200 "search"
                                            :q query :models model :limit 100 :archived archived?))
     :queries (call-count)}))

(defn- compare-searches
  "Searches as rasta for `solo-q` and for `batch-q` among the `model` results.
  Returns the number of rows each search finds and how many more queries the batch search runs than the solo one."
  [model archived? solo-q batch-q]
  ;; the first search of each kind loads caches that the measured ones reuse
  (doseq [q [batch-q solo-q]]
    (search-count model q archived?))
  (let [[solo batch] (for [q [solo-q batch-q]]
                       (let [runs (vec (repeatedly 3 #(search-count model q archived?)))]
                         {:rows    (:rows (first runs))
                          :queries (apply min (map :queries runs))}))]
    {:rows          [(:rows solo) (:rows batch)]
     :extra-queries (- (:queries batch) (:queries solo))}))

(defn- measure-extra-queries!
  "Makes one `model` row (the solo) and `batch-size` rows (the batch) in a collection rasta can read, or can write
  when `archived?`, as that is what shows archived rows to rasta. Returns what [[compare-searches]] finds for them."
  [archived? model]
  (let [[solo-q batch-q] (repeatedly 2 mt/random-name)
        make!            (search-row-factories model)]
    (mt/with-temp [:model/Collection collection {}]
      (if archived?
        (do (perms/revoke-collection-permissions! (perms/all-users-group) collection)
            (perms/grant-collection-readwrite-permissions! (perms/all-users-group) collection))
        (perms/grant-collection-read-permissions! (perms/all-users-group) collection))
      (let [row-attrs (if archived? {:archived true} {})]
        (make! collection [solo-q] row-attrs)
        (make! collection (map #(str batch-q " " %) (range batch-size)) row-attrs))
      (compare-searches model archived? solo-q batch-q))))

(defn- check-models!
  "Asserts that every one of `models` returns its solo and batch rows for `archived?`, with no extra queries."
  [archived? models]
  (is (= (zipmap models (repeat {:rows [1 batch-size], :extra-queries 0}))
         (into {} (map (juxt identity (partial measure-extra-queries! archived?))) models))))

(defn- check-engine!
  "Checks `models` unarchived, and the ones of them that [[archived-write-check-models]] has archived."
  [models]
  (testing "unarchived"
    (check-models! false models))
  (testing "archived"
    (check-models! true (filter archived-write-check-models models))))

(deftest every-search-model-has-a-row-factory-test
  (is (= [] (remove search-row-factories (rasta-visible-models)))))

(deftest search-query-count-does-not-grow-with-results-test
  (let [models (rasta-visible-models)]
    (mt/with-model-cleanup (->> models
                                (map (comp :db-model search.config/model->db-model))
                                (remove #{:model/ModelIndexValue}) ; no id; goes with its model's Card
                                distinct)
      (mt/with-premium-features #{:data-apps}
        (testing "in-place"
          (search.tu/with-legacy-search (check-engine! models)))
        (when (search.engine/supported-engine? :search.engine/appdb)
          (testing "appdb"
            (check-engine! models)))))))

(deftest search-query-count-does-not-grow-past-500-matches-test
  (testing "A search with hundreds of matches runs no more queries than a small one"
    (mt/with-model-cleanup [:model/Table]
      (let [[small-q large-q] (repeatedly 2 mt/random-name)
            make!             (search-row-factories "table")
            ;; search once checked permissions in batches of 500 rows, and repeated its queries for each batch
            large-size        520]
        (make! nil (map #(str small-q " " %) (range batch-size)) {})
        (make! nil (map #(str large-q " " %) (range large-size)) {})
        (is (= {:rows [batch-size large-size], :extra-queries 0}
               (compare-searches "table" false small-q large-q)))))))
