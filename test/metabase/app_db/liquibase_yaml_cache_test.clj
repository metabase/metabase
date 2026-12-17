(ns metabase.app-db.liquibase-yaml-cache-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.app-db.liquibase-yaml-cache :as liquibase-yaml-cache])
  (:import
   (liquibase.changelog ChangeLogParameters ChangeSet DatabaseChangeLog)
   (liquibase.database.core MySQLDatabase PostgresDatabase)
   (liquibase.parser ChangeLogParserFactory)
   (liquibase.parser.core.yaml YamlChangeLogParser)
   (liquibase.resource ClassLoaderResourceAccessor)))

(set! *warn-on-reflection* true)

(defn- changeset-summary [^DatabaseChangeLog cl]
  (mapv (fn [^ChangeSet cs]
          {:id      (.getId cs)
           :author  (.getAuthor cs)
           :changes (count (.getChanges cs))})
        (.getChangeSets cl)))

(deftest caching-parser-matches-stock-parser-test
  (liquibase-yaml-cache/install!)
  ;; Parse a leaf migration file directly so `stock` does not delegate to the factory via `includeAll`.
  (let [path     "migrations/001_update_migrations.yaml"
        accessor (ClassLoaderResourceAccessor.)
        stock    (YamlChangeLogParser.)
        cached   (.getParser (ChangeLogParserFactory/getInstance) path accessor)]
    (testing "cached parser matches stock parser and isolates DBMS-specific parameter substitution"
      (doseq [db [(MySQLDatabase.) (PostgresDatabase.)]]
        (let [stock-params  (ChangeLogParameters. db)
              cached-params (ChangeLogParameters. db)
              stock-cl      (.parse stock path stock-params accessor)
              cached-cl-1   (.parse cached path cached-params accessor)
              cached-cl-2   (.parse cached path (ChangeLogParameters. db) accessor)]
          (is (pos? (count (.getChangeSets stock-cl))))
          (is (= (changeset-summary stock-cl) (changeset-summary cached-cl-1)))
          (is (= (changeset-summary stock-cl) (changeset-summary cached-cl-2))))))))
