(ns metabase-enterprise.search.semantic.scoring-query-test
  (:require
   [clojure.test :refer :all]
   [honey.sql :as sql]
   [metabase-enterprise.search.semantic.scoring :as semantic.scoring]
   [metabase.app-db.core :as mdb]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db))

(deftest postgres-boolean-scores-with-mysql-app-db-test
  (mt/with-premium-features #{:content-verification :official-collections :semantic-search}
    (mt/with-dynamic-fn-redefs [mdb/db-type (constantly :mysql)
                                semantic.scoring/view-count-percentiles (constantly {})]
      (let [scorers (semantic.scoring/semantic-scorers "unused" {:search-string "orders"})]
        (doseq [[scorer column] [[:pinned "pinned"]
                                 [:verified "verified"]]]
          (testing (name scorer)
            (is (= [(format "COALESCE(CAST(\"%s\" AS INTEGER), 0)" column)]
                   (sql/format (scorers scorer) {:quoted true})))))))))

(deftest official-collection-scorer-ors-official-and-remote-synced-test
  (testing "the official collection scorer gives the library tier in the Library, else the official tier for the OR of
            the official and remote-synced columns"
    (mt/with-premium-features #{:official-collections :remote-sync :semantic-search}
      (mt/with-dynamic-fn-redefs [semantic.scoring/view-count-percentiles (constantly {})]
        (is (= [(str "CASE WHEN (\"root_collection_type\" = ?) OR (\"root_collection_type\" = ?)"
                     " OR (\"root_collection_type\" = ?) OR (\"root_collection_type\" = ?) THEN 0"
                     " WHEN \"official_collection\" OR \"is_remote_synced\" THEN 1 ELSE 0 END")
                "library" "library-dashboards" "library-data" "library-metrics"]
               (sql/format (:official-collection (semantic.scoring/semantic-scorers "unused" {:search-string "orders"}))
                           {:quoted true})))))))
