(ns ^:mb/driver-tests metabase.test.data.redshift
  "We use a single redshift database for all test runs in CI, so to isolate test runs and test databases we:
   1. Put each dataset in a schema: a shared one of its own for a static dataset, which every test run on the cluster
      reads, and otherwise a session schema unique to the test run. See [[dataset-schema]].
   2. Prefix table names with the database name, and for each database we only sync tables with the matching prefix.

   e.g.
   H2 Tests                                          | Redshift Tests
   --------------------------------------------------+------------------------------------------------
   `test-data`            PUBLIC.VENUES.ID           | <shared schema of test-data>.test_data_venues.id
   `test-data`            PUBLIC.CHECKINS.USER_ID    | <shared schema of test-data>.test_data_checkins.user_id
   `my-temp-dataset`      PUBLIC.INCIDENTS.TIMESTAMP | <unique-session-schema>.my_temp_dataset_incidents.timestamp"
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [com.climate.claypoole :as cp]
   [java-time.api :as t]
   [metabase.driver :as driver]
   [metabase.driver.ddl.interface :as ddl.i]
   [metabase.driver.redshift]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql.test-util.unique-prefix :as sql.tu.unique-prefix]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.test :as mt]
   [metabase.test.data.impl :as data.impl]
   [metabase.test.data.interface :as tx]
   [metabase.test.data.sql :as sql.tx]
   [metabase.test.data.sql-jdbc.load-data :as load-data]
   [metabase.test.data.sql-jdbc.spec :as spec]
   [metabase.test.data.sql.ddl :as ddl]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

;;; need to load this so we can properly override the implementation of `describe-database` below
(comment metabase.driver.redshift/keep-me)

(defmethod driver/database-supports? [:redshift :test/time-type]
  [_driver _feature _database]
  false)

;; Redshift rejects SAVEPOINT, so the driver's `do-with-test-connection` can't recover from a failed statement.
(defmethod driver/database-supports? [:redshift :test/transforms-testing-continues-after-error]
  [_driver _feature _database]
  false)

;; we don't need to add test extensions here because redshift derives from Postgres and thus already has test
;; extensions

;; Time, UUID types aren't supported by redshift
(doseq [[base-type database-type] {:type/BigInteger     "BIGINT"
                                   :type/Boolean        "BOOL"
                                   :type/Date           "DATE"
                                   :type/DateTime       "TIMESTAMP"
                                   :type/DateTimeWithTZ "TIMESTAMPTZ"
                                   :type/Decimal        "DECIMAL"
                                   :type/Float          "FLOAT8"
                                   :type/Integer        "INTEGER"
                                   ;; Use VARCHAR because TEXT in Redshift is VARCHAR(256)
                                   ;; https://docs.aws.amazon.com/redshift/latest/dg/r_Character_types.html#r_Character_types-varchar-or-character-varying
                                   ;; But don't use VARCHAR(MAX) either because of performance impact
                                   ;; https://docs.aws.amazon.com/redshift/latest/dg/c_best-practices-smallest-column-size.html
                                   :type/Text           "VARCHAR(1024)"}]
  (defmethod sql.tx/field-base-type->sql-type [:redshift base-type] [_ _] database-type))

;; If someone tries to run Time column tests with Redshift give them a heads up that Redshift does not support it
(defmethod sql.tx/field-base-type->sql-type [:redshift :type/Time]
  [_ _]
  (throw (UnsupportedOperationException. "Redshift does not have a TIME data type.")))

(defn unique-session-schema []
  (sql.tu.unique-prefix/unique-prefix "schema"))

;;; Static datasets
;;;
;;; A static dataset (`defdataset`, `defdataset-edn`, and the datasets derived from them) never changes once loaded,
;;; so every test run on a cluster shares one copy of it, in a schema of its own named
;;; `sha_<utc date>_v<loader version>_<hash>_<dataset>`. The hash covers the dataset's definition, so a changed
;;; definition gets a new schema. The date is the UTC day the name was first used, so each copy lives for about a
;;; day: the sweep ([[tx/gc-orphans!]] below) drops it once nothing can still be using it, and a copy that a test
;;; damaged lasts a day rather than forever. Every test run connects as the same superuser, so nothing stronger than
;;; that protects a shared schema.
;;;
;;; Every other dataset is private to its JVM and goes in the session schema, which is also where tests create tables
;;; of their own ([[sql.tx/session-schema]]).

(def ^:private loader-version
  "Part of every shared schema name. Bump it when the way a dataset is created on Redshift changes (column types,
  DDL), so that test runs with the new code do not read copies made by the old."
  1)

(defn- static? [dbdef]
  (boolean (get-in dbdef [:options :static])))

