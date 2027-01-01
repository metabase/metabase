(ns metabase-enterprise.search.scoring-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.search.scoring-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.search.scoring :as ee-scoring]
   [metabase.app-db.core :as mdb]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.search.appdb.scoring-test :as appdb.scoring-test]
   [metabase.search.core :as search]
   [metabase.search.scoring :as search.scoring]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures])
  (:import (java.time Instant)))

;; Initialize before any tests run. The app DB index tests below write search-index bookkeeping before anything
;; else accesses the app DB; a later lazy initialization, triggered by `mt/user->id` in `search-results`, would
;; recreate the H2 test DB while a test is running.
(use-fixtures :once (fixtures/initialize :db :test-users))

(def ^:private git-sync-url
  "A repository URL that git sync is set up with."
  "https://example.com/repo.git")

(set! *warn-on-reflection* true)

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
