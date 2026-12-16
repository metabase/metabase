(ns metabase.sync.analyze
  "Logic responsible for doing deep 'analysis' of the data inside a database.
   This is significantly more expensive than the basic sync-metadata step, and involves things
   like running MBQL queries and fetching values to do things like determine Table row counts
   and infer field semantic types."
  (:require
   [java-time.api :as t]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.sync.analyze.classify :as classify]
   [metabase.sync.analyze.data-sensitivity :as sync.data-sensitivity]
   [metabase.sync.analyze.fingerprint :as sync.fingerprint]
   [metabase.sync.analyze.interestingness :as sync.interestingness]
   [metabase.sync.analyze.internals :as sync.internals]
   [metabase.sync.db :as sync.db]
   [metabase.sync.interface :as sync.interface]
   [metabase.sync.updates :as sync.updates]
   [metabase.sync.util :as sync-util]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]))

;; How does analysis decide which Fields should get analyzed?
;;
;; Good question. There are two situations in which Fields should get analyzed:
;;
;; *  Whenever a new Field is first detected, *or*
;; *  When the fingerprinters are updated in such a way that this Field (based on its base type) ought to be
;; *  re-fingerprinted
;;
;; So how do we check all that?
;;
;; 1.  We keep track of which base types are affected by new fingerprint versions. See the discussion in
;;     `metabase.sync.interface` for more details.
;;
;; 2.  FINGERPRINTING
;;
;;     2a. When running fingerprinting, we calculate a fairly sophisticated SQL query to only fetch Fields that
;;         need to be re-fingerprinted based on type info and their current fingerprint version
;;
;;     2b. All of these fields get updated fingerprints and marked with the newest version. We also set
;;         `last_analyzed` to `nil` so we know we need to re-run classification for them
;;
;; 3.  CLASSIFICATION
;;
;;     All Fields that have the latest fingerprint version but a `nil` `last_analyzed` time need to be re-classified.
;;     Classification takes place for these Fields and semantic types and the like are updated as needed.
;;
;; 4.  MARKING FIELDS AS RECENTLY ANALYZED
;;
;;     Once all of the above is done, we update the `last_analyzed` timestamp for all the Fields that got
;;     re-fingerprinted and re-classified.
;;
;; So what happens during the next analysis?
;;
;; During the next analysis phase, Fields whose fingerprint is up-to-date will be skipped. However, if a new
;; fingerprint version is introduced, Fields that need it will be upgraded to it. We'll still only reclassify the
;; newly re-fingerprinted Fields, because we'll know to skip the ones from last time since their value of
;; `last_analyzed` is not `nil`.

