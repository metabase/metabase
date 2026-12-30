(ns metabase-enterprise.search.scoring-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.search.scoring-test]}}}}}}
  (:require
   [clojure.math.combinatorics :as math.combo]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.search.scoring :as ee-scoring]
   [metabase.app-db.core :as mdb]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.search.appdb.scoring-test :as appdb.scoring-test]
   [metabase.search.core :as search]
   ;; tests the in-place engine's enterprise scoring, until the engine is removed (BOT-2874)
   ^{:clj-kondo/ignore [:deprecated-namespace]}
   [metabase.search.in-place.scoring :as scoring]
   [metabase.search.scoring :as search.scoring]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json])
  (:import (java.time Instant)))

;; Initialize before any tests run. The app DB index tests below write search-index bookkeeping before anything
;; else accesses the app DB; a later lazy initialization, triggered by `mt/user->id` in `search-results`, would
;; recreate the H2 test DB while a test is running.
(use-fixtures :once (fixtures/initialize :db :test-users))

(def ^:private git-sync-url
  "A repository URL that git sync is set up with."
  "https://example.com/repo.git")

(set! *warn-on-reflection* true)

(deftest ^:parallel verified-score-test
  (let [score #'ee-scoring/verified-score
        item  (fn [id status] {:moderated_status status
                               :id               id
                               :model            "card"})
        score (fn [items] (into [] (map :id) (reverse (sort-by score items))))]
    (testing "verification bumps result"
      ;; stable sort all with score 0 and then reverse to get descending rather than ascending
      (is (= [3 2 1] (score [(item 1 nil) (item 2 nil) (item 3 nil)])))
      ;; verified item is promoted
      (is (= [1 3 2] (score [(item 1 "verified") (item 2 nil) (item 3 nil)]))))))

(defn- ee-score
  [search-string item]
  (mt/with-premium-features #{:official-collections :content-verification}
    (-> (scoring/score-and-result item {:search-string search-string}) :score)))

(defn- oss-score
  [search-string item]
  (mt/with-premium-features #{}
    (-> (scoring/score-and-result item {:search-string search-string}) :score)))

(deftest official-collection-bumps-value-test
  (testing "it should bump up the value of items in official collections"
    ;; using the ee implementation that isn't wrapped by premium features token check
    (let [search-string "custom expression examples"
          a             {:id "a" :name "custom expression examples" :model "dashboard"}
          b             {:id "b" :name "examples of custom expressions" :model "dashboard"}
          c             {:id "c"
                         :name                "customer success stories"
                         :dashboardcard_count 50
                         :updated_at          (t/offset-date-time)
                         :collection_position 1
                         :model               "dashboard"}
          d             {:id "d" :name "customer examples of bad sorting" :model "dashboard"}]
      (doseq [item [a b c d]]
        (is (> (ee-score search-string (assoc item :collection_authority_level "official"))
               (ee-score search-string item))
            (str "On EE, should be greater for item: " item " vs " (assoc item :collection_authority_level "official")))
        (is (= (oss-score search-string (assoc item :collection_authority_level "official"))
               (oss-score search-string item))
            (str "On OSS, should be the same for item: " item " vs " (assoc item :collection_authority_level "official"))))
      (is (= ["customer examples of bad sorting"
              "customer success stories"
              "examples of custom expressions"
              "custom expression examples"]
             (mapv :name (sort-by #(oss-score search-string %)
                                  (shuffle [a b c d])))))
      ;; With :official-collection at 1 in :default, the official bump is only a tie-breaker —
      ;; it can't overcome the text scorers, so `d` stays ranked by its (weakest) text match
      ;; and the ordering matches OSS.
      (is (= ["customer examples of bad sorting"
              "customer success stories"
              "examples of custom expressions"
              "custom expression examples"]
             (mapv :name (sort-by #(ee-score search-string %)
                                  (shuffle [a b c (assoc d :collection_authority_level "official")]))))))))

