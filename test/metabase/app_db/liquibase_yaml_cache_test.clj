(ns metabase.app-db.liquibase-yaml-cache-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing]]
   [metabase.app-db.liquibase-yaml-cache :as liquibase-yaml-cache]
   [metabase.test :as mt])
  (:import
   (java.net URL URLClassLoader)
   (liquibase.change ColumnConfig)
   (liquibase.change.core CreateTableChange)
   (liquibase.changelog ChangeLogParameters ChangeSet DatabaseChangeLog)
   (liquibase.database.core H2Database MySQLDatabase PostgresDatabase)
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

(deftest caching-parser-reads-edited-resource-test
  (liquibase-yaml-cache/install!)
  (mt/with-temp-dir [dir nil]
    (let [path "editable-changelog.yaml"
          file (io/file dir path)]
      (with-open [loader   (URLClassLoader. (into-array URL [(-> (io/file dir) .toURI .toURL)]))
                  accessor (ClassLoaderResourceAccessor. loader)]
        (let [parser (.getParser (ChangeLogParserFactory/getInstance) path accessor)]
          (doseq [id ["before" "after"]]
            (spit file (format "databaseChangeLog:\n  - changeSet:\n      id: %s\n      author: test\n" id))
            (is (= [id]
                   (mapv :id (changeset-summary (.parse parser path (ChangeLogParameters.) accessor)))))))))))

(defn- action-created-at-type [^DatabaseChangeLog changelog]
  (some (fn [change]
          (when (and (instance? CreateTableChange change)
                     (= "action" (.getTableName ^CreateTableChange change)))
            (some (fn [^ColumnConfig column]
                    (when (= "created_at" (.getName column))
                      (.getType column)))
                  (.getColumns ^CreateTableChange change))))
        (mapcat (fn [^ChangeSet changeset] (.getChanges changeset)) (.getChangeSets changelog))))

(deftest caching-parser-matches-stock-parser-test
  (liquibase-yaml-cache/install!)
  ;; Parse a leaf migration file directly so `stock` does not delegate to the factory via `includeAll`.
  (let [path     "migrations/001_update_migrations.yaml"
        accessor (ClassLoaderResourceAccessor.)
        stock    (YamlChangeLogParser.)
        cached   (.getParser (ChangeLogParserFactory/getInstance) path accessor)]
    (testing "cached parser matches stock parser and isolates DBMS-specific parameter substitution"
      (doseq [[db timestamp-type] [[(MySQLDatabase.) "timestamp(6)"]
                                   [(PostgresDatabase.) "timestamp with time zone"]]]
        (let [params      #(doto (ChangeLogParameters. db)
                             (.set "timestamp_type" timestamp-type))
              stock-cl    (.parse stock path (params) accessor)
              cached-cl-1 (.parse cached path (params) accessor)
              cached-cl-2 (.parse cached path (params) accessor)]
          (is (pos? (count (.getChangeSets stock-cl))))
          (is (= (changeset-summary stock-cl) (changeset-summary cached-cl-1)))
          (is (= (changeset-summary stock-cl) (changeset-summary cached-cl-2)))
          (is (= timestamp-type
                 (action-created-at-type stock-cl)
                 (action-created-at-type cached-cl-1)
                 (action-created-at-type cached-cl-2))))))))

(deftest caching-parser-matches-stock-root-changelog-test
  (liquibase-yaml-cache/install!)
  (let [path     "liquibase.yaml"
        accessor (ClassLoaderResourceAccessor.)
        parser   (.getParser (ChangeLogParserFactory/getInstance) path accessor)]
    (testing "cached parser matches stock parser across root liquibase.yaml properties and includeAll migrations"
      (doseq [[db expected-timestamp] [[(H2Database.) "timestamp with time zone"]
                                       [(MySQLDatabase.) "timestamp(6)"]
                                       [(PostgresDatabase.) "timestamp with time zone"]]]
        (let [stock-cl  (mt/with-dynamic-fn-redefs [liquibase-yaml-cache/bypass-cache? (constantly true)]
                          (.parse parser path (ChangeLogParameters. db) accessor))
              cached-cl (.parse parser path (ChangeLogParameters. db) accessor)]
          (is (pos? (count (.getChangeSets stock-cl))))
          (is (= (changeset-summary stock-cl) (changeset-summary cached-cl)))
          (is (= expected-timestamp
                 (action-created-at-type stock-cl)
                 (action-created-at-type cached-cl))))))))
