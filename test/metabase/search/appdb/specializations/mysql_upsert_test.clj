(ns metabase.search.appdb.specializations.mysql-upsert-test
  "The MySQL batch upsert, called through its method so that it needs no MySQL app DB."
  (:require
   [clojure.test :refer :all]
   [metabase.search.appdb.specialization.api :as specialization]
   [metabase.search.appdb.specialization.mysql]
   [metabase.search.db :as search.db]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db))

(defn- mysql-batch-upsert! [entries]
  ((get-method specialization/batch-upsert! :mysql) nil :unused entries))

(deftest oversized-document-test
  (let [oversized {:model "card", :model_id "1"}
        other     {:model "card", :model_id "2"}
        written   (atom [])]
    ;; A budget of 5 bytes puts each of these entries in a batch of its own.
    (mt/with-dynamic-fn-redefs [search.db/mysql-max-allowed-packet (constantly 20)
                                search.db/mysql-batch-upsert!      (fn [_conn _table batch]
                                                                     (when (= [oversized] batch)
                                                                       (throw (ex-info "MySQL rejected max_allowed_packet" {})))
                                                                     (swap! written conj batch))]
      (doseq [policy [false :except-writes]]
        (testing (str "with *fail-on-error* " (pr-str policy))
          (reset! written [])
          (binding [search.ingestion/*fail-on-error* policy]
            (testing "a document whose row alone is too large is skipped"
              (is (nil? (mysql-batch-upsert! [oversized]))))
            (testing "and the documents after it are still written"
              (mysql-batch-upsert! [oversized other])
              (is (= [[other]] @written))))))
      (testing "a rebuild hears that the document is rejected, so that it can count it"
        (binding [search.ingestion/*fail-on-error* true]
          (is (=? {:type ::specialization/document-rejected}
                  (try (mysql-batch-upsert! [oversized]) (catch Exception e (ex-data e)))))))))
  (testing "another failure of a batch write stays strict"
    (mt/with-dynamic-fn-redefs [search.db/mysql-max-allowed-packet (constantly 20)
                                search.db/mysql-batch-upsert!      (fn [& _] (throw (ex-info "deadlock" {})))]
      (binding [search.ingestion/*fail-on-error* true]
        (is (thrown-with-msg? Exception #"deadlock"
                              (mysql-batch-upsert! [{:model "card", :model_id "1"}])))))))
