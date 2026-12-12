(ns ^:mb/app-db-migrations-test metabase.app-db.v66-migrations-test
  "Upgrade and rollback coverage for the collapsed v66 changesets."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase.app-db.liquibase :as liquibase]
   [metabase.app-db.liquibase.rollback :as rollback]
   [metabase.app-db.liquibase.versions :as versions]
   [metabase.app-db.schema-migrations-test.impl :as impl]
   [metabase.app-db.schema-worktrees-test :as schema-worktrees-test]
   [metabase.driver :as driver]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2])
  (:import
   (java.sql Connection)
   (liquibase Liquibase)
   (liquibase.changelog ChangeSet)
   (liquibase.parser ChangeLogParserFactory)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- index-shapes [table]
  (t2/with-connection [^Connection conn]
    (let [table-name (cond-> table (= driver/*driver* :h2) u/upper-case-en)]
      (with-open [rs (.getIndexInfo (.getMetaData conn) (.getCatalog conn) (.getSchema conn) table-name false true)]
        (into #{}
              (keep (fn [[index-name rows]]
                      (when index-name
                        [(:non_unique (first rows))
                         (mapv (comp u/lower-case-en :column_name) (sort-by :ordinal_position rows))])))
              (group-by :index_name (resultset-seq rs)))))))

(defn- view-columns [view-name]
  (t2/with-connection [^Connection conn]
    (with-open [statement (.createStatement conn)
                rs (.executeQuery statement (str "SELECT * FROM " view-name " WHERE 1 = 0"))]
      (let [metadata (.getMetaData rs)]
        (into #{} (map #(u/lower-case-en (.getColumnLabel metadata %)))
              (range 1 (inc (.getColumnCount metadata))))))))

(defn- schema []
  (let [tables (update-vals (schema-worktrees-test/app-db-schema) #(update % :foreign-keys set))]
    {:tables  tables
     :indexes (into {} (map (fn [table] [table (index-shapes table)]))
                    (filter #(contains? tables %)
                            ["data_test_run" "metabase_table" "metabase_table_user_settings"
                             "metabase_field_user_settings" "dashboardcard_series" "transform_tag"]))
     :views   (into {} (map (fn [view-name] [view-name (view-columns view-name)]))
                    (filter #(t2/with-connection [^Connection conn]
                               (with-open [rs (.getTables (.getMetaData conn) (.getCatalog conn) (.getSchema conn)
                                                          (cond-> % (= driver/*driver* :h2) u/upper-case-en)
                                                          (into-array String ["VIEW"]))]
                                 (.next rs)))
                            ["v_worktree_table" "v_worktree_field"]))}))

(defn- with-original-changesets! [excluded-ids thunk]
  (let [do-with-liquibase (mt/original-fn #'liquibase/do-with-liquibase)]
    (mt/with-dynamic-fn-redefs [liquibase/do-with-liquibase
                                (fn [conn f]
                                  (do-with-liquibase
                                   conn
                                   (fn [^Liquibase lb]
                                     (let [changelog (.getDatabaseChangeLog lb)
                                           accessor  (.getResourceAccessor lb)
                                           path      "app_db_migrations/v66_before_collapse.yaml"
                                           parser    (.getParser (ChangeLogParserFactory/getInstance) path accessor)
                                           original  (.parse parser path (.getChangeLogParameters lb) accessor)
                                           by-id     (into {} (map (fn [^ChangeSet cs] [(.getId cs) cs]))
                                                           (.getChangeSets original))
                                           changes   (.getChangeSets changelog)]
                                       (doseq [i (range (count changes))
                                               :let [^ChangeSet cs (.get changes i)]
                                               :when (by-id (.getId cs))]
                                         (.set changes i (by-id (.getId cs))))
                                       (.removeIf changes (reify java.util.function.Predicate
                                                            (test [_ cs]
                                                              (contains? excluded-ids (.getId ^ChangeSet cs)))))
                                       (f lb)))))]
      (thunk))))

(defn- seed-content! []
  (let [db-id    (t2/insert-returning-pk! :metabase_database {:name "Collapse migrations" :engine "h2" :details "{}"
                                                              :created_at [:now] :updated_at [:now]})
        table-id (t2/insert-returning-pk! :metabase_table {:db_id db-id :name "kept" :active true
                                                           :created_at [:now] :updated_at [:now]})
        field-id (t2/insert-returning-pk! :metabase_field {:table_id table-id :name "kept" :base_type "type/Text"
                                                           :database_type "TEXT" :active true
                                                           :created_at [:now] :updated_at [:now]})]
    (t2/insert! :metabase_field_user_settings {:field_id field-id :description "kept" :description_set true})
    (t2/insert! :transform_tag {:name "kept" :entity_id (u/generate-nano-id)
                                :created_at [:now] :updated_at [:now]})
    (doseq [[key value] {"remote-sync-url" "https://example.com/repo.git"
                         "remote-sync-type" "read-only" "remote-sync-auto-import" "true"}]
      (t2/insert! :setting {:key key :value value}))
    field-id))

(deftest collapsed-migrations-upgrade-and-rollback-test
  (let [expected (atom {})
        releases (edn/read-string (slurp (io/resource "app_db_migrations/v66_released_histories.edn")))]
    (doseq [{:keys [versions through-id excluded-ids]} (concat [{:versions ["v65"]}
                                                                {:versions ["interrupted v66 upgrade"]
                                                                 :through-id "p7w2nc"
                                                                 :excluded-ids #{"dx32ga" "n1nhpj"}}]
                                                               releases)]
      (testing (str "upgrade from " versions)
        (impl/test-migrations ["pwaj0l"] [_migrate!]
          (t2/with-connection [conn]
            (let [field-id (seed-content!)]
              (when through-id
                (with-original-changesets!
                  excluded-ids
                  #(impl/run-migrations-in-range! conn ["pwaj0l" through-id] {:skip-ran? true})))
              (let [before   (schema)
                    boundary (liquibase/with-liquibase [lb conn]
                               (:deployment-id (first (versions/recorded-deployments conn (.getDatabase lb)))))]
                (impl/run-migrations-in-range! conn ["pwaj0l"] {:skip-ran? true})
                (when-not through-id
                  (swap! expected assoc driver/*driver* (schema))
                  (doseq [id ["t5r8wm" "x8rn3v" "d190qw" "oqhk3y" "ecxoss" "r5vf8m"]]
                    (is (= "MARK_RAN" (t2/select-one-fn :exectype (keyword (liquibase/changelog-table-name conn)) :id id))
                        (str id " skips work already supplied by the collapsed changesets"))))
                (is (= (@expected driver/*driver*) (schema)) "every released history reaches the same final schema")
                (is (= "kept" (t2/select-one-fn :description :metabase_field_user_settings :field_id field-id)))
                (is (= {"git-sync-type" "read-write"}
                       (t2/select-fn->fn :key :value :setting
                                         :key [:in ["remote-sync-type" "git-sync-type"
                                                    "remote-sync-auto-import" "git-sync-auto-import"]])))
                (liquibase/with-liquibase [lb conn]
                  (rollback/rollback-to-deployment! conn lb boundary))
                (is (= before (schema)) "rollback restores the source version's schema")))))))))
