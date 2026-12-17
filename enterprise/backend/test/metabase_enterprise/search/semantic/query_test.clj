(ns metabase-enterprise.search.semantic.query-test
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [metabase-enterprise.search.semantic.index :as semantic.index]
   [metabase-enterprise.search.semantic.settings :as semantic.settings]
   [metabase-enterprise.search.semantic.test-util :as semantic.tu]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(use-fixtures :once #'semantic.tu/once-fixture)

(deftest basic-query-test
  (testing "Simple queries with no filters"
    (mt/with-premium-features #{:semantic-search}
      (mt/as-admin
        (semantic.tu/with-test-db! {:mode :mock-indexed}
          (semantic.tu/with-only-semantic-weights
            (testing "Dog-related query finds dog content"
              (let [results (-> (semantic.tu/query-index {:search-string "puppy"})
                                semantic.tu/filter-for-mock-embeddings)]
                (is (= "Dog Training Guide" (-> results first :name)))))
            (testing "Bird-related query finds bird content"
              (let [results (-> (semantic.tu/query-index {:search-string "avian"})
                                semantic.tu/filter-for-mock-embeddings)]
                (is (= "Bird Watching Tips" (-> results first :name)))))))))))

(deftest vector-search-strategy-test
  (testing "Both vector-search strategies find the closest content and honor the same filters"
    ;; The existing query tests exercise the default :hnsw path; this runs the same kind of filter
    ;; battery under both strategies, since :brute-force applies the filters in a different SQL position
    ;; (inside the materialized CTE) than :hnsw (post-candidate-selection).
    (mt/with-premium-features #{:semantic-search}
      (mt/as-admin
        (semantic.tu/with-test-db! {:mode :mock-indexed}
          (semantic.tu/with-only-semantic-weights
            (doseq [strategy [:hnsw :brute-force]]
              (let [q (fn [ctx] (semantic.tu/query-index (-> ctx (assoc-in [:vector-search :strategy] strategy))))]
                (testing (str "strategy = " strategy)
                  (testing "finds the closest content"
                    (is (= "Dog Training Guide"
                           (-> (q {:search-string "puppy"}) semantic.tu/filter-for-mock-embeddings first :name))))
                  (testing "model filter"
                    (let [results (q {:search-string "avian"
                                      :models        ["card"]})]
                      (is (pos? (count (semantic.tu/filter-for-mock-embeddings results))))
                      (is (every? #(= "card" (:model %)) results))))
                  (testing "archived filter"
                    (let [active (q {:search-string "feline"
                                     :archived?     false})]
                      (is (pos? (count (semantic.tu/filter-for-mock-embeddings active))))
                      (is (every? #(not (:archived %)) active)))
                    (let [archived (q {:search-string "feline"
                                       :archived?     true})]
                      (is (pos? (count (semantic.tu/filter-for-mock-embeddings archived))))
                      (is (every? :archived archived))))
                  (testing "verified filter"
                    (let [results (q {:search-string "puppy"
                                      :filters       {:verified true}})]
                      (is (pos? (count (semantic.tu/filter-for-mock-embeddings results))))
                      (is (every? :verified results))))
                  (testing "creator filter"
                    (let [results (q {:search-string "aquatic"
                                      :filters       {:creator-id [(mt/user->id :crowberto)]}})]
                      (is (pos? (count (semantic.tu/filter-for-mock-embeddings results))))
                      (is (every? #(= (mt/user->id :crowberto) (:creator_id %)) results)))))))))))))

(defn- index-of-name
  "Return the index of the item with :name `name` in `coll`"
  [coll name]
  (first (keep-indexed (fn [idx item]
                         (when (= name (:name item))
                           idx))
                       coll)))

(deftest native-query-test
  (testing "Tests for :search-native-query"
    (mt/with-premium-features #{:semantic-search}
      (mt/as-admin
        (semantic.tu/with-test-db! {:mode :mock-indexed}
          (semantic.tu/with-only-semantic-weights
            (let [not-top-10? #(or (nil? %) (< 10 %))]
              (doseq [strategy [:hnsw :brute-force]
                      {:keys [name desc search-string search-native-query? expected-index?]}
                      [{:name "Dog Training Guide"
                        :desc "contains"
                        :search-string "AVG(tricks)"
                        :search-native-query? false
                        :expected-index? not-top-10?}
                       {:name "Dog Training Guide"
                        :desc "contains"
                        :search-string "AVG(tricks)"
                        :search-native-query? true
                        :expected-index? zero?}
                       {:name "Dog Training Guide"
                        :desc "contains"
                        :search-string "GROUP BY breed"
                        :search-native-query? false
                        :expected-index? not-top-10?}
                       {:name "Dog Training Guide"
                        :desc "contains"
                        :search-string "GROUP BY breed"
                        :search-native-query? true
                        :expected-index? zero?}
                       {:name "Dog Training Guide"
                        :desc "does not contain"
                        :search-string "SUM(tricks)"
                        :search-native-query? false
                        :expected-index? not-top-10?}
                       {:name "Dog Training Guide"
                        :desc "does not contain"
                        :search-string "SUM(tricks)"
                        :search-native-query? true
                        :expected-index? not-top-10?}
                       {:name "Bird Watching Tips"
                        :desc "does not contain (no native query)"
                        :search-string "AVG(tricks)"
                        :search-native-query? true
                        :expected-index? not-top-10?}
                       {:name "Dog Training Guide"
                        :desc "semantic search"
                        :search-string "puppy"
                        :search-native-query? true
                        :expected-index? zero?}
                       {:name "Bird Watching Tips"
                        :desc "semantic search"
                        :search-string "avian"
                        :search-native-query? true
                        :expected-index? zero?}
                       {:name "Dog Training Guide"
                        :desc "non-native keyword query"
                        :search-string "Training"
                        :search-native-query? true
                        :expected-index? zero?}
                       {:name "Bird Watching Tips"
                        :desc "non-native keyword query"
                        :search-string "Watching"
                        :search-native-query? true
                        :expected-index? zero?}]]
                (testing (format "\n[%s] %s %s %s %s" strategy name desc search-string search-native-query?)
                  (is (-> (semantic.tu/query-index {:search-string       search-string
                                                    :search-native-query search-native-query?
                                                    :vector-search       {:strategy strategy}})
                          (index-of-name name)
                          expected-index?)))))))))))

(deftest model-filtering-test
  (testing "Filter results by model type"
    (mt/with-premium-features #{:semantic-search}
      (mt/as-admin
        (semantic.tu/with-test-db! {:mode :mock-indexed}
          (testing "Filter for cards only"
            (let [card-results     (semantic.tu/query-index {:search-string "avian"
                                                             :models        ["card"]})
                  filtered-results (semantic.tu/filter-for-mock-embeddings card-results)]
              (is (pos? (count filtered-results)))
              (is (every? #(= "card" (:model %)) card-results))))
          (testing "Filter for dashboards only"
            (let [dashboard-results (semantic.tu/query-index {:search-string "marine mammal"
                                                              :models        ["dashboard"]})
                  filtered-results  (semantic.tu/filter-for-mock-embeddings dashboard-results)]
              (is (pos? (count filtered-results)))
              (is (every? #(= "dashboard" (:model %)) dashboard-results))))
          (testing "Filter for multiple model types"
            (let [mixed-results    (semantic.tu/query-index {:search-string "predator"
                                                             :models        ["card" "dashboard"]})
                  filtered-results (semantic.tu/filter-for-mock-embeddings mixed-results)]
              (is (pos? (count filtered-results)))
              (is (every? #(contains? #{"card" "dashboard"} (:model %)) mixed-results)))))))))

(deftest archived-filtering-test
  (testing "Filter results by archived status"
    (mt/with-premium-features #{:semantic-search}
      (mt/as-admin
        (semantic.tu/with-test-db! {:mode :mock-indexed}
          (testing "Include only non-archived items"
            (let [active-results (semantic.tu/query-index {:search-string "feline"
                                                           :archived?     false})]
              (is (every? #(not (:archived %)) active-results))))
          (testing "Include only archived items"
            (let [archived-results (semantic.tu/query-index {:search-string "feline"
                                                             :archived?     true})
                  filtered-results (semantic.tu/filter-for-mock-embeddings archived-results)]
              (is (pos? (count filtered-results)))
              (is (every? :archived archived-results))))
          (testing "Include all items regardless of archived status"
            (let [all-results (semantic.tu/query-index {:search-string "feline"})
                  filtered-results (semantic.tu/filter-for-mock-embeddings all-results)]
              (is (pos? (count filtered-results))))))))))

(deftest creator-filtering-test
  (testing "Filter results by creator"
    (mt/with-premium-features #{:semantic-search}
      (mt/as-admin
        (semantic.tu/with-test-db! {:mode :mock-indexed}
          (testing "Filter by single creator"
            (let [crowberto-results (semantic.tu/query-index {:search-string "aquatic"
                                                              :filters       {:creator-id [(mt/user->id :crowberto)]}})
                  filtered-results  (semantic.tu/filter-for-mock-embeddings crowberto-results)]
              (is (pos? (count filtered-results)))
              (is (every? #(= (mt/user->id :crowberto) (:creator_id %)) crowberto-results))))
          (testing "Filter by multiple creators"
            (let [multi-creator-results (semantic.tu/query-index {:search-string "endangered species"
                                                                  :filters
                                                                  {:creator-id [(mt/user->id :crowberto)
                                                                                (mt/user->id :rasta)]}})]
              (is (pos? (count multi-creator-results)))
              (is (every? #(contains? #{(mt/user->id :crowberto) (mt/user->id :rasta)} (:creator_id %)) multi-creator-results)))))))))

(deftest verified-filtering-test
  (testing "Filter results by verified status"
    (mt/with-premium-features #{:semantic-search}
      (mt/as-admin
        (semantic.tu/with-test-db! {:mode :mock-indexed}
          (testing "Include only verified items"
            (let [verified-results (semantic.tu/query-index {:search-string "puppy"
                                                             :filters       {:verified true}})
                  filtered-results (semantic.tu/filter-for-mock-embeddings verified-results)]
              (is (pos? (count filtered-results)))
              (is (every? :verified verified-results))))
          (testing "Include all items regardless of verified status when filter not specified"
            (let [all-results (semantic.tu/query-index {:search-string "puppy"})
                  filtered-results (semantic.tu/filter-for-mock-embeddings all-results)]
              (is (pos? (count filtered-results))))))))))

(deftest complex-filtering-test
  (testing "Complex filters with multiple criteria"
    (mt/with-premium-features #{:semantic-search}
      (mt/as-admin
        (semantic.tu/with-test-db! {:mode :mock-indexed}
          (doseq [strategy [:hnsw :brute-force]]
            (let [q (fn [ctx] (semantic.tu/query-index (-> ctx (assoc-in [:vector-search :strategy] strategy))))]
              (testing (str "strategy = " strategy)
                (testing "Non-archived cards by specific creator"
                  (let [results (q {:search-string "equine"
                                    :models        ["card"]
                                    :archived?     false
                                    :filters       {:creator-id [(mt/user->id :rasta)]}})
                        filtered-results (semantic.tu/filter-for-mock-embeddings results)]
                    (is (pos? (count filtered-results)))
                    (is (every? #(and (= "card" (:model %))
                                      (not (:archived %))
                                      (= (mt/user->id :rasta) (:creator_id %))) results))))
                (testing "Archived dashboards by multiple creators"
                  (let [results (q {:search-string "Antarctic wildlife"
                                    :models        ["dashboard"]
                                    :archived?     true
                                    :filters
                                    {:creator-id [(mt/user->id :crowberto)
                                                  (mt/user->id :rasta)]}})
                        filtered-results (semantic.tu/filter-for-mock-embeddings results)]
                    (is (pos? (count filtered-results)))
                    (is (every? #(and (= "dashboard" (:model %))
                                      (:archived %)
                                      (contains? #{(mt/user->id :crowberto) (mt/user->id :rasta)} (:creator_id %))) results))))
                (testing "Verified items with additional filters"
                  ;; The fixture's only verified entity is a card ("Dog Training Guide"), so filter on
                  ;; cards here -- a verified-dashboard query would return nothing and assert vacuously.
                  (let [results (q {:search-string "puppy"
                                    :models        ["card"]
                                    :archived?     false
                                    :filters       {:verified true}})]
                    (is (pos? (count (semantic.tu/filter-for-mock-embeddings results))))
                    (is (every? #(and (= "card" (:model %))
                                      (:verified %)
                                      (not (:archived %))) results))))))))))))

(deftest permissions-test
  (mt/with-premium-features #{:semantic-search}
    (semantic.tu/with-test-db! {:mode :mock-indexed}
      (let [monsters-table (t2/select-one-pk :model/Table :name "Monsters Table")
            all-users (perms-group/all-users)
            unrestrict-table (fn [table-id]
                               (data-perms/set-table-permission! all-users table-id :perms/create-queries :query-builder)
                               (data-perms/set-table-permission! all-users table-id :perms/view-data :unrestricted))
            restrict-table (fn [table-id]
                             (data-perms/set-table-permission! all-users table-id :perms/create-queries :no)
                             (data-perms/set-table-permission! all-users table-id :perms/view-data :blocked))]
        (doseq [strategy [:hnsw :brute-force]]
          (let [q (fn [model s] (map :name (semantic.tu/query-index {:search-string s
                                                                     :models        [model]
                                                                     :vector-search {:strategy strategy}})))]
            ;; Re-establish the restricted baseline each iteration: the give-data-permissions block below
            ;; unrestricts the table, which would otherwise leak into the next strategy's iteration.
            (perms/revoke-collection-permissions! (perms-group/all-users) (t2/select-one :model/Collection :name "Cryptozoology"))
            (restrict-table monsters-table)
            (testing (str "strategy = " strategy)
              (testing "admin"
                (mt/with-test-user :crowberto
                  (testing "collection permissions"
                    (is (some #{"Loch Ness Stuff"} (q "dashboard" "prehistoric monsters")))
                    (is (some #{"Bigfoot Sightings"} (q "card" "spooky video evidence"))))
                  (testing "data permissions"
                    (is (some #{"Monsters Table"} (q "table" "monster facts"))))))
              (testing "all-users"
                (mt/with-test-user :rasta
                  (testing "collection permissions"
                    (is (not-any? #{"Loch Ness Stuff"} (q "dashboard" "prehistoric monsters")))
                    (is (not-any? #{"Bigfoot Sightings"} (q "card" "spooky video evidence"))))
                  (testing "data permissions"
                    (is (not-any? #{"Monsters Table"} (q "table" "monster facts"))))
                  (testing "give data permissions"
                    (unrestrict-table monsters-table)
                    (is (some #{"Monsters Table"} (q "table" "monster facts")))))))))))))

(deftest basic-batched-query-test
  (testing "Small-batch reindexing"
    (mt/with-premium-features #{:semantic-search}
      (mt/as-admin
        (binding [semantic.index/*batch-size* 1]
          (semantic.tu/with-test-db! {:mode :mock-indexed}
            (semantic.tu/with-only-semantic-weights
              (testing "Horse-related query finds horse content"
                (let [results (-> (semantic.tu/query-index {:search-string "marine mammal"})
                                  semantic.tu/filter-for-mock-embeddings)]
                  (is (= "Whale Communication" (-> results first :name)))))
              (testing "Tiger-related query finds tiger content"
                (let [results (-> (semantic.tu/query-index {:search-string "endangered species"})
                                  semantic.tu/filter-for-mock-embeddings)]
                  (is (= "Tiger Conservation" (-> results first :name))))))))))))

(deftest ^:synchronized collection-scope-applied-before-limit-test
  (testing "The :collection-id filter is applied in SQL, before the results limit"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-temporary-setting-values [semantic.settings/semantic-search-results-limit 2
                                         semantic.settings/semantic-search-min-results-threshold 0]
        (semantic.tu/with-mock-embeddings {"zebra"                  [1.0 0.0 0.0 0.0]
                                           "Zebra outside one"      [1.0 0.0 0.0 0.0]
                                           "Zebra outside two"      [1.0 0.0 0.0 0.0]
                                           "Zebra outside three"    [1.0 0.0 0.0 0.0]
                                           "Zebra in child"         [0.8 0.6 0.0 0.0]
                                           "Zebra in grandchild"    [0.6 0.8 0.0 0.0]
                                           "Zebra in sibling"       [0.7 0.7 0.0 0.0]}
          (mt/as-admin
            (semantic.tu/with-test-db! {:mode :mock-initialized}
              (semantic.tu/with-only-semantic-weights
                (mt/with-temp [:model/Collection {parent-id :id}     {:name "Parent"}
                               :model/Collection {child-id :id}      {:name "Child" :location (str "/" parent-id "/")}
                               :model/Collection {grandchild-id :id} {:name "Grandchild"
                                                                      :location (str "/" parent-id "/" child-id "/")}
                               :model/Collection {sibling-id :id}    {:name "Sibling" :location (str "/" parent-id "/")}
                               :model/Collection {outside-id :id}    {:name "Outside"}]
                  (let [placements [["Zebra outside one" outside-id]
                                    ["Zebra outside two" outside-id]
                                    ["Zebra outside three" outside-id]
                                    ["Zebra in child" child-id]
                                    ["Zebra in grandchild" grandchild-id]
                                    ["Zebra in sibling" sibling-id]]
                        cards      (into []
                                         (map (fn [[card-name collection-id]]
                                                (t2/insert-returning-instance! :model/Card
                                                                               (assoc (mt/with-temp-defaults :model/Card)
                                                                                      :name card-name
                                                                                      :collection_id collection-id))))
                                         placements)]
                    (try
                      (semantic.tu/upsert-index!
                       (for [[{:keys [id name collection_id]} _] (map vector cards placements)]
                         (assoc (first (semantic.tu/mock-documents))
                                :id id
                                :name name
                                :searchable_text name
                                :embeddable_text name
                                :collection_id collection_id
                                :legacy_input {:model "card", :id id, :name name, :collection_id collection_id})))
                      (let [names-in (fn [collection-id]
                                       (->> (semantic.tu/query-index {:search-string "zebra"
                                                                      :models        ["card"]
                                                                      :filters       {:collection-id collection-id}})
                                            (map :name)
                                            set))]
                        (testing "a nested collection returns its own and its descendants' matches"
                          (is (= #{"Zebra in child" "Zebra in grandchild"}
                                 (names-in child-id))))
                        (testing "a leaf collection returns only its own matches"
                          (is (= #{"Zebra in grandchild"}
                                 (names-in grandchild-id))))
                        (testing "a top-level collection fills the limit from its subtree only"
                          (let [names (names-in parent-id)]
                            (is (= 2 (count names)))
                            (is (set/subset? names #{"Zebra in child" "Zebra in grandchild" "Zebra in sibling"})))))
                      (finally
                        (t2/delete! :model/Card :id [:in (map :id cards)])))))))))))))

(deftest ^:synchronized collection-scope-hnsw-vector-only-match-test
  (testing "On the plain :hnsw strategy, closer documents outside the Collection do not crowd out a match inside it
            that only the vector arm finds"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-temporary-setting-values [semantic.settings/semantic-search-results-limit 2
                                         semantic.settings/semantic-search-min-results-threshold 0]
        (semantic.tu/with-mock-embeddings {"zebra"             [1.0 0.0 0.0 0.0]
                                           "Zebra outside one" [1.0 0.0 0.0 0.0]
                                           "Zebra outside two" [1.0 0.0 0.0 0.0]
                                           "Striped horse"     [0.6 0.8 0.0 0.0]}
          (mt/as-admin
            (semantic.tu/with-test-db! {:mode :mock-initialized}
              (semantic.tu/with-only-semantic-weights
                (mt/with-temp [:model/Collection {scope-id :id}   {:name "Scope"}
                               :model/Collection {outside-id :id} {:name "Outside"}]
                  (let [placements [["Zebra outside one" outside-id]
                                    ["Zebra outside two" outside-id]
                                    ["Striped horse" scope-id]]
                        cards      (mapv (fn [[card-name collection-id]]
                                           (t2/insert-returning-instance! :model/Card
                                                                          (assoc (mt/with-temp-defaults :model/Card)
                                                                                 :name card-name
                                                                                 :collection_id collection-id)))
                                         placements)]
                    (try
                      (semantic.tu/upsert-index!
                       (for [{:keys [id name collection_id]} cards]
                         (assoc (first (semantic.tu/mock-documents))
                                :id id
                                :name name
                                :searchable_text name
                                :embeddable_text name
                                :collection_id collection_id
                                :legacy_input {:model "card", :id id, :name name, :collection_id collection_id})))
                      (is (= ["Striped horse"]
                             (->> (semantic.tu/query-index {:search-string "zebra"
                                                            :models        ["card"]
                                                            :filters       {:collection-id scope-id}
                                                            :vector-search {:strategy             :hnsw
                                                                            :allow-missing-index? true}})
                                  (map :name))))
                      (finally
                        (t2/delete! :model/Card :id [:in (map :id cards)])))))))))))))
