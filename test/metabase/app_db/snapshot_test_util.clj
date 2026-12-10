(ns metabase.app-db.snapshot-test-util
  "Pinned dumps of an empty application DB that Liquibase has already migrated through a fixed changeset.

  Loading a snapshot into a fresh DB leaves it in the state a full migration run through [[through-changeset-id]]
  would have: the schema, the rows migrations seed, and the DATABASECHANGELOG/DATABASECHANGELOGLOCK rows.
  A Liquibase run against the loaded DB then applies only what the snapshot does not record, which is what makes it a
  starting point instead of replaying every changeset from `v00.00-000`.

  Two things differ from a fresh install, on purpose.
  Every changelog row carries the same [[deployment-id]] and [[executed-at]], so that regenerating an unchanged
  snapshot writes an unchanged file.
  And there is no `databasechangelog_version`: whatever loads the snapshot backfills its version from the `vNN.`
  changeset ids, the way it would for an install from before version tracking.
  That backfill only works while every changeset up to the boundary has a `vNN.` id, so a boundary past the first
  version-less changeset needs the snapshot to carry its version rows instead.

  The test classpath holds SHA256SUMS and a `meta.edn` for each version, under `app_db_snapshots/<version>/`:

    :through-changeset-id  the boundary, set by a person
    :executed-at           the date of the boundary changeset, set by a person
    :generated-at          when CI generated the SQL, set by the Publish App DB Snapshots workflow

  CI publishes the SQL in S3. Tests use only versions with a `:generated-at`.
  [[snapshot-file]] fetches the pinned SQL on first use into a per-user cache that every worktree shares.
  When a fetch fails, it logs why, and tests that would load that snapshot migrate from scratch instead.

  There is one file per [[flavor]], which is a dialect rather than a driver: MariaDB has two because the schema its
  migrations produce depends on a server setting.

  Each `.sql` file is a list of statements separated by lines containing exactly [[statement-separator]].
  Nothing else about the file is parsed, so [[load-snapshot!]] cannot be broken by semicolons inside string literals.
  The files are written by [[metabase.app-db.snapshot-test-util.generate/generate!]]. See that namespace for how to
  add a snapshot or move its boundary.

  Changesets keep arriving before the boundary after a snapshot is cut: backports to older majors, per-feature files
  dated before it, and ids that move.
  A loaded snapshot does not record them, so Liquibase runs them after the snapshot's own, as it would on an install
  upgrading to a patch release.
  Tests stay correct, and the snapshot saves as much as before, since those changesets cost the same either way.
  Editing a changeset the snapshot records changes its checksum, and Liquibase then rejects the loaded snapshot.
  Editing a custom migration's code does not, and the drift test in [[metabase.app-db.snapshot-test]] is what notices
  that."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.java.shell :as shell]
   [clojure.string :as str]
   [metabase.app-db.liquibase :as liquibase]
   [metabase.app-db.snapshot-test-util.dump-util :as dump-util]
   [metabase.util.encryption :as encryption]
   [metabase.util.log :as log])
  (:import
   (liquibase.changelog ChangeSet)))

(set! *warn-on-reflection* true)

(def statement-separator
  "The line that separates two statements in a snapshot `.sql` file.
  It is a SQL comment, so the file still reads as SQL."
  "--;;")

(defn- snapshot-meta [version]
  (let [resource (io/resource (format "app_db_snapshots/%s/meta.edn" version))]
    (when-not resource
      (throw (ex-info "No app DB snapshot metadata on the classpath" {:version version})))
    (edn/read-string (slurp resource))))

