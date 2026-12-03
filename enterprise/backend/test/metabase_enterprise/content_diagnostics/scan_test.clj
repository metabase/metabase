(ns ^:synchronized metabase-enterprise.content-diagnostics.scan-test
  "The scan pipeline runs the instance-wide `stale` checker, persists a snapshot, and supersedes
  prior findings; the `GET /stale` API lists the latest valid finding per entity, live
  permission-filtered and batch-hydrated."
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.content-diagnostics.api.common :as api.common]
   [metabase-enterprise.content-diagnostics.scan :as scan]
   [metabase-enterprise.content-diagnostics.settings :as cd.settings]
   [metabase-enterprise.content-diagnostics.task.scan :as task.scan]
   [metabase-enterprise.content-diagnostics.test-util :as cd.tu]
   [metabase.analytics-interface.core :as analytics]
   [metabase.analytics.prometheus :as prometheus]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.documents.prose-mirror :as prose-mirror]
   [metabase.permissions.core :as perms]
   [metabase.queries.schema :as queries.schema]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(use-fixtures :each cd.tu/with-authorized-reader!)

(defn- stale-instant
  "Comfortably past the staleness threshold, whatever its default — derived from the setting so a
  default change can't silently desync the fixture."
  []
  (t/minus (t/offset-date-time) (t/days (+ (cd.settings/content-diagnostics-stale-threshold-days) 30))))

(defn- fresh-instant []
  (t/offset-date-time))

(defn- scope-prefix
  "Unique per-test entity-name prefix, passed as `:query` so assertions only see rows the test
  seeded - the findings table is shared, so an unscoped list read can see sibling tests' rows."
  []
  (str "cd-" (mt/random-name)))

(defn- finding-for
  [rows entity-type entity-id]
  (m/find-first #(and (= entity-type (:entity_type %)) (= entity-id (:entity_id %))) rows))

(deftest scan-detects-stale-test
  (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
    (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
      (mt/with-temp [:model/Collection {coll-id :id} {}
                     ;; stale: last activity well past the threshold
                     :model/Card      {stale-card-1 :id} {:collection_id coll-id :last_used_at (stale-instant)}
                     :model/Card      {stale-card-2 :id} {:collection_id coll-id :last_used_at (stale-instant)}
                     :model/Card      {stale-card-3 :id} {:collection_id coll-id :last_used_at (stale-instant)}
                     :model/Dashboard {stale-dash-1 :id} {:collection_id coll-id :last_viewed_at (stale-instant)}
                     :model/Dashboard {stale-dash-2 :id} {:collection_id coll-id :last_viewed_at (stale-instant)}
                     :model/Document  {stale-doc :id} {:collection_id coll-id :last_viewed_at (stale-instant)}
                     ;; never-used arms: document never viewed (view_count 0; last_viewed_at is
                     ;; creation-stamped) / transform never ran — each + created before the cutoff
                     :model/Document  {never-viewed-doc :id} {:collection_id coll-id :created_at (stale-instant)}
                     ;; transforms live in the :transforms collection namespace, not regular collections —
                     ;; irrelevant to the instance-wide scan, so no collection at all
                     :model/Transform {never-ran-transform :id} {:created_at (stale-instant)}
                     ;; fresh: used just now (or, for the never-run transform, created just now) — must NOT be flagged
                     :model/Card      {fresh-card :id} {:collection_id coll-id :last_used_at (fresh-instant)}
                     :model/Dashboard {fresh-dash :id} {:collection_id coll-id :last_viewed_at (fresh-instant)}
                     :model/Document  {fresh-doc :id} {:collection_id coll-id :last_viewed_at (fresh-instant)}
                     :model/Transform {fresh-transform :id} {}]
        (scan/scan!)
        (let [stale-keys #{[:card stale-card-1] [:card stale-card-2] [:card stale-card-3]
                           [:dashboard stale-dash-1] [:dashboard stale-dash-2]
                           [:document stale-doc] [:document never-viewed-doc]
                           [:transform never-ran-transform]}
              fresh-keys #{[:card fresh-card] [:dashboard fresh-dash]
                           [:document fresh-doc] [:transform fresh-transform]}
              ;; recover this run's scan_id from a guaranteed-flagged temp entity — pins that the
              ;; persisted rows (not just scan!'s returned topline) carry the batch's scan_id
              scan-id    (t2/select-one-fn :scan_id :model/ContentDiagnosticsFinding
                                           :entity_type :card :entity_id stale-card-1
                                           :finding_type :stale)
              ;; :stale rows only - the same batch also carries the other checkers' findings (e.g. the
              ;; dashcardless fresh dashboard is legitimately imbalanced-empty)
              rows       (t2/select :model/ContentDiagnosticsFinding :scan_id scan-id :finding_type :stale)
              found-keys (set (map (juxt :entity_type :entity_id) rows))]
          (testing "the run persisted one scan_id batch of findings"
            (is (string? scan-id))
            (is (seq rows))
            ;; a different entity type flagged in the same run shares the scan_id — one unified batch
            (is (= scan-id (t2/select-one-fn :scan_id :model/ContentDiagnosticsFinding
                                             :entity_type :dashboard :entity_id stale-dash-1))))
          (testing "every stale temp entity produced a :stale finding; no fresh one did"
            (is (every? found-keys stale-keys))
            (is (empty? (set/intersection found-keys fresh-keys))))
          (testing "persisted findings carry finding_type + scope_collection_id + last_active_at + details"
            (let [row (finding-for rows :card stale-card-1)]
              (is (=? {:finding_type        :stale
                       ;; scope_collection_id is stamped at scan time from the entity's collection
                       :scope_collection_id coll-id
                       ;; threshold derived from the setting, not a literal — a default change must not desync
                       :details             {:threshold_days (cd.settings/content-diagnostics-stale-threshold-days)}
                       ;; last_active_at frozen from the card's last_used_at (top-level column, not in details)
                       :last_active_at      some?}
                      row))
              ;; details holds ONLY the threshold
              (is (= #{:threshold_days} (set (keys (:details row)))))))
          (testing "dashboard finding freezes last_active_at from last_viewed_at (per-entity-type alias)"
            (let [row (finding-for rows :dashboard stale-dash-1)]
              (is (some? (:last_active_at row)))))
          (testing "never-used document (never viewed, created before the cutoff) lands with nil last_active_at"
            (let [row (finding-for rows :document never-viewed-doc)]
              (is (some? row))
              (is (nil? (:last_active_at row)))))
          (testing "never-ran transform (created before the cutoff) lands with nil last_active_at"
            (let [row (finding-for rows :transform never-ran-transform)]
              (is (some? row))
              (is (nil? (:last_active_at row)))))
          (testing "denormalized columns (entity_name/created_at/creator_id/creator_name) are stamped at scan time"
            (let [row (finding-for rows :card stale-card-1)]
              (is (=? {:entity_name         some?
                       :entity_created_at   some?
                       :entity_creator_id   some?
                       :entity_creator_name some?}
                      row)))))))))

(deftest scan-stale-container-scoping-test
  (testing "stale candidates in ineligible containers are dropped; root-resident ones are kept"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
        (mt/with-temp
          [;; the stale query arms filter collection type but not is_sample - the content-diagnostics
           ;; container post-filter closes that gap
           :model/Collection {sample-coll :id} {:is_sample true}
           :model/Card {sample-card :id} {:collection_id sample-coll :last_used_at (stale-instant)}
           ;; root-resident stale card: the root is always an eligible container
           :model/Card {root-card :id}   {:last_used_at (stale-instant)}
           ;; transforms are container-exempt: they run regardless of their folder's state, so a
           ;; never-run transform in an ARCHIVED folder is still a stale finding
           :model/Collection {archived-folder :id} {:namespace "transforms" :archived true}
           :model/Transform {shelved-transform :id} {:collection_id archived-folder
                                                     :created_at    (stale-instant)}]
          (let [scan-id    (:scan_id (scan/scan!))
                stale-key? (t2/select-fn-set (juxt :entity_type :entity_id)
                                             :model/ContentDiagnosticsFinding
                                             :scan_id scan-id :finding_type :stale)]
            (is (not (contains? stale-key? [:card sample-card])))
            (is (contains? stale-key? [:card root-card]))
            (is (contains? stale-key? [:transform shelved-transform]))))))))

(deftest scan-excludes-document-internal-card-findings-test
  (testing "a card a document owns is never a card finding - whatever the checker - while its document is"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-temporary-setting-values [content-diagnostics-slow-card-threshold-seconds 10]
        (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
          (let [now       (t/offset-date-time)
                card-name (str (scope-prefix) " Revenue")]
            (mt/with-temp
              [:model/Collection {coll-id :id} {}
               ;; the standalone original: stale, slow (30s > 10s), and 0-row - it stays flagged
               :model/Card {original :id} {:collection_id coll-id :name card-name
                                           :last_used_at  (stale-instant)}
               :model/QueryExecution _ {:card_id original :started_at now :cache_hit false
                                        :parameterized false :running_time 30000 :result_rows 0}
               :model/Document {doc-id :id} {:collection_id  coll-id
                                             :creator_id     (mt/user->id :rasta)
                                             :content_type   prose-mirror/prose-mirror-content-type
                                             :last_viewed_at (stale-instant)}
               ;; the document's own copy - same name, same signals, but owned by the document
               :model/Card {doc-card :id} {:collection_id coll-id :name card-name
                                           :document_id   doc-id
                                           :last_used_at  (stale-instant)}
               :model/QueryExecution _ {:card_id doc-card :started_at now :cache_hit false
                                        :parameterized false :running_time 30000 :result_rows 0}]
              ;; the body can only be written once the copy has an id, and `collection_id` rides along
              ;; because the document's after-update syncs it onto every card the document owns
              (t2/update! :model/Document :id doc-id
                          {:collection_id coll-id
                           :document      {:type    "doc"
                                           :content [{:type "cardEmbed" :attrs {:id doc-card}}]}})
              (let [scan-id (:scan_id (scan/scan!))
                    rows    (t2/select :model/ContentDiagnosticsFinding :scan_id scan-id)
                    key?    (into #{} (map (juxt :entity_type :entity_id :finding_type)) rows)]
                (testing "no checker flags the document's copy"
                  (is (= #{} (into #{} (comp (filter #(and (= :card (:entity_type %))
                                                           (= doc-card (:entity_id %))))
                                             (map :finding_type))
                                   rows))))
                (testing "the original still is - ownership is the exclusion, not the signals"
                  (doseq [finding-type [:stale :slow :empty]]
                    (is (contains? key? [:card original finding-type])
                        (str "original missing its " finding-type " finding"))))
                (testing "neither card is duplicated - the copy leaves no dangling peer on the original"
                  (is (not (contains? key? [:card original :duplicate_name]))))
                (testing "the document roll-up survives, still naming the copy as its culprit"
                  (is (= [doc-card]
                         (->> rows
                              (m/find-first #(and (= :document (:entity_type %))
                                                  (= doc-id (:entity_id %))
                                                  (= :slow (:finding_type %))))
                              :details
                              :slow_entity_ids))))))))))))