(mu/defn- update-fields-last-analyzed!
  "Update the `last_analyzed` date for all the recently re-fingerprinted/re-classified Fields in `table`."
  [table :- ::warehouse-schema.schema/table]
  (let [now (t/offset-date-time)]
    (sync.updates/update-fields! (for [id (vec (sync.db/analyzed-field-ids-of-table (:id table) sync.interface/*latest-fingerprint-version*))] {:id id :last_analyzed now}))))

(mu/defn- update-fields-last-analyzed-for-db!
  "Update the `last_analyzed` date for all the recently re-fingerprinted/re-classified Fields in `database`."
  [database :- ::lib.schema.metadata/database]
  (let [now (t/offset-date-time)]
    (sync.updates/update-fields! (for [id (vec (sync.db/analyzed-field-ids-of-database (:id database) sync.interface/*latest-fingerprint-version*))] {:id id :last_analyzed now}))))

(mu/defn analyze-table!
  "Perform in-depth analysis for a `table`."
  [table :- ::warehouse-schema.schema/table]
  (sync.fingerprint/fingerprint-table! table)
  (classify/classify-fields! table)
  (classify/classify-table! table)
  (sync.interestingness/score-fields! table)
  (sync.data-sensitivity/scan-table! table)
  (update-fields-last-analyzed! table))

(defn- maybe-log-progress [progress-bar-fn]
  (fn [step table]
    (let [progress-bar-result (progress-bar-fn)]
      (when progress-bar-result
        (log/info (u/format-color 'blue "%s Analyzed %s %s" step progress-bar-result (sync-util/name-for-logging table)))))))

(defn- fingerprint-fields-summary [{:keys [fingerprints-attempted updated-fingerprints no-data-fingerprints failed-fingerprints]}]
  (format "Fingerprint updates attempted %d, updated %d, no data found %d, failed %d"
          fingerprints-attempted updated-fingerprints no-data-fingerprints failed-fingerprints))

(defn- classify-fields-summary [{:keys [fields-classified fields-failed]}]
  (format "Total number of fields classified %d, %d failed"
          fields-classified fields-failed))

(defn- classify-tables-summary [{:keys [total-tables tables-classified]}]
  (format "Total number of tables classified %d, %d updated"
          total-tables tables-classified))

(defn- interestingness-summary [{:keys [fields-scored fields-failed fields-remaining]}]
  (str (format "Interestingness scored %d fields, %d failed" fields-scored fields-failed)
       ;; only present when the per-sync limit truncated the leftovers pass
       (when (and fields-remaining (pos? fields-remaining))
         (format ", %d still unscored" fields-remaining))))

(defn- data-sensitivity-summary [{:keys [fields-scanned fields-labeled fields-failed]}]
  (format "Data sensitivity scanned %d fields, labeled %d, %d failed"
          fields-scanned fields-labeled fields-failed))

(defn- internals-summary [{:keys [internals-capabilities internals-tables internals-fields]}]
  (format "Stage 1B engine internals recorded %d capabilities, %d tables, %d fields"
          (or internals-capabilities 0) (or internals-tables 0) (or internals-fields 0)))

(defn- make-internals-step []
  (sync-util/create-sync-step "collect-engine-internals"
                              sync.internals/collect-internals-for-db!
                              internals-summary))

(defn- make-analyze-steps [log-fn]
  [(make-internals-step)
   (sync-util/create-sync-step "fingerprint-fields"
                               #(sync.fingerprint/fingerprint-fields-for-db! % log-fn)
                               fingerprint-fields-summary)
   (sync-util/create-sync-step "classify-fields"
                               #(classify/classify-fields-for-db! % log-fn)
                               classify-fields-summary)
   (sync-util/create-sync-step "classify-tables"
                               #(classify/classify-tables-for-db! % log-fn)
                               classify-tables-summary)
   (sync-util/create-sync-step "score-interestingness"
                               #(sync.interestingness/score-fields-for-db! % log-fn)
                               interestingness-summary)
   (sync-util/create-sync-step "classify-data-sensitivity"
                               #(sync.data-sensitivity/scan-fields-for-db! % log-fn)
                               data-sensitivity-summary)])

(mu/defn- analyze-db!*
  "Shared core of [[analyze-db!]] and [[analyze-db-explicit!]]: the analysis work, without the
  surrounding `*-sync-operation` wrapper (which is what applies the eligibility gating)."
  [database :- ::lib.schema.metadata/database]
  (sync-util/with-emoji-progress-bar [emoji-progress-bar (inc (* 4 (sync-util/sync-tables-count database)))]
    (u/prog1 (sync-util/run-sync-operation "analyze" database (make-analyze-steps (maybe-log-progress emoji-progress-bar)))
      (update-fields-last-analyzed-for-db! database))))

(mu/defn analyze-db!
  "Perform in-depth analysis on the data for all Tables in a given `database`. This is dependent on what each database
  driver supports, but includes things like cardinality testing and table row counting. This also updates the
  `:last_analyzed` value for each affected Field. Subject to the `disable-auto-sync` setting; for an
  explicit user-requested analysis use [[analyze-db-explicit!]]."
  [database-id :- ::lib.schema.id/database]
  (let [database (driver.u/lib-database database-id)]
    (sync-util/sync-operation :analyze database (format "Analyze data for %s" (sync-util/name-for-logging database))
      (analyze-db!* database))))

(mu/defn analyze-db-explicit!
  "Like [[analyze-db!]], but for an explicit, user-requested sync (e.g. the Sync-now button): runs even
  when the `disable-auto-sync` setting is enabled."
  [database-id :- ::lib.schema.id/database]
  (let [database (driver.u/lib-database database-id)]
    (sync-util/explicit-sync-operation :analyze database (format "Analyze data for %s" (sync-util/name-for-logging database))
                                       (analyze-db!* database))))

(mu/defn analyze-internals-db!
  "Run only the Stage 1B zero-data-scan engine internals collection step for `database-id`, without firing any
  row-sampling fingerprint queries."
  [database-id :- ::lib.schema.id/database]
  (let [database (driver.u/lib-database database-id)]
    (sync-util/sync-operation :analyze database (format "Collect Stage 1B internals for %s" (sync-util/name-for-logging database))
      (sync-util/run-sync-operation "analyze-internals" database [(make-internals-step)]))))

(mu/defn analyze-internals-db-explicit!
  "Explicit user-requested Stage 1B zero-data-scan engine internals collection for `database-id`, running even when
  `disable-auto-sync` is enabled and executing zero row-sampling queries."
  [database-id :- ::lib.schema.id/database]
  (let [database (driver.u/lib-database database-id)]
    (sync-util/explicit-sync-operation :analyze database (format "Collect Stage 1B internals for %s" (sync-util/name-for-logging database))
                                       (sync-util/run-sync-operation "analyze-internals" database [(make-internals-step)]))))

(mu/defn refingerprint-db!
  "Refingerprint a subset of tables in a given `database`. This will re-fingerprint tables up to a threshold amount of
  [[fingerprint/max-refingerprint-field-count]]."
  [database-id :- ::lib.schema.id/database]
  (let [database (driver.u/lib-database database-id)]
    (sync-util/sync-operation :refingerprint database (format "Refingerprinting tables for %s" (sync-util/name-for-logging database))
      (let [log-fn (fn [step table]
                     (log/info (u/format-color 'blue "%s Analyzed %s" step (sync-util/name-for-logging table))))]
        (sync-util/run-sync-operation "refingerprint database"
                                      database
                                      [(sync-util/create-sync-step "refingerprinting fields"
                                                                   #(sync.fingerprint/refingerprint-fields-for-db! % log-fn)
                                                                   fingerprint-fields-summary)])))))
