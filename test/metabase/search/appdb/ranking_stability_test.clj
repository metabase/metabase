(ns metabase.search.appdb.ranking-stability-test
  (:require
   [clojure.test :refer [deftest is use-fixtures]]
   [metabase.app-db.core :as mdb]
   [metabase.search.appdb.index :as index]
   [metabase.search.appdb.query :as query]
   [metabase.search.appdb.scoring :as scoring]
   [metabase.search.appdb.specialization.api :as specialization]
   [metabase.search.config :as config]
   [metabase.search.db :as db]
   [metabase.search.impl :as impl]
   [metabase.search.ingestion :as ingestion]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- insert-entities! [entities]
  (specialization/batch-upsert! (index/active-table)
                                (map (comp #'index/document->entry #'ingestion/->document) entities)))

(deftest stable-ties-across-query-plans-test
  (let [entities (vec (for [model ["card" "dashboard"], entity-id (range 1 101)]
                        {:model model, :id entity-id, :name "tied ranking"}))
        expected (->> entities
                      (map (fn [{:keys [model id]}] [model (str id)]))
                      (sort-by (fn [[model entity-id]] [(if (= entity-id "2") 0 1) model entity-id]))
                      (take 50)
                      vec)]
    (doseq [rows [entities (vec (reverse entities))]]
      (search.tu/with-temp-index-table
        (insert-entities! rows)
        (let [ctx (impl/search-context {:current-user-id       (mt/user->id :crowberto)
                                        :is-superuser?         true
                                        :is-impersonated-user? false
                                        :is-sandboxed-user?    false
                                        :is-routed-user?       false
                                        :models               #{"card" "dashboard"}
                                        :search-string        nil
                                        :search-engine        "appdb"
                                        :limit                50})
              qry (scoring/with-scores
                    ctx
                    {:model [:case [:= :search_index.model_id "2"] [:inline 2] :else [:inline 1]]}
                    (query/base-filtered-query (index/active-table) ctx nil
                                               [[:search_index.model :entity_model]
                                                [:search_index.model_id :entity_id]]))]
          (doseq [sql-limit? [false true]]
            (is (= expected
                   (mapv (juxt :entity_model :entity_id)
                         (mdb/query (cond-> qry sql-limit? (assoc :limit 50)) :max-rows 50)))
                (str "Tied entities keep their identity order; SQL limit=" sql-limit?))))))))

(deftest postgres-textless-search-bounds-the-sql-sort-test
  (search.tu/with-temp-index-table
    (insert-entities! (for [entity-id (range 1 101)]
                        {:model "card", :id entity-id, :name "candidate cap"}))
    (let [original-query (mt/original-fn #'mdb/query)]
      (doseq [text [nil "candidate"]]
        (let [ctx (impl/search-context {:current-user-id       (mt/user->id :crowberto)
                                        :is-superuser?         true
                                        :is-impersonated-user? false
                                        :is-sandboxed-user?    false
                                        :is-routed-user?       false
                                        :models               #{"card"}
                                        :search-string        text
                                        :search-engine        "appdb"
                                        :limit                20})
              observed (atom [])]
          (binding [config/*db-max-results* 37]
            (mt/with-dynamic-fn-redefs [mdb/query
                                        (fn [qry & options]
                                          (swap! observed conj qry)
                                          (apply original-query qry options))]
              (is (= 37 (count (db/scored-search-rows (index/active-table) ctx text {:model [:inline 1]})))))
            (is (= [(when (and (nil? text) (= :postgres (mdb/db-type))) 37)] (mapv :limit @observed)))))))))
