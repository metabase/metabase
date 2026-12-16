(ns ^:mb/app-db-migrations-test metabase.app-db.custom-migrations-test
  "Tests to make sure the custom migrations work as expected.

  As of #52254, any tests marked `^:mb/old-migrations-test` are only run on pushes to `master` or `release-`
  branches (i.e., PR merges). We don't need to run tests for ancient migrations on every single random PR, but it's
  good to run them occasionally just to be sure we didn't break stuff.

  My policy is that migrations for any version older than the current backport target are 'old'. For example at the
  time of this writing our current release is 52.6, meaning `master` is targeting 53.x; all migrations shipped with
  51.x or older are now 'old'."
  (:require
   [clojure.math :as math]
   [clojure.math.combinatorics :as math.combo]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojure.walk :as walk]
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.cron :as cron]
   [clojurewerkz.quartzite.scheduler :as qs]
   [clojurewerkz.quartzite.triggers :as triggers]
   [medley.core :as m]
   [metabase.app-db.connection :as mdb.connection]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.custom-migrations :as custom-migrations]
   [metabase.app-db.custom-migrations.util :as custom-migrations.util]
   [metabase.app-db.liquibase :as liquibase]
   [metabase.app-db.schema-migrations-test.impl :as impl]
   [metabase.app-db.setting :as mdb.setting]
   [metabase.app-db.test-util :as mdb.test-util]
   [metabase.driver :as driver]
   [metabase.global-system.test-util :as global-system.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
   [metabase.models.interface :as mi]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.pulse.models.pulse-channel-test :as pulse-channel-test]
   [metabase.pulse.task.send-pulses :as task.send-pulses]
   [metabase.pulse.task.send-pulses-trigger :as task.send-pulses-trigger]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.settings.models.setting :as setting]
   [metabase.sync.task.sync-databases-test :as task.sync-databases-test]
   [metabase.task.core :as task]
   [metabase.task.impl :as task.impl]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.encryption :as encryption]
   [metabase.util.encryption-test :as encryption-test]
   [metabase.util.json :as json]
   [metabase.warehouses-rest.api-test :as api.database-test]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)
   (liquibase Liquibase)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

