(ns metabase.search.filter-test
  (:require
   [clojure.math.combinatorics :as math.combo]
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.collections.test-utils :as collections.tu]
   [metabase.config.core :as config]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.measures.models.measure :as measure]
   [metabase.models.resolution]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.search.config :as search.config]
   [metabase.search.filter :as search.filter]
   ;; tests the in-place engine's filters, until the engine is removed (BOT-2874)
   ^{:clj-kondo/ignore [:deprecated-namespace]}
   [metabase.search.in-place.filter :as search.in-place.filter]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.test-util :as search.tu]
   [metabase.segments.models.segment :as segment]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(use-fixtures :each (fn [thunk] (binding [search.ingestion/*force-sync* true]
                                  (search.tu/with-appdb-search-if-available-otherwise-legacy (thunk)))))

(defn- filter-keys []
  (remove #{:id} (keys search.config/filters)))

(defn- active-filter-combinations []
  ;; We ignore :archived? as we've moved some of these filters to the `:where` clause as a simplifying optimization.
  ;; We ignore :database-id as legacy search implements this filter sneakily inside the models themselves.
  (math.combo/subsets (remove #{:archived :database-id} (filter-keys))))

(defn- with-all-models [search-ctx]
  (assoc search-ctx
         :models search.config/all-models
         :enabled-transform-source-types #{"mbql"}))

(defn- with-all-models-and-regular-user [search-ctx]
  (with-all-models (assoc search-ctx
                          :is-impersonated-user? false
                          :is-sandboxed-user?    false
                          :is-routed-user?       false)))

(defn- with-all-models-and-sandboxed-user [search-ctx]
  (assoc (with-all-models-and-regular-user search-ctx) :is-sandboxed-user? true))

(defn- with-all-models-and-routed-user [search-ctx]
  (assoc (with-all-models-and-regular-user search-ctx) :is-routed-user? true))

(defn- with-all-models-and-superuser [search-ctx]
  (-> search-ctx
      with-all-models-and-regular-user
      (assoc :is-superuser? true)))

(defn- test-value-for-filter
  "Returns an appropriate test value for each filter type."
  [filter-key]
  (case filter-key
    ;; Boolean filters
    (:archived :native-query :verified :curated) true
    ;; Collection filters (sets/sequences)
    (:creator-id :last-editor-id :id) #{1}
    :display-type #{"table"}
    ;; Date range filters (strings)
    (:created-at :last-edited-at) "2023-01-01"
    ;; Single value filters
    :database-id 1
    :collection-id 1
    true))

(defn- create-test-filter-context
  "Creates a test filter context with appropriate values for each filter."
  [active-filters]
  (reduce (fn [ctx k]
            (let [path (case k :archived [:archived?] :native-query [:search-native-query] [:filters k])]
              (assoc-in ctx path (test-value-for-filter k))))
          {:filters {}} active-filters))

(deftest search-context->applicable-models-test
  (testing "All models (except transforms, which are admin-only) are relevant if we're not looking in the trash"
    (is (= (disj search.config/all-models "transform")
           (search.filter/search-context->applicable-models (with-all-models-and-regular-user {:archived? false})))))
  (testing "We only search for certain models in the trash"
    (is (= #{"dashboard" "dataset" "document" "exploration" "segment" "measure" "collection" "action" "metric" "card"}
           (search.filter/search-context->applicable-models (with-all-models-and-regular-user {:archived? true})))))
  (testing "Indexed entities and transforms (which are admin-only) are not visible for sandboxed users"
    (is (= (disj search.config/all-models "indexed-entity" "transform")
           (search.filter/search-context->applicable-models (with-all-models-and-sandboxed-user {:archived? false})))))
  (testing "Indexed entities and transforms (which are admin-only) are not visible for users routed to a destination database"
    (is (= (disj search.config/all-models "indexed-entity" "transform")
           (search.filter/search-context->applicable-models (with-all-models-and-routed-user {:archived? false})))))
  (testing "All models including transforms are visible for superusers"
    (is (= search.config/all-models
           (search.filter/search-context->applicable-models (with-all-models-and-superuser {:archived? false})))))
  (doseq [active-filters (active-filter-combinations)]
    (testing (str "Consistent models included when filtering on " (vec active-filters))
      (let [search-ctx (with-all-models-and-regular-user (create-test-filter-context active-filters))]
        (is (= (search.in-place.filter/search-context->applicable-models search-ctx)
               (search.filter/search-context->applicable-models search-ctx)))))))

(def kitchen-sink-filter-context
  {:archived?                      true
   :include-dashboard-questions?   true
   :search-native-query            true
   :models                         (disj search.config/all-models "dataset")
   :enabled-transform-source-types #{"mbql"}
   :filters                        {:collection-id  5
                                    :created-at     "2024-10-01"
                                    :creator-id     [123]
                                    :database-id    231
                                    :last-editor-id [321]
                                    :last-edited-at "2024-10-02"
                                    :verified       true
                                    :curated        true
                                    :id             [1 2 3 4]
                                    :display-type   ["line"]}})

(deftest with-filters-test
  (mt/with-premium-features #{}
    (testing "The kitchen sink context is complete"
      (is (empty? (remove (merge (:filters kitchen-sink-filter-context)
                                 {:archived     (:archived? kitchen-sink-filter-context)
                                  :native-query (:search-native-query kitchen-sink-filter-context)})
                          (filter-keys)))))
    (testing "In the general case, we simply filter by models, and exclude dashboard cards"
      (is (= {:select [:some :stuff],
              :from :somewhere,
              :where
              [:and
               [:= 1 2]
               [:or [:= nil :search_index.dashboard_id] nil]
               [:= nil :search_index.exploration_id]]}
             (search.filter/with-filters {:models []} {:select [:some :stuff], :from :somewhere})))
      (is (= {:select [:some :stuff],
              :from :somewhere,
              :where
              [:and
               [:in :search_index.model ["a"]]
               [:or [:= nil :search_index.dashboard_id] nil]
               [:= nil :search_index.exploration_id]]}
             (search.filter/with-filters {:models ["a"]} {:select [:some :stuff], :from :somewhere}))))
    (testing "We can insert appropriate constraints for all the filters"
      (is (= {:select [:some :stuff],
              :from :somewhere,
              :where
              #{:and
                [:< [:cast :search_index.last_edited_at :date] #t "2024-10-03"]
                [:< [:cast :search_index.model_created_at :date] #t "2024-10-02"]
                [:= :search_index.archived true]
                [:= :search_index.curated true]
                [:or
                 [:= :search_index.model "table"]
                 [:coalesce
                  [:or
                   [:is :search_index.verified true]
                   [:is :search_index.official_collection true]
                   [:and
                    [:or
                     [:is [:inline false] true]
                     [:in :search_index.root_collection_type
                      ["library-metrics" "library-dashboards" "library-data" "library"]]]
                    [:or [:not= :search_index.model "table"] [:= :search_index.data_layer "final"]]]]
                  false]
                 [:not
                  [:coalesce
                   [:or
                    [:is :search_index.verified true]
                    [:is :search_index.official_collection true]
                    [:is :search_index.is_remote_synced true]
                    [:and
                     [:or
                      [:is [:inline false] true]
                      [:in :search_index.root_collection_type
                       ["library-metrics" "library-dashboards" "library-data" "library"]]]
                     [:or [:not= :search_index.model "table"] [:= :search_index.data_layer "final"]]]]
                   false]]]
                [:= :search_index.database_id 231]
                [:= :search_index.verified true]
                [:= nil :search_index.exploration_id]
                [:>= [:cast :search_index.last_edited_at :date] #t "2024-10-02"]
                [:>= [:cast :search_index.model_created_at :date] #t "2024-10-01"]
                [:in
                 :search_index.model
                 (cond-> #{"dashboard"
                           "table"
                           "segment"
                           "collection"
                           "measure"
                           "transform"
                           "document"
                           "exploration"
                           "database"
                           "action"
                           "indexed-entity"
                           "metric"
                           "card"}
                   config/ee-available? (conj "data-app"))]
                [:in :search_index.creator_id [123]]
                [:in :search_index.display_type ["line"]]
                [:in :search_index.last_editor_id [321]]
                [:in :search_index.model ["card" "dataset" "metric" "dashboard" "action" "data-app"]]
                [:in :search_index.model_id ["1" "2" "3" "4"]]
                [:not= :search_index.model "table"]
                [:or
                 [:= nil :search_index.dashboard_id]
                 [:not= [:inline 0] [:coalesce :search_index.dashboardcard_count [:inline 0]]]]
                [:or [:= :search_index.collection_id 5] [:like :collection.location "%/5/%"]]}}
             (-> (search.filter/with-filters kitchen-sink-filter-context {:select [:some :stuff], :from :somewhere})
                 (update :where set)))))
    (testing "While synced content is official, the only official signal the curated filter counts is the synced one"
      (mt/with-dynamic-fn-redefs [remote-sync/synced-content-official? (constantly true)]
        (is (= [:and
                [:= :search_index.curated true]
                [:or
                 [:= :search_index.model "table"]
                 [:coalesce
                  [:or
                   [:is :search_index.is_remote_synced true]
                   [:and
                    [:or
                     [:is [:inline false] true]
                     [:in :search_index.root_collection_type
                      ["library-metrics" "library-dashboards" "library-data" "library"]]]
                    [:or [:not= :search_index.model "table"] [:= :search_index.data_layer "final"]]]]
                  false]
                 [:not
                  [:coalesce
                   [:or
                    [:is :search_index.verified true]
                    [:is :search_index.official_collection true]
                    [:is :search_index.is_remote_synced true]
                    [:and
                     [:or
                      [:is [:inline false] true]
                      [:in :search_index.root_collection_type
                       ["library-metrics" "library-dashboards" "library-data" "library"]]]
                     [:or [:not= :search_index.model "table"] [:= :search_index.data_layer "final"]]]]
                   false]]]]
               (:curated (into {} (search.filter/filter-clauses {:models ["card"], :filters {:curated true}})))))))))

(deftest ^:parallel personal-collections-where-clause-set-based-test
  (testing "the personal-root subquery does not reference the outer collection location"
    (let [ctx {:current-user-id 1}
          only-clause (search.filter/personal-collections-where-clause
                       (assoc ctx :filter-items-in-personal-collection "only") :search_index.collection_id)
          exclude-clause (search.filter/personal-collections-where-clause
                          (assoc ctx :filter-items-in-personal-collection "exclude") :search_index.collection_id)]
      (is (=? [:or any? [:coalesce [:in any? map?] false]] only-clause))
      (is (=? [:or any? [:and any? [:not [:coalesce [:in any? map?] false]]]] exclude-clause))
      (let [roots (get-in only-clause [2 1 2])]
        (is (not-any? #{:collection.location} (tree-seq coll? seq roots)))))))

(deftest personal-collection-path-membership-test
  (mt/initialize-if-needed! :test-users)
  (let [user-id (mt/user->id :rasta)
        other-id (mt/user->id :crowberto)
        own-root (collections.tu/personal-collection-id user-id)
        other-root (collections.tu/personal-collection-id other-id)
        rows {:own-root         {:location "/", :personal_owner_id user-id, :collection_id own-root}
              :own-child        {:location (str "/" own-root "/"), :personal_owner_id nil, :collection_id 800001}
              :own-grandchild   {:location (str "/" own-root "/800001/"), :personal_owner_id nil, :collection_id 800002}
              :other-root       {:location "/", :personal_owner_id other-id, :collection_id other-root}
              :other-child      {:location (str "/" other-root "/"), :personal_owner_id nil, :collection_id 800003}
              :public-root      {:location "/", :personal_owner_id nil, :collection_id 800004}
              :public-child     {:location "/800004/", :personal_owner_id nil, :collection_id 800005}
              :missing-location {:location nil, :personal_owner_id nil, :collection_id 800006}
              :no-collection    {:location nil, :personal_owner_id nil, :collection_id nil}
              :prefix-lookalike {:location          (str "/" own-root "0000000000/")
                                 :personal_owner_id nil
                                 :collection_id     800007}
              :public-under-lookalike {:location (str "/800004/" own-root "/"), :personal_owner_id nil, :collection_id 800008}}
        own #{:own-root :own-child :own-grandchild}
        personal (into own [:other-root :other-child])
        public (apply disj (set (keys rows)) personal)
        id-type (if (= :mysql (mdb/db-type)) :signed :integer)
        column (fn [[k v]]
                 [(cond
                    (string? v)                       [:literal v]
                    (and (nil? v) (not= k :location)) [:cast nil id-type]
                    :else                             v)
                  k])]
    (doseq [[mode expected] [["all" (set (keys rows))]
                             ["only" personal]
                             ["only-mine" own]
                             ["exclude" public]
                             ["exclude-others" (into public own)]]
            [label row] rows]
      (testing (str mode " " label)
        (is (= (contains? expected label)
               (boolean
                (seq (t2/query {:select [[[:inline 1] :matched]]
                                :from   [[^:allow-subquery {:select (mapv column row)} :collection]]
                                :where  (search.filter/personal-collections-where-clause
                                         {:current-user-id user-id, :filter-items-in-personal-collection mode}
                                         :collection.collection_id)})))))))))

(deftest in-place-curated-measure-segment-filter-test
  (testing "the in-place curated filter for measures and segments requires Library publication"
    (mt/with-premium-features #{:library}
      (doseq [model ["measure" "segment"]]
        (is (=? [:and
                 [:= :table_settings.is_published true]
                 [:exists {:where [:and
                                   [:= :collection.id :table_settings.collection_id]
                                   [:exists map?]]}]]
                (:where (#'search.in-place.filter/build-optional-filter-query :curated model {} true))))))
    (testing "and matches nothing without the :library feature"
      (mt/with-premium-features #{}
        (doseq [model ["measure" "segment"]]
          (is (= [:= [:inline 0] [:inline 1]]
                 (:where (#'search.in-place.filter/build-optional-filter-query :curated model {} true)))))))))

(deftest in-place-curated-table-filter-test
  (testing "the in-place curated table filter counts only tables published at the final layer (BOT-2735)"
    (mt/with-premium-features #{:library}
      (is (= [:and
              [:= :table_settings.is_published true]
              [:= :table.data_layer "final"]]
             (:where (#'search.in-place.filter/build-optional-filter-query :curated "table" {} true))))))
  (testing "and matches nothing without the :library feature"
    (mt/with-premium-features #{}
      (is (= [:= [:inline 0] [:inline 1]]
             (:where (#'search.in-place.filter/build-optional-filter-query :curated "table" {} true)))))))

(defn- table-measure-definition
  "A full query on `table-id` with a count aggregation."
  [table-id]
  (let [mp (lib-be/application-database-metadata-provider (mt/id))]
    (-> (lib/query mp (lib.metadata/table mp table-id))
        (lib/aggregate (lib/count)))))

(defn- table-definition
  "A full query on `table-id` with an always-true filter."
  [table-id]
  (let [mp (lib-be/application-database-metadata-provider (mt/id))]
    (-> (lib/query mp (lib.metadata/table mp table-id))
        (lib/filter (lib/= 1 1)))))

(deftest in-place-curated-measure-segment-search-test
  (testing "The in-place curated search keeps only measures and segments whose parent table is in the Library"
    (search.tu/with-legacy-search
      (mt/with-premium-features #{:library}
        (mt/with-temp [:model/Collection {library-id :id} {:type "library"}
                       :model/Collection {data-id :id}    {:location (str "/" library-id "/"), :type "library-data"}
                       :model/Collection {ordinary-id :id} {}
                       :model/Collection {imported-id :id} {:location (str "/" ordinary-id "/"), :type "library-data"}
                       :model/Table {library-table :id}   {:name "lib_tbl"}
                       :model/Table {imported-table :id}  {:name "imported_tbl"}
                       :model/Table {root-table :id}      {:name "root_tbl"}
                       :model/Table {plain-table :id}     {:name "plain_tbl"}
                       :model/TableUserSettings _         {:table_id      library-table
                                                           :is_published  true
                                                           :collection_id data-id}
                       :model/TableUserSettings _         {:table_id      imported-table
                                                           :is_published  true
                                                           :collection_id imported-id}
                       :model/TableUserSettings _         {:table_id root-table, :is_published true}]
          (mt/with-model-cleanup [:model/Measure :model/Segment]
            (measure/create-measures!
             (for [[suffix table-id] [["lib" library-table] ["imported" imported-table]
                                      ["root" root-table] ["plain" plain-table]]]
               (assoc (dissoc (mt/with-temp-defaults :model/Measure) :created_at :updated_at :entity_id)
                      :name (str "inplace measure " suffix), :definition (table-measure-definition table-id))))
            (segment/create-segments!
             (for [[suffix table-id] [["lib" library-table] ["imported" imported-table]
                                      ["root" root-table] ["plain" plain-table]]]
               (assoc (dissoc (mt/with-temp-defaults :model/Segment) :created_at :updated_at :entity_id)
                      :name (str "inplace segment " suffix), :definition (table-definition table-id))))
            (is (= #{"inplace measure lib" "inplace segment lib"}
                   (into #{} (map :name)
                         (search.tu/search-results "inplace" {:search-engine "in-place"
                                                              :models        #{"measure" "segment"}
                                                              :filters       {:curated true}}))))))))))

(deftest date-range-filter-clause-test
  (mt/with-clock #t "2023-05-04T10:02:05Z[UTC]"
    (are [created-at expected-where]
         (= expected-where (#'search.filter/date-range-filter-clause :card.created_at created-at))
      ;; absolute datetime
      "Q1-2023"                                 [:and [:>= [:cast :card.created_at :date] #t "2023-01-01"]
                                                 [:< [:cast :card.created_at :date]  #t "2023-04-01"]]
      "2016-04-18~2016-04-23"                   [:and [:>= [:cast :card.created_at :date] #t "2016-04-18"]
                                                 [:< [:cast :card.created_at :date]  #t "2016-04-24"]]
      "2016-04-18"                              [:and [:>= [:cast :card.created_at :date] #t "2016-04-18"]
                                                 [:< [:cast :card.created_at :date]  #t "2016-04-19"]]
      "2023-05-04~"                             [:>= [:cast :card.created_at :date]  #t "2023-05-05"]
      "~2023-05-04"                             [:< [:cast :card.created_at :date]  #t "2023-05-04"]
      "2016-04-18T10:30:00~2016-04-23T11:30:00" [:and [:>= :card.created_at #t "2016-04-18T10:30"]
                                                 [:< :card.created_at #t "2016-04-23T11:31:00"]]
      "2016-04-23T10:00:00"                     [:and [:>= :card.created_at #t "2016-04-23T10:00"]
                                                 [:< :card.created_at  #t "2016-04-23T10:01"]]
      "2016-04-18T10:30:00~"                    [:>= :card.created_at #t "2016-04-18T10:31"]
      "~2016-04-18T10:30:00"                    [:< :card.created_at #t "2016-04-18T10:30"]
      "2016-04-18T10:30:20~"                    [:>= :card.created_at #t "2016-04-18T10:31"]
      "~2016-04-18T10:30:20"                    [:< :card.created_at #t "2016-04-18T10:30"]
      "2016-04-18T23:59:00~"                    [:>= :card.created_at #t "2016-04-19T00:00"]
      ;; relative datetime
      "past3days"                               [:and [:>= [:cast :card.created_at :date] #t "2023-05-01"]
                                                 [:< [:cast :card.created_at :date]  #t "2023-05-04"]]
      "past3days~"                              [:and [:>= [:cast :card.created_at :date] #t "2023-05-01"]
                                                 [:< [:cast :card.created_at :date] #t "2023-05-05"]]
      "past3hours~"                             [:and [:>= :card.created_at #t "2023-05-04T07:00"]
                                                 [:< :card.created_at #t "2023-05-04T11:00"]]
      "next3days"                               [:and [:>= [:cast :card.created_at :date] #t "2023-05-05"]
                                                 [:< [:cast :card.created_at :date]  #t "2023-05-08"]]
      "thisminute"                              [:and [:>= :card.created_at #t "2023-05-04T10:02"]
                                                 [:< :card.created_at #t "2023-05-04T10:03"]]
      "lasthour"                                [:and [:>= :card.created_at #t "2023-05-04T09:00"]
                                                 [:< :card.created_at #t "2023-05-04T10:00"]]
      "past1months-from-36months"               [:and [:>= [:cast :card.created_at :date] #t "2020-04-01"]
                                                 [:< [:cast :card.created_at :date]  #t "2020-05-01"]]
      "today"                                   [:and [:>= [:cast :card.created_at :date] #t "2023-05-04"]
                                                 [:< [:cast :card.created_at :date] #t "2023-05-05"]]
      "yesterday"                               [:and [:>= [:cast :card.created_at :date] #t "2023-05-03"]
                                                 [:< [:cast :card.created_at :date] #t "2023-05-04"]])))
