(ns metabase.app-db.test-util
  (:require
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [honey.sql :as sql]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.liquibase.versions :as versions]
   [metabase.app-db.query :as mdb.query]
   [metabase.driver.test-util :as driver.tu]
   [metabase.global-system.test-util :as global-system.tu]
   [metabase.test.util.timezone :as test.tz]
   [metabase.util :as u]
   [metabase.util.random :as u.random]
   [metabase.util.yaml :as u.yaml]
   [potemkin :as p]
   [pretty.core :as pretty]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn format-sql
  "The `[sql & params]` of the Honey SQL `honeysql`, with unquoted identifiers like Liquibase's own statements."
  [honeysql]
  (sql/format honeysql {:quoted false}))

(defn do-with-application-db-as-root
  "Install `app-db` as the root application DB for the extent of `thunk`. See [[global-system.tu/do-with-root]]."
  [app-db thunk]
  (global-system.tu/do-with-root (mdb/application-db-handle) app-db thunk))

(defmacro with-application-db-as-root
  "Run `body` with `app-db` installed as the root application DB. See [[do-with-application-db-as-root]]."
  {:style/indent [:defn]}
  [app-db & body]
  `(do-with-application-db-as-root ~app-db (^:once fn* [] ~@body)))

(p/deftype+ ClojureJDBCSpecDataSource [jdbc-spec]
  pretty/PrettyPrintable
  (pretty [_]
    (list `->ClojureJDBCSpecDataSource jdbc-spec))

  javax.sql.DataSource
  (getConnection [_]
    ;; this shim's job is adapting a raw jdbc spec into a DataSource; it opens the connection itself
    #_{:clj-kondo/ignore [:discouraged-var]}
    (jdbc/get-connection jdbc-spec))

  (getConnection [_ _user _password]
    (throw (UnsupportedOperationException. "Use (.getConnection this) instead."))))

