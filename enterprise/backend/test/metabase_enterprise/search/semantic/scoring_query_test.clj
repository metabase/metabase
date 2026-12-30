(ns metabase-enterprise.search.semantic.scoring-query-test
  (:require
   [clojure.test :refer :all]
   [honey.sql :as sql]
   [metabase-enterprise.search.semantic.scoring :as semantic.scoring]
   [metabase.app-db.core :as mdb]
   [metabase.remote-sync.core :as remote-sync]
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

(deftest official-collection-scorer-follows-mark-official-test
  (mt/with-premium-features #{:official-collections :remote-sync :semantic-search}
    (mt/with-dynamic-fn-redefs [semantic.scoring/view-count-percentiles (constantly {})]
      (let [scorer-sql #(sql/format (:official-collection (semantic.scoring/semantic-scorers "unused"
                                                                                             {:search-string "orders"}))
                                    {:quoted true})
            expected   #(vector (str "CASE WHEN (\"root_collection_type\" = ?) OR (\"root_collection_type\" = ?)"
                                     " OR (\"root_collection_type\" = ?) OR (\"root_collection_type\" = ?) THEN 0"
                                     " WHEN \"" % "\" THEN 1 ELSE 0 END")
                                "library" "library-dashboards" "library-data" "library-metrics")]
        (testing "while synced content is official, synced content gets the official tier"
          (mt/with-dynamic-fn-redefs [remote-sync/synced-content-official? (constantly true)]
            (is (= (expected "is_remote_synced") (scorer-sql)))))
        (testing "while it isn't, Official collections get the official tier"
          (mt/with-dynamic-fn-redefs [remote-sync/synced-content-official? (constantly false)]
            (is (= (expected "official_collection") (scorer-sql)))))))))