(deftest scan-denormalizes-card-type-test
  (testing "scan! stamps each card finding's card_type column from report_card.type; non-card rows stay NULL"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
        (mt/with-temp [:model/Collection {coll-id :id} {}
                       :model/Card {question-id :id} {:collection_id coll-id :type :question
                                                      :last_used_at  (stale-instant)}
                       :model/Card {model-id :id}    {:collection_id coll-id :type :model
                                                      :last_used_at  (stale-instant)}
                       :model/Card {metric-id :id}   {:collection_id coll-id :type :metric
                                                      :last_used_at  (stale-instant)}
                       :model/Card {analysis-id :id} {:collection_id coll-id :type :product-analysis
                                                      :last_used_at  (stale-instant)}
                       :model/Dashboard {dash-id :id} {:collection_id coll-id :last_viewed_at (stale-instant)}]
          (let [card-id-by-type {:question question-id :model model-id
                                 :metric metric-id :product-analysis analysis-id}]
            (testing "the card fixtures cover every card type the app defines"
              ;; drives the per-type assertions below - a newly added card type fails here rather
              ;; than silently going uncovered
              (is (= queries.schema/card-types (set (keys card-id-by-type)))))
            (scan/scan!)
            (let [row-for (fn [etype eid]
                            (t2/select-one :model/ContentDiagnosticsFinding
                                           :entity_type etype :entity_id eid
                                           :finding_type :stale :invalidated_at nil))]
              (testing "each card finding stores its card's type verbatim"
                (doseq [[card-type card-id] card-id-by-type]
                  (is (= card-type (:card_type (row-for :card card-id)))
                      (str card-type " card finding should store its card_type"))))
              (testing "a non-card finding stores NULL card_type"
                (let [row (row-for :dashboard dash-id)]
                  (is (some? row))
                  (is (nil? (:card_type row))))))))))))

(deftest scan-denormalizes-collection-name-test
  (testing "scan stamps entity_collection_name from scope_collection_id (root rows get the site-locale root label)"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
        (let [prefix    (scope-prefix)
              coll-name (str prefix " Container")]
          (mt/with-temp [:model/Collection {coll-id :id} {:name coll-name}
                         ;; same name in one collection → duplicated findings with a collection parent
                         :model/Card {in-a :id} {:collection_id coll-id :name (str prefix " twin")}
                         :model/Card {in-b :id} {:collection_id coll-id :name (str prefix " twin")}
                         ;; same name at root → duplicated findings stamped with the root label
                         :model/Card {root-a :id} {:collection_id nil :name (str prefix " rootless")}
                         :model/Card {root-b :id} {:collection_id nil :name (str prefix " rootless")}
                         ;; two top-level SAME-NAMED collections in the transforms namespace → duplicated
                         ;; collection subjects at root (GDGT-2921 admits transforms-namespace collections
                         ;; as duplicated subjects); their root label must be "Transforms", not the default
                         :model/Collection {xf-a :id} {:name (str prefix " Pipeline") :namespace "transforms"}
                         :model/Collection {xf-b :id} {:name (str prefix " Pipeline") :namespace "transforms"}]
            (scan/scan!)
            (let [by-entity  (t2/select-fn->fn :entity_id :entity_collection_name
                                               :model/ContentDiagnosticsFinding
                                               :finding_type :duplicate_name
                                               :entity_type :card
                                               :entity_id [:in [in-a in-b root-a root-b]])
                  ;; queried separately (entity_type-scoped) so a collection id can't collide with a card
                  ;; id from a different sequence
                  by-xf-coll (t2/select-fn->fn :entity_id :entity_collection_name
                                               :model/ContentDiagnosticsFinding
                                               :finding_type :duplicate_name
                                               :entity_type :collection
                                               :entity_id [:in [xf-a xf-b]])]
              (is (= coll-name (get by-entity in-a)))
              (is (= coll-name (get by-entity in-b)))
              (is (= "Our analytics" (get by-entity root-a)))
              (is (= "Our analytics" (get by-entity root-b)))
              (is (= "Transforms" (get by-xf-coll xf-a)))
              (is (= "Transforms" (get by-xf-coll xf-b))))))))))

(deftest scan-soft-invalidates-superseded-findings-test
  (testing "a fresh scan supersedes prior findings it no longer produces — via soft invalidation, not delete"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
        (mt/with-temp [:model/Collection {coll-id :id} {}
                       :model/Card {resolved :id} {:collection_id coll-id :last_used_at (stale-instant)}
                       :model/Card {still :id}    {:collection_id coll-id :last_used_at (stale-instant)}]
          (scan/scan!)                                            ; scan 1: both stale
          (t2/update! :model/Card :id resolved {:last_used_at (fresh-instant)})  ; resolved is now fresh
          (scan/scan!)                                            ; scan 2: only `still` is stale
          (let [active (set (map :entity_id (t2/select :model/ContentDiagnosticsFinding
                                                       :entity_type :card
                                                       :entity_id [:in [resolved still]]
                                                       :invalidated_at nil)))]
            (testing "the re-flagged card stays active; the resolved one does not"
              (is (contains? active still))
              (is (not (contains? active resolved))))
            (testing "the resolved card's prior finding is soft-invalidated (kept + timestamped), not deleted"
              (let [rows (t2/select :model/ContentDiagnosticsFinding :entity_type :card :entity_id resolved)]
                (is (seq rows))                                     ; not hard-deleted — history retained
                (is (every? :invalidated_at rows))))))))))

(defn- scan-task-history
  "The `content-diagnostics-scan` TaskHistory rows, oldest first."
  []
  (t2/select [:model/TaskHistory :status :task_details]
             :task "content-diagnostics-scan"
             {:order-by [[:id :asc]]}))