(alter-meta!
 #'->ClojureJDBCSpecDataSource
 assoc
 :arglists '(^javax.sql.DataSource [jdbc-spec])
 :deprecated :true
 :doc "Return a [[javax.sql.DataSource]] for a [[clojure.java.jdbc]] spec. DEPRECATED -- this is only provided for
 backwards compatibility without having to rewrite a bunch of tests. Prefer
 [[metabase.app-db.data-source/broken-out-details->DataSource]] or
 [[metabase.app-db.data-source/raw-connection-string->DataSource]] instead.")

(deftest jdbc-spec-test
  (let [data-source (->ClojureJDBCSpecDataSource
                     {:subprotocol "h2"
                      :subname     (format "mem:%s" (u.random/random-name))
                      :classname   "org.h2.Driver"})]
    (with-open [conn (.getConnection data-source)]
      (is (= [{:one 1}]
             (jdbc/query {:connection conn} "SELECT 1 AS one;"))))))

(defn do-with-app-db-timezone-id!
  "Sets the app DB time zone to `tz` and runs `thunk`."
  [tz thunk]
  (driver.tu/wrap-notify-all-databases-updated!
   (if (= (mdb/db-type) :h2)
     (test.tz/do-with-system-timezone-id! tz thunk)
     ;; otherwise if db-type is postgres or mysql
     (let [initial-tz (case (mdb/db-type)
                        :postgres (:tz (t2/query-one {:select [[[:current_setting "TIMEZONE"] :tz]]}))
                        :mysql    (:value (t2/query-one ["SHOW GLOBAL VARIABLES LIKE 'time_zone'"])))
           set-tz! (fn [x]
                     (t2/query (case (mdb/db-type)
                                 :postgres (format "SET TIME ZONE '%s';" x)
                                 :mysql (format "SET @@global.time_zone = '%s';" x))))]
       (set-tz! tz)
       (try (thunk)
            (finally
              (set-tz! initial-tz)))))))

(defmacro with-app-db-timezone-id!
  "Execute `body` with the system time zone of the app db temporarily changed to the time zone named by `timezone-id`."
  [timezone-id & body]
  `(do-with-app-db-timezone-id! ~timezone-id (fn [] ~@body)))

(defmacro with-partition-size
  "Run `body` with every read, create, update and delete partition size of the app DB set to `n`."
  [n & body]
  `(let [n# ~n]
     (with-redefs [mdb.query/select-partition-size n#
                   mdb.query/create-partition-size n#
                   mdb.query/update-partition-size n#
                   mdb.query/delete-partition-size n#]
       ~@body)))

(defn liquibase-file->included-ids
  "Read a liquibase migration file and returns all the migration id that is applied to `db-type`.
  Ids are orderer in the order it's defined in migration file."
  [file-path db-type conn]
  (let [content (u.yaml/from-file (io/resource file-path))
        lb-type (if (= "MariaDB" (.getDatabaseProductName (.getMetaData ^java.sql.Connection conn)))
                  :mariadb
                  db-type)]
    (->> (:databaseChangeLog content)
         ;; if the changelog has filter by dbms, remove the ones that doens't apply for the current lb-type
         (remove (fn [{{:keys [dbms]} :changeSet}] (and (not (str/blank? dbms))
                                                        (not (str/includes? dbms (name lb-type))))))
         ;; remove ignored changeSets
         (remove #(get-in % [:changeSet :ignore]))
         (map #(str (get-in % [:changeSet :id])))
         (remove str/blank?))))

(defn all-migration-files
  "Returns a list of existing migration files."
  [include-legacy?]
  (into (if include-legacy?
          ["liquibase_legacy_migrations.yaml" "migrations/001_update_migrations.yaml"]
          ["migrations/001_update_migrations.yaml"])
        (concat
         ;; Per-release migration files (v56-v59 pattern)
         (filter io/resource (for [n (range 56 100)]
                               (format "migrations/%03d_update_migrations.yaml" n)))
         ;; Directory-based migration files: version-numbered directories (v60-v65, `060/...`) and the year-based
         ;; directories of version-less changesets (`2026/...`)
         (let [migrations-dir (io/resource "migrations")]
           (when migrations-dir
             (->> (io/file migrations-dir)
                  file-seq
                  (filter (fn [^java.io.File f]
                            (and (.isFile f)
                                 (re-matches #".*(\d{3}|\d{4})/\d{8}_.+\.yaml$" (str f)))))
                  sort
                  (map (fn [^java.io.File f]
                         (str "migrations/" (.getName (.getParentFile f)) "/" (.getName f))))))))))

(defn all-liquibase-ids
  "Returns a set of all changeset IDs from all migration files."
  [include-legacy? driver conn]
  (apply concat (map #(liquibase-file->included-ids % driver conn) (all-migration-files include-legacy?))))

;;; ------------------------------------------ fabricated deployment histories ------------------------------------

(defn age-changelog-rows!
  "Rewind every existing `databasechangelog` row's `dateexecuted` by `minutes` (default 1); their relative order is
  preserved by the `orderexecuted` tiebreak. Required before layering fabricated rows or a second migration run on top
  of rows Liquibase just wrote: MySQL's second-precision DATEEXECUTED **rounds** sub-second JDBC timestamps, so a row
  Liquibase wrote at xx.5s is stored one second in the FUTURE, and a row written shortly after it (CURRENT_TIMESTAMP
  truncates) can sort at-or-before it. Real deployments are separated by real wall-clock time; this restores that
  separation for back-to-back test writes.

  The rewind is computed ON THE SERVER (`CURRENT_TIMESTAMP - INTERVAL '<n>' MINUTE`, valid on H2/Postgres/MySQL): a
  client-side `java.sql.Timestamp` parameter is rendered in the JVM's zone while Liquibase's rows and
  `CURRENT_TIMESTAMP` land in the server's frame, so on a non-UTC dev machine against a UTC MySQL the aged rows would
  jump hours into the future instead.

  The first runs copied from changelog rows (see [[versions/first-runs]]) are aged with them, so they keep comparing
  with the changelog the same way."
  ([spec changelog-table]
   (age-changelog-rows! spec changelog-table 1))
  ([spec changelog-table minutes]
   (let [first-runs? (if-let [conn (:connection spec)]
                       (versions/table-exists? (versions/first-runs-table-name) conn)
                       (with-open [conn (.getConnection ^javax.sql.DataSource (:datasource spec))]
                         (versions/table-exists? (versions/first-runs-table-name) conn)))]
     (doseq [table (cond-> [changelog-table] first-runs? (conj (versions/first-runs-table-name)))]
       (jdbc/execute! spec (format-sql
                            {:update (keyword table)
                             :set    {:dateexecuted [:- [:raw "CURRENT_TIMESTAMP"] [:raw (format "INTERVAL '%d' MINUTE" (long minutes))]]}}))))))

(defn- insert-changelog-row!
  [conn changelog-table {:keys [id author filename exectype] :or {author "test", filename "synthetic.yaml", exectype "EXECUTED"}}
   deployment-id minutes-ago]
  (jdbc/execute! {:connection conn}
                 (format-sql
                  {:insert-into [[(keyword changelog-table) [:id :author :filename :dateexecuted :orderexecuted :exectype :deployment_id]]
                                 {:select [id author filename
                                           [[:- [:raw "CURRENT_TIMESTAMP"] [:raw (format "INTERVAL '%d' MINUTE" (long minutes-ago))]]]
                                           [[:+ [:coalesce [:max :orderexecuted] 0] 1]]
                                           exectype deployment-id]
                                  :from   [(keyword changelog-table)]}]})))

(defn fabricate-history!
  "Insert a fabricated deployment history into the application database on `conn`, oldest entry first, as the newest
  history of the changelog (rows already there are first aged to before the oldest entry). Each entry is

    {:deployment  \"d64\"                    ; its deployment_id
     :ran         \"x.64.0\"                 ; the version recorded as having run it (optional)
     :booted      [\"x.65.0\"]               ; versions recorded as having booted against it (optional)
     :changesets  [\"c64\" {:id \"v64.abc\", :author \"t\", :filename \"f.yaml\", :exectype \"RERAN\"}] ; its changelog rows
     :minutes-ago 20}                       ; dateexecuted of those rows; defaults to ten minutes per step

  A changeset given as a string is its id with the defaults `test`/`synthetic.yaml`/`EXECUTED`. The version table must
  exist (see [[versions/ensure-version-tracking!]])."
  [conn changelog-table entries]
  (let [n           (count entries)
        minutes-ago (fn [i {:keys [minutes-ago]}] (or minutes-ago (* 10 (- n i))))
        oldest      (apply max 1 (map-indexed minutes-ago entries))]
    (age-changelog-rows! {:connection conn} changelog-table (inc oldest))
    (doseq [[i {:keys [deployment ran booted changesets] :as entry}] (map-indexed vector entries)
            :let [ago (minutes-ago i entry)]]
      (doseq [cs changesets]
        (insert-changelog-row! conn changelog-table (if (string? cs) {:id cs} cs) deployment ago))
      (when ran
        (versions/record-deployment-version! conn deployment ran true))
      (doseq [version booted]
        (versions/record-deployment-version! conn deployment version false)))))

(defn split-legacy-majors-into-deployments!
  "Give every legacy `vNN.` major in the changelog its own deployment (`mjr0NN`) with an `x.NN.0.0` ran-version row, as
  if the database had been upgraded release by release: a single update run covers many majors but records only one
  deployment and one version, while the deployment-based rollback needs a boundary at every major. Version-less ids and
  synthetic `legacy-version-tracking` marker rows keep their deployment. In a full test replay, version-less changesets
  share the first post-legacy major (currently 66), so migrating down to 66 undoes nothing. This grouping describes test
  history only. Changesets from different releases can interleave on master, so one boundary per major cannot reconstruct
  release history. To undo only the changes under test, see [[metabase.app-db.liquibase.rollback/rollback-to-deployment!]]
  and [[metabase.app-db.schema-migrations-test/search-index-metadata-worktree-rollback-test]].

  Untracked deployments with version-less rows use the first post-legacy major or the highest already-recorded release
  major, whichever is higher. Version rows of deployments left without any changelog row are removed. Idempotent."
  [conn changelog-table]
  (let [rows         (jdbc/query {:connection conn} (format-sql {:select [:id :filename :deployment_id]
                                                                 :from   [(keyword changelog-table)]}))
        real-rows    (remove versions/legacy-version-tracking-marker? rows)
        major-of     (fn [id] (some-> (re-find #"^v(\d+)\." id) second parse-long))
        legacy-rows  (filter (comp major-of :id) real-rows)
        legacy-by-mj (sort-by key (group-by (comp major-of :id) legacy-rows))]
    (doseq [[major block-rows] legacy-by-mj]
      (let [deployment-id (format "mjr%03d" major)
            block-ids     (mapv :id block-rows)]
        (jdbc/execute! {:connection conn}
                       (format-sql {:update (keyword changelog-table)
                                    :set    {:deployment_id deployment-id}
                                    :where  [:and
                                             [:in :id block-ids]
                                             [:not= :filename "legacy-version-tracking"]]}))
        (versions/record-deployment-version! conn deployment-id (versions/major->version major) true)))
    (jdbc/execute! {:connection conn}
                   (format-sql
                    {:delete-from (keyword (versions/versions-table-name))
                     :where       [:not-exists {:select [1]
                                                :from   [[(keyword changelog-table) :c]]
                                                :where  [:= :c.deployment_id (u/qualified-key (versions/versions-table-name) :deployment_id)]}]}))
    (let [version-less-deps (into #{}
                                  (comp (remove (comp major-of :id))
                                        (keep :deployment_id))
                                  real-rows)]
      (when (seq version-less-deps)
        (let [existing-rows  (jdbc/query {:connection conn}
                                         (format-sql {:select [:deployment_id :metabase_version :ran_migrations]
                                                      :from   [(keyword (versions/versions-table-name))]}))
              tracked-deps   (into #{}
                                   (comp (filter #(or (true? (:ran_migrations %)) (= 1 (:ran_migrations %))))
                                         (map :deployment_id))
                                   existing-rows)
              highest-legacy (or (some-> (last legacy-by-mj) key) 0)
              highest-known  (->> existing-rows
                                  (keep (comp versions/version->major :metabase_version))
                                  (remove versions/synthetic-dev-major?)
                                  (reduce max 0))
              target-major   (max (inc highest-legacy) highest-known)]
          (doseq [deployment-id (remove tracked-deps version-less-deps)]
            (versions/record-deployment-version! conn deployment-id (versions/major->version target-major) true)))))))
