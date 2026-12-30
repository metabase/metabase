(ns metabase.app-db.liquibase.mysql
  (:require
   [clojure.string :as str])
  (:import
   (liquibase.database Database)
   (liquibase.database.core MySQLDatabase)
   (liquibase.sql Sql UnparsedSql)
   (liquibase.sqlgenerator SqlGeneratorChain SqlGeneratorFactory)
   (liquibase.sqlgenerator.core AddColumnGenerator CreateTableGenerator SetColumnRemarksGenerator)
   (liquibase.statement SqlStatement)
   (liquibase.structure DatabaseObject)))

(set! *warn-on-reflection* true)

(defn- mysql? [database]
  (instance? MySQLDatabase database))

(defn- column-remarks-generator
  "Custom generator for `ALTER TABLE ... MODIFY COLUMN ... COMMENT` statements. Due to upstream bug
  https://github.com/liquibase/liquibase/issues/2634 these do not work correctly in MySQL. This SQL generator is a
  no-op generator that skips these statements (most of our column remarks are added in `CREATE TABLE` anyway, so we're
  not losing much.)"
  ^SetColumnRemarksGenerator []
  ;; Delegate to a stateless superclass instance instead of proxy-super, which mutates the shared proxy fn map.
  (let [delegate (SetColumnRemarksGenerator.)]
    (proxy [SetColumnRemarksGenerator] []
      (getPriority []
        (inc (.getPriority delegate)))

      (supports [^SqlStatement statement ^Database database]
        (and (.supports delegate statement database)
             (mysql? database)))

      (generateSql [_statement _database _sql-generator-chain]
        (into-array Sql [])))))

;;; we need a separate ADD COLUMN generator in case an ADD COLUMN migration is being on launch without any CREATE TABLE
;;; migrations happening before it

(defn- set-mysql-current-datetime-function!
  "It seems like Liquibase actually ignores the `defaultValueComputed` that we set in the migrations YAML file -- see
  https://stackoverflow.com/questions/58816496/force-liquibase-to-current-timestamp-instead-of-now -- so we will do it
  manually."
  [^Database database]
  (.setCurrentDateTimeFunction database "current_timestamp(6)"))

;;; We need generators for both ADD COLUMN and for CREATE TABLE because if we have say just one new migration that is
;;; one type or the other then we need to have that specific generator call [[set-mysql-current-datetime-function!]].
;;;
;;; TODO -- we should probably add a generate for ADD DEFAULT VALUE too. I assumed this didn't work so for a lot of
;;; MySQL/MariaDB migrations that add defaults values to `timestamp` columns we've written them as plain SQL... if we
;;; added the generator for `addDefaultValue` then we wouldn't need to write those migrations by hand.

(defn- add-column-generator
  "Custom generator for `ALTER TABLE ... ADD COLUMN` statements.

  This uses `current_timestamp(6)` as the current date time function."
  ^AddColumnGenerator []
  (let [delegate (AddColumnGenerator.)]
    (proxy [AddColumnGenerator] []
      (getPriority []
        (inc (.getPriority delegate)))

      (supports [^SqlStatement statement ^Database database]
        (and (.supports delegate statement database)
             (mysql? database)))

      (generateSql [^SqlStatement statement ^Database database ^SqlGeneratorChain sql-generator-chain]
        (set-mysql-current-datetime-function! database)
        (.generateSql delegate statement database sql-generator-chain)))))

(defn- create-table-generator
  "Custom generator for `CREATE TABLE` statements. This does two things:

  - Uses `current_timestamp(6)` as the current date time function
  - Adds `CHARACTER SET` and `COLLATE` info at the end of the statement to force UTF-8"
  ^CreateTableGenerator []
  (let [delegate (CreateTableGenerator.)]
    (proxy [CreateTableGenerator] []
      (getPriority []
        (inc (.getPriority delegate)))

      (supports [^SqlStatement statement ^Database database]
        (and (.supports delegate statement database)
             (mysql? database)))

      (generateSql [^SqlStatement statement ^Database database ^SqlGeneratorChain sql-generator-chain]
        (set-mysql-current-datetime-function! database)
        (into-array
         Sql
         (map (fn [^Sql sql]
                (if-not (str/starts-with? (.toSql sql) "CREATE TABLE")
                  sql
                  (UnparsedSql. (str (.toSql sql)
                                     " ENGINE InnoDB CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;")
                                (into-array DatabaseObject (.getAffectedDatabaseObjects sql)))))
              (.generateSql delegate statement database sql-generator-chain)))))))

(defn register-mysql-generators!
  "Register our custom MySQL SQL generators."
  []
  (doto (SqlGeneratorFactory/getInstance)
    (.register (column-remarks-generator))
    (.register (add-column-generator))
    (.register (create-table-generator))))