(deftest verified-items-bump-value-test
  (testing "It should bump up the value of verified items"
    (let [ss "foo"
          a  {:name                "foobar"
              :model               "card"
              :id                  :a
              :dashboardcard_count 0}
          b  {:name                "foo foo"
              :model               "card"
              :id                  :b
              :dashboardcard_count 0}
          c  {:name                "foo foo foo"
              :model               "card"
              :id                  :c
              :dashboardcard_count 0}]
      (doseq [item [a b c]]
        (is (> (ee-score ss (assoc item :moderated_status "verified"))
               (ee-score ss item))
            (str "Item not greater for model: " (:model item))))
      (let [items (shuffle [a b c])]
        (is (= (sort-by #(oss-score ss %) items)
               (sort-by #(ee-score ss %) items))))
      (is (= [:c :b :a] (map :id (sort-by #(ee-score ss %) [a b c]))))
      ;; c is verified and is now last or highest score
      (is (= [:b :a :c]
             (map :id
                  (sort-by #(ee-score ss %)
                           [a
                            b
                            (assoc c :moderated_status "verified")])))))))

(defn- all-permutations-all-orders
  "(all-permutations-all-orders [1]) ;; => [[] [1]]
   (all-permutations-all-orders [1 2])
   ;; => [[] [1] [2] [1 2] [2 1]]
   (all-permutations-all-orders [1 2 3])
   ;; => [[]                                               ;; size 0
   ;;     [1]             [2]             [3]              ;; size 1
   ;;     [1 2]   [2 1]   [1 3]   [3 1]   [2 3]   [3 2]    ;; size 2
   ;;     [1 2 3] [1 3 2] [2 1 3] [2 3 1] [3 1 2] [3 2 1]] ;; size 3
  "
  [values]
  {:pre [(> 10 (count values))]}
  (mapv vec (mapcat math.combo/permutations (math.combo/subsets values))))

(defn test-corpus [words]
  (let [corpus (->> words
                    all-permutations-all-orders
                    (mapv #(str/join " " %))
                    (remove #{""}))
        the-query (json/encode {:type :query :query {:source-table 1}})
        ->query (fn [n] {:name n :dataset_query the-query})
        results (map ->query corpus)]
    (doseq [search-string corpus]
      (is (= search-string
             (-> (scoring/top-results
                  results
                  1
                  (keep #(scoring/score-and-result % {:search-string search-string})))
                 first
                 :name))))))

(deftest identical-results-result-in-identical-hits
  (test-corpus ["foo" "bar"])
  (test-corpus ["foo" "bar" "baz"])
  (test-corpus ["foo" "bar" "baz" "quux"]))

(deftest score-result-test
  (let [score-result-names (fn [] (set (map :name (scoring/score-result {}))))]
    (testing "does not include scores for official collection or verified if features are disabled"
      (mt/with-premium-features #{}
        (is (= #{}
               (set/intersection #{"official collection score" "verified"}
                                 (score-result-names))))))
    (testing "includes official collection score if :official-collections is enabled"
      (mt/with-premium-features #{:official-collections}
        (is (set/subset? #{"official collection score"} (score-result-names)))))
    (testing "includes verified if :content-verification is enabled"
      (mt/with-premium-features #{:content-verification}
        (is (set/subset? #{"verified"} (score-result-names)))))
    (testing "includes both if has both features"
      (mt/with-premium-features #{:official-collections :content-verification}
        (is (set/subset? #{"official collection score" "verified"} (score-result-names)))))))

(deftest additional-scorers-follow-the-app-db-type-test
  (testing "The verified scorer casts for the app DB type of the search, not of the one the namespace loaded with"
    (mt/with-premium-features #{:official-collections :content-verification}
      (doseq [db-type [:mysql :postgres]]
        (mt/with-dynamic-fn-redefs [mdb/db-type (constantly db-type)]
          (is (= {:verified (search.scoring/truthy db-type :verified)}
                 (#'ee-scoring/additional-scorers))))))))

(deftest appdb-official-collection-test
  (appdb.scoring-test/with-index-contents
    [{:model "collection" :id 1 :name "collection normal" :official_collection false}
     {:model "collection" :id 2 :name "collection official" :official_collection true}]
    (testing "official collections has higher rank"
      (mt/with-premium-features #{:official-collections}
        (is (= [["collection" 2 "collection official"]
                ["collection" 1 "collection normal"]]
               (appdb.scoring-test/search-results :official-collection "collection")))))
    (testing "only if feature is enabled"
      (mt/with-premium-features #{}
        (is (= [["collection" 1 "collection normal"]
                ["collection" 2 "collection official"]]
               (appdb.scoring-test/search-results* "collection")))))))

(deftest appdb-remote-synced-collection-test
  (appdb.scoring-test/with-index-contents
    [{:model "card" :id 1 :name "card normal"}
     {:model "card" :id 2 :name "card synced" :is_remote_synced true}
     {:model "card" :id 3 :name "card official" :official_collection true}
     {:model "card" :id 4 :name "card official and synced" :official_collection true :is_remote_synced true}]
    (let [scores (fn []
                   (into {}
                         (map (fn [{:keys [id all-scores]}]
                                [id (some #(when (= :official-collection (:name %)) (:score %)) all-scores)]))
                         (appdb.scoring-test/search-results** "card" {})))]
      (mt/with-temporary-setting-values [git-sync-url git-sync-url]
        (mt/with-premium-features #{:official-collections :remote-sync}
          (testing "while synced content is official, remote-synced items score as official ones"
            (mt/with-temporary-setting-values [git-sync-mark-official true]
              (is (= {1 0, 2 1, 3 0, 4 1} (scores)))))
          (testing "while synced content isn't official, items in Official collections score as official ones"
            (mt/with-temporary-setting-values [git-sync-mark-official false]
              (is (= {1 0, 2 0, 3 1, 4 1} (scores))))))
        (testing "items in remote-synced collections score only with the remote sync feature"
          (mt/with-premium-features #{:official-collections}
            (is (= {1 0, 2 0, 3 1, 4 1} (scores)))))
        (testing "items in official collections score only with the official collections feature"
          (mt/with-premium-features #{:remote-sync}
            (mt/with-temporary-setting-values [git-sync-mark-official false]
              (is (= {1 0, 2 0, 3 0, 4 0} (scores))))))
        (testing "while synced content is official, remote-synced items score without the official collections feature"
          (mt/with-premium-features #{:remote-sync}
            (mt/with-temporary-setting-values [git-sync-mark-official true]
              (is (= {1 0, 2 1, 3 0, 4 1} (scores))))))))))

(deftest data-picker-exact-name-match-outranks-library-metric-test
  (mt/id)
  (search.tu/with-temp-index-table
    (let [mp    (mt/metadata-provider)
          query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                    (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Collection library          {:name "Library" :type "library" :location "/" :is_remote_synced true}
                     :model/Collection {metrics-id :id} {:name             "Metrics"
                                                         :type             "library-metrics"
                                                         :location         (str "/" (:id library) "/")
                                                         :is_remote_synced true}
                     :model/Card       {model-id :id}   {:name "Revenue" :type :model :dataset_query query}
                     :model/Card       {metric-id :id}  {:name          "Revenue by month"
                                                         :type          :metric
                                                         :collection_id metrics-id
                                                         :dataset_query query}]
        (search/reindex! {:async? false :in-place? true})
        (let [top-id (fn []
                       (->> (appdb.scoring-test/search-results** "revenue" {:context :data-picker
                                                                            :models  #{"dataset" "metric"}})
                            (filter (comp #{model-id metric-id} :id))
                            first
                            :id))]
          (testing "In the data picker, the item named exactly the search text ranks above a Library metric that contains it"
            (testing "without remote sync"
              (mt/with-premium-features #{}
                (is (= model-id (top-id)))))
            (testing "with remote sync"
              (mt/with-premium-features #{:remote-sync}
                (is (= model-id (top-id)))))))))))

(deftest remote-synced-collection-score-test
  (let [score (fn [item] (#'ee-scoring/official-collection-score item))
        items [{}
               {:collection_is_remote_synced true}
               {:collection_is_remote_synced 1}
               {:collection_is_remote_synced 1M}
               {:collection_is_remote_synced (.getBytes "1")}
               {:collection_authority_level "official"}
               {:collection_authority_level "official" :collection_is_remote_synced true}
               {:collection_is_remote_synced true :collection_type "library-metrics"}]]
    (mt/with-premium-features #{:official-collections :remote-sync}
      (mt/with-temporary-setting-values [git-sync-url git-sync-url]
        (testing "while synced content is official, in-place search scores a remote-synced item as an official one"
          (mt/with-temporary-setting-values [git-sync-mark-official true]
            (is (= [0 1 1 1 1 0 1 0] (mapv score items)))))
        (testing (str "while synced content isn't official, in-place search scores only an item in an Official"
                      " collection as official")
          (mt/with-temporary-setting-values [git-sync-mark-official false]
            (is (= [0 0 0 0 0 1 1 0] (mapv score items)))))))
    (testing "an item in a remote-synced collection scores only with the remote sync feature"
      (mt/with-premium-features #{:official-collections}
        (mt/with-temporary-setting-values [git-sync-url git-sync-url]
          (is (= [0 0 0 0 0 1 1 0] (mapv score items))))))))

(deftest appdb-verified-test
  (appdb.scoring-test/with-index-contents
    [{:model "card" :id 1 :name "card normal" :verified false}
     {:model "card" :id 2 :name "card verified" :verified true}]
    (testing "verified items have higher rank"
      (mt/with-premium-features #{:content-verification}
        (is (= [["card" 2 "card verified"]
                ["card" 1 "card normal"]]
               (appdb.scoring-test/search-results :verified "card")))))
    (testing "only if feature is enabled"
      (mt/with-premium-features #{}
        (is (= [["card" 1 "card normal"]
                ["card" 2 "card verified"]]
               (appdb.scoring-test/search-results* "card")))))))

(deftest appdb-verified-follows-mark-official-test
  (appdb.scoring-test/with-index-contents
    [{:model "card" :id 1 :name "card normal" :verified false}
     {:model "card" :id 2 :name "card verified" :verified true}]
    (mt/with-premium-features #{:content-verification :remote-sync}
      (mt/with-temporary-setting-values [git-sync-url git-sync-url]
        (testing "while synced content is official, verification doesn't change the rank"
          (mt/with-temporary-setting-values [git-sync-mark-official true]
            (is (= #{1 2} (set (map second (appdb.scoring-test/search-results* "card")))))
            (is (appdb.scoring-test/indifferent? :verified "card"))))
        (testing "while it isn't, verified items have higher rank"
          (mt/with-temporary-setting-values [git-sync-mark-official false]
            (is (= [["card" 2 "card verified"]
                    ["card" 1 "card normal"]]
                   (appdb.scoring-test/search-results :verified "card")))))))))

(deftest in-place-verified-follows-mark-official-test
  (let [item  {:name "foo foo" :model "card" :id :a :dashboardcard_count 0}
        score #(:score (scoring/score-and-result % {:search-string "foo"}))]
    (mt/with-premium-features #{:content-verification :remote-sync}
      (mt/with-temporary-setting-values [git-sync-url git-sync-url]
        (testing "while synced content is official, a verified item scores as an unverified one"
          (mt/with-temporary-setting-values [git-sync-mark-official true]
            (is (= (score item) (score (assoc item :moderated_status "verified"))))))
        (testing "while it isn't, a verified item scores higher"
          (mt/with-temporary-setting-values [git-sync-mark-official false]
            (is (> (score (assoc item :moderated_status "verified")) (score item)))))))))

(deftest transforms-user-recency-test
  ;; Create the temporary index table before `with-temp` opens its transaction. On H2 and MySQL, DDL on the
  ;; ambient connection would implicitly commit that transaction, preventing rollback and leaking rows into later
  ;; tests. The nested index-table scope below reuses this table. Materialize the test-data Database first as well;
  ;; otherwise its ingestion would enter the temporary index and appear as an extra search result.
  (mt/id)
  (search.tu/with-temp-index-table
    (mt/with-premium-features #{:transforms-basic :hosting}
      (let [user-id (mt/user->id :crowberto)
            now     (Instant/now)
            recent-view (fn [model-id timestamp]
                          {:model     "card"
                           :model_id  model-id
                           :user_id   user-id
                           :timestamp timestamp})]
        (mt/with-temp [:model/Card        {c1 :id} {}
                       :model/Card        {c2 :id} {}
                       :model/Transform   {t1 :id} {:name "test transform"
                                                    :source {:type :query
                                                             :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                                                    :target {:type "table"
                                                             :name (mt/random-name)}}
                       :model/RecentViews _ (recent-view c1 now)]
          (appdb.scoring-test/with-index-contents
            [{:model "card"      :id c1 :name "test card recent"}
             {:model "card"      :id c2 :name "test card unseen"}
             {:model "transform" :id t1 :name "test transform" :source_type "mbql"}]
            (testing "Transforms get a hardcoded 1-day recency (between recently viewed card and never viewed card)"
              (is (= [["card"      c1 "test card recent"]
                      ["transform" t1 "test transform"]
                      ["card"      c2 "test card unseen"]]
                     (appdb.scoring-test/search-results :user-recency "test" {:current-user-id user-id
                                                                              :context :metabot}))))))))))