(defn all-versions
  "Every `vNN` directory under `app_db_snapshots/` on the classpath that has a `meta.edn`, published or pending,
  oldest first."
  []
  (->> (.listFiles (io/file (io/resource "app_db_snapshots")))
       (filter #(.isFile (io/file ^java.io.File % "meta.edn")))
       (map #(.getName ^java.io.File %))
       (filter #(re-matches #"v\d+" %))
       (sort-by #(parse-long (subs % 1)))))

(defn pending-versions
  "Snapshot directories whose `meta.edn` has no `:generated-at` yet, oldest first.
  The Publish App DB Snapshots workflow generates them, and tests ignore them until then."
  []
  (remove #(:generated-at (snapshot-meta %)) (all-versions)))

(def snapshot-versions
  "Every published snapshot, oldest first: each directory under `test_resources/app_db_snapshots/` whose `meta.edn`
  has a `:generated-at`. A migration test loads the one with the latest boundary before its start."
  (vec (filter #(:generated-at (snapshot-meta %)) (all-versions))))

(def snapshot-version
  "Snapshot directory test app DBs boot from. It is the newest of [[snapshot-versions]]."
  (peek snapshot-versions))

;; MariaDB is not a MySQL alias: MySQL 8 dumps declare functional indexes (`KEY x ((case when ...)))`) that MariaDB
;; cannot parse. It also needs two snapshots of its own, because `explicit_defaults_for_timestamp` changes the schema
;; the very same migrations produce (see [[flavor]]).
(def flavors
  "The dialects a snapshot is dumped for, one file each."
  #{:h2
    :mariadb
    :mariadb-legacy-timestamp
    :mysql
    :postgres})

(defn sql-path
  "Path of the SQL file for `version` and `flavor` within a snapshot set."
  [version flavor]
  (format "%s/%s.sql" version (str/replace (name flavor) "-" "_")))

(defn pin
  "The SHA-256 that `test_resources/app_db_snapshots/SHA256SUMS` pins for the SQL of `version` and `flavor`, or nil
  when it pins none. It reads only the classpath, so it needs no network."
  [version flavor]
  (let [path (sql-path version flavor)]
    (some (fn [line]
            (let [[digest pinned-path] (str/split (str/trim line) #"\s+" 2)]
              (when (= path pinned-path)
                digest)))
          (str/split-lines (slurp (io/resource "app_db_snapshots/SHA256SUMS"))))))

(defn- fetch-script
  "The fetch script, found from the pins on the classpath so it does not depend on the working directory."
  ^java.io.File []
  (let [pins (.getCanonicalFile (io/file (io/resource "app_db_snapshots/SHA256SUMS")))]
    (io/file (-> pins .getParentFile .getParentFile .getParentFile) "bin/app-db-snapshots/fetch")))

(defonce ^:private fetched (atom {}))

(defonce ^:private offline? (atom false))

(defn- run-fetch-script [path]
  (let [env (cond-> (into {} (System/getenv))
              @offline? (assoc "MB_APP_DB_SNAPSHOT_OFFLINE" "true"))]
    (shell/sh (str (fetch-script)) path :env env)))

(defn- try-fetch
  "Run the fetch script for `path` and return the local file, or nil after logging why it failed."
  ^java.io.File [path]
  (try
    (let [{:keys [exit out err]} (run-fetch-script path)]
      (case (int exit)
        0 (io/file (str/trim out))
        2 (do (when-not @offline?
                (reset! offline? true)
                (log/warnf "Could not download app DB snapshot %s, so this JVM uses only cached snapshots and tests that need another one migrate from scratch: %s"
                           path (str/trim err)))
              nil)
        (log/errorf "Could not fetch app DB snapshot %s (fetch exit %d), so tests that need it migrate from scratch: %s"
                    path exit (str/trim err))))
    (catch Exception e
      (log/errorf e "Could not fetch app DB snapshot %s, so tests that need it migrate from scratch" path)
      nil)))

(defn snapshot-file
  "Return the verified local copy of the pinned SQL for `version` and `flavor`, or nil when it cannot be fetched.
  It never throws: it logs each failure once and remembers it, so tests migrate from scratch instead.
  When the CDN cannot be reached, this JVM uses only the cache after that."
  ^java.io.File [version flavor]
  (let [path (sql-path version flavor)]
    (if (contains? @fetched path)
      (@fetched path)
      (locking fetched
        (if (contains? @fetched path)
          (@fetched path)
          ((swap! fetched assoc path (try-fetch path)) path))))))

(defn through-changeset-id
  "ID of the last changeset baked into the snapshot for `version`."
  ([]
   (through-changeset-id snapshot-version))
  ([version]
   (:through-changeset-id (snapshot-meta version))))

(defn executed-at
  "The `dateexecuted` every changelog row in the snapshot for `version` carries, read from its `meta.edn`.
  By convention it is the date of the boundary changeset, so the rows read as plausible. A person sets it with the
  boundary, and the generator never changes it, so regenerating an unchanged schema writes the same file."
  ^java.time.OffsetDateTime [version]
  (let [executed-at (:executed-at (snapshot-meta version))]
    (when-not executed-at
      (throw (ex-info (format "app_db_snapshots/%s/meta.edn needs an :executed-at, the date of its boundary changeset"
                              version)
                      {:version version})))
    (java.time.OffsetDateTime/parse executed-at)))

(def deployment-id
  "The `deployment_id` every changelog row in a snapshot carries, in place of the random one Liquibase gives each run.
  It fits the column's 10 characters."
  "snapshot")

(defn- legacy-timestamp-handling?
  "Whether this server gives a `TIMESTAMP NOT NULL` column an implicit `DEFAULT CURRENT_TIMESTAMP`.
  That is what `explicit_defaults_for_timestamp = 0` does."
  [^java.sql.Connection conn]
  ;; the same migrations then leave behind a different schema. MariaDB 10.6 ships the setting off; 11.x and later ship
  ;; it on, as MySQL 8 already did.
  (with-open [stmt (.createStatement conn)
              rs   (.executeQuery stmt "SELECT @@explicit_defaults_for_timestamp")]
    (and (.next rs)
         (zero? (.getInt rs 1)))))

(defn flavor
  "Which snapshot dialect `conn` needs, one of [[flavors]].
  It is `db-type`, except that a MariaDB server is `:mariadb`, or `:mariadb-legacy-timestamp` when
  [[legacy-timestamp-handling?]] holds."
  [^java.sql.Connection conn db-type]
  ;; Read from the server, because Metabase runs MariaDB as `:mysql`: the JDBC driver and MB_DB_TYPE both say MySQL,
  ;; and only the product name tells the two apart. Keyed on the timestamp setting rather than on a version number, so
  ;; a new MariaDB release lands on the right snapshot without anyone editing a table of versions.
  (if (and (= db-type :mysql)
           (= "MariaDB" (.getDatabaseProductName (.getMetaData conn))))
    (if (legacy-timestamp-handling? conn)
      :mariadb-legacy-timestamp
      :mariadb)
    db-type))

(defn loadable?
  "Whether a published snapshot of `version` (default [[snapshot-version]]) exists for the SQL dialect of this
  connection and its file is cached or can be downloaded. It is false without network when the file is not cached."
  ([conn db-type]
   (loadable? conn db-type snapshot-version))
  ([^java.sql.Connection conn db-type version]
   (let [flavor (flavor conn db-type)]
     (boolean (and (some #{version} snapshot-versions)
                   (flavors flavor)
                   (snapshot-file version flavor))))))

(defn- comments-only?
  "Whether every line of `chunk` is blank or a `--` comment."
  [chunk]
  (every? #(or (str/blank? %) (str/starts-with? (str/triml %) "--")) (str/split-lines chunk)))

(defn statements
  "Split the contents of a snapshot `.sql` file into individual statements.
  Chunks holding only comments, such as the file's header, are left out."
  [sql]
  ;; sent as a statement, a comment-only chunk is an empty query, which not every server accepts
  (into []
        (comp (map str/trim)
              (remove comments-only?))
        (str/split sql
                   (re-pattern (str "(?m)^" (java.util.regex.Pattern/quote statement-separator) "$")))))

(defn metadata-schema
  "The schema to pass JDBC metadata calls for `db-type`.
  It is `PUBLIC` for H2, and nil for Postgres and MySQL, which find theirs from the connection."
  [db-type]
  (when (= db-type :h2) "PUBLIC"))

(defn user-tables
  "The non-system tables visible to `conn`. Empty exactly when the app DB has not been migrated yet."
  [^java.sql.Connection conn db-type]
  (with-open [rs (.getTables (.getMetaData conn) nil (metadata-schema db-type) "%" (into-array String ["TABLE"]))]
    (vec (jdbc/result-set-seq rs))))

(def ^:private drop-changelog-tables
  "Statements dropping the changelog tables, unquoted and upper-case so that every DB resolves them."
  ;; Anything that opens Liquibase against a connection, [[changesets]] included, creates the changelog tables as a
  ;; side effect, before a single changeset has run. The snapshot carries its own copies, complete with the rows saying
  ;; what has already been applied, so the empty ones have to go first. H2, MySQL and MariaDB store the names
  ;; upper-case, and Postgres folds the unquoted names down to the lower-case ones it stores.
  ["DROP TABLE IF EXISTS DATABASECHANGELOG"
   "DROP TABLE IF EXISTS DATABASECHANGELOGLOCK"])

(def ^:private mysql-family
  "Flavors reached through the MySQL driver, and the only ones [[session-guards]] relaxes anything for."
  #{:mysql :mariadb :mariadb-legacy-timestamp})

(defn backslash-escapes?
  "Whether string literals in `flavor`'s snapshot escape a quote with a backslash, as MySQL's do."
  [flavor]
  (contains? mysql-family flavor))

(defn- session-guards
  "The statements to run before and after a snapshot load of `flavor`, as `[before after]`.
  Every flavor clears the changelog tables first.
  The MySQL family also turns off foreign key checks and strict mode for the duration, and puts both back after."
  [flavor]
  ;; Foreign keys, because mysqldump writes tables in alphabetical rather than dependency order, so a constraint can
  ;; name a table that does not exist yet. Strict mode, because mariadb-dump lists generated columns
  ;; (`metabase_field.unique_field_helper`) in its INSERT column lists, and assigning to one is an error under strict
  ;; mode rather than the warning it is otherwise. The previous sql_mode is stashed in a user variable, which outlives
  ;; the individual statements. pg_dump and H2 emit an order that loads cleanly.
  (if (mysql-family flavor)
    [(into ["SET FOREIGN_KEY_CHECKS = 0"
            "SET @mb_snapshot_sql_mode = @@SESSION.sql_mode"
            "SET SESSION sql_mode = ''"]
           drop-changelog-tables)
     ["SET FOREIGN_KEY_CHECKS = 1"
      "SET SESSION sql_mode = IFNULL(@mb_snapshot_sql_mode, @@SESSION.sql_mode)"]]
    [drop-changelog-tables []]))

(defn- load-order
  "The snapshot's statements split as `[guarded unguarded]`: those that run under [[session-guards]], and those that
  run once the guards are back off.
  Only the MySQL family defers anything, its views, and relative order is kept within each group."
  [flavor stmts]
  ;; MySQL fixes a view's column nullability when the view is created, and the sql_mode in force is part of what it
  ;; reads: with strict mode off `concat(...)` is recorded NOT NULL, where the very same statement under the session's
  ;; own mode records it nullable. Migrations run under that mode, so the relaxation has to be off again before the
  ;; dump recreates the views. A view can only read tables and views defined before it, so deferring them cannot break
  ;; a load.
  (if (mysql-family flavor)
    (dump-util/split-views stmts)
    [stmts []]))

(def ^:private insert-values-pattern
  #"(?s)^(INSERT INTO [^\n]+? VALUES )(\(.+\));?$")

(def ^:private max-coalesced-insert-rows 200)
(def ^:private max-coalesced-insert-chars 262144)

(defn- coalesce-insert-statements
  "Combine contiguous single-row INSERT statements sharing an identical prefix into multi-row INSERTs."
  [stmts]
  (letfn [(flush-batch [acc prefix tuples]
            (if prefix
              (conj acc (str prefix (str/join "," tuples) ";"))
              acc))]
    (loop [[sql & more] stmts
           acc          []
           cur-prefix   nil
           cur-tuples   []
           cur-chars    0]
      (if-not sql
        (flush-batch acc cur-prefix cur-tuples)
        (if-let [[_ prefix tuple] (re-matches insert-values-pattern sql)]
          (let [next-chars (+ cur-chars (count tuple) 1)]
            (if (and (= prefix cur-prefix)
                     (< (count cur-tuples) max-coalesced-insert-rows)
                     (<= next-chars max-coalesced-insert-chars))
              (recur more acc cur-prefix (conj cur-tuples tuple) next-chars)
              (recur more
                     (flush-batch acc cur-prefix cur-tuples)
                     prefix
                     [tuple]
                     (+ (count prefix) (count tuple) 2))))
          (recur more
                 (conj (flush-batch acc cur-prefix cur-tuples) sql)
                 nil
                 []
                 0))))))

(defonce ^:private parsed-snapshot-cache (atom {}))

(defn- load-plan
  [flavor ^java.io.File file]
  (let [coalesce? (= "true" (System/getenv "MB_TEST_SNAPSHOT_COALESCE"))
        cache-key [(.getPath file) flavor coalesce?]]
    (if-not coalesce?
      (load-order flavor (statements (slurp file)))
      (or (@parsed-snapshot-cache cache-key)
          (let [stmts (cond-> (statements (slurp file))
                        (mysql-family flavor) coalesce-insert-statements)
                plan  (load-order flavor stmts)]
            (swap! parsed-snapshot-cache assoc cache-key plan)
            plan)))))

(defn- restore-guards!
  "Run the `after` statements of [[session-guards]] on `stmt`."
  [^java.sql.Statement stmt after]
  (doseq [sql after]
    (.execute stmt sql)))

(defn load-snapshot!
  "Load the pinned snapshot of `version` (default [[snapshot-version]]) into the empty DB behind `conn`, picking
  the dialect from [[flavor]], and commit.
  Throws if the snapshot is not available (see [[loadable?]]) or a statement fails, rolling back what it can."
  ([conn db-type]
   (load-snapshot! conn db-type snapshot-version))
  ([^java.sql.Connection conn db-type version]
   (let [flavor           (flavor conn db-type)
         file             (or (snapshot-file version flavor)
                              (throw (ex-info "App DB snapshot is not available" {:version version, :flavor flavor})))
         [before after]   (session-guards flavor)
         [guarded views]  (load-plan flavor file)]
     (log/debugf "Loading %s app db snapshot %s (%d statements)..." flavor version (+ (count guarded) (count views)))
     (with-open [stmt (.createStatement conn)]
       (letfn [(execute! [sqls]
                 (doseq [sql sqls]
                   (try
                     (.execute stmt sql)
                     (catch Throwable e
                       (throw (ex-info "Error loading app DB snapshot statement"
                                       {:version version, :flavor flavor, :statement sql}
                                       e))))))]
         ;; The whole load goes in one transaction. A snapshot is thousands of statements, and left in autocommit each
         ;; one is a transaction of its own: on Postgres that made loading the snapshot cost more than replaying the
         ;; changelog it stands in for. Statements the MySQL family commits implicitly are unaffected either way.
         (let [autocommit? (.getAutoCommit conn)]
           (when autocommit?
             (.setAutoCommit conn false))
           (try
             ;; the guards are set inside the `try`, so that a failing one still restores those before it and a pooled
             ;; connection never goes back with foreign key checks or strict mode off
             (try
               (doseq [sql before]
                 (.execute stmt sql))
               (execute! guarded)
               (catch Throwable e
                 ;; a restore that fails too must not hide the statement that failed first
                 (try
                   (restore-guards! stmt after)
                   (catch Throwable restore-error
                     (.addSuppressed e restore-error)))
                 (throw e)))
             (restore-guards! stmt after)
             (execute! views)
             ;; Committed even when the caller had autocommit off. Postgres runs DDL inside the transaction, and
             ;; anything that has already opened Liquibase against this connection has left autocommit off; Liquibase
             ;; rolls back before taking its changelog lock, which would undo the entire load.
             (.commit conn)
             (catch Throwable e
               ;; without this, restoring autocommit would commit however much of the load got through
               (try (.rollback conn) (catch Throwable _))
               ;; not a `finally`: on a dead connection this fails as well, and must not hide the statement that failed
               (when autocommit?
                 (try
                   (.setAutoCommit conn true)
                   (catch Throwable restore-error
                     (.addSuppressed e restore-error))))
               (throw e)))
           (when autocommit?
             (.setAutoCommit conn true)))))
     :done)))

(defn changesets
  "The `[id author filename]` of every changeset in the current changelog, in the order Liquibase will run them."
  [^java.sql.Connection conn]
  (liquibase/with-liquibase [lb conn]
    (mapv (fn [^ChangeSet cs] [(.getId cs) (.getAuthor cs) (.getFilePath cs)])
          (.getChangeSets (.getDatabaseChangeLog lb)))))

(defn matches-environment?
  "Whether this JVM sets up an app DB the way the snapshot was generated, which is without an encryption key."
  []
  ;; with a key, custom migrations up to the boundary would have encrypted values the snapshot holds in plain text
  (not (encryption/default-encryption-enabled?)))

(def ^:private changeset-index-cache (atom nil))

(defn- changeset-index
  "Map of changeset id to its position in the changelog, read through the first connection it is called with."
  ;; Parsing the changelog costs about 150 ms, and migration tests ask once per test. The changelog files cannot change
  ;; under a test run. In a REPL that adds a changeset, the new id is simply absent here, so a test starting at it
  ;; replays from scratch rather than loading the snapshot.
  [conn]
  (or @changeset-index-cache
      (reset! changeset-index-cache (zipmap (map first (changesets conn)) (range)))))

(defn version-for-start
  "The snapshot version that can stand in for replaying changesets up to (but not including) `start-id`: the one of
  [[snapshot-versions]] with the latest boundary before `start-id`.
  It is nil when `start-id` is at or before every boundary, since those changesets still need to run, or when
  [[matches-environment?]] does not hold."
  [^java.sql.Connection conn db-type start-id]
  (when (and (matches-environment?)
             (flavors (flavor conn db-type)))
    (let [idx (changeset-index conn)]
      (when-let [start (idx start-id)]
        (->> snapshot-versions
             (keep (fn [version]
                     (when-let [through (idx (through-changeset-id version))]
                       (when (< through start)
                         [through version]))))
             (sort-by first)
             last
             second)))))