(deftest scan-job-gated-on-premium-feature-test
  (let [scans (atom 0)]
    (mt/with-dynamic-fn-redefs [scan/scan! (fn []
                                             (swap! scans inc)
                                             {:scan_id "scan-job-test-scan" :finding_count 0 :duration_ms 0})]
      (testing "the scheduled job body no-ops without the :content-diagnostics feature, recording the skip"
        (mt/with-model-cleanup [:model/TaskHistory]
          (mt/with-premium-features #{}
            (#'task.scan/scan-when-enabled!)
            (is (zero? @scans))
            (is (=? [{:status       :success
                      :task_details {:skipped-reason "content-diagnostics-disabled"
                                     :run-method     "cron"}}]
                    (scan-task-history))))))
      (testing "the scheduled job body scans when the feature is present, recording the scan id"
        (mt/with-model-cleanup [:model/TaskHistory]
          (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
            (#'task.scan/scan-when-enabled!)
            (is (= 1 @scans))
            (is (= [{:status       :success
                     :task_details {:scan-id    "scan-job-test-scan"
                                    :run-method "cron"}}]
                   (map #(into {} %) (scan-task-history))))))))))

(deftest scan-job-failure-recorded-in-task-history-test
  (testing "a scan that throws still fails the job, and its task_history row records the exception"
    (mt/with-model-cleanup [:model/TaskHistory]
      (mt/with-dynamic-fn-redefs [scan/scan! (fn [] (throw (ex-info "scan blew up" {})))]
        (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"scan blew up"
                                (#'task.scan/scan-when-enabled!)))
          (is (=? [{:status       :failed
                    :task_details {:status  "failed"
                                   :message "scan blew up"}}]
                  (scan-task-history))))))))

;;; ------------------------------------------------ Upgrade backfill -----------------------------------------

(defn- backfill-scans!
  "Run the scan job's body for the backfill trigger under `features`, returning how many times it scanned."
  [features]
  (let [scans (atom 0)]
    (mt/with-dynamic-fn-redefs [scan/scan! (fn []
                                             (swap! scans inc)
                                             {:scan_id "backfill-test-scan" :finding_count 0 :duration_ms 0})]
      (mt/with-premium-features features
        (#'task.scan/scan-for-trigger! @#'task.scan/backfill-trigger-key)))
    @scans))

(defn- never-scanned?
  "Precondition for the backfill tests: the shared app DB holds no scan history and no findings."
  []
  (and (empty? (scan-task-history))
       (not (t2/exists? :model/ContentDiagnosticsFinding))))

(deftest backfill-scans-a-never-scanned-licensed-instance-test
  (mt/with-model-cleanup [:model/TaskHistory]
    (is (never-scanned?))
    (testing "scans once, recording the run under the scan's task name with its run method"
      (is (= 1 (backfill-scans! #{:content-diagnostics :advanced-permissions})))
      (is (= [{:status       :success
               :task_details {:scan-id    "backfill-test-scan"
                              :run-method "upgrade-backfill"}}]
             (map #(into {} %) (scan-task-history)))))
    (testing "its own row suppresses a second backfill, so an all-clean instance doesn't re-scan every boot"
      (is (zero? (backfill-scans! #{:content-diagnostics :advanced-permissions})))
      (is (= 1 (count (scan-task-history)))))))

(deftest backfill-skips-without-the-feature-test
  (mt/with-model-cleanup [:model/TaskHistory]
    (is (never-scanned?))
    (is (zero? (backfill-scans! #{})))
    (testing "a skip decision writes no task_history row"
      (is (empty? (scan-task-history))))))

(deftest backfill-skips-when-findings-exist-test
  (doseq [[desc invalidated-at] {"an active finding"         nil
                                 "only invalidated findings" (t/instant)}]
    (testing desc
      (mt/with-model-cleanup [:model/TaskHistory :model/ContentDiagnosticsFinding]
        (mt/with-temp [:model/Card {card-id :id} {}]
          (is (never-scanned?))
          (cd.tu/insert-finding! "old-scan" card-id invalidated-at)
          (is (zero? (backfill-scans! #{:content-diagnostics :advanced-permissions})))
          (is (empty? (scan-task-history))))))))

(deftest backfill-skips-after-a-real-scan-test
  (testing "a completed scheduled scan suppresses the backfill"
    (mt/with-model-cleanup [:model/TaskHistory]
      (is (never-scanned?))
      (mt/with-dynamic-fn-redefs [scan/scan! (constantly {:scan_id "cron-scan" :finding_count 0 :duration_ms 0})]
        (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
          (#'task.scan/scan-for-trigger! @#'task.scan/scan-trigger-key)))
      (is (=? [{:task_details {:run-method "cron"}}]
              (scan-task-history)))
      (is (zero? (backfill-scans! #{:content-diagnostics :advanced-permissions})))
      (is (= 1 (count (scan-task-history))))))
  (testing "an in-flight scan suppresses the backfill"
    (mt/with-model-cleanup [:model/TaskHistory]
      (is (never-scanned?))
      (t2/insert! :model/TaskHistory {:task       "content-diagnostics-scan"
                                      :status     :started
                                      :started_at (t/instant)})
      (is (zero? (backfill-scans! #{:content-diagnostics :advanced-permissions})))
      (is (= 1 (count (scan-task-history)))))))

(deftest backfill-ignores-feature-skipped-firings-test
  (testing "a scheduled firing skipped for the missing feature is not a prior scan"
    (mt/with-model-cleanup [:model/TaskHistory]
      (is (never-scanned?))
      (mt/with-premium-features #{}
        (#'task.scan/scan-when-enabled!))
      (is (=? [{:task_details {:skipped-reason "content-diagnostics-disabled"}}]
              (scan-task-history)))
      (is (= 1 (backfill-scans! #{:content-diagnostics :advanced-permissions}))))))

(deftest backfill-trigger-leaves-the-scheduled-scan-alone-test
  (testing "the backfill is a second trigger on the scan job, and re-initializing as nodes boot keeps the daily one"
    (mt/with-temp-scheduler!
      (task/init! ::task.scan/ContentDiagnosticsScan)
      (task/init! ::task.scan/ContentDiagnosticsScan)
      (let [scan-jobs (filter #(re-find #"content-diagnostics-scan" (:key %))
                              (mt/scheduler-current-tasks))]
        (is (= ["metabase.task.content-diagnostics-scan.job"]
               (map :key scan-jobs)))
        (is (=? [{:key "metabase.task.content-diagnostics-scan-backfill.trigger"}
                 {:key           "metabase.task.content-diagnostics-scan.trigger"
                  :cron-schedule "0 0 4 * * ? *"}]
                (sort-by :key (:triggers (first scan-jobs))))))))
  (testing "a node booting while the backfill is pending pushes it back, so it fires after the last boot"
    (mt/with-temp-scheduler!
      ;; the backfill is the scan job's one trigger without a cron `:schedule`
      (let [backfill-start #(:start-time (m/find-first (comp nil? :schedule)
                                                       (:triggers (task/job-info task.scan/scan-job-key))))]
        (task/init! ::task.scan/ContentDiagnosticsScan)
        (let [first-start (backfill-start)]
          (with-redefs [task.scan/backfill-startup-delay-seconds 3600]
            (task/init! ::task.scan/ContentDiagnosticsScan))
          (is (pos? (compare (backfill-start) first-start))))))))

(deftest api-latest-per-entity-and-hydration-test
  (testing "GET /stale returns the latest valid finding per entity, batch-hydrated"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
          (mt/with-temp [:model/Collection {coll-id :id} {}
                         :model/Card {card-id :id} {:collection_id coll-id
                                                    :name          "Quarterly Revenue"
                                                    :creator_id    (mt/user->id :rasta)}]
            ;; rasta reads this collection → the visibility filter scopes `total` to this card's findings
            (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
            (let [prefix     (scope-prefix)
                  card-name  (str prefix " Quarterly Revenue")
                  insert     (fn [scan threshold]
                               (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                                {:scan_id             scan
                                                                 :entity_type         :card
                                                                 :entity_id           card-id
                                                                 :finding_type        :stale
                                                                 :last_active_at      (t/offset-date-time 2025 9 1)
                                                                 :entity_name         card-name
                                                                 :entity_creator_id   (mt/user->id :rasta)
                                                                 :entity_creator_name "Rasta Toucan"
                                                                 :details             {:threshold_days threshold}})))
                  old-id     (insert "scan-old" 30)
                  new-id     (insert "scan-new" 90)
                  fetch      #(mt/user-http-request :rasta :get 200 "ee/content-diagnostics/stale"
                                                    :query prefix)
                  fetched-ids (fn [resp] (set (map :id (:data resp))))]
              ;; membership assertions (robust to other rows / pagination), not absolute page counts
              (testing "the latest finding is returned, the superseded older one is not - and `total` counts only the latest"
                (let [resp (fetch)
                      ids  (fetched-ids resp)]
                  (is (contains? ids new-id))
                  (is (not (contains? ids old-id)))
                  ;; total must exclude the older row even though it is stale=false: it isn't MAX(id) for the entity
                  (is (= 1 (:total resp)))))
              (testing "the returned finding has flat identity + a nested typed details (collection, description, owner, creator)"
                (let [row (first (filter #(= new-id (:id %)) (:data (fetch))))]
                  (testing "entity_display_name read from the denormalized entity_name"
                    (is (= card-name (:entity_display_name row))))
                  (testing "collection breadcrumb still live-hydrated (not denormalized)"
                    (is (= coll-id (get-in row [:details :collection :id]))))
                  (testing "threshold_days stays in details; last_active_at is hoisted to a top-level property"
                    (is (= 90 (get-in row [:details :threshold_days])))
                    (is (some? (:last_active_at row)))
                    (is (not (contains? (:details row) :last_active_at))))
                  (testing "creator read from the denormalized columns (id + common_name, no live hydrate)"
                    (is (=? {:id   (mt/user->id :rasta)
                             :name "Rasta Toucan"
                             :type "user"}
                            (get-in row [:details :creator]))))
                  (testing "card has no owner column → owner is null"
                    (is (nil? (get-in row [:details :owner]))))))
              (testing "invalidating the latest hides the entity AND drops it from total; older row does NOT resurface"
                (t2/update! :model/ContentDiagnosticsFinding :id new-id {:invalidated_at (t/offset-date-time)})
                (let [resp (fetch)
                      ids  (fetched-ids resp)]
                  (is (not (contains? ids new-id)))
                  (is (not (contains? ids old-id)))
                  ;; total excludes the invalidated latest, and does not fall back to the older row
                  (is (= 0 (:total resp))))))))))))

(deftest api-stale-card-with-legacy-metadata-test
  (testing "GET /stale checks Card write permissions without reading legacy result metadata"
    (mt/with-premium-features #{:content-diagnostics}
      (let [prefix (scope-prefix)]
        (mt/with-temp [:model/Card {card-id :id} {}
                       :model/ContentDiagnosticsFinding {finding-id :id}
                       {:scan_id      "legacy-metadata"
                        :entity_type  :card
                        :entity_id    card-id
                        :entity_name  prefix
                        :finding_type :stale
                        :details      {}}]
          (let [original-metadata (:result_metadata (t2/query-one {:select [:result_metadata]
                                                                   :from   [(t2/table-name :model/Card)]
                                                                   :where  [:= :id card-id]}))]
            ;; Bypass Card's write transforms to reproduce stored metadata from older versions.
            (t2/query {:update (t2/table-name :model/Card)
                       :set    {:result_metadata (json/encode [{:name           "legacy_field"
                                                                :display_name   "Legacy Field"
                                                                :base_type      "type/Integer"
                                                                :effective_type "type/Integer"
                                                                :field_ref      ["field" 1 nil]
                                                                :table_id       1}])}
                       :where  [:= :id card-id]})
            (try
              (let [rows (:data (mt/user-http-request :crowberto :get 200
                                                      "ee/content-diagnostics/stale" :query prefix))]
                (is (=? {:id         finding-id
                         :entity_id  card-id
                         :can_write_entity true}
                        (some #(when (= finding-id (:id %)) %) rows))))
              (finally
                (t2/query {:update (t2/table-name :model/Card)
                           :set    {:result_metadata original-metadata}
                           :where  [:= :id card-id]})))))))))

(deftest api-stale-card-write-permissions-are-batched-test
  (testing "GET /stale does not fetch each Card to resolve its parent Document for write permissions"
    (mt/with-premium-features #{:content-diagnostics}
      (let [prefix      (scope-prefix)
            finding     (fn [card-id]
                          {:scan_id      "batched-card-permissions"
                           :entity_type  :card
                           :entity_id    card-id
                           :entity_name  prefix
                           :finding_type :stale
                           :details      {}})
            fetch       #(mt/user-http-request :crowberto :get 200 "ee/content-diagnostics/stale" :query prefix)
            count-fetch (fn []
                          (t2/with-call-count [call-count]
                            (fetch)
                            (call-count)))]
        (mt/with-temp [:model/Collection {coll-id :id} {}
                       :model/Card {first-card-id :id} {:collection_id coll-id}
                       :model/ContentDiagnosticsFinding {first-finding-id :id} (finding first-card-id)]
          (fetch) ; warm one-time request setup outside the measured window
          (let [one-card-calls (count-fetch)]
            (mt/with-temp [:model/Card {second-card-id :id} {:collection_id coll-id}
                           :model/ContentDiagnosticsFinding {second-finding-id :id} (finding second-card-id)]
              (is (= #{first-finding-id second-finding-id}
                     (set (map :id (:data (fetch))))))
              (is (= one-card-calls (count-fetch))))))))))

(deftest api-include-personal-collections-test
  (testing "GET /stale excludes personal-collection findings by default; includes them with the param"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
          ;; rasta's permanent personal collection - never with-temp (a personal collection can't be deleted)
          (let [pers-id (:id (collection/user->personal-collection (mt/user->id :rasta)))]
            (mt/with-temp [:model/Collection {reg-id :id}     {}
                           :model/Card       {reg-card :id}   {:collection_id reg-id}
                           :model/Card       {pers-card :id}  {:collection_id pers-id}]
              ;; rasta can read the regular collection; their own personal collection is always self-visible
              (perms/grant-collection-read-permissions! (perms/all-users-group) reg-id)
              (let [prefix     (scope-prefix)
                    insert     (fn [card]
                                 (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                                  {:scan_id      "p-scan"
                                                                   :entity_type  :card
                                                                   :entity_id    card
                                                                   :entity_name  (str prefix "-" card)
                                                                   :finding_type :stale
                                                                   :details      {}})))
                    reg-fid    (insert reg-card)
                    pers-fid   (insert pers-card)
                    fetch      (fn [& kvs] (apply mt/user-http-request :rasta :get 200
                                                  "ee/content-diagnostics/stale" :query prefix kvs))
                    fetched-ids (fn [resp] (set (map :id (:data resp))))]
                (testing "default (param omitted) → personal-collection finding excluded, regular one returned"
                  (let [resp (fetch)]
                    (is (contains? (fetched-ids resp) reg-fid))
                    (is (not (contains? (fetched-ids resp) pers-fid)))
                    ;; total honors the live filter - only the regular finding counts
                    (is (= 1 (:total resp)))))
                (testing "include-personal-collections=false → identical to default"
                  (let [ids (fetched-ids (fetch :include-personal-collections false))]
                    (is (contains? ids reg-fid))
                    (is (not (contains? ids pers-fid)))))
                (testing "include-personal-collections=true → both returned, total counts both"
                  (let [resp (fetch :include-personal-collections true)]
                    (is (contains? (fetched-ids resp) reg-fid))
                    (is (contains? (fetched-ids resp) pers-fid))
                    (is (= 2 (:total resp)))))
                (testing "exclusion is live: moving the card out of the personal collection re-surfaces it"
                  (t2/update! :model/Card :id pers-card {:collection_id reg-id})
                  (let [ids (fetched-ids (fetch))]                  ; default (exclude personal)
                    (is (contains? ids pers-fid))))))))))))        ; now in a regular collection → returned

(deftest api-personal-collection-exclusion-spans-descendants-test
  (testing "the personal-collection exclusion reaches nested descendants, and nothing outside them"
    ;; The exclusion is a non-correlated subquery that matches the first segment of `location` against the
    ;; personal roots, so depth and over-matching are the two ways it could go wrong: a card two levels
    ;; under a personal collection must still be excluded, and one at the same depth under a regular
    ;; collection must not be. NB this pins semantic equivalence with the old LIKE-based matcher, which
    ;; also handled any depth - the bind-parameter blowup the rewrite actually fixes is pinned by
    ;; `personal-collection-exclusion-binds-a-constant-param-count-test` below.
    (mt/with-premium-features #{:content-diagnostics}
      (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
        (let [pers-id (:id (collection/user->personal-collection (mt/user->id :rasta)))]
          (mt/with-temp [:model/Collection {p-sub :id}    {:location (str "/" pers-id "/")}
                         :model/Collection {p-subsub :id} {:location (str "/" pers-id "/" p-sub "/")}
                         :model/Collection {reg :id}      {}
                         :model/Collection {reg-sub :id}  {:location (str "/" reg "/")}
                         :model/Card {deep-personal :id}  {:collection_id p-subsub}
                         :model/Card {deep-regular :id}   {:collection_id reg-sub}
                         :model/Card {root-resident :id}  {:collection_id nil}]
            (let [prefix  (scope-prefix)
                  insert! (fn [card] (t2/insert! :model/ContentDiagnosticsFinding
                                                 {:scan_id "pd" :entity_type :card :entity_id card
                                                  :entity_name (str prefix "-" card)
                                                  :finding_type :stale :details {}}))
                  listed  (fn [& kvs] (into #{} (map :entity_id)
                                            (:data (apply mt/user-http-request :crowberto :get 200
                                                          "ee/content-diagnostics/stale" :query prefix kvs))))]
              (run! insert! [deep-personal deep-regular root-resident])
              (testing "default: the personal descendant two levels down is excluded, while a same-depth
                        regular descendant and a root-resident card are kept"
                (is (= #{deep-regular root-resident} (listed))))
              (testing "include-personal-collections=true → the deep personal card comes back"
                (is (= #{deep-personal deep-regular root-resident}
                       (listed :include-personal-collections true)))))))))))

(deftest personal-collection-exclusion-binds-a-constant-param-count-test
  (testing "the personal-collection exclusion inlines no collection ids, so its bind-parameter count cannot
            grow with the number of personal collections"
    ;; The defect behind the subquery rewrite was 5N inlined bind parameters crossing Postgres's 65,535
    ;; limit at roughly 13k personal collections. That is not reproducible in CI, so pin the property that
    ;; makes it impossible instead: the clause is data-independent. A reintroduced id set would grow these
    ;; params and fail here, which `api-personal-collection-exclusion-spans-descendants-test` cannot do -
    ;; the old LIKE matcher handled any depth too, so that test is a semantic-equivalence guard only.
    (let [params   #(rest (mdb/compile {:select [:*]
                                        :from   [(t2/table-name :model/ContentDiagnosticsFinding)]
                                        :where  (api.common/exclude-personal-collections-clause true)}))
          baseline (params)]
      (mt/with-temp [:model/User {user-id :id} {}]
        (collection/user->personal-collection user-id)
        (is (= baseline (params)))))))

(deftest api-paginates-test
  (testing "GET /stale honors limit/offset and reports the full valid total"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
          ;; real cards in a real collection - the read layer permission-filters against live entities
          (mt/with-temp [:model/Collection {coll-id :id} {}
                         :model/Card {c1 :id} {:collection_id coll-id}
                         :model/Card {c2 :id} {:collection_id coll-id}
                         :model/Card {c3 :id} {:collection_id coll-id}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
            (let [prefix (scope-prefix)]
              (doseq [cid [c1 c2 c3]]
                (t2/insert! :model/ContentDiagnosticsFinding
                            {:scan_id "p" :entity_type :card :entity_id cid
                             :entity_name (str prefix "-" cid)
                             :finding_type :stale :details {}}))
              (let [page (fn [limit offset]
                           (mt/user-http-request :rasta :get 200 "ee/content-diagnostics/stale"
                                                 :query prefix :limit limit :offset offset))]
                (testing "limit caps the page; total reflects the full valid set; limit/offset echoed back"
                  (let [r (page 2 0)]
                    (is (= 2 (count (:data r))))
                    (is (= 3 (:total r)))
                    (is (= 2 (:limit r)))
                    (is (= 0 (:offset r)))))
                (testing "offset advances to the remainder"
                  (is (= 1 (count (:data (page 2 2))))))))))))))

(deftest api-permission-filtered-test
  (testing "GET /stale returns only findings whose entity the current user can read"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
          (mt/with-temp [:model/Collection {readable :id}   {}
                         :model/Collection {unreadable :id} {}
                         :model/Card {r-card :id} {:collection_id readable}
                         :model/Card {u-card :id} {:collection_id unreadable}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) readable)
            (let [insert  (fn [card]
                            (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                             {:scan_id      "perm"
                                                              :entity_type  :card
                                                              :entity_id    card
                                                              :finding_type :stale
                                                              :details      {}})))
                  r-fid   (insert r-card)
                  u-fid   (insert u-card)
                  ids-for (fn [user] (set (map :id (:data (mt/user-http-request
                                                           user :get 200 "ee/content-diagnostics/stale")))))]
              (testing "non-admin sees only the finding in the readable collection"
                (let [ids (ids-for :rasta)]
                  (is (contains? ids r-fid))
                  (is (not (contains? ids u-fid)))))
              (testing "superuser sees findings in every collection"
                (let [ids (ids-for :crowberto)]
                  (is (contains? ids r-fid))
                  (is (contains? ids u-fid)))))))))))

(deftest api-sort-test
  (testing "GET /stale honors sort-column + sort-direction (native columns only)"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
          (mt/with-temp [:model/Collection {coll-id :id} {}
                         :model/Card {card-id :id} {:collection_id coll-id}
                         :model/Dashboard {dash-id :id} {:collection_id coll-id}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
            ;; card flagged later than the dashboard → detected-at order ≠ entity-type order (each isolable)
            (let [prefix   (scope-prefix)
                  card-fid (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                            {:scan_id "s" :entity_type :card :entity_id card-id
                                                             :entity_name (str prefix "-" card-id)
                                                             :entity_kind :question
                                                             :finding_type :stale :details {}
                                                             :detected_at (t/offset-date-time 2025 6 1)}))
                  dash-fid (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                            {:scan_id "s" :entity_type :dashboard :entity_id dash-id
                                                             :entity_name (str prefix "-" dash-id)
                                                             :entity_kind :dashboard
                                                             :finding_type :stale :details {}
                                                             :detected_at (t/offset-date-time 2025 1 1)}))
                  order    (fn [& kvs] (mapv :id (:data (apply mt/user-http-request :rasta :get 200
                                                               "ee/content-diagnostics/stale"
                                                               :query prefix kvs))))]
              (testing "sort-column=entity-type - flat kind lexical: dashboard < question"
                (is (= [dash-fid card-fid] (order :sort-column "entity-type" :sort-direction "asc")))
                (is (= [card-fid dash-fid] (order :sort-column "entity-type" :sort-direction "desc"))))
              (testing "sort-column=detected-at - dashboard (Jan) before card (Jun)"
                (is (= [dash-fid card-fid] (order :sort-column "detected-at" :sort-direction "asc")))
                (is (= [card-fid dash-fid] (order :sort-column "detected-at" :sort-direction "desc"))))
              (testing "default sort = detected-at asc"
                (is (= [dash-fid card-fid] (order)))))))))))

(deftest api-sort-by-flat-entity-type-test
  (testing "GET /stale sort-column=entity-type orders card sub-kinds as peers (dashboard < model < question)"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
          (mt/with-temp [:model/Collection {coll-id :id} {}
                         :model/Card {question-id :id} {:collection_id coll-id}
                         :model/Card {model-id :id}    {:collection_id coll-id}
                         :model/Dashboard {dash-id :id} {:collection_id coll-id}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
            (let [prefix (scope-prefix)
                  insert (fn [row]
                           (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                            (merge {:scan_id "s" :finding_type :stale
                                                                    :details {}}
                                                                   row))))
                  ;; ids inserted in an order that differs from the expected sort, to isolate the column
                  question-fid (insert {:entity_type :card :entity_id question-id :card_type :question
                                        :entity_kind :question :entity_name (str prefix " q")})
                  dash-fid     (insert {:entity_type :dashboard :entity_id dash-id
                                        :entity_kind :dashboard :entity_name (str prefix " d")})
                  model-fid    (insert {:entity_type :card :entity_id model-id :card_type :model
                                        :entity_kind :model :entity_name (str prefix " m")})
                  order (fn [& kvs] (mapv :id (:data (apply mt/user-http-request :rasta :get 200
                                                            "ee/content-diagnostics/stale"
                                                            :query prefix kvs))))]
              (is (= [dash-fid model-fid question-fid]
                     (order :sort-column "entity-type" :sort-direction "asc")))
              (is (= [question-fid model-fid dash-fid]
                     (order :sort-column "entity-type" :sort-direction "desc"))))))))))

(deftest api-sort-by-entity-attrs-test
  (testing "GET /stale sorts by denormalized entity columns (name / created-at / created-by / last-active-at)"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
          (mt/with-temp [:model/Collection {coll-id :id} {}
                         :model/Card {card-a :id} {:collection_id coll-id}
                         :model/Card {card-b :id} {:collection_id coll-id}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
            ;; each attr orders A,B differently so the column under test is isolated
            ;; creator NAME order (Amy < Zoe) is the inverse of creator ID order (5 < 10) → isolates name-sort
            (let [prefix (scope-prefix)
                  insert (fn [row]
                           (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                            (merge {:scan_id      "s"
                                                                    :entity_type  :card
                                                                    :finding_type :stale
                                                                    :details      {}}
                                                                   row))))
                  ;; lowercase-first "alpha" (vs capitalized "Beta") pins CASE-INSENSITIVE ordering: a
                  ;; bytewise sort would put "Beta" (B = 0x42) before "alpha" (a = 0x61), the opposite of
                  ;; the asserted order
                  a-fid  (insert {:entity_id           card-a
                                  :entity_name         (str prefix " alpha")
                                  :entity_created_at   (t/offset-date-time 2025 1 1)
                                  :entity_creator_id   10
                                  :entity_creator_name "amy"
                                  :last_active_at      (t/offset-date-time 2025 6 1)})
                  b-fid  (insert {:entity_id           card-b
                                  :entity_name         (str prefix " Beta")
                                  :entity_created_at   (t/offset-date-time 2025 6 1)
                                  :entity_creator_id   5
                                  :entity_creator_name "Zoe"
                                  :last_active_at      (t/offset-date-time 2025 1 1)})
                  order  (fn [& kvs] (mapv :id (:data (apply mt/user-http-request :rasta :get 200
                                                             "ee/content-diagnostics/stale"
                                                             :query prefix kvs))))]
              (testing "name - alpha < Beta, case-insensitive"
                (is (= [a-fid b-fid] (order :sort-column "name" :sort-direction "asc")))
                (is (= [b-fid a-fid] (order :sort-column "name" :sort-direction "desc"))))
              (testing "created-at - Jan before Jun"
                (is (= [a-fid b-fid] (order :sort-column "created-at" :sort-direction "asc"))))
              (testing "created-by - amy < Zoe, case-insensitive (a bytewise sort puts Zoe first),
                        independent of the 10-vs-5 id order"
                (is (= [a-fid b-fid] (order :sort-column "created-by" :sort-direction "asc")))
                (is (= [b-fid a-fid] (order :sort-column "created-by" :sort-direction "desc"))))
              (testing "last-active-at - Jan before Jun"
                (is (= [b-fid a-fid] (order :sort-column "last-active-at" :sort-direction "asc")))))))))))

(deftest api-sort-by-collection-name-test
  (testing "GET /stale sorts by the denormalized entity_collection_name"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
          (mt/with-temp [:model/Collection {coll-id :id} {}
                         :model/Card {card-a :id} {:collection_id coll-id}
                         :model/Card {card-b :id} {:collection_id coll-id}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
            (let [prefix (scope-prefix)
                  insert (fn [row]
                           (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                            (merge {:scan_id "s" :entity_type :card
                                                                    :finding_type :stale :details {}}
                                                                   row))))
                  ;; collection order (alpha < Beta) inverts entity-name order so the column under test is
                  ;; isolated. Lowercase-first fixture pins CASE-INSENSITIVE ordering: a bytewise
                  ;; sort would put "Beta" (B = 0x42) before "alpha" (a = 0x61).
                  a-fid  (insert {:entity_id card-b
                                  :entity_name (str prefix " b")
                                  :entity_collection_name "alpha collection"})
                  b-fid  (insert {:entity_id card-a
                                  :entity_name (str prefix " a")
                                  :entity_collection_name "Beta Collection"})
                  order  (fn [& kvs] (mapv :id (:data (apply mt/user-http-request :rasta :get 200
                                                             "ee/content-diagnostics/stale"
                                                             :query prefix kvs))))]
              (is (= [a-fid b-fid] (order :sort-column "collection-name" :sort-direction "asc")))
              (is (= [b-fid a-fid] (order :sort-column "collection-name"
                                          :sort-direction "desc"))))))))))

(deftest api-entity-types-filter-test
  (testing "GET /stale filters by entity-types (repeatable; omitted = all)"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions :transforms-basic :hosting}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
          (mt/with-temp [:model/Collection {coll-id :id} {}
                         ;; transforms only go in the :transforms collection namespace
                         :model/Collection {tcoll-id :id} {:namespace "transforms"}
                         :model/Card {card-id :id} {:collection_id coll-id}
                         :model/Dashboard {dash-id :id} {:collection_id coll-id}
                         :model/Document {doc-id :id} {:collection_id coll-id}
                         :model/Transform {transform-id :id} {:collection_id tcoll-id}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
            (perms/grant-collection-read-permissions! (perms/all-users-group) tcoll-id)
            (let [prefix        (scope-prefix)
                  insert        (fn [etype eid]
                                  (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                                   {:scan_id "e" :entity_type etype :entity_id eid
                                                                    :entity_name (str prefix "-" eid)
                                                                    :entity_kind etype
                                                                    :finding_type :stale :details {}})))
                  card-fid      (insert :card card-id)
                  dash-fid      (insert :dashboard dash-id)
                  doc-fid       (insert :document doc-id)
                  transform-fid (insert :transform transform-id)
                  ids           (fn [& kvs] (set (map :id (:data (apply mt/user-http-request :rasta :get 200
                                                                        "ee/content-diagnostics/stale"
                                                                        :query prefix kvs)))))]
              (testing "omitted → all entity types"
                (is (= #{card-fid dash-fid doc-fid transform-fid} (ids))))
              (testing "single value → only that type"
                (is (= #{card-fid} (ids :entity-types "card")))
                (is (= #{dash-fid} (ids :entity-types "dashboard")))
                ;; also exercises document hydration (no description column → returned description: nil)
                (is (= #{doc-fid} (ids :entity-types "document")))
                (is (= #{transform-fid} (ids :entity-types "transform"))))
              (testing "multiple values → union of the given types"
                (is (= #{card-fid dash-fid} (ids :entity-types ["card" "dashboard"])))))))))))

(deftest api-card-type-test
  (testing "GET /stale serves each card finding's stored card_type as a top-level field - card findings only"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions :transforms-basic :hosting}
      (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
        (mt/with-temp [:model/Collection {coll-id :id} {}
                       ;; transforms only go in the :transforms collection namespace
                       :model/Collection {tcoll-id :id} {:namespace "transforms"}
                       :model/Card {question-id :id} {:collection_id coll-id :type :question}
                       :model/Card {model-id :id}    {:collection_id coll-id :type :model}
                       :model/Card {metric-id :id}   {:collection_id coll-id :type :metric}
                       :model/Card {analysis-id :id} {:collection_id coll-id :type :product-analysis}
                       :model/Dashboard {dash-id :id} {:collection_id coll-id}
                       :model/Document {doc-id :id} {:collection_id coll-id}
                       :model/Transform {xform-id :id} {:collection_id tcoll-id}]
          (let [prefix          (scope-prefix)
                card-id-by-type {:question question-id :model model-id
                                 :metric metric-id :product-analysis analysis-id}
                insert!         (fn [etype eid & [card-type]]
                                  (t2/insert! :model/ContentDiagnosticsFinding
                                              {:scan_id      "ct"
                                               :entity_type  etype
                                               :entity_id    eid
                                               :entity_name  (str prefix "-" (name etype) "-" eid)
                                               :finding_type :stale
                                               ;; what scan-time denormalization stamps (nil for non-cards)
                                               :card_type    card-type
                                               :details      {}}))]
            (testing "the card fixtures cover every card type the app defines"
              ;; drives the per-type assertions below - a newly added card type fails here rather
              ;; than silently going uncovered
              (is (= queries.schema/card-types (set (keys card-id-by-type)))))
            (doseq [[card-type card-id] card-id-by-type]
              (insert! :card card-id card-type))
            (doseq [[etype eid] [[:dashboard dash-id] [:document doc-id] [:transform xform-id]]]
              (insert! etype eid))
            (let [by-id (into {} (map (juxt (juxt :entity_type :entity_id) identity))
                              (:data (mt/user-http-request :crowberto :get 200
                                                           "ee/content-diagnostics/stale" :query prefix)))]
              (testing "every card type is served verbatim; entity_type stays \"card\""
                (doseq [[card-type card-id] card-id-by-type]
                  (is (=? {:entity_type "card" :card_type (name card-type)} (by-id ["card" card-id]))
                      (str card-type " finding should carry its card_type"))))
              (testing "dashboard/document/transform findings carry no card_type key at all"
                (doseq [k [["dashboard" dash-id] ["document" doc-id] ["transform" xform-id]]]
                  (let [finding (get by-id k)]
                    (is (some? finding) (str k " should be served"))
                    (is (not (contains? finding :card_type)))))))))))))

(deftest api-entity-types-card-sub-kinds-test
  (testing "GET /stale entity-types takes the card sub-kinds as peers of the other entity types"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
        (mt/with-temp [:model/Collection {coll-id :id} {}
                       :model/Card {question-id :id} {:collection_id coll-id :type :question}
                       :model/Card {model-id :id}    {:collection_id coll-id :type :model}
                       :model/Card {metric-id :id}   {:collection_id coll-id :type :metric}
                       ;; stands in for a pre-migration finding row (NULL card_type)
                       :model/Card {legacy-id :id}   {:collection_id coll-id :type :question}
                       :model/Dashboard {dash-id :id} {:collection_id coll-id}]
          (let [prefix       (scope-prefix)
                insert!      (fn [etype eid card-type]
                               (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                                {:scan_id     "ctf" :entity_type etype
                                                                 :entity_id   eid
                                                                 :entity_name (str prefix "-" eid)
                                                                 :card_type   card-type
                                                                 :entity_kind (or card-type etype)
                                                                 :finding_type :stale :details {}})))
                question-fid (insert! :card question-id :question)
                model-fid    (insert! :card model-id :model)
                metric-fid   (insert! :card metric-id :metric)
                legacy-fid   (insert! :card legacy-id nil)
                dash-fid     (insert! :dashboard dash-id nil)
                ids          (fn [& kvs] (set (map :id (:data (apply mt/user-http-request :crowberto :get 200
                                                                     "ee/content-diagnostics/stale"
                                                                     :query prefix kvs)))))]
            (testing "omitted → all findings, including the NULL-card_type legacy row"
              (is (= #{question-fid model-fid metric-fid legacy-fid dash-fid} (ids))))
            (testing "a sub-kind selects only cards of that type - no other entity type rides along"
              (is (= #{model-fid} (ids :entity-types "model"))))
            (testing "sub-kinds and plain entity types compose as peers in one list"
              (is (= #{model-fid dash-fid} (ids :entity-types ["model" "dashboard"]))))
            (testing "several sub-kinds union"
              (is (= #{question-fid metric-fid} (ids :entity-types ["question" "metric"]))))
            (testing "`card` means any card type, keeping a NULL card_type row that a sub-kind drops"
              (is (= #{question-fid model-fid metric-fid legacy-fid} (ids :entity-types "card")))
              ;; the canonical all-types list, so a newly added card type can't silently weaken this
              (is (not (contains? (ids :entity-types (mapv name queries.schema/card-types)) legacy-fid))))
            (testing "`card` subsumes a sub-kind listed alongside it"
              (is (= #{question-fid model-fid metric-fid legacy-fid}
                     (ids :entity-types ["card" "model"]))))))))))

(deftest api-transform-owner-hydration-test
  (testing "GET /stale hydrates the transform owner - a Metabase user or an external email, exclusively"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions :transforms-basic :hosting}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
          (mt/with-temp [;; transforms only go in the :transforms collection namespace
                         :model/Collection {coll-id :id} {:namespace "transforms"}
                         :model/Transform {owned-id :id}    {:collection_id coll-id
                                                             :owner_user_id (mt/user->id :rasta)}
                         :model/Transform {external-id :id} {:collection_id coll-id
                                                             :owner_email   "etl@vendor.io"}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
            (let [prefix       (scope-prefix)
                  insert       (fn [tid]
                                 (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                                  {:scan_id "o" :entity_type :transform :entity_id tid
                                                                   :entity_name (str prefix "-" tid)
                                                                   :finding_type :stale :details {}})))
                  owned-fid    (insert owned-id)
                  external-fid (insert external-id)
                  rows         (:data (mt/user-http-request :rasta :get 200 "ee/content-diagnostics/stale"
                                                            :query prefix))
                  owner-for    (fn [fid] (get-in (first (filter #(= fid (:id %)) rows)) [:details :owner]))]
              (testing "owner_user_id → full user object"
                (is (=? {:id    (mt/user->id :rasta)
                         :name  "Rasta Toucan"
                         :email "rasta@metabase.com"
                         :type  "user"}
                        (owner-for owned-fid))))
              (testing "owner_email (no Metabase account) → external"
                (is (=? {:email "etl@vendor.io"
                         :type  "external"}
                        (owner-for external-fid)))))))))))

(deftest api-archived-folder-transform-test
  (testing "GET /stale serves transforms in archived folders - archiving a folder neither archives nor stops its transforms - while archived-folder cards stay hidden"
    ;; The unprivileged actor is a `:monitoring` grantee rather than the suite's usual `:rasta`: the
    ;; namespace fixture makes rasta an analyst, and an analyst reads every `transforms`-namespace
    ;; collection outright (`collection/visible-collection-query`) - which is the very thing the last
    ;; assertion denies. `:monitoring` clears the endpoint gate without touching collection visibility.
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions :transforms-basic :hosting}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
          (mt/with-user-in-groups [group        {:name "Content Diagnostics Monitoring"}
                                   unprivileged [group]]
            (perms/grant-application-permissions! group :monitoring)
            (mt/with-temp [:model/Collection {xf-folder :id} {:name      "Shelved pipelines"
                                                              :namespace "transforms"}
                           :model/Transform {xf-id :id} {:collection_id xf-folder}
                           :model/Collection {card-folder :id} {}
                           :model/Card {card-id :id} {:collection_id card-folder}]
              (t2/update! (t2/table-name :model/Collection) :id [:in [xf-folder card-folder]] {:archived true})
              (let [prefix   (scope-prefix)
                    insert!  (fn [etype eid]
                               (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                                {:scan_id "af" :entity_type etype :entity_id eid
                                                                 :entity_name (str prefix "-" eid)
                                                                 :finding_type :stale :details {}})))
                    xf-fid   (insert! :transform xf-id)
                    card-fid (insert! :card card-id)
                    rows-for (fn [user] (:data (mt/user-http-request user :get 200
                                                                     "ee/content-diagnostics/stale" :query prefix)))
                    rows     (rows-for :crowberto)
                    ids      (set (map :id rows))]
                (testing "the archived-folder transform finding is served"
                  (is (contains? ids xf-fid)))
                (testing "its breadcrumb names the archived folder"
                  (is (=? {:id        xf-folder
                           :name      "Shelved pipelines"
                           :namespace "transforms"}
                          (get-in (finding-for rows "transform" xf-id) [:details :collection]))))
                (testing "a card in an archived folder stays hidden"
                  (is (not (contains? ids card-fid))))
                (testing "archived-folder inclusion does not bypass collection permissions"
                  (is (not (contains? (set (map :id (rows-for unprivileged))) xf-fid))))))))))))

(deftest api-transform-findings-gate-on-analyst-role-test
  (testing "GET /stale serves a transform finding to any data analyst, source-table perms or not"
    ;; The chosen read model for transform findings is the analyst role plus an enabled transforms feature -
    ;; the two conjuncts `transforms.u/enabled-source-types-for-user` gates on, used by `GET /api/transform`
    ;; and by a collection's items. Neither of those lists applies the source-table check, so hiding here
    ;; would make the monitor stricter than the feature it monitors and would make `total` disagree with the
    ;; page. The source-table check stays on the peer hydrator, covered by
    ;; `duplicated-api-transform-peers-hydrate-test`, which also pins that a non-analyst `:monitoring`
    ;; grantee gets no transform finding at all.
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions :transforms-basic :hosting}
      (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
        (mt/with-temp [:model/Transform {xf-id :id} {}]
          (let [prefix (scope-prefix)
                fid    (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                        {:scan_id      "src"
                                                         :entity_type  :transform
                                                         :entity_id    xf-id
                                                         :entity_name  (str prefix "-" xf-id)
                                                         :finding_type :stale
                                                         :details      {}}))
                resp   (fn [user] (mt/user-http-request user :get 200 "ee/content-diagnostics/stale"
                                                        :query prefix))]
            (testing "a superuser reads every transform"
              (let [r (resp :crowberto)]
                (is (= #{fid} (set (map :id (:data r)))))
                (is (= 1 (:total r)))))
            ;; the suite fixture makes rasta an analyst, so only the source-table half differs here
            (testing "an analyst blocked from the source database still sees it, and `total` agrees"
              (mt/with-db-perm-for-group! (perms/all-users-group) (mt/id) :perms/view-data :blocked
                (let [r (resp :rasta)]
                  (is (= #{fid} (set (map :id (:data r)))))
                  (is (= 1 (:total r))))))))))))

(deftest api-transform-findings-need-the-transforms-feature-test
  (testing "GET /stale withholds transform findings when transforms are feature-disabled, even from a superuser"
    ;; matches the rest of the product: with transforms off, `GET /api/transform` 403s and a collection
    ;; lists none
    (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
      (mt/with-temp [:model/Transform {xf-id :id} {}]
        (let [prefix  (scope-prefix)
              _       (t2/insert! :model/ContentDiagnosticsFinding
                                  {:scan_id      "feat"
                                   :entity_type  :transform
                                   :entity_id    xf-id
                                   :entity_name  (str prefix "-" xf-id)
                                   :finding_type :stale
                                   :details      {}})
              listed  (fn [] (into #{} (map :entity_id)
                                   (:data (mt/user-http-request :crowberto :get 200
                                                                "ee/content-diagnostics/stale"
                                                                :query prefix))))]
          (testing "transforms enabled: the finding is served"
            (mt/with-premium-features #{:content-diagnostics :transforms-basic :hosting}
              (is (= #{xf-id} (listed)))))
          (testing "transforms disabled: it is withheld, though the row is still in the table"
            (mt/with-premium-features #{:content-diagnostics}
              (is (= #{} (listed))))
            (is (some? (t2/select-one-pk :model/ContentDiagnosticsFinding
                                         :entity_type "transform" :entity_id xf-id)))))))))

(deftest api-threshold-days-filter-test
  (testing "GET /stale threshold-days drops findings less stale than the cutoff; never-used always passes"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
          (mt/with-temp [:model/Collection {coll-id :id} {}
                         :model/Card {c-old :id}    {:collection_id coll-id}
                         :model/Card {c-recent :id} {:collection_id coll-id}
                         :model/Card {c-never :id}  {:collection_id coll-id}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
            (let [prefix     (scope-prefix)
                  insert     (fn [card active-at]
                               (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                                {:scan_id "t" :entity_type :card :entity_id card
                                                                 :entity_name (str prefix "-" card)
                                                                 :finding_type :stale :details {}
                                                                 :last_active_at active-at})))
                  old-fid    (insert c-old    (t/minus (t/offset-date-time) (t/days 400)))
                  recent-fid (insert c-recent (t/minus (t/offset-date-time) (t/days 100)))
                  never-fid  (insert c-never  nil)
                  ids        (fn [& kvs] (set (map :id (:data (apply mt/user-http-request :rasta :get 200
                                                                     "ee/content-diagnostics/stale"
                                                                     :query prefix kvs)))))]
              (testing "no threshold → all three"
                (is (= #{old-fid recent-fid never-fid} (ids))))
              (testing "threshold-days=200 → keeps the 400-day-old + never-used, drops the 100-day-old"
                (is (= #{old-fid never-fid} (ids :threshold-days "200"))))
              (testing "threshold-days=50 → all qualify (each ≥50 days stale, or never used)"
                (is (= #{old-fid recent-fid never-fid} (ids :threshold-days "50")))))))))))

(deftest api-query-search-test
  (testing "GET /stale ?query= case-insensitively substring-matches the denormalized entity name"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
          (mt/with-temp [:model/Collection {coll-id :id} {}
                         :model/Card {c-rev :id}  {:collection_id coll-id}
                         :model/Card {c-cost :id} {:collection_id coll-id}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
            (let [prefix   (scope-prefix)
                  insert   (fn [card nm]
                             (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                              {:scan_id "q" :entity_type :card :entity_id card
                                                               :finding_type :stale :details {}
                                                               :entity_name (str prefix " " nm)})))
                  rev-fid  (insert c-rev  "Quarterly Revenue")
                  cost-fid (insert c-cost "Cost Analysis")
                  ids      (fn [& kvs] (set (map :id (:data (apply mt/user-http-request :rasta :get 200
                                                                   "ee/content-diagnostics/stale" kvs)))))]
              ;; the no-query/blank cases can't be prefix-scoped (that's what they test) → membership, not
              ;; exact sets, so rows from other tests on the shared findings table can't break them
              (testing "no query → all findings"
                (is (set/subset? #{rev-fid cost-fid} (ids))))
              (testing "substring match, case-insensitive"
                (is (= #{rev-fid} (ids :query (u/upper-case-en (str prefix " quarterly rev")))))
                (is (= #{cost-fid} (ids :query (u/lower-case-en (str prefix " cost"))))))
              (testing "no match → empty"
                (is (empty? (ids :query (str prefix " zzz")))))
              (testing "blank query is a no-op → all findings"
                (is (set/subset? #{rev-fid cost-fid} (ids :query "   ")))))))))))

(deftest api-response-serves-entity-kind-test
  (testing "findings carry additive entity_kind; the entity_type/card_type pair is unchanged"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
          (mt/with-temp [:model/Collection {coll-id :id} {}
                         :model/Card {card-a :id} {:collection_id coll-id :type :model}
                         :model/Card {card-b :id} {:collection_id coll-id :type :model}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
            (let [prefix (scope-prefix)
                  insert (fn [row] (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                                    (merge {:scan_id "s" :entity_type :card
                                                                            :finding_type :stale :details {}}
                                                                           row))))
                  kind-fid (insert {:entity_id card-a :card_type :model :entity_kind :model
                                    :entity_name (str prefix " new-row")})
                  ;; pre-migration shape: entity_kind NULL, card_type present - coalesce covers it
                  old-fid  (insert {:entity_id card-b :card_type :model
                                    :entity_name (str prefix " old-row")})
                  by-id    (m/index-by :id (:data (mt/user-http-request :rasta :get 200
                                                                        "ee/content-diagnostics/stale"
                                                                        :query prefix)))]
              (is (= "model" (get-in by-id [kind-fid :entity_kind])))
              (is (= "model" (get-in by-id [old-fid :entity_kind])))
              ;; the shipped pair is untouched
              (is (= "card"  (get-in by-id [kind-fid :entity_type])))
              (is (= "model" (get-in by-id [kind-fid :card_type]))))))))))

(deftest api-response-serves-collection-name-test
  (testing "top-level collection_name = scan-time stored name; nil for pre-migration (NULL-column) rows"
    (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
          (mt/with-temp [:model/Collection {coll-id :id} {}
                         :model/Card {card-a :id} {:collection_id coll-id}
                         :model/Card {card-b :id} {:collection_id nil}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
            (let [prefix  (scope-prefix)
                  insert  (fn [row] (first (t2/insert-returning-pks! :model/ContentDiagnosticsFinding
                                                                     (merge {:scan_id "s" :entity_type :card
                                                                             :finding_type :stale :details {}}
                                                                            row))))
                  in-fid   (insert {:entity_id card-a :entity_name (str prefix " in")
                                    :scope_collection_id coll-id
                                    :entity_collection_name "Scan Time Name"})
                  ;; pre-migration shape: NULL entity_collection_name on a root-resident row - the
                  ;; breadcrumb (root sentinel) passes the gate, the nil comes from the column.
                  ;; Post-migration scans stamp root rows with the root label (pinned by
                  ;; scan-denormalizes-collection-name-test).
                  ;; Queried as :crowberto - the root-resident row is excluded from :rasta's response
                  ;; entirely (root perms are stripped by with-non-admin-groups-no-root-collection-perms),
                  ;; which would make the nil assertion vacuous rather than exercising the gate.
                  old-fid  (insert {:entity_id card-b :entity_name (str prefix " root")})
                  by-id    (m/index-by :id (:data (mt/user-http-request :crowberto :get 200
                                                                        "ee/content-diagnostics/stale"
                                                                        :query prefix)))]
              (is (= "Scan Time Name" (get-in by-id [in-fid :collection_name])))
              ;; presence first - `get-in` on a missing key is indistinguishable from a present nil value,
              ;; so without this the nil assertion below would pass vacuously if the row were dropped
              (is (some? (get by-id old-fid)))
              (is (nil? (get-in by-id [old-fid :collection_name]))))))))))

(deftest api-drops-archived-entities-without-a-rescan-test
  (testing "GET /stale drops a card archived after the scan, even when no card event fired"
    ;; Invalidation rides :event/card-update, but some archive paths publish none: archiving a dashboard
    ;; archives its dashboard questions through one bulk t2/update! in
    ;; `dashboards.db/archive-dashboard-questions!`, and so does removing a question from its dashboard.
    ;; The serve gate therefore has to check `archived` itself rather than trust the event.
    (mt/with-premium-features #{:content-diagnostics}
      (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
        (mt/with-temp [:model/Collection {coll :id} {}
                       :model/Dashboard  {dash :id} {:collection_id coll}
                       :model/Card {dq :id} {:collection_id coll :dashboard_id dash}
                       :model/Card {plain :id} {:collection_id coll}]
          (let [prefix   (scope-prefix)
                insert!  (fn [card-id suffix]
                           (t2/insert! :model/ContentDiagnosticsFinding
                                       {:scan_id "s" :entity_type :card :entity_id card-id
                                        :finding_type :stale :details {:threshold_days 90}
                                        :entity_name (str prefix " " suffix)}))
                listed   (fn [] (into #{} (map :entity_id)
                                      (:data (mt/user-http-request :crowberto :get 200
                                                                   "ee/content-diagnostics/stale"
                                                                   :query prefix))))]
            (insert! dq "dq")
            (insert! plain "plain")
            (testing "both findings are served while the cards are active"
              (is (= #{dq plain} (listed))))
            ;; exactly what archive-dashboard-questions! does - a bulk update, so no :event/card-update
            (t2/update! :model/Card :id dq {:archived true :archived_directly false})
            (testing "the archived dashboard question drops out immediately; its sibling is untouched"
              (is (= #{plain} (listed))))))))))

(deftest scan-survives-unbounded-upstream-names-test
  (testing "a name longer than any varchar cap round-trips: the denormalized columns are text, not truncated"
    ;; collection/document/transform names are `text` upstream and a creator's common_name is first+last
    ;; (509) or the email (citext on Postgres), so a cap on entity_name/entity_creator_name would throw in
    ;; the insert stage - leaving the already-committed chunks active, invalidate-superseded! unrun, and
    ;; every later scan failing the same way.
    (mt/with-premium-features #{:content-diagnostics}
      (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
        (let [long-name  (str (scope-prefix) " " (apply str (repeat 300 "n")))
              first-name (apply str (repeat 254 "f"))
              last-name  (apply str (repeat 254 "l"))]
          (mt/with-temp [:model/User {creator :id} {:first_name first-name :last_name last-name}
                         ;; an empty collection, so the imbalanced checker flags the collection itself and
                         ;; its name lands in entity_name
                         :model/Collection {coll :id} {:name long-name}
                         :model/Card _ {:collection_id coll :creator_id creator
                                        :last_used_at (stale-instant)}]
            (scan/scan!)
            (testing "the collection's 300-character name is stored and served in full"
              (is (= long-name
                     (t2/select-one-fn :entity_name :model/ContentDiagnosticsFinding
                                       :entity_type "collection" :entity_id coll))))
            (testing "the card's 509-character creator name is stored in full"
              (is (= (str first-name " " last-name)
                     (t2/select-one-fn :entity_creator_name :model/ContentDiagnosticsFinding
                                       :entity_type "card" :entity_id
                                       (t2/select-one-pk :model/Card :collection_id coll)))))))))))

(deftest api-endpoint-is-feature-gated-test
  (testing "GET /stale is gated on the :content-diagnostics premium feature (premium-handler)"
    (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
      (testing "licensed → 200 with the paginated envelope"
        (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
          (let [resp (mt/user-http-request :rasta :get 200 "ee/content-diagnostics/stale")]
            (is (contains? resp :data))
            (is (contains? resp :total)))))
      (testing "unlicensed → 402"
        (mt/with-premium-features #{}
          (mt/user-http-request :rasta :get 402 "ee/content-diagnostics/stale"))))))

;;; ---------------------------------------------- metrics -----------------------------------------------

(defn- runs
  "The `scan-runs` count for one (status, stage) pair - `stage` is `none` on the success arm."
  [system status stage]
  (mt/metric-value system :metabase-content-diagnostics/scan-runs {:status status :stage stage}))

(defn- duration-ms [system status]
  (mt/metric-value system :metabase-content-diagnostics/scan-duration-ms {:status status}))

(def ^:private all-stages
  "Every `stage` label a successful scan emits. Deriving the checker arms from the registry keeps a new
  checker from silently falling out of the coverage below."
  (into ["enrich" "insert" "invalidate"]
        (map #(str "checker." (:name %)))
        scan/checkers))

(deftest scan-metrics-test
  ;; one registry boot for every block - boot is expensive; blocks that re-read a metric clear! it first
  (mt/with-premium-features #{:content-diagnostics :advanced-permissions}
    (mt/with-prometheus-system! [_ system]
      (mt/with-model-cleanup [:model/ContentDiagnosticsFinding]
        (mt/with-temp [:model/Collection {coll-id :id} {}
                       ;; guarantees >= 1 finding, so the insert stage really runs a chunk
                       :model/Card      _ {:collection_id coll-id :last_used_at (stale-instant)}]
          (testing "feature absent: the scheduled scan does not run and emits nothing"
            ;; a metric reading 0 would prove nothing - an untouched label child reads 0 either way
            (let [emitted (atom [])]
              (mt/with-dynamic-fn-redefs [analytics/inc!     (fn [& args] (swap! emitted conj args))
                                          analytics/observe! (fn [& args] (swap! emitted conj args))]
                (mt/with-premium-features #{}
                  (#'task.scan/scan-when-enabled!)))
              (is (= [] @emitted))))
          (testing "successful scan: counted once, timed, every stage timed, findings counted"
            (scan/scan!)
            (is (== 1 (runs system "ok" "none")))
            (is (pos? (duration-ms system "ok")))
            (is (== 0 (duration-ms system "error")))
            (doseq [stage all-stages]
              (is (pos? (mt/metric-value system :metabase-content-diagnostics/scan-stage-ms {:stage stage}))
                  stage))
            (is (<= 1 (mt/metric-value system :metabase-content-diagnostics/findings-persisted
                                       {:finding-type "stale"})))
            (doseq [stage (conj all-stages "unknown")]
              (is (== 0 (runs system "error" stage)) stage)))
          (testing "a throwing checker: the scan fails, attributed to that checker's stage"
            (prometheus/clear! :metabase-content-diagnostics/scan-duration-ms)
            (prometheus/clear! :metabase-content-diagnostics/scan-runs)
            (with-redefs [scan/checkers [{:name "slow" :finding-types #{:slow}
                                          :run  (fn [] (throw (ex-info "boom" {})))}]]
              ;; the wrapped message keeps the original class, not just its message
              (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                    #"stage checker\.slow failed: clojure\.lang\.ExceptionInfo: boom"
                                    (scan/scan!))))
            (is (== 1 (runs system "error" "checker.slow")))
            (is (== 0 (runs system "ok" "none")))
            (is (pos? (duration-ms system "error")))
            (is (== 0 (duration-ms system "ok"))))
          (testing "insert failure: attributed to the insert stage; nothing counted as persisted"
            (prometheus/clear! :metabase-content-diagnostics/scan-runs)
            (prometheus/clear! :metabase-content-diagnostics/findings-persisted)
            (with-redefs [t2/insert! (fn [& _] (throw (ex-info "db down" {})))]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stage insert failed" (scan/scan!))))
            (is (== 1 (runs system "error" "insert")))
            (is (== 0 (mt/metric-value system :metabase-content-diagnostics/findings-persisted
                                       {:finding-type "stale"}))))
          (testing "a throw outside any stage is attributed to unknown"
            (prometheus/clear! :metabase-content-diagnostics/scan-duration-ms)
            (prometheus/clear! :metabase-content-diagnostics/scan-runs)
            ;; `count-persisted!` calls `covered-finding-types` outside any `run-stage!` - no stage in ex-data
            (mt/with-dynamic-fn-redefs [scan/covered-finding-types (fn [] (throw (ex-info "boom" {})))]
              (is (thrown? clojure.lang.ExceptionInfo (scan/scan!))))
            (is (== 1 (runs system "error" "unknown")))
            (is (pos? (duration-ms system "error"))))
          (testing "an undeclared finding type clamps to unknown"
            (prometheus/clear! :metabase-content-diagnostics/findings-persisted)
            (#'scan/count-persisted! [{:finding-type :bogus}])
            (is (== 1 (mt/metric-value system :metabase-content-diagnostics/findings-persisted
                                       {:finding-type "unknown"})))
            (is (== 0 (mt/metric-value system :metabase-content-diagnostics/findings-persisted
                                       {:finding-type "stale"}))))
          (testing "with :tasks tracing enabled the scan still succeeds and no span attribute collides"
            (prometheus/clear! :metabase-content-diagnostics/scan-runs)
            (try
              ;; every `add-span-attrs!` runs for real here, and a duplicate key within one span is
              ;; fail-loud in dev/test - a collision would surface as a scan failure
              (tracing/init-enabled-groups! "tasks" "INFO")
              (is (map? (scan/scan!)))
              (is (== 1 (runs system "ok" "none")))
              (is (== 0 (runs system "error" "unknown")))
              (finally
                (tracing/shutdown-groups!)))))))))