;; Disable the search index, as older schemas may not be compatible with ingestion.
(use-fixtures :each (fn [thunk]
                      (binding [search.ingestion/*disable-updates* true]
                        (thunk))))

(defn- migrations-versions []
  (letfn [(form->version [form]
            (cond
              (sequential? form)
              (some form->version form)

              (string? form)
              (some-> (re-find #"^(v\d{2,})\." form) second)))]
    (with-open [r (java.io.PushbackReader. (java.io.FileReader. "test/metabase/app_db/custom_migrations_test.clj"))]
      (binding [*ns*        (the-ns 'metabase.app-db.custom-migrations-test)
                *read-eval* false]
        (into []
              (comp (take-while some?)
                    (keep form->version))
              (repeatedly #(read {:eof nil} r)))))))

;; Kooky that I have to write this, but I do. Make sure people keep tests in order -- I don't want to find any more 52
;; tests sandwiched between 48 tests.
(deftest ^:parallel order-your-migration-tests-test
  (testing "Migrations tests should be grouped together by major version and those major versions should be in order"
    (let [versions (migrations-versions)]
      (is (= (sort versions)
             versions)))))

(task/defjob AbandonmentEmail
  {:saved-class "metabase.app_db.custom_migrations_test.AbandonmentEmail"
   :worktree-scope :main}
  [_]
  :default)

(defn- table-default [table]
  (letfn [(with-timestamped [props]
            (merge props {:created_at [:now] :updated_at [:now]}))]
    (case table
      :core_user         {:first_name  (mt/random-name)
                          :last_name   (mt/random-name)
                          :email       (mt/random-email)
                          :password    "superstrong"
                          :date_joined [:now]}
      :metabase_database (with-timestamped
                           {:name       (mt/random-name)
                            :engine     "h2"
                            :details    "{}"})
      :report_card       (with-timestamped
                           {:name                   (mt/random-name)
                            :dataset_query          "{}"
                            :display                "table"
                            :visualization_settings "{}"})
      :revision          {:timestamp [:now]}
      :pulse             (with-timestamped
                           {:name       (mt/random-name)
                            :parameters "{}"})
      :pulse_channel     (with-timestamped
                           {:channel_type  "slack"
                            :details       (json/encode {:channel "general"})
                            :schedule_type "daily"
                            :schedule_hour 15})
      :metabase_table    (with-timestamped
                           {:name (mt/random-name)
                            :active true})
      :permissions_group {:name (mt/random-name)}
      {})))

(defn- new-instance-with-default
  ([table]
   (new-instance-with-default table {}))
  ([table properties]
   (t2/insert-returning-instance! table (merge (table-default table) properties))))

;;;
;;; 46 tests
;;;

(deftest ^:mb/old-migrations-test delete-abandonment-email-task-test
  (testing "Migration v46.00-086: Delete the abandonment email task"
    (impl/test-migrations ["v46.00-086"] [migrate!]
      (try
        (task/start-scheduler!)
        (let [abandonment-emails-job-key     "metabase.task.abandonment-emails.job"
              abandonment-emails-trigger-key "metabase.task.abandonment-emails.trigger"
              ;; this corresponds to the job and trigger removed in metabase#27348
              job     (jobs/build
                       (jobs/of-type AbandonmentEmail)
                       (jobs/with-identity (jobs/key abandonment-emails-job-key)))
              trigger (triggers/build
                       (triggers/with-identity (triggers/key abandonment-emails-trigger-key))
                       (triggers/start-now)
                       (triggers/with-schedule
                        (cron/cron-schedule "0 0 12 * * ? *")))]
          (task/schedule-task! job trigger)
          (testing "before the migration, the job and trigger exist"
            (is (some? (qs/get-job (@#'task/scheduler) (jobs/key abandonment-emails-job-key))))
            (is (some? (qs/get-trigger (@#'task/scheduler) (triggers/key abandonment-emails-trigger-key)))))
          ;; stop the scheduler because the scheduler won't be started when migrations start
          (task/stop-scheduler!)
          (migrate!)
          ;; check the job and trigger are deleted
          (task/start-scheduler!)
          (testing "after the migration, the job and trigger are deleted"
            (is (nil? (qs/get-job (@#'task/scheduler) (jobs/key abandonment-emails-job-key))))
            (is (nil? (qs/get-trigger (@#'task/scheduler) (triggers/key abandonment-emails-trigger-key))))))
        (finally (task/stop-scheduler!))))))

;;;
;;; 47 tests
;;;

(deftest ^:mb/old-migrations-test migrate-legacy-column-settings-field-refs-test
  (testing "Migrations v47.00-016: update visualization_settings.column_settings legacy field refs"
    (impl/test-migrations ["v47.00-016"] [migrate!]
      (let [visualization-settings
            {"column_settings" (-> {["name" "column_name"]                              {"column_title" "ID6"},
                                    ["ref" ["field-literal" "column_name" "type/Text"]] {"column_title" "ID5"},
                                    ["ref" ["field-id" 39]]                             {"column_title" "ID1"},
                                    ["ref" ["field" 40 nil]]                            {"column_title" "ID2"},
                                    ["ref" ["fk->" ["field-id" 39] ["field-id" 40]]]    {"column_title" "ID3"},
                                    ["ref" ["fk->" 41 42]]                              {"column_title" "ID4"}}
                                   (update-keys json/encode))}
            expected
            {"column_settings" (-> {["name" "column_name"]                                    {"column_title" "ID6"},
                                    ["ref" ["field" "column_name" {"base-type" "type/Text"}]] {"column_title" "ID5"},
                                    ["ref" ["field" 39 nil]]                                  {"column_title" "ID1"},
                                    ["ref" ["field" 40 nil]]                                  {"column_title" "ID2"},
                                    ["ref" ["field" 40 {"source-field" 39}]]                  {"column_title" "ID3"},
                                    ["ref" ["field" 42 {"source-field" 41}]]                  {"column_title" "ID4"}}
                                   (update-keys json/encode))}
            user-id     (t2/insert-returning-pks! (t2/table-name :model/User)
                                                  {:first_name  "Howard"
                                                   :last_name   "Hughes"
                                                   :email       "howard@aircraft.com"
                                                   :password    "superstrong"
                                                   :date_joined [:now]})
            database-id (t2/insert-returning-pks! (t2/table-name :model/Database)
                                                  {:name       "DB"
                                                   :engine     "h2"
                                                   :created_at [:now]
                                                   :updated_at [:now]
                                                   :details    "{}"})
            card-id     (t2/insert-returning-pks! (t2/table-name :model/Card)
                                                  {:name                   "My Saved Question"
                                                   :created_at             [:now]
                                                   :updated_at             [:now]
                                                   :creator_id             user-id
                                                   :display                "table"
                                                   :dataset_query          "{}"
                                                   :visualization_settings (json/encode visualization-settings)
                                                   :database_id            database-id
                                                   :collection_id          nil})]
        (migrate!)
        (testing "legacy column_settings are updated"
          (is (= expected
                 (-> (t2/query-one {:select [:visualization_settings]
                                    :from   [:report_card]
                                    :where  [:= :id card-id]})
                     :visualization_settings
                     json/decode))))
        (testing "legacy column_settings are updated to the current format"
          (is (= (-> visualization-settings
                     (->> (lib/normalize ::lib.schema.visualization/visualization-settings))
                     walk/stringify-keys)
                 (-> (t2/query-one {:select [:visualization_settings]
                                    :from   [:report_card]
                                    :where  [:= :id card-id]})
                     :visualization_settings
                     json/decode))))
        (testing "visualization_settings are equivalent before and after migration"
          (is (= (-> visualization-settings
                     (->> (lib/normalize ::lib.schema.visualization/visualization-settings)))
                 (-> (t2/query-one {:select [:visualization_settings]
                                    :from   [:report_card]
                                    :where  [:= :id card-id]})
                     :visualization_settings
                     json/decode
                     (->> (lib/normalize ::lib.schema.visualization/visualization-settings))))))))))

(deftest ^:mb/old-migrations-test migrate-legacy-result-metadata-field-refs-test
  (testing "Migrations v47.00-027: update report_card.result_metadata legacy field refs"
    (impl/test-migrations ["v47.00-027"] [migrate!]
      (let [result_metadata [{"field_ref" ["field-literal" "column_name" "type/Text"]}
                             {"field_ref" ["field-id" 39]}
                             {"field_ref" ["field" 40 nil]}
                             {"field_ref" ["fk->" ["field-id" 39] ["field-id" 40]]}
                             {"field_ref" ["fk->" 41 42]}
                             {"field_ref" ["aggregation" 0]}
                             {"field_ref" ["expression" "expr"]}]
            expected        [{"field_ref" ["field" "column_name" {"base-type" "type/Text"}]}
                             {"field_ref" ["field" 39 nil]}
                             {"field_ref" ["field" 40 nil]}
                             {"field_ref" ["field" 40 {"source-field" 39}]}
                             {"field_ref" ["field" 42 {"source-field" 41}]}
                             {"field_ref" ["aggregation" 0]}
                             {"field_ref" ["expression" "expr"]}]
            user-id     (t2/insert-returning-pks! (t2/table-name :model/User)
                                                  {:first_name  "Howard"
                                                   :last_name   "Hughes"
                                                   :email       "howard@aircraft.com"
                                                   :password    "superstrong"
                                                   :date_joined [:now]})
            database-id (t2/insert-returning-pks! (t2/table-name :model/Database)
                                                  {:name       "DB"
                                                   :engine     "h2"
                                                   :created_at [:now]
                                                   :updated_at [:now]
                                                   :details    "{}"})
            card-id     (t2/insert-returning-pks! (t2/table-name :model/Card)
                                                  {:name                   "My Saved Question"
                                                   :created_at             [:now]
                                                   :updated_at             [:now]
                                                   :creator_id             user-id
                                                   :display                "table"
                                                   :dataset_query          "{}"
                                                   :visualization_settings "{}"
                                                   :result_metadata        (json/encode result_metadata)
                                                   :database_id            database-id
                                                   :collection_id          nil})]
        (migrate!)
        (let [migrated-result-metadata (:result_metadata (t2/query-one {:select [:result_metadata]
                                                                        :from   [:report_card]
                                                                        :where  [:= :id card-id]}))]
          (testing "legacy result_metadata field refs are updated"
            (is (= expected
                   (json/decode migrated-result-metadata))))
          (testing "legacy result_metadata are updated to the current format"
            (is (= (->> result_metadata
                        json/encode
                        ((:out mi/transform-result-metadata))
                        json/encode)
                   migrated-result-metadata)))
          (testing "result_metadata is equivalent before and after migration"
            (is (= (->> result_metadata
                        json/encode
                        ((:out mi/transform-result-metadata))
                        json/encode)
                   (-> migrated-result-metadata
                       json/decode
                       ((:out mi/transform-result-metadata))
                       json/encode)))))))))

(deftest ^:mb/old-migrations-test add-join-alias-to-visualization-settings-field-refs-test
  (testing "Migrations v47.00-028: update visualization_settings.column_settings legacy field refs"
    (impl/test-migrations ["v47.00-028"] [migrate!]
      (let [result_metadata
            [{:field_ref [:field 1 nil]}
             {:field_ref [:field 1 {:join-alias "Self-joined Table"}]}
             {:field_ref [:field 2 {:source-field 3}]}
             {:field_ref [:field 3 {:temporal-unit "default"}]}
             {:field_ref [:field 4 {:join-alias "Self-joined Table"
                                    :binning {:strategy "default"}}]}
             {:field_ref [:field "column_name" {:base-type :type/Text}]}
             {:field_ref [:name "column_name"]}]
            visualization-settings
            {"column_settings" (-> {["ref" ["field" 1 nil]]                                   {"column_title" "1"}
                                    ["ref" ["field" 2 {"source-field" 3}]]                    {"column_title" "2"}
                                    ["ref" ["field" 3 nil]]                                   {"column_title" "3"}
                                    ["ref" ["field" 4 nil]]                                   {"column_title" "4"}
                                    ["ref" ["field" "column_name" {"base-type" "type/Text"}]] {"column_title" "5"}
                                    ["name" "column_name"]                                    {"column_title" "6"}}
                                   (update-keys json/encode))}
            expected
            {"column_settings" (-> {["ref" ["field" 1 nil]]                                   {"column_title" "1"}
                                    ["ref" ["field" 1 {"join-alias" "Self-joined Table"}]]    {"column_title" "1"}
                                    ["ref" ["field" 2 {"source-field" 3}]]                    {"column_title" "2"}
                                    ["ref" ["field" 3 nil]]                                   {"column_title" "3"}
                                    ["ref" ["field" 4 {"join-alias" "Self-joined Table"}]]    {"column_title" "4"}
                                    ["ref" ["field" "column_name" {"base-type" "type/Text"}]] {"column_title" "5"}
                                    ["name" "column_name"]                                    {"column_title" "6"}}
                                   (update-keys json/encode))}
            user-id     (t2/insert-returning-pks! (t2/table-name :model/User)
                                                  {:first_name  "Howard"
                                                   :last_name   "Hughes"
                                                   :email       "howard@aircraft.com"
                                                   :password    "superstrong"
                                                   :date_joined [:now]})
            database-id (t2/insert-returning-pks! (t2/table-name :model/Database)
                                                  {:name       "DB"
                                                   :engine     "h2"
                                                   :created_at [:now]
                                                   :updated_at [:now]
                                                   :details    "{}"})
            card-id     (t2/insert-returning-pks! (t2/table-name :model/Card)
                                                  {:name                   "My Saved Question"
                                                   :created_at             [:now]
                                                   :updated_at             [:now]
                                                   :creator_id             user-id
                                                   :display                "table"
                                                   :dataset_query          "{}"
                                                   :result_metadata        (json/encode result_metadata)
                                                   :visualization_settings (json/encode visualization-settings)
                                                   :database_id            database-id
                                                   :collection_id          nil})]
        (migrate!)
        (testing "After the migration, column_settings field refs are updated to include join-alias"
          (is (= expected
                 (-> (t2/query-one {:select [:visualization_settings]
                                    :from   [:report_card]
                                    :where  [:= :id card-id]})
                     :visualization_settings
                     json/decode))))
        (when (not= driver/*driver* :mysql) ; skipping MySQL because of rollback flakes (metabase#37434)
          (migrate! :down 46)
          (testing "After reversing the migration, column_settings field refs are updated to remove join-alias"
            (is (= visualization-settings
                   (-> (t2/query-one {:select [:visualization_settings]
                                      :from   [:report_card]
                                      :where  [:= :id card-id]})
                       :visualization_settings
                       json/decode)))))))))

(deftest ^:mb/old-migrations-test downgrade-dashboard-tabs-test
  (testing "Migrations v47.00-029: downgrade dashboard tab test"
    ;; it's "v47.00-030" but not "v47.00-029" for some reason,
    ;; SOMETIMES the rollback of custom migration doesn't get triggered on mysql and this test got flaky.
    (impl/test-migrations "v47.00-030" [migrate!]
      (migrate!)
      (let [user-id      (first (t2/insert-returning-pks! (t2/table-name :model/User) {:first_name  "Howard"
                                                                                       :last_name   "Hughes"
                                                                                       :email       "howard@aircraft.com"
                                                                                       :password    "superstrong"
                                                                                       :date_joined [:now]}))
            dashboard-id (first (t2/insert-returning-pks! :model/Dashboard {:name       "A dashboard"
                                                                            :creator_id user-id}))
            tab1-id      (first (t2/insert-returning-pks! :model/DashboardTab {:name         "Tab 1"
                                                                               :position     0
                                                                               :dashboard_id dashboard-id}))
            tab2-id      (first (t2/insert-returning-pks! :model/DashboardTab {:name         "Tab 2"
                                                                               :position     1
                                                                               :dashboard_id dashboard-id}))
            ;; adds a dummy tab without cards to make sure our migration doesn't fail on such case
            _            (first (t2/insert-returning-pks! :model/DashboardTab {:name         "Tab 3"
                                                                               :position     2
                                                                               :dashboard_id dashboard-id}))
            tab4-id      (first (t2/insert-returning-pks! :model/DashboardTab {:name         "Tab 4"
                                                                               :position     3
                                                                               :dashboard_id dashboard-id}))
            default-card {:dashboard_id           dashboard-id
                          :visualization_settings {:virtual_card {:display "text"}
                                                   :text         "A text card"}}
            tab1-card1-id (first (t2/insert-returning-pks! :model/DashboardCard (merge
                                                                                 default-card
                                                                                 {:dashboard_tab_id tab1-id
                                                                                  :row              0
                                                                                  :col              0
                                                                                  :size_x           4
                                                                                  :size_y           4})))

            tab1-card2-id (first (t2/insert-returning-pks! :model/DashboardCard (merge
                                                                                 default-card
                                                                                 {:dashboard_tab_id tab1-id
                                                                                  :row              2
                                                                                  :col              0
                                                                                  :size_x           2
                                                                                  :size_y           6})))

            tab2-card1-id (first (t2/insert-returning-pks! :model/DashboardCard (merge
                                                                                 default-card
                                                                                 {:dashboard_tab_id tab2-id
                                                                                  :row              0
                                                                                  :col              0
                                                                                  :size_x           4
                                                                                  :size_y           4})))

            tab2-card2-id (first (t2/insert-returning-pks! :model/DashboardCard (merge
                                                                                 default-card
                                                                                 {:dashboard_tab_id tab2-id
                                                                                  :row              4
                                                                                  :col              0
                                                                                  :size_x           4
                                                                                  :size_y           2})))
            tab4-card1-id (first (t2/insert-returning-pks! :model/DashboardCard (merge
                                                                                 default-card
                                                                                 {:dashboard_tab_id tab4-id
                                                                                  :row              0
                                                                                  :col              0
                                                                                  :size_x           4
                                                                                  :size_y           4})))
            tab4-card2-id (first (t2/insert-returning-pks! :model/DashboardCard (merge
                                                                                 default-card
                                                                                 {:dashboard_tab_id tab4-id
                                                                                  :row              4
                                                                                  :col              0
                                                                                  :size_x           4
                                                                                  :size_y           2})))]
        (migrate! :down 46)
        (is (= [;; tab 1
                {:id  tab1-card1-id
                 :row 0}
                {:id  tab1-card2-id
                 :row 2}
                ;; tab 2
                {:id  tab2-card1-id
                 :row 8}
                {:id  tab2-card2-id
                 :row 12}
                ;; tab 3
                {:id  tab4-card1-id
                 :row 14}
                {:id  tab4-card2-id
                 :row 18}]
               (t2/select-fn-vec #(select-keys % [:id :row]) :model/DashboardCard :dashboard_id dashboard-id)))))))

(deftest ^:mb/old-migrations-test migrate-dashboard-revision-grid-from-18-to-24-test
  (impl/test-migrations ["v47.00-032" "v47.00-033"] [migrate!]
    (let [user-id      (first (t2/insert-returning-pks! (t2/table-name :model/User)
                                                        {:first_name  "Howard"
                                                         :last_name   "Hughes"
                                                         :email       "howard@aircraft.com"
                                                         :password    "superstrong"
                                                         :date_joined [:now]}))

          cards        [{:row 15 :col 0  :size_x 12 :size_y 8}
                        {:row 7  :col 12 :size_x 6  :size_y 8}
                        {:row 2  :col 5  :size_x 5  :size_y 3}
                        {:row 25 :col 0  :size_x 7  :size_y 10}
                        {:row 2  :col 0  :size_x 5  :size_y 3}
                        {:row 7  :col 6  :size_x 6  :size_y 8}
                        {:row 25 :col 7  :size_x 11 :size_y 10}
                        {:row 7  :col 0  :size_x 6  :size_y 4}
                        {:row 23 :col 0  :size_x 18 :size_y 2}
                        {:row 5  :col 0  :size_x 18 :size_y 2}
                        {:row 0  :col 0  :size_x 18 :size_y 2}
                        ;; these 2 last cases is a specical case where the last card has (width, height) = (1, 1)
                        ;; it's to test an edge case to make sure downgrade from 24 -> 18 does not remove this card
                        {:row 36 :col 0  :size_x 17 :size_y 1}
                        {:row 36 :col 17 :size_x 1  :size_y 1}]
          revision-id (first (t2/insert-returning-pks! (t2/table-name :model/Revision)
                                                       {:object    (json/encode {:cards cards})
                                                        :model     "Dashboard"
                                                        :model_id  1
                                                        :user_id   user-id
                                                        :timestamp [:now]}))]
      (migrate!)
      (testing "forward migration migrate correclty"
        (is (= [{:row 15 :col 0  :size_x 16 :size_y 8}
                {:row 7  :col 16 :size_x 8  :size_y 8}
                {:row 2  :col 7  :size_x 6  :size_y 3}
                {:row 25 :col 0  :size_x 9  :size_y 10}
                {:row 2  :col 0  :size_x 7  :size_y 3}
                {:row 7  :col 8  :size_x 8  :size_y 8}
                {:row 25 :col 9  :size_x 15 :size_y 10}
                {:row 7  :col 0  :size_x 8  :size_y 4}
                {:row 23 :col 0  :size_x 24 :size_y 2}
                {:row 5  :col 0  :size_x 24 :size_y 2}
                {:row 0  :col 0  :size_x 24 :size_y 2}
                {:row 36 :col 0  :size_x 23 :size_y 1}
                {:row 36 :col 23 :size_x 1  :size_y 1}]
               (-> (t2/select-one (t2/table-name :model/Revision) :id revision-id)
                   :object json/decode+kw :cards))))
      (migrate! :down 46)
      (testing "downgrade works correctly"
        (is (= cards (-> (t2/select-one (t2/table-name :model/Revision) :id revision-id)
                         :object json/decode+kw :cards)))))))

(deftest ^:mb/old-migrations-test migrate-dashboard-revision-grid-from-18-to-24-handle-faliure-test
  (impl/test-migrations ["v47.00-032" "v47.00-033"] [migrate!]
    (let [user-id      (first (t2/insert-returning-pks! (t2/table-name :model/User)
                                                        {:first_name  "Howard"
                                                         :last_name   "Hughes"
                                                         :email       "howard@aircraft.com"
                                                         :password    "superstrong"
                                                         :date_joined [:now]}))

          cards        [{:id 1 :row 0 :col 0 :size_x 4 :size_y 4}          ; correct case
                        {:id 2 :row 0 :col 0 :sizeX 4 :sizeY 4}            ; sizeX and sizeY are legacy names
                        {:id 3 :row nil :col nil :size_x nil :size_y nil}  ; contains nil fields
                        {:id 4 :row "x" :col "x" :size_x "x" :size_y "x"}  ; string values need to be skipped
                        {:id 5 :row 0 :col 0 :size_x 4 :size_y 4 :series [1 2 3]}]  ; include keys other than size
          revision-id (first (t2/insert-returning-pks! (t2/table-name :model/Revision)
                                                       {:object    (json/encode {:cards cards})
                                                        :model     "Dashboard"
                                                        :model_id  1
                                                        :user_id   user-id
                                                        :timestamp [:now]}))]
      (migrate!)
      (testing "forward migration migrate correclty and ignore failures"
        (is (= [{:id 1 :row 0 :col 0 :size_x 5 :size_y 4}
                {:id 2 :row 0 :col 0 :size_x 5 :size_y 4}
                {:id 3 :row 0 :col 0 :size_x 5 :size_y 4}
                {:id 4 :row "x" :col "x" :size_x "x" :size_y "x"}
                {:id 5 :row 0 :col 0 :size_x 5 :size_y 4 :series [1 2 3]}]
               (-> (t2/select-one (t2/table-name :model/Revision) :id revision-id)
                   :object json/decode+kw :cards))))
      (migrate! :down 46)
      (testing "downgrade works correctly and ignore failures"
        (is (= [{:id 1 :row 0 :col 0 :size_x 4 :size_y 4}
                {:id 2 :row 0 :col 0 :size_x 4 :size_y 4}
                {:id 3 :size_y 4 :size_x 4 :col 0 :row 0}
                {:id 4 :row "x" :col "x" :size_x "x" :size_y "x"}
                {:id 5 :row 0 :col 0 :size_x 4 :size_y 4 :series [1 2 3]}]
               (-> (t2/select-one (t2/table-name :model/Revision) :id revision-id)
                   :object json/decode+kw :cards)))))))

(defn two-cards-overlap? [box1 box2]
  (let [{col1    :col
         row1    :row
         size_x1 :size_x
         size_y1 :size_y} box1
        {col2    :col
         row2    :row
         size_x2 :size_x
         size_y2 :size_y} box2]
    (and (< col1 (+ col2 size_x2))
         (> (+ col1 size_x1) col2)
         (< row1 (+ row2 size_y2))
         (> (+ row1 size_y1) row2))))

(defn no-cards-are-overlap?
  "Return false if the cards contains at least 1 pair of cards that overlap, else returns true"
  [boxes]
  (not (some #(apply two-cards-overlap? %) (math.combo/combinations boxes 2))))

(defn no-cards-are-out-of-grid-and-has-size-0?
  "Return true if all cards are inside the grid and has size >= 1."
  [boxes grid-size]
  (every? (fn [{:keys [col size_x size_y]}]
            (and (<= (+ col size_x) grid-size)
                 (pos? size_x)
                 (pos? size_y)))
          boxes))

(def ^:private big-random-dashboard-cards
  (let [num-rows 20]
    (for [[col row size_x size_y]
          (loop [i   0
                 row 0
                 acc []]
            (let [size-y (inc (math/round (* 6 (math/random))))]
              (if (> i num-rows)
                acc
                (recur
                 (inc i)
                 (+ row size-y)
                 (concat acc
                         (loop [col     0
                                acc-row []]
                           (let [size-x  (inc (math/round (* 9 (math/random))))
                                 new-col (+ col size-x)]
                             ;; we want to ensure we have a card at the end of the row
                             (if (>= new-col 18)
                               (cons [col row (- 18 col) size-y] acc-row)
                               ;; probability of skipping is 5%
                               (if (> (math/random) 0.95)
                                 (recur (+ col size-x) acc-row)
                                 (recur (+ col size-x) (cons [col row size-x size-y] acc-row)))))))))))]
      {:row    row
       :col    col
       :size_x size_x
       :size_y size_y})))

(deftest ^:mb/old-migrations-test migrated-grid-18-to-24-stretch-test
  (let [migrated-to-18   (map @#'custom-migrations/migrate-dashboard-grid-from-18-to-24 big-random-dashboard-cards)
        rollbacked-to-24 (map @#'custom-migrations/migrate-dashboard-grid-from-24-to-18 migrated-to-18)]
    (testing "make sure the initial arry is good to start with"
      (is (true? (no-cards-are-out-of-grid-and-has-size-0? big-random-dashboard-cards 18)))
      (is (true? (no-cards-are-overlap? big-random-dashboard-cards))))
    (testing "migrates to 24"
      (testing "shouldn't have any cards out of grid"
        (is (true? (no-cards-are-out-of-grid-and-has-size-0? migrated-to-18 24))))
      (testing "shouldn't have overlapping cards"
        (is (true? (no-cards-are-overlap? migrated-to-18)))))
    (testing "rollbacked to 18"
      (testing "shouldn't have any cards out of grid"
        (is (true? (no-cards-are-out-of-grid-and-has-size-0? rollbacked-to-24 18))))
      (testing "shouldn't have overlapping cards"
        (is (true? (no-cards-are-overlap? rollbacked-to-24)))))))

(deftest ^:mb/old-migrations-test revision-migrate-legacy-column-settings-field-refs-test
  (testing "Migrations v47.00-033: update visualization_settings.column_settings legacy field refs"
    (impl/test-migrations ["v47.00-033"] [migrate!]
      (let [visualization-settings
            {"column_settings" (-> {["name" "column_name"]                              {"column_title" "ID6"},
                                    ["ref" ["field-literal" "column_name" "type/Text"]] {"column_title" "ID5"},
                                    ["ref" ["field-id" 39]]                             {"column_title" "ID1"},
                                    ["ref" ["field" 40 nil]]                            {"column_title" "ID2"},
                                    ["ref" ["fk->" ["field-id" 39] ["field-id" 40]]]    {"column_title" "ID3"},
                                    ["ref" ["fk->" 41 42]]                              {"column_title" "ID4"}}
                                   (update-keys json/encode))}
            expected
            {"column_settings" (-> {["name" "column_name"]                                    {"column_title" "ID6"},
                                    ["ref" ["field" "column_name" {"base-type" "type/Text"}]] {"column_title" "ID5"},
                                    ["ref" ["field" 39 nil]]                                  {"column_title" "ID1"},
                                    ["ref" ["field" 40 nil]]                                  {"column_title" "ID2"},
                                    ["ref" ["field" 40 {"source-field" 39}]]                  {"column_title" "ID3"},
                                    ["ref" ["field" 42 {"source-field" 41}]]                  {"column_title" "ID4"}}
                                   (update-keys json/encode))}
            user-id     (t2/insert-returning-pks! (t2/table-name :model/User)
                                                  {:first_name  "Howard"
                                                   :last_name   "Hughes"
                                                   :email       "howard@aircraft.com"
                                                   :password    "superstrong"
                                                   :date_joined [:now]})
            card        {:visualization_settings visualization-settings}
            revision-id (t2/insert-returning-pks! (t2/table-name :model/Revision)
                                                  {:model     "Card"
                                                   :model_id  1 ;; TODO: this could be a foreign key in the future
                                                   :user_id   user-id
                                                   :object    (json/encode card)
                                                   :timestamp [:now]})]
        (migrate!)
        (testing "legacy column_settings are updated"
          (is (= expected
                 (-> (t2/query-one {:select [:object]
                                    :from   [:revision]
                                    :where  [:= :id revision-id]})
                     :object
                     json/decode
                     (get "visualization_settings")))))
        (testing "legacy column_settings are updated to the current format"
          (is (= (-> visualization-settings
                     (->> (lib/normalize ::lib.schema.visualization/visualization-settings))
                     walk/stringify-keys)
                 (-> (t2/query-one {:select [:object]
                                    :from   [:revision]
                                    :where  [:= :id revision-id]})
                     :object
                     json/decode
                     (get "visualization_settings")))))
        (testing "visualization_settings are equivalent before and after migration"
          (is (= (-> visualization-settings
                     (->> (lib/normalize ::lib.schema.visualization/visualization-settings)))
                 (-> (t2/query-one {:select [:object]
                                    :from   [:revision]
                                    :where  [:= :id revision-id]})
                     :object
                     json/decode
                     (get "visualization_settings")
                     (->> (lib/normalize ::lib.schema.visualization/visualization-settings))))))))))

(deftest ^:mb/old-migrations-test revision-add-join-alias-to-column-settings-field-refs-test
  (testing "Migrations v47.00-034: update visualization_settings.column_settings legacy field refs"
    (impl/test-migrations ["v47.00-034"] [migrate!]
      (let [visualization-settings
            {"column_settings" (-> {["ref" ["field" 1 {"join-alias" "Joined table"}]]         {"column_title" "THIS SHOULD TAKE PRECENDCE"}
                                    ["ref" ["field" 1 nil]]                                   {"column_title" "THIS SHOULD NOT TAKE PRECEDENCE"}
                                    ["ref" ["field" 2 {"source-field" 3}]]                    {"column_title" "2"}
                                    ["ref" ["field" "column_name" {"base-type" "type/Text"}]] {"column_title" "3"}
                                    ["name" "column_name"]                                    {"column_title" "4"}}
                                   (update-keys json/encode))}
            expected
            {"column_settings" (-> {["ref" ["field" 1 {"join-alias" "Joined table"}]]             {"column_title" "THIS SHOULD TAKE PRECENDCE"}
                                    ["ref" ["field" 1 nil]]                                       {"column_title" "THIS SHOULD NOT TAKE PRECEDENCE"}
                                    ["ref" ["field" 2 {"source-field" 3}]]                        {"column_title" "2"}
                                    ["ref" ["field" 2 {"source-field" 3
                                                       "join-alias"   "Joined table"}]]           {"column_title" "2"}
                                    ["ref" ["field" "column_name" {"base-type" "type/Text"}]]     {"column_title" "3"}
                                    ["ref" ["field" "column_name" {"base-type"  "type/Text"
                                                                   "join-alias" "Joined table"}]] {"column_title" "3"}
                                    ["name" "column_name"]                                        {"column_title" "4"}}
                                   (update-keys json/encode))}
            card        {:visualization_settings visualization-settings
                         :dataset_query          {:database 1
                                                  :query    {:joins        [{:alias        "Joined table"
                                                                             :condition    [:=
                                                                                            [:field 43 nil]
                                                                                            [:field 46 {:join-alias "Joined table"}]]
                                                                             :fields       :all
                                                                             :source-table 5}]
                                                             :source-table 2}
                                                  :type     :query}}
            user-id     (t2/insert-returning-pks! (t2/table-name :model/User)
                                                  {:first_name  "Howard"
                                                   :last_name   "Hughes"
                                                   :email       "howard@aircraft.com"
                                                   :password    "superstrong"
                                                   :date_joined [:now]})
            revision-id (t2/insert-returning-pks! (t2/table-name :model/Revision)
                                                  {:model     "Card"
                                                   :model_id  1 ;; TODO: this could be a foreign key in the future
                                                   :user_id   user-id
                                                   :object    (json/encode card)
                                                   :timestamp [:now]})]
        (migrate!)
        (testing "column_settings field refs are updated"
          (is (= expected
                 (-> (t2/query-one {:select [:object]
                                    :from   [:revision]
                                    :where  [:= :id revision-id]})
                     :object
                     json/decode
                     (get "visualization_settings")))))
        (migrate! :down 46)
        (testing "down migration restores original visualization_settings, except it's okay if join-alias are missing"
          (is (= (m/dissoc-in visualization-settings
                              ["column_settings" (json/encode ["ref" ["field" 1 {"join-alias" "Joined table"}]])])
                 (-> (t2/query-one {:select [:object]
                                    :from   [:revision]
                                    :where  [:= :id revision-id]})
                     :object
                     json/decode
                     (get "visualization_settings")))))))))

(deftest ^:mb/old-migrations-test migrate-legacy-dashboard-card-column-settings-field-refs-test
  (testing "Migrations v47.00-043: update report_dashboardcard.visualization_settings.column_settings legacy field refs"
    (impl/test-migrations ["v47.00-043"] [migrate!]
      (let [visualization-settings
            {"column_settings" (-> {["name" "column_name"]                              {"column_title" "ID6"},
                                    ["ref" ["field-literal" "column_name" "type/Text"]] {"column_title" "ID5"},
                                    ["ref" ["field-id" 39]]                             {"column_title" "ID1"},
                                    ["ref" ["field" 40 nil]]                            {"column_title" "ID2"},
                                    ["ref" ["fk->" ["field-id" 39] ["field-id" 40]]]    {"column_title" "ID3"},
                                    ["ref" ["fk->" 41 42]]                              {"column_title" "ID4"}}
                                   (update-keys json/encode))}
            expected
            {"column_settings" (-> {["name" "column_name"]                                    {"column_title" "ID6"},
                                    ["ref" ["field" "column_name" {"base-type" "type/Text"}]] {"column_title" "ID5"},
                                    ["ref" ["field" 39 nil]]                                  {"column_title" "ID1"},
                                    ["ref" ["field" 40 nil]]                                  {"column_title" "ID2"},
                                    ["ref" ["field" 40 {"source-field" 39}]]                  {"column_title" "ID3"},
                                    ["ref" ["field" 42 {"source-field" 41}]]                  {"column_title" "ID4"}}
                                   (update-keys json/encode))}
            user-id     (t2/insert-returning-pks! (t2/table-name :model/User)
                                                  {:first_name  "Howard"
                                                   :last_name   "Hughes"
                                                   :email       "howard@aircraft.com"
                                                   :password    "superstrong"
                                                   :date_joined [:now]})
            database-id (t2/insert-returning-pks! (t2/table-name :model/Database)
                                                  {:name       "DB"
                                                   :engine     "h2"
                                                   :created_at [:now]
                                                   :updated_at [:now]
                                                   :details    "{}"})
            card-id     (t2/insert-returning-pks! (t2/table-name :model/Card)
                                                  {:name                   "My Saved Question"
                                                   :created_at             [:now]
                                                   :updated_at             [:now]
                                                   :creator_id             user-id
                                                   :display                "table"
                                                   :dataset_query          "{}"
                                                   :visualization_settings "{}"
                                                   :database_id            database-id
                                                   :collection_id          nil})
            dashboard-id (t2/insert-returning-pks! :model/Dashboard {:name                "My Dashboard"
                                                                     :creator_id          user-id
                                                                     :parameters          []})
            dashcard-id  (t2/insert-returning-pks! :model/DashboardCard {:dashboard_id dashboard-id
                                                                         :visualization_settings (json/encode visualization-settings)
                                                                         :card_id      card-id
                                                                         :size_x       4
                                                                         :size_y       4
                                                                         :col          1
                                                                         :row          1})]
        (migrate!)
        (testing "legacy column_settings are updated"
          (is (= expected
                 (-> (t2/query-one {:select [:visualization_settings]
                                    :from   [:report_dashboardcard]
                                    :where  [:= :id dashcard-id]})
                     :visualization_settings
                     json/decode))))
        (testing "legacy column_settings are updated to the current format"
          (is (= (-> visualization-settings
                     (->> (lib/normalize ::lib.schema.visualization/visualization-settings))
                     walk/stringify-keys)
                 (-> (t2/query-one {:select [:visualization_settings]
                                    :from   [:report_dashboardcard]
                                    :where  [:= :id dashcard-id]})
                     :visualization_settings
                     json/decode))))
        (testing "visualization_settings are equivalent before and after migration"
          (is (= (-> visualization-settings
                     (->> (lib/normalize ::lib.schema.visualization/visualization-settings)))
                 (-> (t2/query-one {:select [:visualization_settings]
                                    :from   [:report_dashboardcard]
                                    :where  [:= :id dashcard-id]})
                     :visualization_settings
                     json/decode
                     (->> (lib/normalize ::lib.schema.visualization/visualization-settings))))))))))

(deftest ^:mb/old-migrations-test add-join-alias-to-dashboard-card-visualization-settings-field-refs-test
  (testing "Migrations v47.00-044: update report_dashboardcard.visualization_settings.column_settings legacy field refs"
    (impl/test-migrations ["v47.00-044"] [migrate!]
      (let [result_metadata
            [{:field_ref [:field 1 nil]}
             {:field_ref [:field 1 {:join-alias "Self-joined Table"}]}
             {:field_ref [:field 2 {:source-field 3}]}
             {:field_ref [:field 3 {:temporal-unit "default"}]}
             {:field_ref [:field 4 {:join-alias "Self-joined Table"
                                    :binning {:strategy "default"}}]}
             {:field_ref [:field "column_name" {:base-type :type/Text}]}
             {:field_ref [:name "column_name"]}]
            visualization-settings
            {"column_settings" (-> {["ref" ["field" 1 nil]]                                   {"column_title" "1"}
                                    ["ref" ["field" 2 {"source-field" 3}]]                    {"column_title" "2"}
                                    ["ref" ["field" 3 nil]]                                   {"column_title" "3"}
                                    ["ref" ["field" 4 nil]]                                   {"column_title" "4"}
                                    ["ref" ["field" "column_name" {"base-type" "type/Text"}]] {"column_title" "5"}
                                    ["name" "column_name"]                                    {"column_title" "6"}}
                                   (update-keys json/encode))}
            expected
            {"column_settings" (-> {["ref" ["field" 1 nil]]                                   {"column_title" "1"}
                                    ["ref" ["field" 1 {"join-alias" "Self-joined Table"}]]    {"column_title" "1"}
                                    ["ref" ["field" 2 {"source-field" 3}]]                    {"column_title" "2"}
                                    ["ref" ["field" 3 nil]]                                   {"column_title" "3"}
                                    ["ref" ["field" 4 {"join-alias" "Self-joined Table"}]]    {"column_title" "4"}
                                    ["ref" ["field" "column_name" {"base-type" "type/Text"}]] {"column_title" "5"}
                                    ["name" "column_name"]                                    {"column_title" "6"}}
                                   (update-keys json/encode))}
            user-id     (t2/insert-returning-pks! (t2/table-name :model/User)
                                                  {:first_name  "Howard"
                                                   :last_name   "Hughes"
                                                   :email       "howard@aircraft.com"
                                                   :password    "superstrong"
                                                   :date_joined [:now]})
            database-id (t2/insert-returning-pks! (t2/table-name :model/Database)
                                                  {:name       "DB"
                                                   :engine     "h2"
                                                   :created_at [:now]
                                                   :updated_at [:now]
                                                   :details    "{}"})
            card-id     (t2/insert-returning-pks! (t2/table-name :model/Card)
                                                  {:name                   "My Saved Question"
                                                   :created_at             [:now]
                                                   :updated_at             [:now]
                                                   :creator_id             user-id
                                                   :display                "table"
                                                   :dataset_query          "{}"
                                                   :result_metadata        (json/encode result_metadata)
                                                   :visualization_settings "{}"
                                                   :database_id            database-id
                                                   :collection_id          nil})
            dashboard-id (t2/insert-returning-pks! :model/Dashboard {:name                "My Dashboard"
                                                                     :creator_id          user-id
                                                                     :parameters          []})
            dashcard-id  (t2/insert-returning-pks! :model/DashboardCard {:dashboard_id dashboard-id
                                                                         :visualization_settings (json/encode visualization-settings)
                                                                         :card_id      card-id
                                                                         :size_x       4
                                                                         :size_y       4
                                                                         :col          1
                                                                         :row          1})]
        (migrate!)
        (testing "After the migration, column_settings field refs are updated to include join-alias"
          (is (= expected
                 (-> (t2/query-one {:select [:visualization_settings]
                                    :from   [:report_dashboardcard]
                                    :where  [:= :id dashcard-id]})
                     :visualization_settings
                     json/decode))))
        (migrate! :down 46)
        (testing "After reversing the migration, column_settings field refs are updated to remove join-alias"
          (is (= visualization-settings
                 (-> (t2/query-one {:select [:visualization_settings]
                                    :from   [:report_dashboardcard]
                                    :where  [:= :id dashcard-id]})
                     :visualization_settings
                     json/decode))))))))

(deftest ^:mb/old-migrations-test revision-migrate-legacy-dashboard-card-column-settings-field-refs-test
  (testing "Migrations v47.00-045: update dashboard cards' visualization_settings.column_settings legacy field refs"
    (impl/test-migrations ["v47.00-045"] [migrate!]
      (let [visualization-settings
            {"column_settings" (-> {["name" "column_name"]                              {"column_title" "ID6"},
                                    ["ref" ["field-literal" "column_name" "type/Text"]] {"column_title" "ID5"},
                                    ["ref" ["field-id" 39]]                             {"column_title" "ID1"},
                                    ["ref" ["field" 40 nil]]                            {"column_title" "ID2"},
                                    ["ref" ["fk->" ["field-id" 39] ["field-id" 40]]]    {"column_title" "ID3"},
                                    ["ref" ["fk->" 41 42]]                              {"column_title" "ID4"}}
                                   (update-keys json/encode))}
            expected
            {"column_settings" (-> {["name" "column_name"]                                    {"column_title" "ID6"},
                                    ["ref" ["field" "column_name" {"base-type" "type/Text"}]] {"column_title" "ID5"},
                                    ["ref" ["field" 39 nil]]                                  {"column_title" "ID1"},
                                    ["ref" ["field" 40 nil]]                                  {"column_title" "ID2"},
                                    ["ref" ["field" 40 {"source-field" 39}]]                  {"column_title" "ID3"},
                                    ["ref" ["field" 42 {"source-field" 41}]]                  {"column_title" "ID4"}}
                                   (update-keys json/encode))}
            user-id     (t2/insert-returning-pks! (t2/table-name :model/User)
                                                  {:first_name  "Howard"
                                                   :last_name   "Hughes"
                                                   :email       "howard@aircraft.com"
                                                   :password    "superstrong"
                                                   :date_joined [:now]})
            dashboard   {:cards [{:visualization_settings visualization-settings}]}
            revision-id (t2/insert-returning-pks! (t2/table-name :model/Revision)
                                                  {:model     "Dashboard"
                                                   :model_id  1
                                                   :user_id   user-id
                                                   :object    (json/encode dashboard)
                                                   :timestamp [:now]})]
        (migrate!)
        (testing "legacy column_settings are updated"
          (is (= expected
                 (-> (t2/query-one {:select [:object]
                                    :from   [:revision]
                                    :where  [:= :id revision-id]})
                     :object
                     json/decode
                     (get-in ["cards" 0 "visualization_settings"])))))
        (testing "legacy column_settings are updated to the current format"
          (is (= (-> visualization-settings
                     (->> (lib/normalize ::lib.schema.visualization/visualization-settings))
                     walk/stringify-keys)
                 (-> (t2/query-one {:select [:object]
                                    :from   [:revision]
                                    :where  [:= :id revision-id]})
                     :object
                     json/decode
                     (get-in ["cards" 0 "visualization_settings"])))))
        (testing "visualization_settings are equivalent before and after migration"
          (is (= (-> visualization-settings
                     (->> (lib/normalize ::lib.schema.visualization/visualization-settings)))
                 (-> (t2/query-one {:select [:object]
                                    :from   [:revision]
                                    :where  [:= :id revision-id]})
                     :object
                     json/decode
                     (get-in ["cards" 0 "visualization_settings"])
                     (->> (lib/normalize ::lib.schema.visualization/visualization-settings))))))))))

(deftest ^:mb/old-migrations-test revision-add-join-alias-to-dashboard-card-column-settings-field-refs-test
  (testing "Migrations v47.00-046: update dashboard cards' visualization_settings.column_settings legacy field refs"
    (impl/test-migrations ["v47.00-046"] [migrate!]
      (let [visualization-settings
            {"column_settings" (-> {["ref" ["field" 1 {"join-alias" "Joined table"}]]         {"column_title" "THIS SHOULD TAKE PRECENDCE"}
                                    ["ref" ["field" 1 nil]]                                   {"column_title" "THIS SHOULD NOT TAKE PRECEDENCE"}
                                    ["ref" ["field" 2 {"source-field" 3}]]                    {"column_title" "2"}
                                    ["ref" ["field" "column_name" {"base-type" "type/Text"}]] {"column_title" "3"}
                                    ["name" "column_name"]                                    {"column_title" "4"}}
                                   (update-keys json/encode))}
            expected
            {"column_settings" (-> {["ref" ["field" 1 {"join-alias" "Joined table"}]]             {"column_title" "THIS SHOULD TAKE PRECENDCE"}
                                    ["ref" ["field" 1 nil]]                                       {"column_title" "THIS SHOULD NOT TAKE PRECEDENCE"}
                                    ["ref" ["field" 2 {"source-field" 3}]]                        {"column_title" "2"}
                                    ["ref" ["field" 2 {"source-field" 3
                                                       "join-alias"   "Joined table"}]]           {"column_title" "2"}
                                    ["ref" ["field" "column_name" {"base-type" "type/Text"}]]     {"column_title" "3"}
                                    ["ref" ["field" "column_name" {"base-type"  "type/Text"
                                                                   "join-alias" "Joined table"}]] {"column_title" "3"}
                                    ["name" "column_name"]                                        {"column_title" "4"}}
                                   (update-keys json/encode))}
            user-id            (t2/insert-returning-pks! (t2/table-name :model/User)
                                                         {:first_name  "Howard"
                                                          :last_name   "Hughes"
                                                          :email       "howard@aircraft.com"
                                                          :password    "superstrong"
                                                          :date_joined [:now]})
            database-id        (t2/insert-returning-pks! (t2/table-name :model/Database)
                                                         {:name       "DB"
                                                          :engine     "h2"
                                                          :created_at [:now]
                                                          :updated_at [:now]
                                                          :details    "{}"})
            [card-id]          (t2/insert-returning-pks! (t2/table-name :model/Card)
                                                         {:name                   "My Saved Question"
                                                          :created_at             [:now]
                                                          :updated_at             [:now]
                                                          :creator_id             user-id
                                                          :display                "table"
                                                          :dataset_query          (json/encode {:database 1
                                                                                                :query    {:joins [{:alias        "Joined table"
                                                                                                                    :condition    [:=
                                                                                                                                   [:field 43 nil]
                                                                                                                                   [:field 46 {:join-alias "Joined table"}]]
                                                                                                                    :fields       :all
                                                                                                                    :source-table 5}]
                                                                                                           :source-table 2}
                                                                                                :type     :query})
                                                          :result_metadata        "{}"
                                                          :visualization_settings "{}"
                                                          :database_id            database-id
                                                          :collection_id          nil})
            dashboard   {:cards [{:card_id                card-id
                                  :visualization_settings visualization-settings}]}
            revision-id (t2/insert-returning-pks! (t2/table-name :model/Revision)
                                                  {:model     "Dashboard"
                                                   :model_id  1
                                                   :user_id   user-id
                                                   :object    (json/encode dashboard)
                                                   :timestamp [:now]})]
        (migrate!)
        (testing "column_settings field refs are updated"
          (is (= expected
                 (-> (t2/query-one {:select [:object]
                                    :from   [:revision]
                                    :where  [:= :id revision-id]})
                     :object
                     json/decode
                     (get-in ["cards" 0 "visualization_settings"])))))
        (migrate! :down 46)
        (testing "down migration restores original visualization_settings, except it's okay if join-alias are missing"
          (is (= (m/dissoc-in visualization-settings
                              ["column_settings" (json/encode ["ref" ["field" 1 {"join-alias" "Joined table"}]])])
                 (-> (t2/query-one {:select [:object]
                                    :from   [:revision]
                                    :where  [:= :id revision-id]})
                     :object
                     json/decode
                     (get-in ["cards" 0 "visualization_settings"])))))))))

;;;
;;; 48 tests
;;;

(deftest ^:mb/old-migrations-test migrate-database-options-to-database-settings-test
  (let [do-test
        (fn [encrypted?]
          (impl/test-migrations ["v48.00-001" "v48.00-002"] [migrate!]
            (let [default-db                {:name       "DB"
                                             :engine     "postgres"
                                             :created_at [:now]
                                             :updated_at [:now]}
                  success-id                (first (t2/insert-returning-pks!
                                                    :model/Database
                                                    (merge default-db
                                                           {:options  (json/encode {:persist-models-enabled true})
                                                            :settings {:database-enable-actions true}})))
                  options-nil-settings-id   (first (t2/insert-returning-pks!
                                                    :model/Database
                                                    (merge default-db
                                                           {:options  (json/encode {:persist-models-enabled true})
                                                            :settings nil})))
                  options-empty-settings-id (first (t2/insert-returning-pks!
                                                    :model/Database
                                                    (merge default-db
                                                           {:options  (json/encode {:persist-models-enabled true})
                                                            :settings {}})))
                  nil-options-id            (first (t2/insert-returning-pks!
                                                    :model/Database
                                                    (merge default-db
                                                           {:options  nil
                                                            :settings {:database-enable-actions true}})))
                  empty-options-id          (first (t2/insert-returning-pks!
                                                    :model/Database
                                                    (merge default-db
                                                           {:options  "{}"
                                                            :settings {:database-enable-actions true}})))]
              (testing "fowward migration\n"
                (when encrypted?
                  (testing "make sure the settings is encrypted before the migration"
                    (is (true? (encryption/possibly-encrypted-string?
                                (:settings (t2/query-one {:select [:settings]
                                                          :from [:metabase_database]
                                                          :where [[:= :id success-id]]})))))))
                (migrate!)
                (when encrypted?
                  (testing "make sure the settings is encrypted after the migration"
                    (is (true? (encryption/possibly-encrypted-string?
                                (:settings (t2/query-one {:select [:settings]
                                                          :from [:metabase_database]
                                                          :where [[:= :id success-id]]})))))))
                (testing "the options is merged into settings correctly"
                  (is (= {:persist-models-enabled true
                          :database-enable-actions true}
                         (t2/select-one-fn :settings :model/Database :id success-id)))
                  (testing "even when settings is nil"
                    (is (= {:persist-models-enabled true}
                           (t2/select-one-fn :settings :model/Database :id options-nil-settings-id))))
                  (testing "even when settings is empty"
                    (is (= {:persist-models-enabled true}
                           (t2/select-one-fn :settings :model/Database :id options-empty-settings-id)))))
                (testing "nil or empty options doesn't break migration"
                  (is (= {:database-enable-actions true}
                         (t2/select-one-fn :settings :model/Database :id nil-options-id)))
                  (is (= {:database-enable-actions true}
                         (t2/select-one-fn :settings :model/Database :id empty-options-id)))))
              (testing "rollback migration"
                (migrate! :down 46)
                (testing "the persist-models-enabled is assoced back to options"
                  (is (= {:options  "{\"persist-models-enabled\":true}"
                          :settings {:database-enable-actions true}}
                         (t2/select-one [:model/Database :settings :options] :id success-id))))
                (testing "if settings doesn't have :persist-models-enabled, then options is empty map"
                  (is (= {:options  nil
                          :settings {:database-enable-actions true}}
                         (t2/select-one [:model/Database :settings :options] :id empty-options-id))))))))]
    (do-test false)
    (encryption-test/with-secret-key "dont-tell-anyone-about-this"
      (do-test true))))

(defn- fix-click-thru [card dash]
  (:visualization_settings
   (#'custom-migrations/fix-click-through {:id                     1
                                           :dashcard_visualization dash
                                           :card_visualization     card})))

(deftest ^:mb/old-migrations-test ^:parallel fix-click-through-test
  (testing "toplevel"
    (let [card {"some_setting:"       {"foo" 123}
                "click_link_template" "http://example.com/{{col_name}}"
                "click"               "link"}
          dash {"other_setting" {"bar" 123}}]
      (is (= {"other_setting"  {"bar" 123}
              "click_behavior" {"type"         "link"
                                "linkType"     "url"
                                "linkTemplate" "http://example.com/{{col_name}}"}}
             (fix-click-thru card dash))))))

(deftest ^:mb/old-migrations-test ^:parallel fix-click-through-test-2
  (testing "top level disabled"
    (let [card {"some_setting:"       {"foo" 123}
                "click_link_template" "http://example.com/{{col_name}}"
                "click"               "link"}
          dash {"other_setting"       {"bar" 123}
                "click_link_template" "http://example.com/{{col_name}}"
                "click"               "menu"}]
      ;; click: "menu" turned off the custom drill through so it's not migrated. Dropping click and click_link_template
      ;; would be fine but isn't needed.
      (is (nil? (fix-click-thru card dash))))))

(deftest ^:mb/old-migrations-test ^:parallel fix-click-through-test-3
  (testing "column settings"
    (let [card {"some_setting" {"foo" 123}
                "column_settings"
                {"[\"ref\",[\"field-id\",1]]"
                 {"view_as"       "link"
                  "link_template" "http://example.com/{{id}}"
                  "link_text"     "here is my id: {{id}}"}}}
          dash {"other_setting" {"bar" 123}
                "column_settings"
                {"[\"ref\",[\"field-id\",1]]" {"fun_formatting" "foo"}
                 "[\"ref\",[\"field-id\",2]]" {"other_fun_formatting" 123}}}]
      (is (= {"other_setting" {"bar" 123}
              "column_settings"
              {"[\"ref\",[\"field-id\",1]]"
               {"fun_formatting" "foo"
                "click_behavior" {"type"             "link"
                                  "linkType"         "url"
                                  "linkTemplate"     "http://example.com/{{id}}"
                                  "linkTextTemplate" "here is my id: {{id}}"}}
               "[\"ref\",[\"field-id\",2]]"
               {"other_fun_formatting" 123}}}
             (fix-click-thru card dash))))))

(deftest ^:mb/old-migrations-test ^:parallel fix-click-through-test-4
  (testing "manually updated new behavior"
    (let [card {"some_setting"        {"foo" 123}
                "click_link_template" "http://example.com/{{col_name}}"
                "click"               "link"}
          dash {"other_setting"  {"bar" 123}
                "click_behavior" {"type"         "link"
                                  "linkType"     "url"
                                  "linkTemplate" "http://example.com/{{other_col_name}}"}}]
      (is (nil? (fix-click-thru card dash))))))

(deftest ^:mb/old-migrations-test ^:parallel fix-click-through-test-5
  (testing "Manually updated to new behavior on Column"
    (let [card {"some_setting" {"foo" 123},
                "column_settings"
                {"[\"ref\",[\"field-id\",1]]"
                 {"view_as"                  "link"
                  "link_template"            "http://example.com/{{id}}"
                  "other_special_formatting" "currency"}
                 "[\"ref\",[\"field-id\",2]]"
                 {"view_as"              "link",
                  "link_template"        "http://example.com/{{something_else}}",
                  "other_fun_formatting" 0}}}
          dash {"other_setting" {"bar" 123}
                "column_settings"
                {"[\"ref\",[\"field-id\",1]]"
                 {"click_behavior"
                  {"type"         "link"
                   "linkType"     "url"
                   "linkTemplate" "http://example.com/{{id}}"}}
                 "[\"ref\",[\"field-id\",2]]"
                 {"other_fun_formatting" 123}}}]
      (is (= {"other_setting" {"bar" 123}
              "column_settings"
              {"[\"ref\",[\"field-id\",1]]"
               {"click_behavior"
                {"type"         "link",
                 "linkType"     "url",
                 "linkTemplate" "http://example.com/{{id}}"}}
               "[\"ref\",[\"field-id\",2]]"
               {"other_fun_formatting" 123,
                "click_behavior"
                {"type"         "link",
                 "linkType"     "url",
                 "linkTemplate" "http://example.com/{{something_else}}"}}}}
             (fix-click-thru card dash))))))

(deftest ^:mb/old-migrations-test ^:parallel fix-click-through-test-6
  (testing "If there is migration eligible on dash but also new style on dash, new style wins"
    (let [dash {"column_settings"
                {"[\"ref\",[\"field-id\",4]]"
                 {"view_as"       "link"
                  "link_template" "http://old" ;; this stuff could be migrated
                  "link_text"     "old"
                  "column_title"  "column title"
                  "click_behavior"
                  {"type"             "link",
                   "linkType"         "url", ;; but there is already a new style and it wins
                   "linkTemplate"     "http://new",
                   "linkTextTemplate" "new"}}}}]
      ;; no change
      (is (nil? (fix-click-thru nil dash))))))

(deftest ^:mb/old-migrations-test ^:parallel fix-click-through-test-7
  (testing "flamber case"
    (let [card {"column_settings"
                {"[\"ref\",[\"field-id\",4]]"
                 {"view_as"       "link"
                  "link_template" "http//localhost/?QCDT&{{CATEGORY}}"
                  "link_text"     "MyQCDT {{CATEGORY}}"
                  "column_title"  "QCDT Category"}
                 "[\"ref\",[\"field-id\",6]]"
                 {"view_as"       "link"
                  "column_title"  "QCDT Rating"
                  "link_text"     "Rating {{RATING}}"
                  "link_template" "http//localhost/?QCDT&{{RATING}}"
                  "prefix"        "prefix-"
                  "suffix"        "-suffix"}
                 "[\"ref\",[\"field-id\",5]]"
                 {"view_as"       nil
                  "link_text"     "QCDT was disabled"
                  "link_template" "http//localhost/?QCDT&{{TITLE}}"
                  "column_title"  "(QCDT disabled) Title"}}
                "table.pivot_column" "CATEGORY"
                "table.cell_column"  "PRICE"}
          dash {"table.cell_column"  "PRICE"
                "table.pivot_column" "CATEGORY"
                "column_settings"
                {"[\"ref\",[\"field-id\",5]]"
                 {"view_as"       nil
                  "link_text"     "QCDT was disabled"
                  "link_template" "http//localhost/?QCDT&{{TITLE}}"
                  "column_title"  "(QCDT disabled) Title"}
                 "[\"ref\",[\"field-id\",4]]"
                 {"view_as"       "link"
                  "link_template" "http//localhost/?QCDT&{{CATEGORY}}"
                  "link_text"     "MyQCDT {{CATEGORY}}"
                  "column_title"  "QCDT Category"
                  "click_behavior"
                  {"type"             "link"
                   "linkType"         "url"
                   "linkTemplate"     "http//localhost/?CB&{{CATEGORY}}"
                   "linkTextTemplate" "MyCB {{CATEGORY}}"}}
                 "[\"ref\",[\"field-id\",6]]"
                 {"view_as"       "link"
                  "column_title"  "QCDT Rating"
                  "link_text"     "Rating {{RATING}}"
                  "link_template" "http//localhost/?QCDT&{{RATING}}"
                  "prefix"        "prefix-"
                  "suffix"        "-suffix"}}
                "card.title"         "Table with QCDT - MANUALLY ADDED CB 37"}]
      (is (= {"card.title"         "Table with QCDT - MANUALLY ADDED CB 37"
              "column_settings"
              {"[\"ref\",[\"field-id\",4]]"
               {"column_title"  "QCDT Category"
                "view_as"       "link"
                "link_template" "http//localhost/?QCDT&{{CATEGORY}}"
                "link_text"     "MyQCDT {{CATEGORY}}"
                "click_behavior"
                {"type"             "link"
                 "linkType"         "url"
                 "linkTemplate"     "http//localhost/?CB&{{CATEGORY}}"
                 "linkTextTemplate" "MyCB {{CATEGORY}}"}}
               "[\"ref\",[\"field-id\",5]]"
               {"link_text"     "QCDT was disabled"
                "column_title"  "(QCDT disabled) Title"
                "link_template" "http//localhost/?QCDT&{{TITLE}}"}
               "[\"ref\",[\"field-id\",6]]"
               {"prefix"        "prefix-"
                "suffix"        "-suffix"
                "column_title"  "QCDT Rating"
                "view_as"       "link"
                "link_text"     "Rating {{RATING}}"
                "link_template" "http//localhost/?QCDT&{{RATING}}"
                "click_behavior"
                {"type"             "link"
                 "linkType"         "url"
                 "linkTemplate"     "http//localhost/?QCDT&{{RATING}}"
                 "linkTextTemplate" "Rating {{RATING}}"}}}
              "table.cell_column"  "PRICE"
              "table.pivot_column" "CATEGORY"}
             (fix-click-thru card dash))))))

(deftest ^:mb/old-migrations-test ^:parallel fix-click-through-general-test
  (testing "general case"
    (let [card-vis              {"column_settings"
                                 {"[\"ref\",[\"field-id\",2]]"
                                  {"view_as"       "link",
                                   "link_template" "http://example.com/{{ID}}",
                                   "link_text"     "here's an id: {{ID}}"},
                                  "[\"ref\",[\"field-id\",6]]"
                                  {"view_as"       "link",
                                   "link_template" "http://example.com//{{id}}",
                                   "link_text"     "here is my id: {{id}}"}},
                                 "table.pivot_column"  "QUANTITY",
                                 "table.cell_column"   "DISCOUNT",
                                 "click"               "link",
                                 "click_link_template" "http://example.com/{{count}}",
                                 "graph.dimensions"    ["CREATED_AT"],
                                 "graph.metrics"       ["count"],
                                 "graph.show_values"   true}
          original-dashcard-vis {"click"            "link",
                                 "click_link_template"
                                 "http://localhost:3001/?year={{CREATED_AT}}&cat={{CATEGORY}}&count={{count}}",
                                 "graph.dimensions" ["CREATED_AT" "CATEGORY"],
                                 "graph.metrics"    ["count"]}
          fixed                 (#'custom-migrations/fix-click-through {:id                     1,
                                                                        :card_visualization     card-vis
                                                                        :dashcard_visualization original-dashcard-vis})]
      (is (= {:id 1,
              :visualization_settings
              {"graph.dimensions"    ["CREATED_AT" "CATEGORY"],
               "graph.metrics"       ["count"],
               "click"               "link",
               "click_link_template" "http://localhost:3001/?year={{CREATED_AT}}&cat={{CATEGORY}}&count={{count}}",
               "click_behavior"
               {"type"         "link",
                "linkType"     "url",
                "linkTemplate" "http://localhost:3001/?year={{CREATED_AT}}&cat={{CATEGORY}}&count={{count}}"},
               "column_settings"
               ;; note none of this keywordizes keys in json parsing since these structures are gross as keywords
               {"[\"ref\",[\"field-id\",2]]"
                {"click_behavior"
                 {"type"             "link",
                  "linkType"         "url",
                  "linkTemplate"     "http://example.com/{{ID}}",
                  "linkTextTemplate" "here's an id: {{ID}}"}},
                "[\"ref\",[\"field-id\",6]]"
                {"click_behavior"
                 {"type"             "link",
                  "linkType"         "url",
                  "linkTemplate"     "http://example.com//{{id}}",
                  "linkTextTemplate" "here is my id: {{id}}"}}}}}
             fixed))
      (testing "won't fix if fix is already applied"
        ;; a customer got a custom script from flamber (for which this is making that fix available for everyone. See
        ;; #15014)
        (is (= nil (#'custom-migrations/fix-click-through
                    {:id                     1
                     :card_visualization     card-vis
                     :dashcard_visualization (:visualization_settings fixed)})))))))

(deftest ^:mb/old-migrations-test ^:parallel fix-click-through-general-test-2
  (testing "ignores columns when `view_as` is null"
    (let [card-viz {"column_settings"
                    {"normal"
                     ;; this one is view_as link so we should get it
                     {"view_as"       "link",
                      "link_template" "dash",
                      "link_text"     "here's an id: {{ID}}"}
                     "null-view-as"
                     {"view_as"       nil
                      "link_template" "i should not be present",
                      "link_text"     "i should not be present"}}}
          dash-viz {}]
      (is (= ["normal"]
             (keys (get-in
                    (#'custom-migrations/fix-click-through {:id                     1
                                                            :card_visualization     card-viz
                                                            :dashcard_visualization dash-viz})
                    [:visualization_settings "column_settings"])))))))

(deftest ^:mb/old-migrations-test migrate-click-through-test
  (let [expect-correct-settings!
        (fn [f]
          (let [card-vis       (json/encode
                                {"column_settings"
                                 {"[\"ref\",[\"field-id\",2]]"
                                  {"view_as"       "link",
                                   "link_template" "http://example.com/{{ID}}",
                                   "link_text"     "here's an id: {{ID}}"},
                                  "[\"ref\",[\"field-id\",6]]"
                                  {"view_as"       "link",
                                   "link_template" "http://example.com//{{id}}",
                                   "link_text"     "here is my id: {{id}}"}},
                                 "table.pivot_column"  "QUANTITY",
                                 "table.cell_column"   "DISCOUNT",
                                 "click"               "link",
                                 "click_link_template" "http://example.com/{{count}}",
                                 "graph.dimensions"    ["CREATED_AT"],
                                 "graph.metrics"       ["count"],
                                 "graph.show_values"   true})
                dashcard-vis   (json/encode
                                {"click"            "link",
                                 "click_link_template"
                                 "http://localhost:3001/?year={{CREATED_AT}}&cat={{CATEGORY}}&count={{count}}",
                                 "graph.dimensions" ["CREATED_AT" "CATEGORY"],
                                 "graph.metrics"    ["count"]})
                [user-id]      (t2/insert-returning-pks! (t2/table-name :model/User)
                                                         {:first_name  "Howard"
                                                          :last_name   "Hughes"
                                                          :email       "howard@aircraft.com"
                                                          :password    "superstrong"
                                                          :date_joined [:now]})
                [database-id]  (t2/insert-returning-pks! (t2/table-name :model/Database)
                                                         {:name       "DB"
                                                          :engine     "h2"
                                                          :created_at [:now]
                                                          :updated_at [:now]
                                                          :details    "{}"})
                [card-id]      (t2/insert-returning-pks!
                                :report_card
                                {:visualization_settings card-vis
                                 :display                "table"
                                 :dataset_query          "{}"
                                 :creator_id             user-id
                                 :database_id            database-id
                                 :name                   "My Card"
                                 :created_at             [:now]
                                 :updated_at             [:now]})
                [dashboard-id] (t2/insert-returning-pks! :model/Dashboard {:name       "My Dashboard"
                                                                           :creator_id user-id
                                                                           :parameters []})
                [dashcard-id]  (t2/insert-returning-pks! :model/DashboardCard {:dashboard_id           dashboard-id
                                                                               :visualization_settings dashcard-vis
                                                                               :card_id                card-id
                                                                               :size_x                 4
                                                                               :size_y                 4
                                                                               :col                    1
                                                                               :row                    1})
                expected-settings {:graph.dimensions ["CREATED_AT" "CATEGORY"],
                                   :graph.metrics    ["count"],
                                   :click            "link",
                                   :click_link_template
                                   "http://localhost:3001/?year={{CREATED_AT}}&cat={{CATEGORY}}&count={{count}}"
                                   :click_behavior
                                   {:type         "link",
                                    :linkType     "url",
                                    :linkTemplate "http://localhost:3001/?year={{CREATED_AT}}&cat={{CATEGORY}}&count={{count}}"},
                                   :column_settings
                                   ;; the model keywordizes the json parsing yielding this monstrosity below
                                   {"[\"ref\",[\"field\",2,null]]"
                                    {:click_behavior
                                     {:type             "link",
                                      :linkType         "url",
                                      :linkTemplate     "http://example.com/{{ID}}",
                                      :linkTextTemplate "here's an id: {{ID}}"}},
                                    "[\"ref\",[\"field\",6,null]]"
                                    {:click_behavior
                                     {:type             "link",
                                      :linkType         "url",
                                      :linkTemplate     "http://example.com//{{id}}",
                                      :linkTextTemplate "here is my id: {{id}}"}}}}]
            (f)
            (is (= expected-settings
                   (-> (t2/select-one :model/DashboardCard :id dashcard-id)
                       :visualization_settings)))))]
    (testing "Running the migration from scratch"
      (impl/test-migrations ["v48.00-022"] [migrate!]
        (expect-correct-settings! migrate!)))
    (testing "Running the migration after a previous data-migration still works"
      (impl/test-migrations ["v48.00-022"] [migrate!]
        (expect-correct-settings! (fn []
                                    (#'custom-migrations/migrate-click-through!)
                                    (migrate!)))))))

(defn- get-json-setting
  [setting-k]
  (json/decode (t2/select-one-fn :value :setting :key (name setting-k))))

(defn- call-with-ldap-and-sso-configured! [ldap-group-mappings sso-group-mappings f]
  (mt/with-temporary-raw-setting-values
    [ldap-group-mappings    (json/encode ldap-group-mappings)
     saml-group-mappings    (json/encode sso-group-mappings)
     jwt-group-mappings     (json/encode sso-group-mappings)
     saml-enabled           "true"
     ldap-enabled           "true"
     jwt-enabled            "true"]
    (f)))

(defmacro ^:private with-ldap-and-sso-configured!
  "Run body with ldap and SSO configured, in which SSO will only be configured if enterprise is available"
  [ldap-group-mappings sso-group-mappings & body]
  (binding [setting/*allow-retired-setting-names* true]
    `(call-with-ldap-and-sso-configured! ~ldap-group-mappings ~sso-group-mappings (fn [] ~@body))))

;; The `remove-admin-from-group-mapping-if-needed` migration is written to run in OSS version
;; even though it might make changes to some enterprise-only settings.
;; In order to write tests that runs in both OSS and EE, we can't use
;; [[metabase.settings.models.setting/get]] and [[metabase.test.util/with-temporary-setting-values]]
;; because they require all settings are defined.
;; That's why we use a set of helper functions that get setting directly from DB during tests
(deftest ^:mb/old-migrations-test migrate-remove-admin-from-group-mapping-if-needed-test
  (let [admin-group-id        (u/the-id (perms-group/admin))
        sso-group-mappings    {"group-mapping-a" [admin-group-id (inc admin-group-id)]
                               "group-mapping-b" [admin-group-id (inc admin-group-id) (+ 2 admin-group-id)]}
        ldap-group-mappings   {"dc=metabase,dc=com" [admin-group-id (inc admin-group-id)]}
        sso-expected-mapping  {"group-mapping-a" [(inc admin-group-id)]
                               "group-mapping-b" [(inc admin-group-id) (+ 2 admin-group-id)]}
        ldap-expected-mapping {"dc=metabase,dc=com" [(inc admin-group-id)]}]
    (testing "Remove admin from group mapping for LDAP, SAML, JWT if they are enabled"
      (with-ldap-and-sso-configured! ldap-group-mappings sso-group-mappings
        (#'custom-migrations/migrate-remove-admin-from-group-mapping-if-needed)
        (is (= ldap-expected-mapping (get-json-setting :ldap-group-mappings)))
        (is (= sso-expected-mapping (get-json-setting :jwt-group-mappings)))
        (is (= sso-expected-mapping (get-json-setting :saml-group-mappings)))))
    (testing "remove admin from group mapping for LDAP, SAML, JWT even if they are disabled"
      (with-ldap-and-sso-configured! ldap-group-mappings sso-group-mappings
        (mt/with-temporary-raw-setting-values
          [ldap-enabled "false"
           saml-enabled "false"
           jwt-enabled  "false"]
          (#'custom-migrations/migrate-remove-admin-from-group-mapping-if-needed)
          (is (= ldap-expected-mapping (get-json-setting :ldap-group-mappings)))
          (is (= sso-expected-mapping (get-json-setting :jwt-group-mappings)))
          (is (= sso-expected-mapping (get-json-setting :saml-group-mappings))))))
    (testing "Don't remove admin group if `ldap-sync-admin-group` is enabled"
      (with-ldap-and-sso-configured! ldap-group-mappings sso-group-mappings
        (mt/with-temporary-raw-setting-values
          [ldap-sync-admin-group "true"]
          (#'custom-migrations/migrate-remove-admin-from-group-mapping-if-needed)
          (is (= ldap-group-mappings (get-json-setting :ldap-group-mappings))))))))

(deftest ^:mb/old-migrations-test check-data-migrations-rollback
  ;; We're actually testing `v48.00-024`, but we want the `migrate!` function to run all the migrations in 48
  ;; after rolling back to 47, so we're using `v48.00-000` as the start of the migration range in `test-migrations`
  (impl/test-migrations ["v48.00-000"] [migrate!]
    (testing "we can migrate even if data_migrations is empty"
      ;; 0 because we removed them and fresh db won't trigger any
      (is (= 0 (t2/count :data_migrations)))
      (migrate!))
    (testing "no data_migrations table after v.48.00-024"
      (is (thrown? ExceptionInfo
                   (t2/count :data_migrations))))
    (testing "rollback causes all known data_migrations to reappear"
      (migrate! :down 47)
      ;; 34 because there was a total of 34 data migrations (which are filled on rollback)
      (is (= 34 (t2/count :data_migrations))))))

(defn- table-and-column-of-type
  [ttype]
  (->> (t2/query
        {:select [:table_name :column_name :is_nullable]
         :from   [:information_schema.columns]
         :where  (case (mdb/db-type)
                   :postgres [:and [:= :data_type ttype] [:= :table_schema "public"]]
                   :mysql    [:and [:= :data_type ttype] [:= :table_schema (-> (mdb/data-source) .getConnection .getCatalog)]]
                   :h2       [:= :data_type ttype])})
       (map (fn [{:keys [table_name column_name is_nullable]}]
              [(keyword (u/lower-case-en table_name)) (keyword (u/lower-case-en column_name)) (= is_nullable "YES")]))
       set))

;;;
;;; 49 tests
;;;

(deftest ^:mb/old-migrations-test unify-type-of-time-columns-test
  (impl/test-migrations ["v49.00-054"] [migrate!]
    (let [db-type       (mdb/db-type)
          datetime-type (case db-type
                          :postgres "timestamp without time zone"
                          :h2       "TIMESTAMP"
                          :mysql    "datetime")]
      (testing "Sanity check"
        (is (true? (set/subset?
                    (set (#'custom-migrations/db-type->to-unified-columns db-type))
                    (table-and-column-of-type datetime-type)))))
      (testing "all of our time columns are now converted to timestamp-tz type, only changelog tables are intact"
        (migrate!)
        (is (= #{[:databasechangelog :dateexecuted false] [:databasechangeloglock :lockgranted true]}
               (set (table-and-column-of-type datetime-type)))))
      (testing "downgrade should revert all converted columns to its original type"
        (migrate! :down 48)
        (is (true? (set/subset?
                    (set (#'custom-migrations/db-type->to-unified-columns db-type))
                    (table-and-column-of-type datetime-type)))))
      ;; this is a weird behavior on mariadb that I can only find on CI, but it's nice to have this test anw
      (testing "not nullable timestamp column should not have extra on update"
        (let [user-id (t2/insert-returning-pk! :core_user {:first_name  "Howard"
                                                           :last_name   "Hughes"
                                                           :email       "howard@aircraft.com"
                                                           :password    "superstrong"
                                                           :date_joined [:now]})
              session (t2/insert-returning-instance! :core_session {:user_id    user-id
                                                                    :id         (str (random-uuid))
                                                                    :created_at [:now]})]
          (t2/update! :core_session :id (:id session) {:anti_csrf_token "normal"})
          (testing "created_at shouldn't change if there is an update"
            (is (= (:created_at session)
                   (t2/select-one-fn :created_at :core_session :id (:id session))))))))))

(def ^:private deep-nested-map
  "A 35 level nested map to test for mariadb"
  (reduce (fn [m _]
            (hash-map "a" m))
          {:a 1}
          (range 35)))

(deftest ^:mb/old-migrations-test card-revision-add-type-test
  (impl/test-migrations "v49.2024-01-22T11:52:00" [migrate!]
    (let [user-id          (:id (new-instance-with-default :core_user))
          db-id            (:id (new-instance-with-default :metabase_database))
          card             (new-instance-with-default :report_card {:dataset false :creator_id user-id :database_id db-id})
          model            (new-instance-with-default :report_card {:dataset true :creator_id user-id :database_id db-id})
          card-2           (new-instance-with-default :report_card {:dataset false :creator_id user-id :database_id db-id})
          card-revision-id (:id (new-instance-with-default :revision
                                                           {:object    (json/encode (dissoc card :type))
                                                            :model     "Card"
                                                            :model_id  (:id card)
                                                            :user_id   user-id}))
          model-revision-id (:id (new-instance-with-default :revision
                                                            {:object    (json/encode (dissoc model :type))
                                                             :model     "Card"
                                                             :model_id  (:id card)
                                                             :user_id   user-id}))
          ;; this is only here to test that the migration doesn't break when there's a deep nested map on mariadb see #41924
          _                (:id (new-instance-with-default :revision
                                                           {:object    (json/encode deep-nested-map)
                                                            :model     "Card"
                                                            :model_id  (:id card-2)
                                                            :user_id   user-id}))]
      (testing "sanity check revision object"
        (let [card-revision-object (t2/select-one-fn (comp json/decode :object) :revision :id card-revision-id)]
          (testing "doesn't have type"
            (is (not (contains? card-revision-object "type"))))
          (testing "has dataset"
            (is (contains? card-revision-object "dataset")))))
      (testing "after migration card revisions should have type"
        (migrate!)
        (let [card-revision-object  (t2/select-one-fn (comp json/decode :object) :revision :id card-revision-id)
              model-revision-object (t2/select-one-fn (comp json/decode :object) :revision :id model-revision-id)]
          (is (= "question" (get card-revision-object "type")))
          (is (= "model" (get model-revision-object "type")))))
      (testing "rollback should remove type and keep dataset"
        (migrate! :down 48)
        (let [card-revision-object  (t2/select-one-fn (comp json/decode :object) :revision :id card-revision-id)
              model-revision-object (t2/select-one-fn (comp json/decode :object) :revision :id model-revision-id)]
          (is (contains? card-revision-object "dataset"))
          (is (contains? model-revision-object "dataset"))
          (is (not (contains? card-revision-object "type")))
          (is (not (contains? model-revision-object "type"))))))))

(deftest ^:mb/old-migrations-test card-revision-add-type-null-character-test
  (testing "CardRevisionAddType migration works even if there's a null character in revision.object (metabase#40835)"
    (impl/test-migrations "v49.2024-01-22T11:52:00" [migrate!]
      (let [user-id          (:id (new-instance-with-default :core_user))
            db-id            (:id (new-instance-with-default :metabase_database))
            card             (new-instance-with-default :report_card {:dataset false :creator_id user-id :database_id db-id})
            viz-settings     "{\"table.pivot_column\":\"\u0000..\\u0000\"}" ; note the escaped and unescaped null characters
            card-revision-id (:id (new-instance-with-default :revision
                                                             {:object   (json/encode
                                                                         (assoc (dissoc card :type)
                                                                                :visualization_settings viz-settings))
                                                              :model    "Card"
                                                              :model_id (:id card)
                                                              :user_id  user-id}))]
        (testing "sanity check revision object"
          (let [card-revision-object (t2/select-one-fn (comp json/decode :object) :revision :id card-revision-id)]
            (testing "doesn't have type"
              (is (not (contains? card-revision-object "type"))))))
        (testing "after migration card revisions should have type"
          (migrate!)
          (let [card-revision-object (t2/select-one-fn (comp json/decode :object) :revision :id card-revision-id)]
            (is (= "question" (get card-revision-object "type")))
            (testing "original visualization_settings should be preserved"
              (is (= viz-settings
                     (get card-revision-object "visualization_settings"))))))))))

(deftest ^:mb/old-migrations-test delete-scan-field-values-trigger-test
  (testing "We should delete the triggers for DBs that are configured not to scan their field values\n"
    (impl/test-migrations "v49.2024-04-09T10:00:03" [migrate!]
      (letfn [(do-test []
                (api.database-test/with-db-scheduler-setup!
                  (let [db-with-full-schedules (new-instance-with-default :metabase_database
                                                                          {:metadata_sync_schedule      "0 0 * * * ? *"
                                                                           :cache_field_values_schedule "0 0 1 * * ? *"
                                                                           :is_full_sync                true
                                                                           :is_on_demand                false})
                        db-manual-schedule     (new-instance-with-default :metabase_database
                                                                          {:details                     (json/encode {:let-user-control-scheduling true})
                                                                           :is_full_sync                true
                                                                           :is_on_demand                false
                                                                           :metadata_sync_schedule      "0 0 * * * ? *"
                                                                           :cache_field_values_schedule "0 0 2 * * ? *"})
                        db-on-demand           (new-instance-with-default :metabase_database
                                                                          {:details                     (json/encode {:let-user-control-scheduling true})
                                                                           :is_full_sync                false
                                                                           :is_on_demand                true
                                                                           :metadata_sync_schedule      "0 0 * * * ? *"
                                                                           :cache_field_values_schedule "0 0 2 * * ? *"})
                        db-never-scan          (new-instance-with-default :metabase_database
                                                                          {:details                     (json/encode {:let-user-control-scheduling true})
                                                                           :is_full_sync                false
                                                                           :is_on_demand                false
                                                                           :metadata_sync_schedule      "0 0 * * * ? *"
                                                                           :cache_field_values_schedule "0 0 2 * * ? *"})
                        db-with-scan-fv        [db-with-full-schedules db-manual-schedule]
                        db-without-scan-fv     [db-on-demand db-never-scan]]
                    (doseq [db (concat db-with-scan-fv db-without-scan-fv)]
                      (#'database/check-and-schedule-tasks-for-db! (t2/instance :model/Database db))
                      (testing "sanity check that the schedule exists"
                        (is (= (#'task.sync-databases-test/all-db-sync-triggers-name db)
                               (#'task.sync-databases-test/query-all-db-sync-triggers-name db)))))
                    (migrate!)
                    (testing "default options and scan with manual schedules should have scan field values"
                      (doseq [db db-with-scan-fv]
                        (is (= (#'task.sync-databases-test/all-db-sync-triggers-name db)
                               (#'task.sync-databases-test/query-all-db-sync-triggers-name db)))))
                    (testing "never scan and on demand should not have scan field values"
                      (doseq [db (t2/select :model/Database :id [:in (map :id db-without-scan-fv)])]
                        (is (= #{(#'api.database-test/sync-and-analyze-trigger-name db)}
                               (#'task.sync-databases-test/query-all-db-sync-triggers-name db)))
                        (is (nil? (:cache_field_values_schedule db))))))))]
        (testing "without encryption key"
          (do-test))
        (testing "with encryption key"
          (encryption-test/with-secret-key "dont-tell-anyone-about-this"
            (do-test)))))))

(deftest ^:mb/old-migrations-test migration-works-when-have-encryption-key-test
  ;; this test is here to warn developers that they should test their migrations with and without encryption key
  (encryption-test/with-secret-key "dont-tell-anyone-about-this"
    ;; run migration to the latest migration
    (impl/test-migrations ["v49.2024-04-09T10:00:03"] [migrate!]
      ;; create a db because db.details should be encrypted
      (let [db-id     (:id (new-instance-with-default :metabase_database {:details (encryption/maybe-encrypt "{}")}))
            db-detail (fn []
                        (:details (t2/query-one {:select [:details]
                                                 :from   [:metabase_database]
                                                 :where  [:= :id db-id]})))]
        (testing "sanity check that db details is encrypted"
          (is (true? (encryption/possibly-encrypted-string? (db-detail)))))
        (testing "after migrate up, db details should still be encrypted"
          (migrate!)
          (is (true? (encryption/possibly-encrypted-string? (db-detail)))))
        (migrate! :down 48)
        (testing "after migrate down, db details should still be encrypted"
          (is (true? (encryption/possibly-encrypted-string? (db-detail)))))))))

(defn scheduler-job-keys
  []
  (->> (task/scheduler-info)
       :jobs
       (map :key)
       set))

;;;
;;; 50 tests
;;;

(deftest ^:mb/old-migrations-test ^:synchronized delete-send-pulse-job-on-migrate-down-test
  (impl/test-migrations ["v50.2024-04-25T01:04:06"] [migrate!]
    (migrate!)
    (pulse-channel-test/with-send-pulse-setup!
      ;; `with-send-pulse-setup!` binds an in-memory scheduler, but the InitSendPulseTriggers job runs on a Quartz
      ;; thread, which does not inherit bindings, so install that scheduler as the root too
      (global-system.tu/with-root (task.impl/scheduler-handle) (task.impl/scheduler)
        (let [user-id  (:id (new-instance-with-default :core_user))
              pulse-id (:id (new-instance-with-default :pulse {:creator_id user-id}))
              pc       (new-instance-with-default :pulse_channel {:pulse_id pulse-id})]
          ;; trigger this so we schedule a trigger for send-pulse
          (task.send-pulses-trigger/update-send-pulse-trigger-if-needed! pulse-id pc :add-pc-ids #{(:id pc)})
          (testing "sanity check that we have a send pulse trigger and 2 jobs"
            (is (= 1 (count (pulse-channel-test/send-pulse-triggers pulse-id))))
            (is (= #{"metabase.task.send-pulses.send-pulse.job"
                     "metabase.task.send-pulses.init-send-pulse-triggers.job"}
                   (scheduler-job-keys))))
          (testing "migrate down will remove init-send-pulse-triggers job, send-pulse job and send-pulse triggers"
            (migrate! :down 49)
            (is (= #{} (scheduler-job-keys))))
          (testing "the init-send-pulse-triggers job should be re-run after migrate up"
            (migrate!)
            ;; quartz triggers run on other threads, so install this test's app DB as the root for them to see
            (mdb.test-util/with-application-db-as-root (mdb.connection/current-application-db)
              ;; simulate starting MB after migrate up, which will trigger this function
              (task/init! ::task.send-pulses/SendPulses)
              ;; wait a bit for the InitSendPulseTriggers to run
              (u/poll {:thunk #(pulse-channel-test/send-pulse-triggers pulse-id)
                       :done? #(= 1 %)})
              (testing "sanity check that we have a send pulse trigger and 2 jobs after restart"
                (is (= #{(pulse-channel-test/pulse->trigger-info pulse-id pc [(:id pc)])}
                       (pulse-channel-test/send-pulse-triggers pulse-id)))
                (is (= #{"metabase.task.send-pulses.send-pulse.job"
                         "metabase.task.send-pulses.init-send-pulse-triggers.job"}
                       (scheduler-job-keys)))))))))))

(def ^:private area-bar-combo-cards-test-data
  {"stack display takes priority"
   {:card     {:display                "area"
               :visualization_settings (json/encode
                                        {:stackable.stack_type    "stacked"
                                         :stackable.stack_display "bar"})}
    :expected {:display                "bar"
               :visualization_settings {:stackable.stack_type "stacked"}}}

   "series settings have no display"
   {:card     {:display                "area"
               :visualization_settings (json/encode
                                        {:stackable.stack_type "normalized"
                                         :series_settings      {:A {:display :bar}}})}
    :expected {:display                "area"
               :visualization_settings {:stackable.stack_type "normalized"
                                        :series_settings      {:A {}}}}}

   "combo display has no stack type"
   {:card     {:display                "combo"
               :visualization_settings (json/encode
                                        {:stackable.stack_type "stacked"})}
    :expected {:display                "combo"
               :visualization_settings {}}}

   "series settings display can override combo if all equal, and area or bar"
   {:card     {:display                "combo"
               :visualization_settings (json/encode
                                        {:stackable.stack_type "stacked"
                                         :series_settings      {:A {:display :bar}
                                                                :B {:display :bar}
                                                                :C {:display :bar}}})}
    :expected {:display                "bar"
               :visualization_settings {:stackable.stack_type "stacked"
                                        :series_settings      {:A {}
                                                               :B {}
                                                               :C {}}}}}

   "series settings display do not override combo if not equal"
   {:card     {:display                "combo"
               :visualization_settings (json/encode
                                        {:stackable.stack_type "stacked"
                                         :series_settings      {:A {:display :bar}
                                                                :B {:display :area}
                                                                :C {:display :bar}}})}
    :expected {:display                "combo"
               :visualization_settings {:series_settings {:A {:display "bar"}
                                                          :B {:display "area"}
                                                          :C {:display "bar"}}}}}

   "series settings display do not override combo if all equal, but not area or bar"
   {:card     {:display                "combo"
               :visualization_settings (json/encode
                                        {:stackable.stack_type "normalized"
                                         :series_settings      {:A {:display :line}
                                                                :B {:display :line}
                                                                :C {:display :line}}})}
    :expected {:display                "combo"
               :visualization_settings {:series_settings {:A {:display "line"}
                                                          :B {:display "line"}
                                                          :C {:display "line"}}}}}

   "any card with stackable.stack_display should have that key removed"
   {:card     {:display                "table"
               :visualization_settings (json/encode
                                        {:stackable.stack_display :line})}
    :expected {:display                "table"
               :visualization_settings {}}}})

(deftest ^:mb/old-migrations-test migrate-stacked-area-bar-combo-display-settings-test
  (testing "Migrations v50.2024-05-15T13:13:13: Fix visualization settings for stacked area/bar/combo displays"
    (impl/test-migrations ["v50.2024-05-15T13:13:13"] [migrate!]
      (let [user-id     (t2/insert-returning-pks! (t2/table-name :model/User)
                                                  {:first_name  "Howard"
                                                   :last_name   "Hughes"
                                                   :email       "howard@aircraft.com"
                                                   :password    "superstrong"
                                                   :date_joined [:now]})
            database-id (t2/insert-returning-pks! (t2/table-name :model/Database)
                                                  {:name       "DB"
                                                   :engine     "h2"
                                                   :created_at [:now]
                                                   :updated_at [:now]
                                                   :details    "{}"})
            card-ids    (t2/insert-returning-pks! (t2/table-name :model/Card)
                                                  (mapv (fn [[name {:keys [card]}]]
                                                          (merge card {:name name
                                                                       :created_at    [:now]
                                                                       :updated_at    [:now]
                                                                       :creator_id    user-id
                                                                       :dataset_query "{}"
                                                                       :database_id   database-id
                                                                       :collection_id nil}))
                                                        area-bar-combo-cards-test-data))]
        (migrate!)
        (testing "Area Bar Combo Stacked Viz settings migration"
          (let [cards (->> (t2/query {:select [:name :display :visualization_settings]
                                      :from   [:report_card]
                                      :where  [:in :id card-ids]})
                           (map (fn [card] (update card :visualization_settings json/decode+kw))))]
            (doseq [{:keys [name] :as card} cards]
              (testing (format "Migrating a card where: %s" name)
                (is (= (-> (get-in area-bar-combo-cards-test-data [name :expected])
                           (dissoc :name))
                       (-> card
                           (dissoc :name))))))))))))

(def ^:private migrate-uploads-default-db
  {:name       "DB"
   :engine     "h2"
   :created_at [:now]
   :updated_at [:now]
   :details    "{}"})

(deftest ^:mb/old-migrations-test migrate-uploads-settings-test-1
  (testing "MigrateUploadsSettings with valid settings state works as expected."
    (encryption-test/with-secret-key "dont-tell-anyone-about-this"
      (impl/test-migrations ["v50.2024-05-17T19:54:26"] [migrate!]
        (let [uploads-db-id     (t2/insert-returning-pk! :metabase_database (assoc migrate-uploads-default-db :name "DB 1"))
              not-uploads-db-id (t2/insert-returning-pk! :metabase_database (assoc migrate-uploads-default-db :name "DB 2"))
              settings [{:key "uploads-database-id",  :value (encryption/maybe-encrypt (str uploads-db-id))}
                        {:key "uploads-enabled",      :value (encryption/maybe-encrypt "true")}
                        {:key "uploads-table-prefix", :value (encryption/maybe-encrypt "uploads_")}
                        {:key "uploads-schema-name",  :value (encryption/maybe-encrypt "uploads")}]
              _ (t2/insert! :setting settings)
              get-settings #(t2/query {:select [:key :value], :from :setting, :where [:in :key (map :key settings)]})
              settings-before (get-settings)]
          (testing "make sure the settings are encrypted before the migrations"
            (is (not-empty settings-before))
            (is (every? encryption/possibly-encrypted-string?
                        (map :value settings-before))))
          (migrate!)
          (testing "make sure the settings are removed after the migrations"
            (is (empty? (get-settings))))
          (is (=? {uploads-db-id     {:uploads_enabled true,  :uploads_schema_name "uploads", :uploads_table_prefix "uploads_"}
                   not-uploads-db-id {:uploads_enabled false, :uploads_schema_name  nil,      :uploads_table_prefix nil}}
                  (m/index-by :id (t2/select :metabase_database))))
          (when (not= driver/*driver* :mysql) ; skipping MySQL because of rollback flakes (metabase#37434)
            (migrate! :down 49)
            (testing "make sure the settings contain the same decrypted values after the migrations"
              (let [settings-after (get-settings)]
                (is (not-empty settings-after))
                (is (every? encryption/possibly-encrypted-string?
                            (map :value settings-after)))
                (is (= (set (map #(update % :value encryption/maybe-decrypt-accepting-plaintext) settings-before))
                       (set (map #(update % :value encryption/maybe-decrypt-accepting-plaintext) settings-after))))))))))))

(deftest ^:mb/old-migrations-test migrate-uploads-settings-test-2
  (testing "MigrateUploadsSettings with invalid settings state (missing uploads-database-id) doesn't fail."
    (encryption-test/with-secret-key "dont-tell-anyone-about-this"
      (impl/test-migrations ["v50.2024-05-17T19:54:26"] [migrate!]
        (let [uploads-db-id (t2/insert-returning-pk! :metabase_database migrate-uploads-default-db)
              settings      [;; no uploads-database-id and uploads-schema-name
                             {:key "uploads-enabled",      :value (encryption/maybe-encrypt "true")}
                             {:key "uploads-table-prefix", :value (encryption/maybe-encrypt "uploads_")}]
              _             (t2/insert! :setting settings)
              get-settings  #(t2/query {:select [:key :value], :from :setting, :where [:in :key (map :key settings)]})]
          (migrate!)
          (testing "make sure the settings are removed after the migrations"
            (is (empty? (get-settings))))
          (is (=? {uploads-db-id {:uploads_enabled      false
                                  :uploads_schema_name  nil
                                  :uploads_table_prefix nil}}
                  (m/index-by :id (t2/select :metabase_database)))))))))

(deftest ^:mb/old-migrations-test migrate-uploads-settings-test-3
  (testing "MigrateUploadsSettings with invalid settings state (missing uploads-enabled) doesn't set uploads_enabled on the database."
    (encryption-test/with-secret-key "dont-tell-anyone-about-this"
      (impl/test-migrations ["v50.2024-05-17T19:54:26"] [migrate!]
        (let [uploads-db-id (t2/insert-returning-pk! :metabase_database migrate-uploads-default-db)
              settings      [;; no uploads-enabled
                             {:key "uploads-database-id", :value (encryption/maybe-encrypt "uploads_")}]
              _             (t2/insert! :setting settings)
              get-settings  #(t2/query {:select [:key :value], :from :setting, :where [:in :key (map :key settings)]})]
          (migrate!)
          (testing "make sure the settings are removed after the migrations"
            (is (empty? (get-settings))))
          (is (=? {uploads-db-id {:uploads_enabled      false
                                  :uploads_schema_name  nil
                                  :uploads_table_prefix nil}}
                  (m/index-by :id (t2/select :metabase_database)))))))))

(defn- sample-content-created? []
  (boolean (not-empty (t2/query {:select [:*] :from [:report_dashboard] :where [:= :name "E-commerce Insights"]}))))

(deftest ^:mb/old-migrations-test decrypt-cache-settings-test
  (impl/test-migrations "v50.2024-06-12T12:33:07" [migrate!]
    (encryption-test/with-secret-key "whateverwhatever"
      (t2/insert! :setting [{:key "enable-query-caching", :value (encryption/maybe-encrypt "true")}
                            {:key "query-caching-ttl-ratio", :value (encryption/maybe-encrypt "100")}
                            {:key "query-caching-min-ttl", :value (encryption/maybe-encrypt "123")}]))
    (testing "Values were indeed encrypted"
      (is (not= "true" (t2/select-one-fn :value :setting :key "enable-query-caching"))))
    (encryption-test/with-secret-key "whateverwhatever"
      (migrate!))
    (testing "But not anymore"
      (is (= "true" (t2/select-one-fn :value :setting :key "enable-query-caching")))
      (is (= "100" (t2/select-one-fn :value :setting :key "query-caching-ttl-ratio")))
      (is (= "123" (t2/select-one-fn :value :setting :key "query-caching-min-ttl"))))))

;;;
;;; 51 tests
;;;

(def ^:private result-metadata-for-viz-settings
  [{:name "C1"    :field_ref [:field 1 nil]}
   {:name "C2"    :field_ref [:field 2 {:base-type :type/BigInteger :join-alias "Products"}]}
   {:name "C3"    :field_ref [:field 3 {:base-type :type/BigInteger :source-field 10}]}
   {:name "C4"    :field_ref [:expression "Exp"]}
   {:name "C5"    :field_ref [:field 5 {:temporal-unit :month}]}
   {:name "C6"    :field_ref [:field 6 {:base-type :type/Float :binning {:strategy :num-bins :min-value 0 :max-value 160 :num-bins 8 :bin-width 20}}]}
   {:name "C7"    :field_ref [:field "C7" {:base-type :type/BigInteger}]}
   {:name "count" :field_ref [:aggregation 0]}])

(def ^:private viz-settings-with-field-ref-keys
  {:column_settings (-> {[:ref [:field 1 nil]]                                                  {:column_title "1"}
                         [:ref [:field 2 {:base-type :type/BigInteger :join-alias "Products"}]] {:column_title "2"}
                         [:ref [:field 3 {:base-type :type/BigInteger :source-field 10}]]       {:column_title "3"}
                         [:ref [:expression "Exp"]]                                             {:column_title "4"}
                         [:ref [:field 5 nil]]                                                  {:column_title "5"}
                         [:ref [:field 6 {:base-type :type/Float}]]                             {:column_title "6"}
                         [:name "C7"]                                                           {:column_title "7"}
                         [:name "count"]                                                        {:column_title "8"}
                         ;; unmatched column
                         [:ref [:field 9 nil]]                                                  {:column_title "9"}}
                        (update-keys json/encode))})

(def ^:private viz-settings-with-name-keys
  {:column_settings (-> {[:name "C1"]           {:column_title "1"}
                         [:name "C2"]           {:column_title "2"}
                         [:name "C3"]           {:column_title "3"}
                         [:name "C4"]           {:column_title "4"}
                         [:name "C5"]           {:column_title "5"}
                         [:name "C6"]           {:column_title "6"}
                         [:name "C7"]           {:column_title "7"}
                         [:name "count"]        {:column_title "8"}
                         ;; unmatched column
                         [:ref [:field 9 nil]]  {:column_title "9"}}
                        (update-keys json/encode))})

(defn- keyword-except-column-key [key]
  (if (str/starts-with? key "[") key (keyword key)))

(deftest ^:mb/old-migrations-test update-legacy-column-keys-in-card-viz-settings-test
  (testing "v51.2024-08-07T10:00:00"
    (impl/test-migrations ["v51.2024-08-07T10:00:00"] [migrate!]
      (let [user-id (t2/insert-returning-pks! (t2/table-name :model/User)
                                              {:first_name  "Howard"
                                               :last_name   "Hughes"
                                               :email       "howard@aircraft.com"
                                               :password    "superstrong"
                                               :date_joined [:now]})
            database-id (t2/insert-returning-pks! (t2/table-name :model/Database)
                                                  {:name       "DB"
                                                   :engine     "h2"
                                                   :created_at [:now]
                                                   :updated_at [:now]
                                                   :details    "{}"})
            card-id (t2/insert-returning-pks! (t2/table-name :model/Card)
                                              {:name                   "My Saved Question"
                                               :created_at             [:now]
                                               :updated_at             [:now]
                                               :creator_id             user-id
                                               :display                "table"
                                               :dataset_query          "{}"
                                               :result_metadata        (json/encode result-metadata-for-viz-settings)
                                               :visualization_settings (json/encode viz-settings-with-field-ref-keys)
                                               :database_id            database-id
                                               :collection_id          nil})]
        (migrate!)
        (testing "After the migration, column_settings are migrated to name-based keys"
          (is (= viz-settings-with-name-keys
                 (-> (t2/query-one {:select [:visualization_settings]
                                    :from   [:report_card]
                                    :where  [:= :id card-id]})
                     :visualization_settings
                     (json/decode keyword-except-column-key)))))
        (migrate! :down 49)
        (testing "After reversing the migration, column_settings are restored to field ref-based keys"
          (is (= viz-settings-with-field-ref-keys
                 (-> (t2/query-one {:select [:visualization_settings]
                                    :from   [:report_card]
                                    :where  [:= :id card-id]})
                     :visualization_settings
                     (json/decode keyword-except-column-key)))))))))

(deftest ^:mb/old-migrations-test update-legacy-column-keys-in-dashboard-card-viz-settings-test
  (testing "v51.2024-08-07T11:00:00"
    (impl/test-migrations ["v51.2024-08-07T11:00:00"] [migrate!]
      (let [user-id (t2/insert-returning-pks! (t2/table-name :model/User)
                                              {:first_name  "Howard"
                                               :last_name   "Hughes"
                                               :email       "howard@aircraft.com"
                                               :password    "superstrong"
                                               :date_joined [:now]})
            database-id (t2/insert-returning-pks! (t2/table-name :model/Database)
                                                  {:name       "DB"
                                                   :engine     "h2"
                                                   :created_at [:now]
                                                   :updated_at [:now]
                                                   :details    "{}"})
            card-id (t2/insert-returning-pks! (t2/table-name :model/Card)
                                              {:name                   "My Saved Question"
                                               :created_at             [:now]
                                               :updated_at             [:now]
                                               :creator_id             user-id
                                               :display                "table"
                                               :dataset_query          "{}"
                                               :result_metadata        (json/encode result-metadata-for-viz-settings)
                                               :visualization_settings "{}"
                                               :database_id            database-id
                                               :collection_id          nil})
            dashboard-id (t2/insert-returning-pks! :model/Dashboard {:name                "My Dashboard"
                                                                     :creator_id          user-id
                                                                     :parameters          []})
            dashcard-id (t2/insert-returning-pks! :model/DashboardCard {:dashboard_id dashboard-id
                                                                        :visualization_settings (json/encode viz-settings-with-field-ref-keys)
                                                                        :card_id      card-id
                                                                        :size_x       4
                                                                        :size_y       4
                                                                        :col          1
                                                                        :row          1})]
        (migrate!)
        (testing "After the migration, column_settings are migrated to name-based keys"
          (is (= viz-settings-with-name-keys
                 (-> (t2/query-one {:select [:visualization_settings]
                                    :from   [:report_dashboardcard]
                                    :where  [:= :id dashcard-id]})
                     :visualization_settings
                     (json/decode keyword-except-column-key)))))
        (migrate! :down 49)
        (testing "After reversing the migration, column_settings are restored to field ref-based keys"
          (is (= viz-settings-with-field-ref-keys
                 (-> (t2/query-one {:select [:visualization_settings]
                                    :from   [:report_dashboardcard]
                                    :where  [:= :id dashcard-id]})
                     :visualization_settings
                     (json/decode keyword-except-column-key)))))))))

;;;
;;; 52 tests
;;;

(deftest ^:mb/old-migrations-test create-sample-content-test
  (testing "The sample content is created iff *create-sample-content*=true"
    (doseq [create? [true false]]
      (testing (str "*create-sample-content* = " create?)
        (impl/test-migrations "v52.2024-12-03T15:55:22" [migrate!]
          (binding [custom-migrations/*create-sample-content* create?]
            (is (false? (sample-content-created?)))
            (migrate!)
            (is (= create? (sample-content-created?))))
          (when (true? create?)
            (testing "The Examples collection has permissions set to grant read-write access to all users"
              (let [id (t2/select-one-pk :model/Collection :is_sample true)]
                (is (partial=
                     {:collection_id id
                      :perm_type     :perms/collection-access
                      :perm_value    :read-and-write}
                     (t2/select-one :model/Permissions :collection_id id)))))))))))

(deftest ^:mb/old-migrations-test create-sample-content-test-2
  (testing "The sample content isn't created if the sample database existed already in the past (or any database for that matter)"
    (impl/test-migrations "v52.2024-12-03T15:55:22" [migrate!]
      (is (false? (sample-content-created?)))
      (t2/insert-returning-pks! :metabase_database {:name       "db"
                                                    :engine     "h2"
                                                    :created_at [:now]
                                                    :updated_at [:now]
                                                    :details    "{}"})
      (t2/query {:delete-from :metabase_database})
      (migrate!)
      (is (false? (sample-content-created?)))
      (is (empty? (t2/query {:select [:*] :from [:metabase_database]}))
          "No database should have been created"))))

(deftest ^:mb/old-migrations-test create-sample-content-test-3
  (testing "The sample content isn't created if a user existed already"
    (impl/test-migrations "v52.2024-12-03T15:55:22" [migrate!]
      (is (false? (sample-content-created?)))
      (t2/insert-returning-pks!
       :core_user
       {:first_name    "Rasta"
        :last_name     "Toucan"
        :email         "rasta@metabase.com"
        :password      "password"
        :password_salt "and pepper"
        :date_joined   [:now]})
      (migrate!)
      (is (false? (sample-content-created?))))))

(deftest ^:mb/old-migrations-test create-sample-content-effective-type-test
  (testing "Every sample-database field has a non-null effective_type after migration (GHY-3367)"
    (impl/test-migrations "v52.2024-12-03T15:55:22" [migrate!]
      (migrate!)
      (let [fields (t2/query {:select [:name :base_type :effective_type] :from [:metabase_field]})]
        (is (seq fields))
        (is (empty? (filter #(nil? (:effective_type %)) fields)))))))

(defn- insert-returning-pk!
  [table record]
  (first (t2/insert-returning-pks! table record)))

(defn- insert-stage-number-data!
  []
  (let [single-stage-query {:source-table 29, :filter [:> [:field 288 nil] "2015-01-01"]},
        multi-stage-query {:source-query
                           {:source-query single-stage-query
                            :aggregation [:count],
                            :order-by [[:asc [:field 275 {:source-field 290}]]],
                            :breakout [[:field 200 nil]
                                       [:field 275 {:source-field 290}]],
                            :filter [:starts-with [:field 275 {:source-field 290}] "F"]},
                           :filter [:> [:field "count" {:base-type :type/Integer}] 5]}
        native-query {:query "SELECT ID, NAME, CATEGORY_ID FROM VENUES ORDER BY ID DESC LIMIT 2"}
        user-id (insert-returning-pk! (t2/table-name :model/User)
                                      {:first_name  "Howard"
                                       :last_name   "Hughes"
                                       :email       "howard@aircraft.com"
                                       :password    "superstrong"
                                       :date_joined [:now]})
        database-id (insert-returning-pk! (t2/table-name :model/Database)
                                          {:name       "DB"
                                           :engine     "h2"
                                           :created_at [:now]
                                           :updated_at [:now]
                                           :details    "{}"})
        dashboard-id (insert-returning-pk! :model/Dashboard {:name                "My Dashboard"
                                                             :creator_id          user-id
                                                             :parameters          []})
        single-stage-dataset-query (json/encode {:type "query"
                                                 :database database-id
                                                 :query single-stage-query})
        multi-stage-dataset-query (json/encode {:type "query"
                                                :database database-id
                                                :query multi-stage-query})
        native-dataset-query (json/encode {:type "native"
                                           :database database-id
                                           :native native-query})
        single-stage-question-id (insert-returning-pk! (t2/table-name :model/Card)
                                                       {:name                   "Single-stage Question"
                                                        :created_at             [:now]
                                                        :updated_at             [:now]
                                                        :creator_id             user-id
                                                        :type                   "question"
                                                        :display                "table"
                                                        :dataset_query          single-stage-dataset-query
                                                        :visualization_settings "{}"
                                                        :database_id            database-id
                                                        :collection_id          nil})
        native-question-id (insert-returning-pk! (t2/table-name :model/Card)
                                                 {:name                   "Native Question"
                                                  :created_at             [:now]
                                                  :updated_at             [:now]
                                                  :creator_id             user-id
                                                  :type                   "question"
                                                  :display                "table"
                                                  :dataset_query          native-dataset-query
                                                  :visualization_settings "{}"
                                                  :database_id            database-id
                                                  :collection_id          nil})
        multi-stage-question-id (insert-returning-pk! (t2/table-name :model/Card)
                                                      {:name                    "Multi-stage Question"
                                                       :created_at             [:now]
                                                       :updated_at             [:now]
                                                       :creator_id             user-id
                                                       :type                   "question"
                                                       :display                "table"
                                                       :dataset_query          multi-stage-dataset-query
                                                       :visualization_settings "{}"
                                                       :database_id            database-id
                                                       :collection_id          nil})
        multi-stage-model-id (insert-returning-pk! (t2/table-name :model/Card)
                                                   {:name                   "Single Stage Question"
                                                    :created_at             [:now]
                                                    :updated_at             [:now]
                                                    :creator_id             user-id
                                                    :type                   "model"
                                                    :display                "table"
                                                    :dataset_query          multi-stage-dataset-query
                                                    :visualization_settings "{}"
                                                    :database_id            database-id
                                                    :collection_id          nil})]
    {:user-id                  user-id
     :database-id              database-id
     :dashboard-id             dashboard-id
     :single-stage-question-id single-stage-question-id
     :native-question-id       native-question-id
     :multi-stage-question-id  multi-stage-question-id
     :multi-stage-model-id     multi-stage-model-id}))

(deftest ^:mb/old-migrations-test set-stage-number-in-parameter-mappings-test
  (testing "v52.2024-10-26T18:42:42"
    (impl/test-migrations ["v52.2024-10-26T18:42:42"] [migrate!]
      (let [{:keys [dashboard-id
                    single-stage-question-id
                    native-question-id
                    multi-stage-question-id
                    multi-stage-model-id]}
            (insert-stage-number-data!)

            parameter-mappings-without-stage-numbers
            (fn [card-id]
              [{:card_id card-id
                :parameter_id (str (random-uuid))
                :target ["dimension" ["field" 200 {:base-type "type/Integer"}]]}
               {:card_id card-id
                :parameter_id (str (random-uuid))
                :target ["strange-long-forgotten-target" ["field" "count" {:base-type "type/Integer"}]]}
               {:card_id card-id
                :parameter_id (str (random-uuid))
                :target ["dimension" ["field" 275 {:base-type "type/Text"}]]}])

            create-dashcard (fn create-dashcard
                              ([card-id] (create-dashcard card-id (parameter-mappings-without-stage-numbers card-id)))
                              ([card-id pmappings]
                               (insert-returning-pk! (t2/table-name :model/DashboardCard)
                                                     {:dashboard_id           dashboard-id
                                                      :parameter_mappings     (json/encode pmappings)
                                                      :created_at             [:now]
                                                      :updated_at             [:now]
                                                      :visualization_settings "{}"
                                                      :card_id                card-id
                                                      :size_x                 4
                                                      :size_y                 4
                                                      :col                    1
                                                      :row                    1})))
            single-stage-dashcard-id      (create-dashcard single-stage-question-id)
            native-dashcard-id            (create-dashcard native-question-id)
            multi-stage-dashcard1-id      (create-dashcard multi-stage-question-id)
            multi-stage-dashcard2-id      (create-dashcard multi-stage-question-id [])
            multi-stage-dashcard3-id      (create-dashcard multi-stage-question-id)
            multi-stage-model-dashcard-id (create-dashcard multi-stage-model-id)
            stage-0-pattern (fn [card-id]
                              [{:card_id card-id
                                :parameter_id string?
                                :target ["dimension" ["field" 200 {:base-type "type/Integer"}] {:stage-number 0}]}
                               {:card_id card-id
                                :parameter_id string?
                                :target ["strange-long-forgotten-target" ["field" "count" {:base-type "type/Integer"}]]}
                               {:card_id card-id
                                :parameter_id string?
                                :target ["dimension" ["field" 275 {:base-type "type/Text"}] {:stage-number 0}]}])
            stage-2-pattern (fn [card-id]
                              [{:card_id card-id
                                :parameter_id string?
                                :target ["dimension" ["field" 200 {:base-type "type/Integer"}] {:stage-number 2}]}
                               {:card_id card-id
                                :parameter_id string?
                                :target ["strange-long-forgotten-target" ["field" "count" {:base-type "type/Integer"}]]}
                               {:card_id card-id
                                :parameter_id string?
                                :target ["dimension" ["field" 275 {:base-type "type/Text"}] {:stage-number 2}]}])
            no-stage-pattern (fn [card-id]
                               [{:card_id card-id
                                 :parameter_id string?
                                 :target ["dimension" ["field" 200 {:base-type "type/Integer"}]]}
                                {:card_id card-id
                                 :parameter_id string?
                                 :target ["strange-long-forgotten-target" ["field" "count" {:base-type "type/Integer"}]]}
                                {:card_id card-id
                                 :parameter_id string?
                                 :target ["dimension" ["field" 275 {:base-type "type/Text"}]]}])
            query-parameter-mappings (fn []
                                       (->> (t2/query {:select   [:parameter_mappings]
                                                       :from     [:report_dashboardcard]
                                                       :where    [:in :id [single-stage-dashcard-id ; stage 0
                                                                           native-dashcard-id       ; stage 0
                                                                           multi-stage-dashcard1-id ; stage 2
                                                                           multi-stage-dashcard2-id ; no params
                                                                           multi-stage-dashcard3-id ; stage 2
                                                                           multi-stage-model-dashcard-id]] ; stage 0
                                                       :order-by [:id]})
                                            (map #(-> % :parameter_mappings json/decode+kw))))]
        (migrate!)
        (testing "After the migration, dimension parameter_mappings have stage numbers"
          (is (=? [(stage-0-pattern single-stage-question-id)
                   (stage-0-pattern native-question-id)
                   (stage-2-pattern multi-stage-question-id)
                   []
                   (stage-2-pattern multi-stage-question-id)
                   (stage-0-pattern multi-stage-model-id)]
                  (query-parameter-mappings))))
        (migrate! :down 51)
        (testing "After reversing the migration, parameter_mappings have no stage numbers"
          (is (=? [(no-stage-pattern single-stage-question-id)
                   (no-stage-pattern native-question-id)
                   (no-stage-pattern multi-stage-question-id)
                   []
                   (no-stage-pattern multi-stage-question-id)
                   (no-stage-pattern multi-stage-model-id)]
                  (query-parameter-mappings))))))))

(deftest ^:mb/old-migrations-test set-stage-number-in-viz-settings-parameter-mappings-test
  (testing "v52.2024-11-12T15:13:18"
    (impl/test-migrations ["v52.2024-11-12T15:13:18"] [migrate!]
      (let [{:keys [dashboard-id
                    single-stage-question-id
                    native-question-id
                    multi-stage-question-id
                    multi-stage-model-id]}
            (insert-stage-number-data!)

            viz-settings-generator
            (fn [dimensions]             ; 4 dimensions are consumed
              ;; crazy as it sounds, the FE uses the JSON encoded form of the dimensions as IDs and keys
              (let [dimension-strs (mapv json/encode dimensions)
                    dimension-keys (mapv keyword dimension-strs)
                    click-behavior (fn [target-id & dimension-indices]
                                     {:targetId target-id
                                      :parameterMapping (into {} (for [i dimension-indices]
                                                                   [(dimension-keys i)
                                                                    {:source {:type "column"
                                                                              :id "0"
                                                                              :name "0"}
                                                                     :target {:type "dimension"
                                                                              :id (dimension-strs i)
                                                                              :dimension (dimensions i)}
                                                                     :id (dimension-strs i)}]))
                                      :linkType "question"
                                      :type "link"})]
                (fn [[target-id0 target-id1 target-id2]]
                  {:table.cell_column "model_id"
                   :table.columns
                   [{:enabled true
                     :fieldRef ["field" 146 {:base-type "type/Text", :join-alias "People - User"}]
                     :name "full_name"}
                    {:enabled false
                     :fieldRef ["field" 191 {:base-type "type/Integer"}]
                     :name "user_id"}
                    {:enabled true
                     :fieldRef ["aggregation" 0]
                     :name "count"}],
                   :table.pivot_column "end_timestamp",
                   ;; interesting part starts here (the fields above this are just random stuff from viz settings)
                   :column_settings
                   {:name0 {:click_behavior (click-behavior target-id0 0 1)} ; two column_settings level mappings
                    :name1 {:click_behavior (-> (click-behavior target-id1 2) ; dashboard target -> should not change
                                                (assoc :linkType "dashboard"))}}
                   :click_behavior
                   (click-behavior target-id2 3)}))) ; a single visualization_settings level mapping

            dimensions (mapv (fn [id] ["dimension" ["field" id nil]]) (range 200 204))
            viz-settings-without-stage-numbers (viz-settings-generator dimensions)

            viz-settings-with-stage-numbers
            (fn [target-ids stage-numbers]
              (let [enriched-dimensions (mapv (fn [dim stage-number]
                                                (cond-> dim
                                                  stage-number (assoc 2 {:stage-number stage-number})))
                                              dimensions
                                              ;; The penultimate dimension (index 2) is for a dashboard,
                                              ;; so it should get no stage-number. The last element is
                                              ;; moved to the end (index 3).
                                              (-> stage-numbers
                                                  (assoc 2 nil)
                                                  (conj (peek stage-numbers))))]
                ((viz-settings-generator enriched-dimensions) target-ids)))

            create-dashcard (fn create-dashcard
                              [card-id targets-or-viz-settings]
                              (insert-returning-pk! (t2/table-name :model/DashboardCard)
                                                    {:dashboard_id           dashboard-id
                                                     :created_at             [:now]
                                                     :updated_at             [:now]
                                                     :parameter_mappings     "[]"
                                                     :visualization_settings (json/encode
                                                                              (if (map? targets-or-viz-settings)
                                                                                targets-or-viz-settings
                                                                                (viz-settings-without-stage-numbers
                                                                                 targets-or-viz-settings)))
                                                     :card_id                card-id
                                                     :size_x                 4
                                                     :size_y                 4
                                                     :col                    1
                                                     :row                    1}))
            single-stage-dashcard-id (create-dashcard single-stage-question-id
                                                      [single-stage-question-id dashboard-id native-question-id])
            multi-stage-dashcard-id  (create-dashcard single-stage-question-id
                                                      [multi-stage-question-id dashboard-id multi-stage-model-id])
            no-vs-dashcard-id        (create-dashcard multi-stage-question-id {})
            query-viz-settings (fn []
                                 (->> (t2/query {:select   [:visualization_settings]
                                                 :from     [:report_dashboardcard]
                                                 :where    [:in :id [single-stage-dashcard-id
                                                                     multi-stage-dashcard-id
                                                                     no-vs-dashcard-id]]
                                                 :order-by [:id]})
                                      (map #(-> % :visualization_settings json/decode+kw))))]
        (migrate!)
        (testing "After the migration, dimension parameterMappings have stage numbers"
          (is (= [(viz-settings-with-stage-numbers [single-stage-question-id dashboard-id native-question-id]
                                                   [0 0 0])
                  (viz-settings-with-stage-numbers [multi-stage-question-id dashboard-id multi-stage-model-id]
                                                   [2 2 0])
                  {}]
                 (query-viz-settings))))
        (migrate! :down 51)
        (testing "After reversing the migration, parameterMappings have no stage numbers"
          (is (= [(viz-settings-without-stage-numbers [single-stage-question-id dashboard-id native-question-id])
                  (viz-settings-without-stage-numbers [multi-stage-question-id dashboard-id multi-stage-model-id])
                  {}]
                 (query-viz-settings))))))))

;; see [[custom-migrations/MigrateAlertToNotification]] for info about how this migration works
(deftest ^:mb/old-migrations-test migrate-alert-to-notification-test
  (testing "v53.2024-12-12T08:06:00: migrate alerts from pulse to notification"
    (impl/test-migrations ["v53.2024-12-12T08:05:00"] [migrate!]
      (binding [custom-migrations.util/*allow-temp-scheduling* true]
        (let [user-id     (:id (new-instance-with-default :core_user))
              database-id (:id (new-instance-with-default :metabase_database))
              card-id     (:id (new-instance-with-default :report_card
                                                          {:creator_id  user-id
                                                           :database_id database-id}))
              pulse-id    (:id (new-instance-with-default :pulse
                                                          {:name             "My Alert"
                                                           :creator_id       user-id
                                                           :alert_condition  "rows"
                                                           :alert_first_only false
                                                           :archived        false}))
              _pc-id     (:id (new-instance-with-default :pulse_card
                                                         {:pulse_id pulse-id
                                                          :card_id  card-id
                                                          :position 0}))
              schedule   {:schedule_type "daily"
                          :schedule_hour  18
                          :schedule_day   nil
                          :schedule_frame nil}
              _pc-ch-id  (:id (new-instance-with-default :pulse_channel
                                                         (merge schedule
                                                                {:pulse_id     pulse-id
                                                                 :channel_type "email"
                                                                 :details      (json/encode {:emails ["test@test.com"]})
                                                                 :enabled      true})))]
          (testing "after migration"
            (migrate!)
            (testing "pulse is migrated to notification"
              (let [notification      (t2/select-one :notification)
                    notification-card (t2/select-one :notification_card :id (:payload_id notification))
                    subscription      (t2/select-one :notification_subscription :notification_id (:id notification))
                    handler           (t2/select-one :notification_handler :notification_id (:id notification))
                    recipient         (t2/select-one :notification_recipient :notification_handler_id (:id handler))]
                (is (= {:payload_type "notification/card"
                        :active       true
                        :creator_id   user-id}
                       (select-keys notification [:payload_type :active :creator_id])))
                (is (= {:card_id        card-id
                        :send_once      false
                        :send_condition "has_result"}
                       (select-keys notification-card [:card_id :send_once :send_condition])))
                (is (= {:type          "notification-subscription/cron"
                        :cron_schedule "0 0 18 * * ? *"}
                       (select-keys subscription [:type :cron_schedule])))
                (is (= {:channel_type "channel/email"}
                       (select-keys handler [:channel_type])))
                (is (= {:type    "notification-recipient/raw-value"
                        :details "{\"value\":\"test@test.com\"}"}
                       (select-keys recipient [:type :details])))
                (is (= {:type    "notification-recipient/raw-value"
                        :details "{\"value\":\"test@test.com\"}"}
                       (select-keys recipient [:type :details]))))))
          (testing "after downgrade"
            (migrate! :down 52)
            (is (zero? (t2/count :notification :payload_type "notification/card")))))))))

(deftest migrate-clickhouse-details-to-multi-db-test
  (testing "v57.2025-08-23T16:00:00: migrate clickhouse db details to use `enable-multiple-db` with db filters"
    (encryption-test/with-secret-key "dont-tell-anyone-about-this"
      (impl/test-migrations
       ["v57.2025-08-23T16:00:00"] [migrate!]
        (letfn [(insert-clickhouse-db [name details]
                  (let [details (merge {:host "localhost"
                                        :port 8123
                                        :user "default"
                                        :password nil
                                        :ssl false
                                        :tunnel-enabled false
                                        :advanced-options false
                                        :destination-database false}
                                       details)]
                    (t2/insert! :metabase_database
                                {:name name
                                 :engine "clickhouse"
                                 :created_at [:now]
                                 :updated_at [:now]
                                 :details (mi/encrypted-json-in details)})))
                (assert-pre-conditions []
                  (let [clickhouse-dbs (t2/select :metabase_database :engine "clickhouse")
                        details-list (map #(mi/encrypted-json-out (:details %)) clickhouse-dbs)]
                    (is (= 4 (count clickhouse-dbs)))
                    (is (every? #(contains? % :scan-all-databases) details-list))
                    (is (every? #(contains? % :dbname) details-list))
                    (is (every? #(not (contains? % :enable-multiple-db)) details-list))
                    (is (every? #(not (contains? % :db-filters-type)) details-list))
                    (is (every? #(not (contains? % :db-filters-patterns)) details-list))
                    (is (= 2 (count (filter :scan-all-databases details-list))))
                    (is (= 2 (count (filter #(nil? (:dbname %)) details-list))))
                    (is (= 2 (count (filter #(= "db_1 db_2 db_3" (:dbname %)) details-list))))))]
          ;; load data
          (insert-clickhouse-db "clickhouse no scan no dbs" {:scan-all-databases false :dbname nil})
          (insert-clickhouse-db "clickhouse no scan with dbs" {:scan-all-databases false :dbname "db_1 db_2 db_3"})
          (insert-clickhouse-db "clickhouse scan all no dbs" {:scan-all-databases true :dbname nil})
          (insert-clickhouse-db "clickhouse scan all with db" {:scan-all-databases true :dbname "db_1 db_2 db_3"})
          ;; assert pre conditions
          (assert-pre-conditions)
          ;; run migration
          (migrate!)
          ;; assert post conditions
          (let [clickhouse-dbs (t2/select :metabase_database :engine "clickhouse")]
            (is (= 4 (count clickhouse-dbs)))
            (doseq [db clickhouse-dbs]
              (let [details (mi/encrypted-json-out (:details db))]
                (is (true? (:enable-multiple-db details)))
                (is (contains? details :db-filters-type))
                (cond
                  (and (false? (:scan-all-databases details)) (nil? (:dbname details)))
                  (do
                    (is (= "inclusion" (:db-filters-type details)))
                    (is (= "default" (:db-filters-patterns details))))

                  (and (false? (:scan-all-databases details)) (= "db_1 db_2 db_3" (:dbname details)))
                  (do
                    (is (= "inclusion" (:db-filters-type details)))
                    (is (= "db_1, db_2, db_3" (:db-filters-patterns details))))

                  (and (true? (:scan-all-databases details)) (nil? (:dbname details)))
                  (do
                    (is (= "all" (:db-filters-type details)))
                    (is (not (contains? details :db-filters-patterns))))

                  (and (true? (:scan-all-databases details)) (= "db_1 db_2 db_3" (:dbname details)))
                  (do
                    (is (= "all" (:db-filters-type details)))
                    (is (not (contains? details :db-filters-patterns))))

                  :else
                  (throw (ex-info "Unexpected database configuration" {:details details}))))))
          ;; rollback
          (migrate! :down 56)
          ;; assert pre conditions
          (testing "everything back to normal after downgrade"
            (assert-pre-conditions)))))))

(deftest migrate-clickhouse-details-keeps-encryption-state-test
  (testing "v57.2025-08-23T16:00:00 : rewriting details keeps each row as plaintext or ciphertext, whichever it was"
    (encryption-test/with-secret-key "clickhouse-details-state-key-1234"
      (impl/test-migrations "v57.2025-08-23T16:00:00" [migrate!]
        (let [plain-id (:id (new-instance-with-default :metabase_database {:engine  "clickhouse"
                                                                           :details (json/encode {:dbname "plain_db"})}))
              enc-id   (:id (new-instance-with-default :metabase_database {:engine  "clickhouse"
                                                                           :details (encryption/encrypt (json/encode {:dbname "enc_db"}))}))
              raw      (fn [id] (t2/select-one-fn :details :metabase_database :id id))]
          (migrate!)
          (testing "a plaintext row stays plaintext"
            (is (not (encryption/decryptable-string? (raw plain-id))))
            (is (= "plain_db" (:db-filters-patterns (json/decode+kw (raw plain-id))))))
          (testing "an encrypted row stays encrypted"
            (is (encryption/decryptable-string? (raw enc-id)))
            (is (= "enc_db" (:db-filters-patterns (json/decode+kw (encryption/maybe-decrypt (raw enc-id))))))))))))

(deftest escape-existing-at-symbol-user-attributes-test
  (testing "v58.2025-11-18T12:31:49 : rename any existing `@.+` user attrs to add a preceding underscore"
    (impl/test-migrations ["v58.2025-11-18T12:31:49"] [migrate!]
      (let [user-id (:id (new-instance-with-default :core_user {:login_attributes "{\"@foo\": \"bar\"}"}))
            other-user-id (:id (new-instance-with-default :core_user {:login_attributes "{\"@foo\": \"bang\"}"}))
            database-id (:id (new-instance-with-default :metabase_database))
            table-id (:id (new-instance-with-default :metabase_table {:db_id database-id}))
            group-id (:id (new-instance-with-default :permissions_group))
            sandbox-id (:id (new-instance-with-default :sandboxes {:attribute_remappings "{\"@foo\": \"bar\"}"
                                                                   :table_id table-id
                                                                   :group_id group-id}))
            impersonation-id (:id (new-instance-with-default :connection_impersonations {:attribute "@foo"
                                                                                         :db_id database-id
                                                                                         :group_id group-id}))
            db-router-id (:id (new-instance-with-default :db_router {:user_attribute "@foo" :database_id database-id}))]
        (migrate!)
        (is (= {"_@foo" "bar"}
               (json/decode (:attribute_remappings (t2/select-one :sandboxes :id sandbox-id)))))
        (is (= "_@foo" (:attribute (t2/select-one :connection_impersonations :id impersonation-id))))
        (is (= "_@foo" (:user_attribute (t2/select-one :db_router :id db-router-id))))
        (is (= {"_@foo" "bar"}
               (json/decode (t2/select-one-fn :login_attributes :core_user :id user-id))))
        (is (= {"_@foo" "bang"}
               (json/decode (t2/select-one-fn :login_attributes :core_user :id other-user-id))))))))

(deftest backfill-example-dashboard-id-value-with-aad-test
  (testing "v58.2026-09-03T00:00:04 : the example-dashboard-id row gets its value_with_aad from its encrypted value"
    (encryption-test/with-secret-key "example-dashboard-id-key-1234"
      (impl/test-migrations "v58.2026-09-03T00:00:04" [migrate!]
        (t2/query {:delete-from :setting :where [:= :key "example-dashboard-id"]})
        (t2/query {:insert-into :setting :values [{:key "example-dashboard-id" :value (encryption/encrypt "7")}]})
        (migrate!)
        (let [{:keys [value value_with_aad]} (t2/select-one :setting :key "example-dashboard-id")]
          (is (= "7" (encryption/maybe-decrypt value)))
          (is (= "7" (encryption/maybe-decrypt value_with_aad {:aad (mdb.setting/setting-aad "example-dashboard-id")})))))))
  (testing "a plaintext numeric value written by a version predating encryption of this setting is taken as-is"
    (encryption-test/with-secret-key "example-dashboard-id-key-1234"
      (impl/test-migrations "v58.2026-09-03T00:00:04" [migrate!]
        (t2/query {:delete-from :setting :where [:= :key "example-dashboard-id"]})
        (t2/query {:insert-into :setting :values [{:key "example-dashboard-id" :value "7"}]})
        (migrate!)
        (let [{:keys [value value_with_aad]} (t2/select-one :setting :key "example-dashboard-id")]
          (is (= "7" value))
          (is (encryption/decryptable-string? value_with_aad {:aad (mdb.setting/setting-aad "example-dashboard-id")}))
          (is (= "7" (encryption/maybe-decrypt value_with_aad {:aad (mdb.setting/setting-aad "example-dashboard-id")})))))))
  (testing "without a key both columns stay plaintext"
    (encryption-test/with-secret-key nil
      (impl/test-migrations "v58.2026-09-03T00:00:04" [migrate!]
        (t2/query {:delete-from :setting :where [:= :key "example-dashboard-id"]})
        (t2/query {:insert-into :setting :values [{:key "example-dashboard-id" :value "7"}]})
        (migrate!)
        (is (= {:value "7", :value_with_aad "7"}
               (select-keys (t2/select-one :setting :key "example-dashboard-id") [:value :value_with_aad])))))))

(deftest backfill-transform-target-db-id-test
  (testing "v59.2026-01-31T12:01:23 : backfill target_db_id from target and source JSON"
    (impl/test-migrations ["v59.2026-01-31T12:01:23"] [migrate!]
      (let [db-id         (:id (new-instance-with-default :metabase_database))
            deleted-db-id (+ db-id 9999)
            query-source  (fn [id] (json/encode {:type "query" :query {:database id}}))
            ;; Python transforms were meant to support 0-N source databases, but the table now has a single source id.
            python-db-id  db-id
            python-source (json/encode {:type "python" :script "x = 1", :source-database python-db-id})
            target        (fn [& {:keys [database]}]
                            (json/encode (cond-> {:schema "public" :table "out" :type "append"}
                                           database (assoc :database database))))
            insert!       (fn [source-type source target]
                            (t2/insert-returning-pk!
                             :transform
                             {:name               "t"
                              :source             source
                              :target             target
                              :source_type        source-type
                              :source_database_id db-id
                              :created_at         [:now]
                              :updated_at         [:now]}))
            ;; source.query.database takes precedence over target.database
            both-id       (insert! "mbql" (query-source db-id) (target :database db-id))
            ;; source.query.database used when target has no database
            source-id     (insert! "mbql" (query-source db-id) (target))
            ;; target.database used as fallback for python transforms
            target-id     (insert! "python" python-source (target :database db-id))
            ;; no database anywhere — stays nil
            none-id       (insert! "python" python-source (target))
            ;; deleted database reference — stays nil
            deleted-id    (insert! "mbql" (query-source deleted-db-id) (target :database deleted-db-id))
            id->target    #(t2/select-one-fn :target_db_id :transform :id %)]
        (testing "Before backfill, the field is uniformly empty"
          ;; Haven't turned this into a loop, as it would obscure which case failed.
          (is (nil? (id->target both-id)))
          (is (nil? (id->target source-id)))
          (is (nil? (id->target target-id)))
          (is (nil? (id->target none-id)))
          (is (nil? (id->target deleted-id))))
        (migrate!)
        (testing "Valid database ids are backfilled"
          ;; Ditto, since the IDs are opaque in CI, give each case its own line for transparent failures.
          (is (= db-id (id->target both-id)))
          (is (= db-id (id->target source-id)))
          (is (= db-id (id->target target-id)))
          (is (nil? (id->target none-id)))
          (is (nil? (id->target deleted-id))))))))

(deftest fix-clickhouse-upload-db-schema-names-test
  (testing "FixClickHouseUploadDBSchemaNames, v59.2026-03-04T00:00:00: fix clickhouse upload db schema names"
    (encryption-test/with-secret-key "fake-secret-key"
      ;; Test when the upload db doesn't have an upload_schema_name set (both upload db and upload
      ;; tables are in a bad state) and when it does have an upload_schema_name set (upload db and
      ;; new upload tables are in a good state, but existing upload tables are in a bad state)
      (doseq [uploads-schema-name [nil "db_foo"]]
        (impl/test-migrations
         ["v59.2026-03-04T00:00:00"] [migrate!]
          (let [db-id (t2/insert-returning-pk! :metabase_database
                                               {:name "clickhouse cloud upload db"
                                                :engine "clickhouse"
                                                :created_at [:now]
                                                :updated_at [:now]
                                                :uploads_enabled true
                                                :uploads_schema_name uploads-schema-name
                                                :uploads_table_prefix "uploads_"
                                                :details (mi/encrypted-json-in {:dbname "db_foo"})})
                insert-table! (fn [db-id name schema active is-upload display-name]
                                (t2/insert-returning-pk! :metabase_table
                                                         {:db_id db-id
                                                          :name name
                                                          :schema schema
                                                          :active active
                                                          :is_upload is-upload
                                                          :display_name display-name
                                                          :created_at [:now]
                                                          :updated_at [:now]}))
                ;; An uploads table in a good state, created before uploads_schema_name was set to null
                uploaded-0 (insert-table! db-id "uploads_test_table_0" "db_foo" true true "Test Table 0")
                ;; Two upload tables in a bad state, created after uploads_schema_name was set to null
                uploaded-1 (insert-table! db-id "uploads_test_table_1" nil false true "Test Table 1")
                uploaded-2 (insert-table! db-id "uploads_test_table_2" nil false true "Test Table 2")
                ;; The two non-upload versions of the above tables, created by the sync process
                synced-1 (insert-table! db-id "uploads_test_table_1" "db_foo" true false "Uploads Test Table 1")
                synced-2 (insert-table! db-id "uploads_test_table_2" "db_foo" true false "Uploads Test Table 2")
                ;; An unrelated non-upload table in the same schema that should be left alone
                unrelated (insert-table! db-id "unrelated_table" "db_foo" true false "Unrelated Table")]
            (migrate!)
            ;; The uploads db has the correct uploads_schema_name from the details
            (is (= "db_foo" (:uploads_schema_name (t2/select-one :metabase_database :id db-id))))
            (are [exp table-id] (= exp
                                   (t2/select-one [:metabase_table :name :schema :active :is_upload] :id table-id))
              ;; The upload table that was already in a good state remains unchanged
              {:name "uploads_test_table_0"
               :schema "db_foo"
               :active true
               :is_upload true} uploaded-0
              ;; The two upload tables in a bad state are updated to be active and have the correct schema
              {:name "uploads_test_table_1"
               :schema "db_foo"
               :active true
               :is_upload true} uploaded-1
              {:name "uploads_test_table_2"
               :schema "db_foo"
               :active true
               :is_upload true} uploaded-2
              ;; The two non-upload tables created by the sync have been renamed and set as inactive
              {:name "uploads_test_table_1_retired_69667"
               :schema "db_foo"
               :active false
               :is_upload false} synced-1
              {:name "uploads_test_table_2_retired_69667"
               :schema "db_foo"
               :active false
               :is_upload false} synced-2
              ;; The unrelated table remains unchanged
              {:name "unrelated_table"
               :schema "db_foo"
               :active true
               :is_upload false} unrelated)))))))

(deftest remove-legacy-incremental-strategies-test
  (testing "v59.2026-03-13T00:00:00: migrate legacy checkpoint-filter to checkpoint-filter-field-id"
    (impl/test-migrations ["v59.2026-03-13T00:00:00"] [migrate!]
      (let [db-id    (:id (new-instance-with-default :metabase_database))
            table-id (:id (new-instance-with-default :metabase_table {:db_id db-id}))
            field-id (t2/insert-returning-pk! :metabase_field
                                              {:name          "updated_at"
                                               :table_id      table-id
                                               :base_type     "type/DateTimeWithLocalTZ"
                                               :database_type "timestamptz"
                                               :active        true
                                               :created_at    [:now]
                                               :updated_at    [:now]})
            target   (json/encode {:type "table" :schema "public" :name "out"})
            insert-transform!
            (fn [source]
              (t2/insert-returning-pk!
               :transform {:name               (mt/random-name)
                           :source             source
                           :target             target
                           :source_type        "mbql"
                           :source_database_id db-id
                           :created_at         [:now]
                           :updated_at         [:now]}))
            ;; Transform with resolvable legacy checkpoint strategy
            resolvable-source
            (json/encode {:type  "query"
                          :query {:stages [{:source-table table-id}]}
                          :source-incremental-strategy
                          {:type                        "checkpoint"
                           :checkpoint-filter-unique-key "column-unique-key-v1$updated_at"
                           :checkpoint-filter           {:some "filter"}}})
            resolvable-id (insert-transform! resolvable-source)
            ;; Transform with unresolvable legacy checkpoint strategy (no matching field)
            unresolvable-source
            (json/encode {:type  "query"
                          :query {:stages [{:source-table table-id}]}
                          :source-incremental-strategy
                          {:type                        "checkpoint"
                           :checkpoint-filter-unique-key "column-unique-key-v1$nonexistent_column"
                           :checkpoint-filter           {:some "filter"}}})
            unresolvable-id (insert-transform! unresolvable-source)
            ;; Transform without any incremental strategy — should be untouched
            no-strategy-source
            (json/encode {:type  "query"
                          :query {:stages [{:source-table table-id}]}})
            no-strategy-id (insert-transform! no-strategy-source)
            ;; Python transform with resolvable checkpoint strategy
            python-resolvable-source
            (json/encode {:type          "python"
                          :body          "x=1"
                          :source-tables [{"alias" "t" "table_id" table-id}]
                          :source-incremental-strategy
                          {:type                        "checkpoint"
                           :checkpoint-filter-unique-key "column-unique-key-v1$updated_at"
                           :checkpoint-filter           {:some "filter"}}})
            python-resolvable-id (insert-transform! python-resolvable-source)
            ;; Native transform — can't resolve source table, strategy stripped
            native-source
            (json/encode {:type "native"
                          :source-incremental-strategy
                          {:type                        "checkpoint"
                           :checkpoint-filter-unique-key "column-unique-key-v1$updated_at"
                           :checkpoint-filter           {:some "filter"}}})
            native-id (insert-transform! native-source)
            get-source (fn [id]
                         (json/decode
                          (t2/select-one-fn :source :transform :id id)
                          keyword))]
        (migrate!)
        (testing "Resolvable legacy strategy is migrated to checkpoint-filter-field-id"
          (let [strategy (:source-incremental-strategy (get-source resolvable-id))]
            (is (= field-id (:checkpoint-filter-field-id strategy)))
            (is (not (contains? strategy :checkpoint-filter-unique-key)))
            (is (not (contains? strategy :checkpoint-filter)))))
        (testing "Unresolvable legacy strategy is stripped entirely"
          (is (not (contains? (get-source unresolvable-id) :source-incremental-strategy))))
        (testing "Transform without strategy is untouched"
          (is (not (contains? (get-source no-strategy-id) :source-incremental-strategy))))
        (testing "Python transform with single source-table resolves correctly"
          (let [strategy (:source-incremental-strategy (get-source python-resolvable-id))]
            (is (= field-id (:checkpoint-filter-field-id strategy)))
            (is (not (contains? strategy :checkpoint-filter-unique-key)))
            (is (not (contains? strategy :checkpoint-filter)))))
        (testing "Native transform strategy is stripped (can't resolve source table)"
          (is (not (contains? (get-source native-id) :source-incremental-strategy))))))))

(deftest backfill-transform-target-tables-test
  (testing "v60.2026-03-07T00:00:04 : backfill transform target tables"
    (impl/test-migrations ["v60.2026-03-07T00:00:04"] [migrate!]
      (let [db-id     (:id (new-instance-with-default :metabase_database))
            source    (json/encode {:type "query" :query {:database db-id}})
            ;; -- Transform with a target that has no existing metabase_table → should create provisional row --
            _         (t2/insert-returning-pk!
                       :transform {:name               "create-output"
                                   :source             source
                                   :target             (json/encode {:type "table" :schema "public" :name "new_target_table"})
                                   :source_type        "mbql"
                                   :source_database_id db-id
                                   :target_db_id       db-id
                                   :created_at         [:now]
                                   :updated_at         [:now]})]
        (migrate!)
        (testing "Provisional metabase_table created for transform target"
          (let [provisional (first (t2/query {:select [:active :transform_target :data_source :data_authority :display_name]
                                              :from   [:metabase_table]
                                              :where  [:and
                                                       [:= :db_id db-id]
                                                       [:= :name "new_target_table"]
                                                       [:= :schema "public"]]}))]
            (is (some? provisional))
            (is (false? (:active provisional)))
            (is (true? (:transform_target provisional)))
            (is (= "metabase-transform" (:data_source provisional)))
            (is (= "computed" (:data_authority provisional)))
            (is (= "New Target Table" (:display_name provisional)))))))))

(deftest backfill-mfa-confirmed-at-test
  (testing "v63.2026-07-10T22:29:17: confirmed_at is lifted out of the credentials JSON into the column"
    (encryption-test/with-secret-key "backfill-mfa-test-key-1234"
      (impl/test-migrations ["v63.2026-07-10T22:29:17"] [migrate!]
        (let [confirmed-at "2026-07-01T12:00:00Z"
              insert-identity!
              (fn [user-id credentials-str]
                (t2/insert-returning-pk! :auth_identity {:user_id     user-id
                                                         :provider    "totp"
                                                         :credentials credentials-str
                                                         :created_at  [:now]
                                                         :updated_at  [:now]}))
              enc-confirmed   (insert-identity! (:id (new-instance-with-default :core_user))
                                                (encryption/maybe-encrypt
                                                 (json/encode {:secret "s1" :confirmed_at confirmed-at})))
              plain-confirmed (insert-identity! (:id (new-instance-with-default :core_user))
                                                (json/encode {:secret "s2" :confirmed_at confirmed-at}))
              pending         (insert-identity! (:id (new-instance-with-default :core_user))
                                                (encryption/maybe-encrypt
                                                 (json/encode {:secret "s3"})))]
          (migrate!)
          (testing "encrypted confirmed row gets the column"
            (is (some? (t2/select-one-fn :confirmed_at :auth_identity :id enc-confirmed))))
          (testing "legacy plaintext confirmed row gets the column"
            (is (some? (t2/select-one-fn :confirmed_at :auth_identity :id plain-confirmed))))
          (testing "pending (unconfirmed) enrollment stays null"
            (is (nil? (t2/select-one-fn :confirmed_at :auth_identity :id pending)))))))))

(deftest retire-mcp-v1-oauth-scopes-test
  (testing (str "v64.2026-09-09T12:00:00/01: a client connected to a shipped v0.60–v0.63 release holds a 17-scope "
                "registration snapshot and tokens scoped to it. The v2 surface gates on six coarse scopes that no "
                "legacy scope satisfies, so without this migration the client gets HTTP 200 with an empty tools list "
                "and never recovers — the refresh grant can only narrow. The migration widens the ceiling so a "
                "re-authorization validates. GHY-4491: the second changeset is a no-op. tools/list now lists every "
                "tool and a call short of scope gets a 403 insufficient_scope step-up, so a legacy client "
                "re-authorizes on its own; revoking its tokens would only force it through the refresh-failure path.")
    (impl/test-migrations ["v64.2026-09-09T12:00:00" "v64.2026-09-09T12:00:01"] [migrate!]
      (let [;; The 17 scopes DCR snapshots on v0.63: 15 per-entity agent scopes + 2 mcp-ui resource scopes.
            legacy-scopes   ["agent:sql:construct" "agent:sql:create" "agent:sql:edit" "agent:sql:read"
                             "agent:notebook:create" "agent:query:construct" "agent:query:execute"
                             "agent:question:create" "agent:question:update" "agent:question:execute"
                             "agent:metric:create" "agent:metric:update"
                             "agent:dashboard:create" "agent:dashboard:update" "agent:collection:create"
                             "agent:viz:mcp-ui:query" "agent:viz:mcp-ui:drill-through"]
            v2-scopes       ["agent:content:read" "agent:content:write" "agent:query:run"
                             "agent:sql:run" "agent:delivery:write" "agent:resource:read"]
            ;; `oauth_access_token.user_id` is a real FK, so the row must exist. Inserted directly rather
            ;; than via `new-instance-with-default` because this release makes `entity_id` NOT NULL.
            user-id         (t2/insert-returning-pk!
                             :core_user {:first_name  "MCP"
                                         :last_name   "Migration"
                                         :email       (str (random-uuid) "@metabase.com")
                                         :password    "irrelevant"
                                         :entity_id   (subs (str/replace (str (random-uuid)) "-" "") 0 21)
                                         :date_joined [:now]})
            insert-client!  (fn [client-id registration-type scopes]
                              (t2/insert-returning-pk!
                               :oauth_client {:client_id         client-id
                                              :client_name       "Legacy MCP Client"
                                              :redirect_uris     (json/encode ["http://localhost/callback"])
                                              :grant_types       (json/encode ["authorization_code"])
                                              :response_types    (json/encode ["code"])
                                              :scopes            (json/encode scopes)
                                              :registration_type registration-type
                                              :client_type       "public"
                                              :created_at        [:now]
                                              :updated_at        [:now]}))
            insert-token!   (fn [table client-id scopes]
                              (t2/insert-returning-pk!
                               table {:token      (str (random-uuid))
                                      :user_id    user-id
                                      :client_id  client-id
                                      :scope      (json/encode scopes)
                                      :expiry     (u/wallclock-ms-in 3600000)
                                      :created_at [:now]}))
            dynamic-id      (insert-client! "dynamic-legacy" "dynamic" legacy-scopes)
            static-id       (insert-client! "static-legacy" "static" legacy-scopes)
            legacy-access   (insert-token! :oauth_access_token "dynamic-legacy" legacy-scopes)
            legacy-refresh  (insert-token! :oauth_refresh_token "dynamic-legacy" legacy-scopes)
            ;; A token already minted against the v2 surface — the migration must leave it alone, or upgrading
            ;; would log out clients that were working.
            v2-access       (insert-token! :oauth_access_token "dynamic-legacy" ["agent:content:read"])
            v2-refresh      (insert-token! :oauth_refresh_token "dynamic-legacy" v2-scopes)
            scopes-of       (fn [table id col]
                              (set (json/decode (get (t2/query-one {:select [col] :from [table] :where [:= :id id]}) col))))
            revoked?        (fn [table id]
                              (some? (:revoked_at (t2/query-one {:select [:revoked_at] :from [table] :where [:= :id id]}))))]
        (migrate!)
        (testing "the dynamic client's snapshot gains the six v2 scopes, so a re-authorization validates"
          (let [scopes (scopes-of :oauth_client dynamic-id :scopes)]
            (is (every? scopes v2-scopes))
            (testing "and keeps its legacy scopes — issued tokens carry literal strings, so none may be dropped"
              (is (every? scopes legacy-scopes)))))
        (testing "a statically registered client is left alone — it did not snapshot via DCR"
          (is (= (set legacy-scopes) (scopes-of :oauth_client static-id :scopes))))
        (testing "GHY-4491: legacy-scoped tokens are NOT revoked; the client self-heals through the 403 step-up"
          (is (not (revoked? :oauth_access_token legacy-access)))
          (is (not (revoked? :oauth_refresh_token legacy-refresh))))
        (testing "tokens already carrying a v2 tool scope keep working"
          (is (not (revoked? :oauth_access_token v2-access)))
          (is (not (revoked? :oauth_refresh_token v2-refresh))))))))

(deftest move-data-app-resource-collections-to-their-namespace-test
  (testing "v65.2026-10-06T00:00:01: every data app's resource collection is in the data-apps namespace"
    (impl/test-migrations ["v65.2026-10-06T00:00:01"] [migrate!]
      (let [insert-app! (fn [slug collection-id]
                          (t2/insert-returning-pk! :data_app {:name                   slug
                                                              :display_name           slug
                                                              :bundle_path            "dist/index.js"
                                                              :entity_id              (str slug "Entity0000000000")
                                                              :resource_collection_id collection-id
                                                              :created_at             [:now]
                                                              :updated_at             [:now]}))
            old-coll    (t2/insert-returning-pk! :collection {:name       "Data App: sales"
                                                              :slug       "data_app__sales"
                                                              :location   "/"
                                                              :entity_id  "salesCollection000001"
                                                              :created_at [:now]})
            with-coll   (insert-app! "sales" old-coll)
            without     (insert-app! "ops" nil)]
        (migrate!)
        (testing "a collection from before the namespace existed is moved into it"
          (is (= "data-apps" (t2/select-one-fn :namespace :collection :id old-coll)))
          (is (= old-coll (t2/select-one-fn :resource_collection_id :data_app :id with-coll))))
        (testing "an app without a collection gets one, at the root of the namespace"
          (let [collection-id (t2/select-one-fn :resource_collection_id :data_app :id without)]
            (is (some? collection-id))
            (is (=? {:name "Data App: ops" :slug "data_app__ops" :location "/" :namespace "data-apps"}
                    (t2/select-one :collection :id collection-id)))
            (is (= 21 (count (t2/select-one-fn :entity_id :collection :id collection-id))))))))))

(deftest delete-data-app-drafts-test
  (testing "v65.2026-10-07T00:00:00: draft rows go with their assignments and empty collections"
    (impl/test-migrations ["v65.2026-10-07T00:00:00" "v65.2026-10-07T00:00:01"] [migrate!]
      (let [insert-collection! (fn [name]
                                 (t2/insert-returning-pk! :collection {:name       name
                                                                       :slug       name
                                                                       :location   "/"
                                                                       :namespace  "data-apps"
                                                                       :entity_id  (u/generate-nano-id)
                                                                       :created_at [:now]}))
            insert-app!        (fn [slug draft? collection-id]
                                 (t2/insert-returning-pk! :data_app {:name                   slug
                                                                     :display_name           slug
                                                                     :bundle_path            "dist/index.js"
                                                                     :entity_id              (u/generate-nano-id)
                                                                     :draft                  draft?
                                                                     :resource_collection_id collection-id
                                                                     :created_at             [:now]
                                                                     :updated_at             [:now]}))
            empty-coll   (insert-collection! "empty")
            used-coll    (insert-collection! "used")
            kept-coll    (insert-collection! "kept")
            shared-group (t2/insert-returning-pk! :permissions_group {:name      "App viewers"
                                                                      :entity_id (u/generate-nano-id)})
            empty-draft  (insert-app! "empty-draft" true empty-coll)
            used-draft   (insert-app! "used-draft" true used-coll)
            real-app     (insert-app! "real" false kept-coll)]
        (doseq [app-id [empty-draft used-draft real-app]]
          (t2/insert! :data_app_group_assignment {:data_app_id app-id :permission_group_id shared-group}))
        (t2/insert! :permissions {:object (str "/collection/" empty-coll "/read/") :group_id 1 :collection_id empty-coll})
        ;; something was put in the used draft's collection: a child collection here, cards and actions count the same
        (t2/insert! :collection {:name       "Inside"
                                 :slug       "inside"
                                 :location   (str "/" used-coll "/")
                                 :namespace  "data-apps"
                                 :entity_id  (u/generate-nano-id)
                                 :created_at [:now]})
        (migrate!)
        (testing "every draft row is gone, with its assignments"
          (is (not (t2/exists? :data_app :id empty-draft)))
          (is (not (t2/exists? :data_app :id used-draft)))
          (is (not (t2/exists? :data_app_group_assignment :data_app_id [:in [empty-draft used-draft]]))))
        (testing "the empty collection went with its draft, grants included"
          (is (not (t2/exists? :collection :id empty-coll)))
          (is (not (t2/exists? :permissions :collection_id empty-coll))))
        (testing "a collection holding content stays"
          (is (t2/exists? :collection :id used-coll)))
        (testing "an app that is not a draft is untouched"
          (is (t2/exists? :data_app :id real-app))
          (is (t2/exists? :collection :id kept-coll))
          (is (t2/exists? :data_app_group_assignment :data_app_id real-app :permission_group_id shared-group)))
        (testing "the shared permission group survives draft deletion"
          (is (t2/exists? :permissions_group :id shared-group)))))))

(def ^:private remote-sync-and-git-sync-setting-keys
  ["remote-sync-url" "remote-sync-type" "remote-sync-branch" "remote-sync-token" "remote-sync-git-timeout-seconds"
   "git-sync-url" "git-sync-type" "git-sync-branch" "git-sync-token" "git-sync-timeout-seconds"
   "git-sync-mark-official"])

(defn- remote-sync-and-git-sync-setting-rows
  "The `[value value_with_aad]` of each setting row stored under a key in [[remote-sync-and-git-sync-setting-keys]],
  by key."
  []
  (into {}
        (map (fn [{setting-key :key, value :value, value-with-aad :value_with_aad}]
               [setting-key [value value-with-aad]]))
        (t2/query {:select [:key :value :value_with_aad]
                   :from   [:setting]
                   :where  [:in :key remote-sync-and-git-sync-setting-keys]})))

(defn- encrypted-setting-value
  [value setting-key]
  (encryption/encrypt value {:aad (mdb.setting/setting-aad setting-key)}))

(defn- decrypted-setting-rows
  "[[remote-sync-and-git-sync-setting-rows]], with each `value_with_aad` decrypted under the AAD of its key."
  []
  (into {}
        (map (fn [[setting-key [value value-with-aad]]]
               [setting-key [value (encryption/decrypt value-with-aad {:aad (mdb.setting/setting-aad setting-key)})]]))
        (remote-sync-and-git-sync-setting-rows)))

(deftest rename-remote-sync-settings-to-git-sync-test
  (testing "tes70v : without an encryption key, the rows move to the git-sync-* keys unchanged"
    (encryption-test/with-secret-key nil
      (impl/test-migrations "tes70v" [migrate!]
        (t2/insert! :setting [{:key            "remote-sync-url"
                               :value          "https://example.com/repo.git"
                               :value_with_aad "https://example.com/repo.git"}
                              {:key "remote-sync-git-timeout-seconds" :value "7" :value_with_aad "7"}
                              {:key "remote-sync-branch" :value "main"}
                              {:key "git-sync-branch" :value "stale" :value_with_aad "stale"}])
        (migrate!)
        (is (= {"git-sync-url"             ["https://example.com/repo.git" "https://example.com/repo.git"]
                "git-sync-timeout-seconds" ["7" "7"]
                "git-sync-branch"          ["main" nil]}
               (remote-sync-and-git-sync-setting-rows)))
        (testing "and a rollback moves them back"
          (migrate! :down 64)
          (is (= {"remote-sync-url"                 ["https://example.com/repo.git" "https://example.com/repo.git"]
                  "remote-sync-git-timeout-seconds" ["7" "7"]
                  "remote-sync-branch"              ["main" nil]}
                 (remote-sync-and-git-sync-setting-rows))))))))

(deftest rename-remote-sync-settings-to-git-sync-reencrypts-test
  (testing "tes70v : with an encryption key, value_with_aad is decrypted under the AAD of the old setting key and
           encrypted under the AAD of the new one, and the legacy value moves unchanged, ciphertext or plaintext"
    (encryption-test/with-secret-key "remote-sync-rename-key-1234"
      (impl/test-migrations "tes70v" [migrate!]
        (let [encrypted-url   (encryption/encrypt "https://example.com/repo.git")
              encrypted-token (encryption/encrypt "github_pat_example")]
          (t2/insert! :setting [{:key            "remote-sync-url"
                                 :value          encrypted-url
                                 :value_with_aad (encrypted-setting-value "https://example.com/repo.git"
                                                                          "remote-sync-url")}
                                {:key            "remote-sync-token"
                                 :value          encrypted-token
                                 :value_with_aad (encrypted-setting-value "github_pat_example" "remote-sync-token")}
                                {:key            "remote-sync-type"
                                 :value          "read-write"
                                 :value_with_aad (encrypted-setting-value "read-write" "remote-sync-type")}])
          (migrate!)
          (is (= {"git-sync-url"   [encrypted-url "https://example.com/repo.git"]
                  "git-sync-token" [encrypted-token "github_pat_example"]
                  "git-sync-type"  ["read-write" "read-write"]}
                 (decrypted-setting-rows)))
          (testing "and a rollback moves them back under the old keys"
            (migrate! :down 64)
            (is (= {"remote-sync-url"   [encrypted-url "https://example.com/repo.git"]
                    "remote-sync-token" [encrypted-token "github_pat_example"]
                    "remote-sync-type"  ["read-write" "read-write"]}
                   (decrypted-setting-rows)))))))))

(deftest rename-remote-sync-settings-to-git-sync-keeps-plaintext-test
  (testing "tes70v : with an encryption key, a plaintext value_with_aad stays plaintext"
    (encryption-test/with-secret-key "remote-sync-rename-key-1234"
      (impl/test-migrations "tes70v" [migrate!]
        (t2/insert! :setting [{:key "remote-sync-branch" :value "feature/x" :value_with_aad "feature/x"}])
        (migrate!)
        (is (= {"git-sync-branch" ["feature/x" "feature/x"]}
               (remote-sync-and-git-sync-setting-rows)))))))

(deftest rename-remote-sync-settings-to-git-sync-undecryptable-test
  (testing "tes70v : with an encryption key, a value_with_aad that looks encrypted but does not decrypt under the AAD
           of the old setting key fails the migration and changes nothing"
    (encryption-test/with-secret-key "remote-sync-rename-key-1234"
      (impl/test-migrations "tes70v" [migrate!]
        (let [moved-value-with-aad (encrypted-setting-value "secret" "llm-openai-api-key")]
          (t2/insert! :setting [{:key "remote-sync-token" :value "" :value_with_aad moved-value-with-aad}])
          (is (thrown? Exception (migrate!)))
          (is (= {"remote-sync-token" ["" moved-value-with-aad]}
                 (remote-sync-and-git-sync-setting-rows))))))))

(def ^:private git-sync-url
  "A repository URL that git integration is set up with."
  "https://example.com/repo.git")

(defn- insert-official-collection!
  "Inserts an Official collection with the column values `values`."
  ([]
   (insert-official-collection! {}))
  ([values]
   (t2/insert! :collection (merge {:name            "Official"
                                   :slug            "official"
                                   :location        "/"
                                   :authority_level "official"
                                   :entity_id       (u/generate-nano-id)
                                   :created_at      [:now]}
                                  values))))

(defn- insert-reviewed-item!
  "Inserts a card or dashboard, as `item-type` says, with the column values `values`, and a moderation review of it for
  each of `statuses`, the last one most recent, all by one new user with a fixed email: call it once per app DB."
  [item-type values statuses]
  (let [user-id (t2/insert-returning-pk! :core_user {:first_name  "Test"
                                                     :last_name   "User"
                                                     :email       "user@example.com"
                                                     :password    "superstrong"
                                                     :entity_id   (u/generate-nano-id)
                                                     :date_joined [:now]})
        item-id (case item-type
                  "card"      (t2/insert-returning-pk!
                               :report_card
                               (merge {:name                   "Card"
                                       :entity_id              (u/generate-nano-id)
                                       :display                "table"
                                       :dataset_query          "{}"
                                       :visualization_settings "{}"
                                       :creator_id             user-id
                                       :database_id            (t2/insert-returning-pk! :metabase_database
                                                                                        {:name       "DB"
                                                                                         :engine     "h2"
                                                                                         :created_at [:now]
                                                                                         :updated_at [:now]
                                                                                         :details    "{}"})
                                       :created_at             [:now]
                                       :updated_at             [:now]}
                                      values))
                  "dashboard" (t2/insert-returning-pk!
                               :report_dashboard
                               (merge {:name       "Dashboard"
                                       :creator_id user-id
                                       :parameters "[]"
                                       :entity_id  (u/generate-nano-id)
                                       :created_at [:now]
                                       :updated_at [:now]}
                                      values)))]
    (t2/insert! :moderation_review (map-indexed (fn [i status]
                                                  {:status              status
                                                   :moderated_item_id   item-id
                                                   :moderated_item_type item-type
                                                   :moderator_id        user-id
                                                   :most_recent         (= i (dec (count statuses)))
                                                   :created_at          [:now]
                                                   :updated_at          [:now]})
                                                statuses))))

(deftest turn-git-sync-mark-official-off-over-official-content-test
  (mt/with-empty-h2-app-db!
    (encryption-test/with-secret-key nil
      (doseq [[label {:keys [url-row insert-content!]} expected]
              [["a URL and an Official collection turn the setting off"
                {:url-row         {:value git-sync-url :value_with_aad git-sync-url}
                 :insert-content! insert-official-collection!}
                ["false" "false"]]
               ["a URL only in the legacy value column counts as set"
                {:url-row {:value git-sync-url} :insert-content! insert-official-collection!}
                ["false" "false"]]
               ["a blank URL doesn't count as set"
                {:url-row {:value "" :value_with_aad ""} :insert-content! insert-official-collection!}
                nil]
               ["an Official collection in another namespace counts"
                {:url-row         {:value git-sync-url :value_with_aad git-sync-url}
                 :insert-content! #(insert-official-collection! {:namespace "snippets"})}
                ["false" "false"]]
               ["an archived Official collection doesn't count"
                {:url-row         {:value git-sync-url :value_with_aad git-sync-url}
                 :insert-content! #(insert-official-collection! {:archived true})}
                nil]
               ["a verified card counts"
                {:url-row         {:value git-sync-url :value_with_aad git-sync-url}
                 :insert-content! #(insert-reviewed-item! "card" {} ["verified"])}
                ["false" "false"]]
               ["a verified dashboard counts"
                {:url-row         {:value git-sync-url :value_with_aad git-sync-url}
                 :insert-content! #(insert-reviewed-item! "dashboard" {} ["verified"])}
                ["false" "false"]]
               ["an archived verified card doesn't count"
                {:url-row         {:value git-sync-url :value_with_aad git-sync-url}
                 :insert-content! #(insert-reviewed-item! "card" {:archived true} ["verified"])}
                nil]
               ["an archived verified dashboard doesn't count"
                {:url-row         {:value git-sync-url :value_with_aad git-sync-url}
                 :insert-content! #(insert-reviewed-item! "dashboard" {:archived true} ["verified"])}
                nil]
               ["a card whose most recent review removed its verification doesn't count"
                {:url-row         {:value git-sync-url :value_with_aad git-sync-url}
                 :insert-content! #(insert-reviewed-item! "card" {} ["verified" nil])}
                nil]
               ["without official content, the setting stays unset"
                {:url-row {:value git-sync-url :value_with_aad git-sync-url}}
                nil]
               ["without a URL, the setting stays unset"
                {:insert-content! insert-official-collection!}
                nil]]]
        (testing (str "yhzlh0 : " label)
          (impl/test-migrations "yhzlh0" [migrate!]
            (when url-row
              (t2/insert! :setting (assoc url-row :key "git-sync-url")))
            (when insert-content!
              (insert-content!))
            (migrate!)
            (is (= expected (get (remote-sync-and-git-sync-setting-rows) "git-sync-mark-official")))))))))

(deftest turn-git-sync-mark-official-off-keeps-saved-value-test
  (testing "yhzlh0 : a saved git-sync-mark-official is kept"
    (mt/with-empty-h2-app-db!
      (encryption-test/with-secret-key nil
        (impl/test-migrations "yhzlh0" [migrate!]
          (t2/insert! :setting [{:key "git-sync-url" :value git-sync-url :value_with_aad git-sync-url}
                                {:key "git-sync-mark-official" :value "true" :value_with_aad "true"}])
          (insert-official-collection!)
          (migrate!)
          (is (= ["true" "true"] (get (remote-sync-and-git-sync-setting-rows) "git-sync-mark-official"))))))))

(deftest turn-git-sync-mark-official-off-env-var-test
  (testing "yhzlh0 : a URL set by MB_GIT_SYNC_URL counts as set"
    (mt/with-temp-env-var-value! [mb-git-sync-url git-sync-url]
      (mt/with-empty-h2-app-db!
        (encryption-test/with-secret-key nil
          (impl/test-migrations "yhzlh0" [migrate!]
            (insert-official-collection!)
            (migrate!)
            (is (= ["false" "false"] (get (remote-sync-and-git-sync-setting-rows) "git-sync-mark-official"))))))))
  (testing "yhzlh0 : a URL set by MB_REMOTE_SYNC_URL counts as set"
    (mt/with-temp-env-var-value! [mb-remote-sync-url git-sync-url]
      (mt/with-empty-h2-app-db!
        (encryption-test/with-secret-key nil
          (impl/test-migrations "yhzlh0" [migrate!]
            (insert-official-collection!)
            (migrate!)
            (is (= ["false" "false"] (get (remote-sync-and-git-sync-setting-rows) "git-sync-mark-official")))))))))

(deftest turn-git-sync-mark-official-off-encrypted-test
  (testing "yhzlh0 : with an encryption key, an encrypted URL counts as set, and value_with_aad is encrypted under the
           AAD of git-sync-mark-official"
    (mt/with-empty-h2-app-db!
      (encryption-test/with-secret-key "git-sync-mark-official-key-1234"
        (impl/test-migrations "yhzlh0" [migrate!]
          (t2/insert! :setting {:key            "git-sync-url"
                                :value          (encryption/encrypt git-sync-url)
                                :value_with_aad (encrypted-setting-value git-sync-url "git-sync-url")})
          (insert-official-collection!)
          (migrate!)
          (is (= ["false" "false"] (get (decrypted-setting-rows) "git-sync-mark-official"))))))))

(defn- test-migration-over-official-collection!
  "Runs yhzlh0 over an Official collection, without a `git-sync-url` row, and checks that it leaves the
  `[value value_with_aad]` of git-sync-mark-official at `expected`."
  [expected]
  (mt/with-empty-h2-app-db!
    (encryption-test/with-secret-key nil
      (impl/test-migrations "yhzlh0" [migrate!]
        (insert-official-collection!)
        (migrate!)
        (is (= expected (get (remote-sync-and-git-sync-setting-rows) "git-sync-mark-official")))))))

(deftest turn-git-sync-mark-official-off-reads-env-vars-as-git-sync-url-does-test
  (testing "yhzlh0 : a URL in MB_GIT_SYNC_URL counts as set"
    (mt/with-temp-env-var-value! [mb-git-sync-url git-sync-url]
      (test-migration-over-official-collection! ["false" "false"])))
  (testing "yhzlh0 : an MB_GIT_SYNC_URL of spaces counts as set, as it sets git-sync-url"
    (mt/with-temp-env-var-value! [mb-git-sync-url "   "]
      (test-migration-over-official-collection! ["false" "false"])))
  (testing "yhzlh0 : an MB_REMOTE_SYNC_URL of spaces, without MB_GIT_SYNC_URL, counts as set, as it sets git-sync-url"
    (mt/with-temp-env-var-value! [mb-remote-sync-url "   "]
      (test-migration-over-official-collection! ["false" "false"])))
  (testing "yhzlh0 : an empty MB_GIT_SYNC_URL keeps MB_REMOTE_SYNC_URL from counting, as it keeps it from setting
           git-sync-url"
    (mt/with-temp-env-var-value! [mb-git-sync-url "" mb-remote-sync-url git-sync-url]
      (test-migration-over-official-collection! nil))))

(deftest turn-git-sync-mark-official-off-review-of-other-item-type-test
  (mt/with-empty-h2-app-db!
    (encryption-test/with-secret-key nil
      (doseq [[reviewed-type other-type] [["dashboard" "card"] ["card" "dashboard"]]]
        (testing (str "yhzlh0 : a verification of an archived " reviewed-type " doesn't count for the " other-type
                      " that has the same id")
          (impl/test-migrations "yhzlh0" [migrate!]
            (t2/insert! :setting {:key "git-sync-url" :value git-sync-url :value_with_aad git-sync-url})
            (let [user-id      (t2/insert-returning-pk! :core_user {:first_name  "Test"
                                                                    :last_name   "User"
                                                                    :email       "user@example.com"
                                                                    :password    "superstrong"
                                                                    :entity_id   (u/generate-nano-id)
                                                                    :date_joined [:now]})
                  database-id  (t2/insert-returning-pk! :metabase_database {:name       "DB"
                                                                            :engine     "h2"
                                                                            :created_at [:now]
                                                                            :updated_at [:now]
                                                                            :details    "{}"})
                  insert-item! (fn [item-type archived?]
                                 (case item-type
                                   "card"      (t2/insert-returning-pk! :report_card
                                                                        {:name                   "Card"
                                                                         :entity_id              (u/generate-nano-id)
                                                                         :display                "table"
                                                                         :dataset_query          "{}"
                                                                         :visualization_settings "{}"
                                                                         :creator_id             user-id
                                                                         :database_id            database-id
                                                                         :archived               archived?
                                                                         :created_at             [:now]
                                                                         :updated_at             [:now]})
                                   "dashboard" (t2/insert-returning-pk! :report_dashboard
                                                                        {:name       "Dashboard"
                                                                         :creator_id user-id
                                                                         :parameters "[]"
                                                                         :entity_id  (u/generate-nano-id)
                                                                         :archived   archived?
                                                                         :created_at [:now]
                                                                         :updated_at [:now]})))
                  reviewed-id  (insert-item! reviewed-type true)
                  other-id     (insert-item! other-type false)]
              (testing "premise: the two items share an id"
                (is (= reviewed-id other-id)))
              (t2/insert! :moderation_review {:status              "verified"
                                              :moderated_item_id   reviewed-id
                                              :moderated_item_type reviewed-type
                                              :moderator_id        user-id
                                              :most_recent         true
                                              :created_at          [:now]
                                              :updated_at          [:now]})
              (migrate!)
              (is (nil? (get (remote-sync-and-git-sync-setting-rows) "git-sync-mark-official"))))))))))

(deftest migrate-dashboard-subscriptions-to-notifications-test
  (testing "d3byyt : a dashboard subscription becomes a dashboard notification, and the pulse rows stay"
    (encryption-test/with-secret-key nil
      (impl/test-migrations "d3byyt" [migrate!]
        (let [user-id      (t2/insert-returning-pk! :core_user {:first_name  "Test"
                                                                :last_name   "User"
                                                                :email       "user@example.com"
                                                                :password    "superstrong"
                                                                :entity_id   (u/generate-nano-id)
                                                                :date_joined [:now]})
              database-id  (t2/insert-returning-pk! :metabase_database {:name       "DB"
                                                                        :engine     "h2"
                                                                        :created_at [:now]
                                                                        :updated_at [:now]
                                                                        :details    "{}"})
              card-id      (t2/insert-returning-pk! :report_card {:name                   "Card"
                                                                  :entity_id              (u/generate-nano-id)
                                                                  :display                "table"
                                                                  :dataset_query          "{}"
                                                                  :visualization_settings "{}"
                                                                  :creator_id             user-id
                                                                  :database_id            database-id
                                                                  :created_at             [:now]
                                                                  :updated_at             [:now]})
              dashboard-id (t2/insert-returning-pk! :report_dashboard {:name       "Dashboard"
                                                                       :creator_id user-id
                                                                       :parameters "[]"
                                                                       :entity_id  (u/generate-nano-id)
                                                                       :created_at [:now]
                                                                       :updated_at [:now]})
              insert-pulse (fn [props]
                             (let [pulse-id (t2/insert-returning-pk! :pulse
                                                                     (merge {:creator_id   user-id
                                                                             :name         "Pulse"
                                                                             :parameters   "[]"
                                                                             :entity_id    (u/generate-nano-id)
                                                                             :created_at   [:now]
                                                                             :updated_at   [:now]}
                                                                            props))]
                               (t2/insert! :pulse_card {:pulse_id pulse-id :card_id card-id :position 0
                                                        :entity_id (u/generate-nano-id)})
                               (let [pc-id (t2/insert-returning-pk! :pulse_channel
                                                                    {:pulse_id      pulse-id
                                                                     :channel_type  "email"
                                                                     :details       (json/encode {:emails ["a@metabase.com"]})
                                                                     :schedule_type "daily"
                                                                     :schedule_hour 6
                                                                     :entity_id     (u/generate-nano-id)
                                                                     :created_at    [:now]
                                                                     :updated_at    [:now]})]
                                 (t2/insert! :pulse_channel_recipient {:pulse_channel_id pc-id :user_id user-id}))
                               pulse-id))
              live-id      (insert-pulse {:dashboard_id dashboard-id})
              archived-id  (insert-pulse {:dashboard_id dashboard-id :archived true})
              collection-id (insert-pulse {})
              alert-id     (insert-pulse {:alert_condition "rows"})
              pulse-counts (fn [] (mapv #(t2/count %) [:pulse :pulse_card :pulse_channel :pulse_channel_recipient]))
              before       (pulse-counts)]
          (migrate!)
          (is (= before (pulse-counts)))
          (is (= {live-id 1 archived-id 1}
                 (frequencies (t2/select-fn-vec :legacy_pulse_id :notification_dashboard))))
          (is (= {live-id true archived-id false}
                 (into {} (map (fn [{:keys [payload_id active]}]
                                 [(t2/select-one-fn :legacy_pulse_id :notification_dashboard :id payload_id) active]))
                       (t2/select :notification :payload_type "notification/dashboard"))))
          (is (= ["0 0 6 * * ? *" "0 0 6 * * ? *"] (t2/select-fn-vec :cron_schedule :notification_subscription))
              "one subscription each, at 6 am daily")
          (is (= 2 (t2/count :notification_dashboard_card)))
          (is (= 2 (t2/count :notification_handler)))
          (is (= 4 (t2/count :notification_recipient)))
          (is (not-any? #{collection-id alert-id} (t2/select-fn-vec :legacy_pulse_id :notification_dashboard))))))))

(defn- rollback-last-changesets!
  "Roll back the last `n` changesets that ran on the app DB, a raw Liquibase rollback."
  [n]
  (with-open [conn (.getConnection (mdb/data-source))]
    (liquibase/with-liquibase [^Liquibase liquibase conn]
      (liquibase/with-scope-locked liquibase
        (.rollback liquibase (int n) "")))))

(deftest migrate-dashboard-subscriptions-to-notifications-rollback-test
  (testing "d3byyt : rolling it back deletes the dashboard notifications, so migrating up again gives one per pulse schedule"
    (encryption-test/with-secret-key nil
      (impl/test-migrations "d3byyt" [migrate!]
        (let [user-id      (t2/insert-returning-pk! :core_user {:first_name  "Test"
                                                                :last_name   "User"
                                                                :email       "user@example.com"
                                                                :password    "superstrong"
                                                                :entity_id   (u/generate-nano-id)
                                                                :date_joined [:now]})
              database-id  (t2/insert-returning-pk! :metabase_database {:name       "DB"
                                                                        :engine     "h2"
                                                                        :created_at [:now]
                                                                        :updated_at [:now]
                                                                        :details    "{}"})
              card-id      (t2/insert-returning-pk! :report_card {:name                   "Card"
                                                                  :entity_id              (u/generate-nano-id)
                                                                  :display                "table"
                                                                  :dataset_query          "{}"
                                                                  :visualization_settings "{}"
                                                                  :creator_id             user-id
                                                                  :database_id            database-id
                                                                  :created_at             [:now]
                                                                  :updated_at             [:now]})
              dashboard-id (t2/insert-returning-pk! :report_dashboard {:name       "Dashboard"
                                                                       :creator_id user-id
                                                                       :parameters "[]"
                                                                       :entity_id  (u/generate-nano-id)
                                                                       :created_at [:now]
                                                                       :updated_at [:now]})
              pulse-id     (t2/insert-returning-pk! :pulse {:creator_id   user-id
                                                            :name         "Pulse"
                                                            :parameters   "[]"
                                                            :dashboard_id dashboard-id
                                                            :entity_id    (u/generate-nano-id)
                                                            :created_at   [:now]
                                                            :updated_at   [:now]})
              _            (t2/insert! :pulse_card {:pulse_id pulse-id :card_id card-id :position 0
                                                    :entity_id (u/generate-nano-id)})
              pc-id        (t2/insert-returning-pk! :pulse_channel {:pulse_id      pulse-id
                                                                    :channel_type  "email"
                                                                    :details       (json/encode {:emails ["a@metabase.com"]})
                                                                    :schedule_type "daily"
                                                                    :schedule_hour 6
                                                                    :entity_id     (u/generate-nano-id)
                                                                    :created_at    [:now]
                                                                    :updated_at    [:now]})
              _            (t2/insert! :pulse_channel_recipient {:pulse_channel_id pc-id :user_id user-id})
              tables       [:notification :notification_dashboard :notification_dashboard_card
                            :notification_subscription :notification_handler :notification_recipient]
              row-counts   (fn [] (into {} (map (juxt identity t2/count)) tables))]
          (migrate!)
          (is (= {:notification 1 :notification_dashboard 1 :notification_dashboard_card 1
                  :notification_subscription 1 :notification_handler 1 :notification_recipient 2}
                 (row-counts)))
          (rollback-last-changesets! 1)
          (is (= (zipmap tables (repeat 0)) (row-counts)) "the rollback leaves no notification row")
          (migrate!)
          (is (= [pulse-id] (t2/select-fn-vec :legacy_pulse_id :notification_dashboard)))
          (is (= 1 (t2/count :notification :payload_type "notification/dashboard"))))))))