(def ^:private ^{:arglists '([dataset-hash database-name])} shared-schema-name
  ;; Memoized, so a JVM that crosses midnight UTC keeps using the copy it already has rather than looking for a new
  ;; one partway through.
  (memoize
   (fn [dataset-hash database-name]
     (-> (format "sha_%s_v%d_%s_%s"
                 (t/local-date (t/instant) (t/zone-id "UTC"))
                 loader-version
                 (subs dataset-hash 0 16)
                 database-name)
         (str/replace #"-" "_")
         u/lower-case-en))))

(defn- shared-schema
  "Name of the schema every test run shares for the static dataset `dbdef`."
  [dbdef]
  (shared-schema-name (tx/hash-dataset (update dbdef :options dissoc :static))
                      (:database-name dbdef)))

(defn- schema-of [dbdef]
  (if (static? dbdef)
    (shared-schema dbdef)
    (unique-session-schema)))

;; [[sql.tx/qualified-name-components]] and [[tx/fake-sync-schema]] get a dataset's name without its definition, and
;; only the definition says whether the dataset is static. So every method that is handed a definition records where
;; its tables are.
(defonce ^:private ^{:doc "Dataset name -> the schema its tables are in."}
  dataset-schemas
  (atom {}))

(defn- remember-dataset-schema!
  "Record the schema of `dbdef` under its name, and return the schema."
  [dbdef]
  (let [schema (schema-of dbdef)]
    (swap! dataset-schemas assoc (:database-name dbdef) schema)
    schema))

(defn- definition-named
  "A dataset definition named `database-name` that is in reach without having been handed one: the dataset that
  `mt/dataset` bound, the default dataset, or one in [[metabase.test.data.dataset-definitions]]. Tests that name a
  dataset before they use it, as in `(sql.tx/qualify-and-quote driver \"test-data\" \"venues\")`, need this."
  [database-name]
  (let [named? (fn [dbdef]
                 (= (:database-name dbdef) database-name))
        bound  data.impl/*dbdef-used-to-create-db*]
    (if (and bound (named? bound))
      bound
      (let [default (tx/get-dataset-definition (tx/default-dataset :redshift))]
        (if (named? default)
          default
          (try
            (tx/get-dataset-definition
             (data.impl/resolve-dataset-definition 'metabase.test.data.dataset-definitions (symbol database-name)))
            (catch Exception _
              nil)))))))

(defn dataset-schema
  "The schema that holds the tables of a dataset, given its definition or only its name: a shared schema for a static
  dataset, the session schema for any other."
  [dbdef-or-name]
  (if (string? dbdef-or-name)
    (or (get @dataset-schemas dbdef-or-name)
        (some-> (definition-named dbdef-or-name) schema-of)
        (unique-session-schema))
    (schema-of dbdef-or-name)))

;;; `MB_REDSHIFT_TEST_HOSTS`
;;;
;;; We've had lots of problems with Redshift timing out because of too much CPU load on our single cluster in the past;
;;; instead of continuing to increase the size of the cluster (which doesn't seem to help much) we're switching to a
;;; handful of smaller clusters; there is no reason all the jobs of a CI run need to be done on a single cluster
;;; anyway. Other than the `:host` these are all configured identically with the same user, password, and database
;;; name.
;;;
;;; `MB_REDSHIFT_TEST_HOST_SLOT`
;;;
;;; The jobs of one CI run slow each other down when they land on the same cluster, and a random pick puts three or
;;; more of the six on one cluster in most runs while another sits idle. So `drivers.yml` gives each job a slot of its
;;; own, and the slots wrap around at the number of hosts: jobs share a cluster only when there are more jobs than
;;; hosts. The cluster a slot maps to moves on by one with every run and every attempt of a run, so that over time each
;;; job uses every cluster, and a rerun does not go back to a cluster that is having a bad time.

(defonce ^:private hosts
  (delay
    (when-let [hosts (not-empty (tx/db-test-env-var :redshift :hosts))]
      (str/split hosts #","))))

(defn- slot-host
  "The one of `hosts` for the job in `slot` of attempt `run-attempt` of CI run `run-id`."
  [hosts slot run-id run-attempt]
  (nth hosts (mod (+ run-id run-attempt slot) (count hosts))))

(deftest ^:parallel slot-host-test
  (mt/test-driver :redshift
    (let [hosts ["a" "b" "c" "d"]]
      (testing "the slots of one run get different hosts"
        (is (= ["c" "d" "a" "b"]
               (mapv #(slot-host hosts % 48327689328 2) [0 1 2 3]))))
      (testing "the next run, and the next attempt of a run, move every slot on by one host"
        (is (= "c"
               (slot-host hosts 0 48327689328 2)))
        (is (= "d"
               (slot-host hosts 0 48327689329 2)
               (slot-host hosts 0 48327689328 3))))
      (testing "more slots than hosts wrap around"
        (is (= (slot-host hosts 1 7 1)
               (slot-host hosts 5 7 1)))))
    (testing "the number of hosts decides how many of the six slots share one"
      (are [host-count expected] (= expected
                                    (mapv #(slot-host (vec (range host-count)) % 0 0) (range 6)))
        1 [0 0 0 0 0 0]
        2 [0 1 0 1 0 1]
        3 [0 1 2 0 1 2]
        4 [0 1 2 3 0 1]
        5 [0 1 2 3 4 0]
        6 [0 1 2 3 4 5]
        7 [0 1 2 3 4 5]))))

(defn- test-run-host
  "The host to test against. With `MB_REDSHIFT_TEST_HOSTS`, the one that [[slot-host]] gives this job when CI says
  which slot, run and attempt this is, and otherwise a random one. Without it, the host in `MB_REDSHIFT_TEST_HOST`."
  []
  (let [slot        (some-> (tx/db-test-env-var :redshift :host-slot) parse-long)
        run-id      (some-> (System/getenv "GITHUB_RUN_ID") parse-long)
        run-attempt (or (some-> (System/getenv "GITHUB_RUN_ATTEMPT") parse-long)
                        1)]
    (u/prog1 (cond
               (empty? @hosts)
               (tx/db-test-env-var-or-throw :redshift :host)

               (and slot run-id)
               (slot-host @hosts slot run-id run-attempt)

               :else
               (rand-nth @hosts))
      ;; println on purpose: which cluster a job used is the first thing to check when it is slow, and the job log is
      ;; where to look
      #_{:clj-kondo/ignore [:discouraged-var]}
      (println "Using Redshift host" (pr-str (first (str/split <> #"\.")))))))

(defonce ^:private host (delay (test-run-host)))

(def db-connection-details
  (delay {:host                    @host
          :port                    (parse-long (tx/db-test-env-var :redshift :port "5439"))
          :db                      (tx/db-test-env-var :redshift :db "testdb")
          :user                    (tx/db-test-env-var :redshift :user "metabase_ci")
          :password                (tx/db-test-env-var-or-throw :redshift :password)
          :schema-filters-type     "inclusion"
          :schema-filters-patterns (str "spectrum," (unique-session-schema))}))

(def db-routing-connection-details
  (delay
    (assoc @db-connection-details :db (tx/db-test-env-var :redshift :db-routing "dev"))))

(defmethod tx/dbdef->connection-details :redshift
  [_driver & [_context dbdef]]
  (let [details (if tx/*use-routing-details*
                  @db-routing-connection-details
                  @db-connection-details)]
    (if (static? dbdef)
      ;; the session schema too: tests create tables of their own in it and expect this Database to see them
      (assoc details :schema-filters-patterns (str/join "," ["spectrum"
                                                             (remember-dataset-schema! dbdef)
                                                             (unique-session-schema)]))
      details)))

(defmethod sql.tx/create-db-sql :redshift [& _] nil)
(defmethod sql.tx/drop-db-if-exists-sql :redshift [& _] nil)

(defmethod sql.tx/pk-sql-type :redshift [_] "INTEGER IDENTITY(1,1)")

(defmethod sql.tx/session-schema :redshift [_driver] (unique-session-schema))

(defmethod sql.tx/qualified-name-components :redshift
  ([_driver db-name]
   [db-name])
  ([_driver db-name table-name]
   [(dataset-schema db-name) (tx/db-qualified-table-name db-name table-name)])
  ([driver db-name table-name field-name]
   (conj (sql.tx/qualified-name-components driver db-name table-name) field-name)))

;; don't use the Postgres implementation of `drop-db-ddl-statements` because it adds an extra statement to kill all
;; open connections to that DB, which doesn't work with Redshift
(defmethod ddl/drop-db-ddl-statements :redshift
  [& args]
  (apply (get-method ddl/drop-db-ddl-statements :sql-jdbc/test-extensions) args))

(defmethod sql.tx/drop-table-if-exists-sql :redshift
  [& args]
  (apply sql.tx/drop-table-if-exists-cascade-sql args))

;;; Create + destroy the schema used for this test session

(defn- reducible-result-set [^java.sql.ResultSet rset]
  (reify clojure.lang.IReduceInit
    (reduce [_ rf init]
      (with-open [rset rset]
        (loop [res init]
          (if (.next rset)
            (recur (rf res rset))
            res))))))

(defn- fetch-schemas [^java.sql.Connection conn]
  (reify clojure.lang.IReduceInit
    (reduce [_ rf init]
      (reduce ((map (fn [^java.sql.ResultSet rset]
                      (.getString rset "TABLE_SCHEM"))) rf)
              init
              (reducible-result-set (.. conn getMetaData getSchemas))))))

(defn- classify-cache-schemas
  "Classifies the persistence cache schemas. Returns a map with where each value is a (possibly empty) sequence of
  schemas:

  {:old-style-cache    schemas without a `cache_info` table
   :recent             schemas with a `cache_info` table and are recently created
   :expired            `cache_info` table and created [[hours-before-expired-threshold]] ago
   :lacking-created-at should never happen, but if they lack an entry for `created-at`
   :unknown-error      if an error was thrown while classifying the schema}"
  [^java.sql.Connection conn schemas hours]
  (let [threshold (t/minus (t/instant) (t/hours hours))]
    (with-open [stmt (.createStatement conn)]
      (let [classify (fn [schema-name]
                       (try (let [sql (format "select value from %s.cache_info where key = 'created-at'"
                                              schema-name)]
                              (with-open [rset (.executeQuery stmt sql)]
                                (if (.next rset)
                                  (let [date-string (.getString rset "value")
                                        created-at  (java.time.Instant/parse date-string)]
                                    (if (t/before? created-at threshold)
                                      :expired
                                      :recent))
                                  :lacking-created-at)))
                            (catch com.amazon.redshift.util.RedshiftException e
                              (if (re-find #"relation .* does not exist" (or (ex-message e) ""))
                                :old-style-cache
                                (do (log/error e "Error classifying cache schema")
                                    :unknown-error)))
                            (catch Exception e
                              (log/error e "Error classifying cache schema")
                              :unknown-error)))]
        (group-by classify schemas)))))

;;; --------------------------------- Enumeration ----------------------------------
;;;
;;; Pure (read-only) classifiers. Call from REPL to preview what cleanup WOULD do:
;;;
;;;     (with-open [c (.. (sql-jdbc.conn/connection-details->spec :redshift @db-connection-details)
;;;                       jdbc/get-connection)]
;;;       (rs-tx/orphan-schemas c))
;;;     ;; => {:old [...] :expired-cache [...]}

(defn- orphan-schemas
  "Classify every schema in the connected Redshift DB into orphan buckets.
   Returns a map with possibly-empty vectors under each key:
     :old                 -- session schemas of earlier test runs, and shared schemas of earlier days
     :expired-cache       -- model-persistence cache schemas past TTL
     :lacking-created-at  -- cache schemas with no `cache_info.created-at`
     :old-style-cache     -- cache schemas without a `cache_info` table at all

   Pure: makes 1-2 catalog queries but does NOT drop anything. Use the
   `drop-orphan-*!` fns to act on the result.

   `hours-threshold` is how old a test data schema must be to count as `:old`; nil for the usual default. A shared
   schema is aged from the end of the UTC day in its name. Cache schemas are classified by their own TTL and are
   unaffected by it."
  [^java.sql.Connection conn hours-threshold]
  (let [{old-convention   :old
         caches-with-info :cache} (reduce (fn [acc s]
                                            (cond (or (sql.tu.unique-prefix/old-temp-dataset? hours-threshold s)
                                                      (sql.tu.unique-prefix/old-shared-dataset? hours-threshold s))
                                                  (update acc :old conj s)
                                                  (str/starts-with? s "metabase_cache_")
                                                  (update acc :cache conj s)
                                                  :else acc))
                                          {:old [] :cache []}
                                          (fetch-schemas conn))
        {expired-cache      :expired
         old-style-cache    :old-style-cache
         lacking-created-at :lacking-created-at} (classify-cache-schemas
                                                  conn caches-with-info hours-threshold)]
    {:old                (vec old-convention)
     :expired-cache      (vec expired-cache)
     :old-style-cache    (vec old-style-cache)
     :lacking-created-at (vec lacking-created-at)}))

;;; --------------------------------- Destruction ----------------------------------

(defn- drop-orphan-schemas!
  "Drop every schema classified by [[orphan-schemas]] as expired/old, reporting per schema whether it went. See
  [[tx/gc-orphans!]] for the shape; the caller adds `:server`, since a Statement does not know which cluster it is
  on. Never let one orphan block the rest.

  Takes the orphan-map directly so callers can preview-then-drop without
  re-querying. Caller owns the Statement."
  [^java.sql.Statement stmt dry-run? orphans]
  (mapv (fn [[fmt-str schema]]
          (tx/print-progress! :redshift fmt-str schema)
          (try
            (when-not dry-run?
              (.execute stmt (format "DROP SCHEMA IF EXISTS \"%s\" CASCADE;" schema)))
            {:name schema, :status :deleted}
            (catch Exception e
              {:name schema, :status :failed, :error (ex-message e)})))
        (for [[k fmt-str] [[:old                "Dropping old data schema: %s"]
                           [:expired-cache      "Dropping expired cache schema: %s"]
                           [:lacking-created-at "Dropping cache without created-at info: %s"]
                           [:old-style-cache    "Dropping old cache schema without `cache_info` table: %s"]]
              schema       (get orphans k)]
          [fmt-str schema])))

(defn- delete-old-schemas!
  "Remove unneeded schemas from redshift. Local databases are thrown away after
  a test run; shared cloud instances are not. Test runs can leak schemas
  (e.g. persisted models), leading to clusters hitting the max-tables limits.

  Glue: thin wrapper that calls the enumerator + dropper in order. To preview
  from a REPL, call [[orphan-schemas]] directly."
  [^java.sql.Connection conn]
  (let [orphans (orphan-schemas conn 12)]
    (with-open [stmt (.createStatement conn)]
      (drop-orphan-schemas! stmt false orphans))))

(defn- gc-hosts
  "Every cluster tests run against, not just the one a run would pick. `MB_REDSHIFT_TEST_HOSTS` is the fleet
  `drivers.yml` uses; `MB_REDSHIFT_TEST_HOST` is the cluster the stress-test workflows use, and nothing sets both.
  Taking either alone -- as [[test-run-host]] does, correctly, for a single run -- leaves the other to grow into the
  max-tables limit this sweep exists to prevent."
  []
  (or (not-empty (distinct (concat @hosts (some-> (tx/db-test-env-var :redshift :host) vector))))
      (throw (ex-info "no Redshift hosts configured: set MB_REDSHIFT_TEST_HOSTS or MB_REDSHIFT_TEST_HOST" {}))))

(defn- gc-connection-details
  "Every cluster and database a leaked schema could be in. Built from env vars rather than
  [[db-connection-details]], which pins one random host for the process (fine for tests, but `MB_REDSHIFT_TEST_HOSTS`
  is several clusters) and computes schema filters we don't need via [[unique-session-schema]]."
  []
  (for [host (gc-hosts)
        db   [(tx/db-test-env-var :redshift :db "testdb")
              (tx/db-test-env-var :redshift :db-routing "dev")]]
    {:host     host
     :port     (parse-long (tx/db-test-env-var :redshift :port "5439"))
     :db       db
     :user     (tx/db-test-env-var :redshift :user "metabase_ci")
     :password (tx/db-test-env-var-or-throw :redshift :password)}))

(defn- server-label
  "`host/db`, the `:server` key identifying one cluster+database pair in the nightly report."
  [{:keys [host db]}]
  (str host "/" db))

(defn- with-gc-connection
  "Call `f` with a write-capable Connection to one cluster+database, or return `fallback` built from the exception: a
  cluster that is down, or a database that does not exist on it, must not cost us the others."
  [driver details f fallback]
  (try
    (sql-jdbc.execute/do-with-connection-with-options
     driver
     (sql-jdbc.conn/connection-details->spec driver details)
     {:write? true}
     f)
    (catch Exception e
      (fallback e))))

(defn- with-gc-pool!
  "Map `f` over every cluster+database at once. They are separate servers -- waiting on them one at a time made the
  sweep cost the sum of their latencies rather than the worst of them."
  [f]
  (let [servers (gc-connection-details)]
    (cp/with-shutdown! [pool (cp/threadpool (count servers))]
      (doall (cp/pmap pool f servers)))))

(defmethod tx/gc-orphans! :redshift
  [driver {:keys [hours dry-run?]}]
  ;; Redshift schema names carry their own creation time, so we scan for age via the name
  (into []
        cat
        (with-gc-pool!
          (fn [details]
            (let [server (server-label details)]
              (with-gc-connection
                driver details
                (fn [^java.sql.Connection conn]
                  (with-open [stmt (.createStatement conn)]
                    (mapv #(assoc % :server server)
                          (drop-orphan-schemas! stmt dry-run? (orphan-schemas conn hours)))))
                (fn [e]
                  [{:server server, :name nil, :status :failed, :error (ex-message e)}])))))))

(defmethod tx/count-datasets :redshift
  [driver]
  (into {}
        (with-gc-pool!
          (fn [details]
            (let [server (server-label details)]
              [server (with-gc-connection
                        driver details
                        ;; every schema on the cluster, catalog schemas included: the number worth watching is
                        ;; total pressure toward the max-tables limit, not our share of it
                        (fn [^java.sql.Connection conn]
                          (reduce (fn [n _] (inc n)) 0 (fetch-schemas conn)))
                        (fn [e]
                          (log/errorf "[redshift] could not count schemas on %s: %s" server (ex-message e))
                          nil))])))))

(defn- create-session-schema! [^java.sql.Connection conn]
  (with-open [stmt (.createStatement conn)]
    (doseq [^String sql [(format "DROP SCHEMA IF EXISTS \"%s\" CASCADE;" (unique-session-schema))
                         (format "CREATE SCHEMA \"%s\";" (unique-session-schema))]]
      (log/info (u/format-color 'blue "[redshift] %s" sql))
      (.execute stmt sql))))

(defmethod tx/before-run :redshift
  [driver]
  (sql-jdbc.execute/do-with-connection-with-options
   driver
   (sql-jdbc.conn/connection-details->spec driver @db-connection-details)
   {:write? true}
   (fn [conn]
     (delete-old-schemas! conn)
     (create-session-schema! conn)))
  (sql-jdbc.execute/do-with-connection-with-options
   driver
   (sql-jdbc.conn/connection-details->spec driver @db-routing-connection-details)
   {:write? true}
   (fn [conn]
     (delete-old-schemas! conn)
     (create-session-schema! conn))))

(defn- delete-session-schema!
  "Delete our session schema when the test suite has finished running (CLI only)."
  [^java.sql.Connection conn]
  (with-open [stmt (.createStatement conn)]
    (let [sql (format "DROP SCHEMA IF EXISTS \"%s\" CASCADE;" (unique-session-schema))]
      (log/info (u/format-color 'blue "[redshift] %s" sql))
      (.execute stmt sql))))

(defmethod tx/after-run :redshift
  [driver]
  (sql-jdbc.execute/do-with-connection-with-options
   driver
   (sql-jdbc.conn/connection-details->spec driver @db-connection-details)
   {:write? true}
   delete-session-schema!)
  (sql-jdbc.execute/do-with-connection-with-options
   driver
   (sql-jdbc.conn/connection-details->spec driver @db-routing-connection-details)
   {:write? true}
   delete-session-schema!))

(def ^:dynamic *override-describe-database-to-filter-by-db-name?*
  "Whether to override the production implementation for `describe-database` with a special one that only syncs
  the tables qualified by the database name. This is `true` by default during tests to fake database isolation.
  See (metabase#40310)"
  true)

(defonce ^:private ^{:arglists '([driver database])}
  original-describe-database
  (get-method driver/describe-database* :redshift))

;; For test databases, only sync the tables that are qualified by the db name
(defmethod driver/describe-database* :redshift
  [driver database]
  (if *override-describe-database-to-filter-by-db-name?*
    (let [r                (original-describe-database driver database)
          physical-db-name (data.impl/database-source-dataset-name database)]
      (update r :tables (fn [tables]
                          (into #{}
                                (filter #(or (tx/qualified-by-db-name? physical-db-name (:name %))
                                             ;; the `extsales` table is used for testing external tables (only when
                                             ;; using the normal test-data dataset)
                                             (when (= physical-db-name "test-data")
                                               (= (:name %) "extsales"))))
                                tables))))
    (original-describe-database driver database)))

(deftest ^:parallel describe-database-sanity-check-test
  (testing "Make sure even tho tables from different datasets are all stuffed in one DB we still sync them separately"
    (mt/test-driver :redshift
      (mt/dataset airports
        (is (= #{"airports_airport"
                 "airports_continent"
                 "airports_country"
                 "airports_municipality"
                 "airports_region"}
               (into #{}
                     (map :name)
                     (:tables (driver/describe-database :redshift (lib.metadata/database (mt/metadata-provider)))))))))))

(defmethod ddl.i/format-name :redshift
  [_driver s]
  ;; Redshift is case-insensitive for identifiers and returns them in lower-case by default from system tables, even if
  ;; you create the tables with upper-case characters.
  (u/lower-case-en s))

(defn- relation-missing? [^Throwable e]
  (boolean (re-find #"relation .* does not exist" (or (ex-message e) ""))))

(defn- probe-with-retry
  "Call `probe`, once more after a second if it throws anything but a missing relation. A fresh connection can time
  out or drop for reasons that have nothing to do with whether the data is there."
  [description probe]
  (try
    (probe)
    (catch Exception e
      (if (relation-missing? e)
        (throw e)
        (do
          (log/warnf e "%s failed, retrying" description)
          (Thread/sleep 1000)
          (probe))))))

(defn- dataset-table-names
  "Names of the tables in the definition of `dbdef`, as Redshift reports them."
  [dbdef]
  (into #{}
        (map (fn [tabledef]
               (ddl.i/format-name :redshift (tx/db-qualified-table-name (:database-name dbdef) (:table-name tabledef)))))
        (:table-definitions dbdef)))

(defn- schema-table-names
  "Names of the tables in `schema`, read on `conn`. Empty when there is no such schema."
  [^java.sql.Connection conn schema]
  (into #{}
        (map :relname)
        (jdbc/query {:connection conn}
                    [(str "select c.relname"
                          " from pg_catalog.pg_class c"
                          " join pg_catalog.pg_namespace n on n.oid = c.relnamespace"
                          " where n.nspname = ? and c.relkind = 'r'")
                     schema])))

(defn- shared-dataset-complete?
  "Does the shared schema of `dbdef` have every table of its definition? A shared schema is published whole, so one
  that lacks a table was damaged later, and using it would fail every test run until the next UTC day."
  [^java.sql.Connection conn dbdef]
  (set/subset? (dataset-table-names dbdef)
               (schema-table-names conn (shared-schema dbdef))))

(defn- shared-dataset-loaded? [driver dbdef]
  (probe-with-retry
   (format "probe of shared schema %s" (shared-schema dbdef))
   (fn []
     (sql-jdbc.execute/do-with-connection-with-options
      driver
      (spec/dbdef->spec driver :db dbdef)
      {:write? false}
      (fn [^java.sql.Connection conn]
        (shared-dataset-complete? conn dbdef))))))

(defn- private-dataset-loaded?
  "Is the first table of `dbdef` in the session schema?"
  [driver dbdef]
  (let [session-schema (unique-session-schema)
        tabledef       (first (:table-definitions dbdef))
        table-name     (tx/db-qualified-table-name (:database-name dbdef) (:table-name tabledef))
        jdbc-spec      (sql-jdbc.conn/connection-details->spec driver (tx/dbdef->connection-details driver))
        probe-sql      (format "SELECT 1 FROM \"%s\".\"%s\" LIMIT 0" session-schema table-name)]
    (try
      (probe-with-retry
       (format "dataset-already-loaded? probe for %s.%s" session-schema table-name)
       (fn []
         (sql-jdbc.execute/do-with-connection-with-options
          driver jdbc-spec {:write? false}
          (fn [^java.sql.Connection conn]
            (jdbc/query {:connection conn} [probe-sql])
            true))))
      (catch Exception e
        (if (relation-missing? e)
          false
          (throw e))))))

(mu/defmethod tx/dataset-already-loaded? :redshift
  [driver :- :keyword
   dbdef  :- [:map
              [:database-name     :string]
              [:table-definitions [:sequential
                                   [:map
                                    [:table-name :string]]]]]]
  (remember-dataset-schema! dbdef)
  (cond
    ;; if this is a dataset with no tables (for example when using [[metabase.actions.test-util/with-empty-db]]) then
    ;; we can consider the dataset to already be loaded
    (empty? (:table-definitions dbdef))
    true

    (static? dbdef)
    (shared-dataset-loaded? driver dbdef)

    :else
    (private-dataset-loaded? driver dbdef)))

;;; Loading a dataset
;;;
;;; A dataset is created and loaded in one transaction. Redshift's DDL is transactional, so other test runs see a
;;; shared schema with all of its tables and rows or not at all, and a test run that is cancelled midway leaves
;;; nothing behind. It is also one commit rather than one per statement, and a commit is the slow part of a small
;;; statement on Redshift.

(defmethod load-data/do-insert! :redshift
  [driver conn table-identifier rows]
  ;; no transaction per insert: it would commit the one that [[tx/create-db!]] has open for the whole dataset
  (load-data/do-insert*! driver conn table-identifier rows {:transaction? false}))

(defn- do-in-one-transaction!
  "Call `(f conn)` on a connection for `dbdef` with a transaction open, and commit when it returns."
  [driver dbdef f]
  (sql-jdbc.execute/do-with-connection-with-options
   driver
   (spec/dbdef->spec driver :db dbdef)
   {:write? true}
   (fn [^java.sql.Connection conn]
     (.setAutoCommit conn false)
     (try
       (f conn)
       (.commit conn)
       (catch Throwable e
         (try
           (.rollback conn)
           (catch Throwable rollback-error
             (.addSuppressed e rollback-error)))
         (throw e))))))

(defn- execute-on! [^java.sql.Connection conn ^String sql]
  (log/info (u/format-color 'blue "[redshift] %s" sql))
  (with-open [stmt (.createStatement conn)]
    (.execute stmt sql)))

(defn- create-shared-dataset!
  "Create the shared schema of the static dataset `dbdef` and load it.

  Test runs that miss the same dataset at the same time all try. The schema name can be created once, so one of them
  wins and the others fail, some only after waiting for the winner to commit. A test run whose load failed looks
  again, and uses the copy it finds.

  A shared schema that exists but lacks tables of its definition is dropped and loaded again, in the same
  transaction, so that no test run ever sees it missing."
  [driver dbdef options]
  (let [schema (shared-schema dbdef)]
    (try
      (do-in-one-transaction!
       driver dbdef
       (fn [^java.sql.Connection conn]
         ;; look again on this connection: another test run may have published it since [[tx/dataset-already-loaded?]]
         (when-not (shared-dataset-complete? conn dbdef)
           (when (seq (jdbc/query {:connection conn}
                                  ["select 1 from pg_catalog.pg_namespace where nspname = ?" schema]))
             (log/warnf "Shared schema %s lacks tables of its dataset; replacing it" schema)
             (execute-on! conn (format "DROP SCHEMA \"%s\" CASCADE" schema)))
           ;; not IF NOT EXISTS: a test run that lost the race has to fail here rather than load into the winner's
           ;; schema
           (execute-on! conn (format "CREATE SCHEMA \"%s\"" schema))
           (apply load-data/create-tables-and-load-data! driver conn dbdef options))))
      (catch Throwable e
        (if (try
              (shared-dataset-loaded? driver dbdef)
              (catch Throwable _
                false))
          (log/infof "Loading shared schema %s failed (%s), and another test run has published it; using that"
                     schema (ex-message e))
          (throw e))))))

(defmethod tx/create-db! :redshift
  [driver dbdef & options]
  (remember-dataset-schema! dbdef)
  (if (static? dbdef)
    (create-shared-dataset! driver dbdef options)
    (do-in-one-transaction!
     driver dbdef
     (fn [^java.sql.Connection conn]
       (apply load-data/create-tables-and-load-data! driver conn dbdef options)))))

(defmethod driver/database-supports? [:redshift :test/use-fake-sync]
  [_driver _feature _database]
  ;; Use real sync in tests on master/release branches to catch sync regressions.
  ;; Use fake sync in tests on feature branches for speed (~10 min savings per test run).
  (not (tx/on-master-or-release-branch?)))

(defmethod tx/fake-sync-schema :redshift
  [_driver database-name]
  (dataset-schema database-name))

(defn- do-with-one-connection
  [driver details f]
  (sql-jdbc.execute/do-with-connection-with-options
   driver
   (sql-jdbc.conn/connection-details->spec driver details)
   {:write? true}
   (fn [^java.sql.Connection conn]
     (f {:connection conn}))))

(defn drop-if-exists-and-create-roles!
  [driver details roles]
  (do-with-one-connection
   driver details
   (fn [spec]
     (doseq [[role-name _table-perms] roles]
       (let [role-name (sql.tx/qualify-and-quote driver role-name)]
         (doseq [statement [(format "DROP USER IF EXISTS %s;" role-name)
                            (format "CREATE USER %s WITH PASSWORD '%s';" role-name (:password details))]]
           (jdbc/execute! spec [statement] {:transaction? false})))))))

(defn- table-schema
  "The schema in a table name that [[sql.tx/qualify-and-quote]] made, like `\"schema\".\"table\"`."
  [qualified-table-name]
  (second (re-matches #"\"([^\"]+)\"\..+" qualified-table-name)))

(defn- table-perms-schemas
  "The schemas that the tables of `table-perms` are in: the session schema, or the shared schema of a static dataset."
  [table-perms]
  (into []
        (comp (keep table-schema)
              (distinct))
        (keys table-perms)))

(defn- concurrent-transaction-conflict?
  [^Throwable e]
  (boolean (some #(some->> (ex-message %) (re-find #"conflict with concurrent transaction"))
                 (take-while some? (iterate ex-cause e)))))

(defn- execute-privilege-statement!
  "Run an idempotent GRANT, REVOKE or DROP USER statement. Test runs grant and revoke on the tables of the shared
  schemas at the same time, and Redshift aborts one of two transactions that change the privileges of the same object,
  so run an aborted statement again."
  [spec statement]
  (loop [attempt 1]
    (when-let [e (try
                   (jdbc/execute! spec [statement] {:transaction? false})
                   nil
                   (catch Exception e
                     (if (and (< attempt 5) (concurrent-transaction-conflict? e))
                       e
                       (throw e))))]
      (log/warnf e "%s conflicted with a concurrent transaction; retrying (attempt %d)" statement attempt)
      (Thread/sleep (long (+ (* 500 attempt) (rand-int 500))))
      (recur (inc attempt)))))

(defn grant-table-perms-to-roles!
  [driver details roles]
  (do-with-one-connection
   driver details
   (fn [spec]
     (doseq [[role-name table-perms] roles]
       (let [role-name (sql.tx/qualify-and-quote driver role-name)]
         (doseq [schema (table-perms-schemas table-perms)]
           (execute-privilege-statement! spec (format "GRANT USAGE ON SCHEMA \"%s\" TO %s" schema role-name)))
         (doseq [[table-name _perms] table-perms]
           (execute-privilege-statement! spec (format "GRANT SELECT ON %s TO %s" table-name role-name))))))))

(defmethod tx/create-and-grant-roles! :redshift
  [driver details roles _user-name _default-role]
  (drop-if-exists-and-create-roles! driver details roles)
  (grant-table-perms-to-roles! driver details roles))

(defmethod tx/drop-roles! :redshift
  [driver details roles _user-name]
  (do-with-one-connection
   driver details
   (fn [spec]
     (doseq [[role-name table-perms] roles]
       (let [role-name      (sql.tx/qualify-and-quote driver role-name)
             session-schema (unique-session-schema)
             shared-schemas (remove #{session-schema} (table-perms-schemas table-perms))
             shared-tables  (remove #(= session-schema (table-schema %)) (keys table-perms))
             statements     (concat
                             ;; In a shared schema, revoke only what was granted. Other test runs are reading the
                             ;; other tables in it, and may be granting on them.
                             (for [table-name shared-tables]
                               (format "REVOKE ALL PRIVILEGES ON %s FROM %s" table-name role-name))
                             (for [schema shared-schemas]
                               (format "REVOKE ALL PRIVILEGES ON SCHEMA \"%s\" FROM %s" schema role-name))
                             [(format "REVOKE ALL PRIVILEGES ON ALL TABLES IN SCHEMA \"%s\" FROM %s"
                                      session-schema role-name)
                              (format "REVOKE ALL PRIVILEGES ON SCHEMA \"%s\" FROM %s;" session-schema role-name)
                              (format "DROP USER IF EXISTS %s" role-name)])]
         (doseq [statement statements]
           (execute-privilege-statement! spec statement)))))))

(defmethod sql.tx/generated-column-sql :redshift [_ _] nil)
