(ns metabase-enterprise.search.options-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.search.semantic.index :as semantic.index]
   [metabase.app-db.core :as mdb]
   [metabase.search.config :as search.config]
   [metabase.search.impl :as search.impl]
   [metabase.search.options-test :as options.tu]
   [metabase.test.fixtures :as fixtures]
   [next.jdbc :as jdbc]
   [next.jdbc.result-set :as jdbc.rs]))

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- fixture-select [row]
  {:select (into (mapv (fn [[k v]] [[:lift (if (#{:model_created_at :model_updated_at} k) (t/offset-date-time v) v)] k])
                       (sort-by key (assoc (dissoc row :native-content) :root_collection_type nil)))
                 [[[:to_tsvector [:lift (:name row)]] :text_search_vector]
                  [[:to_tsvector [:lift (str (:name row) " " (:native-content row))]]
                   :text_search_with_native_query_vector]])})

(deftest semantic-registered-filters-test
  ;; The predicates use PostgreSQL alone, so they can run without pgvector or an embedding provider.
  (when (= :postgres (mdb/db-type))
    (options.tu/do-with-filter-fixture!
     (fn [{:keys [cases boundary-cases base rows]}]
       (is (= (set (keys search.config/filters)) (set (keys cases))))
       (doseq [[filter-key {:keys [expected], :as filter-case}] (concat cases boundary-cases)]
         (testing (str "semantic " filter-key)
           (let [ctx   (search.impl/search-context (merge base (options.tu/filter-options filter-key filter-case)))
                 query (-> (#'semantic.index/keyword-search-query {:table-name "fixture"} ctx)
                           (dissoc :order-by)
                           (assoc :with [[:fixture {:union-all (mapv fixture-select rows)}]]
                                  :select [:model_id :collection_id]))
                 matches (jdbc/execute! (mdb/data-source)
                                        (semantic.index/sql-format-quoted query)
                                        {:builder-fn jdbc.rs/as-unqualified-lower-maps})
                 hits  (#'semantic.index/apply-collection-id-filter ctx matches)]
             (is (= expected (into #{} (map (comp parse-long :model_id)) hits))))))))))
