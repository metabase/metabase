(ns metabase-enterprise.serialization.v2.normalize-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.v2.normalize :as v2.normalize]
   [metabase.notification.task.send :as task.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.serialization.core :as serialization]
   [metabase.sync.task.sync-databases :as task.sync-databases]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.transforms.models.transform-job :as transform-job]
   [metabase.transforms.schedule :as transforms.schedule]
   [metabase.util :as u]
   [metabase.util.random :as u.random]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- normalize-entities!
  "What [[v2.normalize/normalize-dir]] returns for an export directory that holds an entity file for each of `entities`."
  [entities]
  (let [dir (io/file (System/getProperty "java.io.tmpdir") (str "serdes-normalize-" (u.random/random-name)))]
    (try
      (doseq [[i entity] (map-indexed vector entities)]
        (let [file (io/file dir "collections" (str "entity_" i ".yaml"))]
          (io/make-parents file)
          (spit file (serialization/entity-yaml entity))))
      (v2.normalize/normalize-dir dir)
      (finally
        (run! io/delete-file (reverse (file-seq dir)))))))

(defn- export-one [model row]
  (first (into [] (serialization/export model [row]))))

(deftest normalize-dir-keeps-alert-triggers-test
  (testing "normalizing a change of a Card that breaks its alert keeps the alert and its Quartz trigger"
    (mt/with-temp-scheduler!
      (task/init! ::task.notification/SendNotifications)
      (notification.tu/with-card-notification
        [{notification-id :id :as notification}
         {:card          {:display :table}
          :subscriptions [{:type :notification-subscription/cron :cron_schedule "0 0 0 1 1 ? 2099"}]
          :handlers      [{:channel_type :channel/email
                           :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}]
        (let [exported (export-one :model/Card (t2/select-one :model/Card :id (-> notification :payload :card_id)))
              triggers (notification.tu/notification-triggers notification-id)]
          (is (= 1 (count triggers)))
          (is (= [] (:results (normalize-entities! [(assoc exported :display :bar)]))))
          (is (t2/exists? :model/Notification :id notification-id :active true))
          (is (= triggers (notification.tu/notification-triggers notification-id))))))))

(defn- quartz-tasks
  "The names of the jobs of the current Quartz scheduler, and the cron schedule of each of its triggers by name."
  []
  (let [tasks (mt/scheduler-current-tasks)]
    {:jobs     (into #{} (map :key) tasks)
     :triggers (into {} (comp (mapcat :triggers) (map (juxt :key :cron-schedule))) tasks)}))

(deftest normalize-dir-keeps-trigger-schedules-test
  (mt/with-temp-scheduler!
    (#'task.sync-databases/job-init)
    (testing "normalizing a TransformJob with another schedule leaves its trigger on the schedule of its row"
      (mt/with-model-cleanup [:model/TransformJob]
        (let [[{job-id :id :as job}] (transform-job/create-transform-jobs! [{:name     (mt/random-name)
                                                                             :schedule "0 0 0 1 1 ? 2098"}])]
          (is (= [] (:results (normalize-entities! [(assoc (export-one :model/TransformJob job)
                                                          :schedule "0 0 0 1 1 ? 2099")]))))
          (is (= (t2/select-one-fn :schedule :model/TransformJob :id job-id)
                 (:schedule (transforms.schedule/existing-trigger job-id)))))))
    (testing "normalizing a Database with another sync schedule leaves its trigger on the schedule of its row"
      (mt/with-model-cleanup [:model/Database]
        (let [details              {:let-user-control-scheduling true}
              [{db-id :id :as db}] (database/create-databases! [{:name                        (mt/random-name)
                                                                 :engine                      :postgres
                                                                 :details                     details
                                                                 :metadata_sync_schedule      "0 0 0 1 1 ? 2098"
                                                                 :cache_field_values_schedule "0 0 0 1 1 ? 2098"}])
              trigger-schedule     #(get-in (quartz-tasks) [:triggers (str "metabase.task.sync-and-analyze.trigger." db-id)])]
          (is (= "0 0 0 1 1 ? 2098" (trigger-schedule)))
          (is (= [] (:results (normalize-entities! [(assoc (export-one :model/Database db)
                                                          :details                     details
                                                          :metadata_sync_schedule      "0 0 0 1 1 ? 2099"
                                                          :cache_field_values_schedule "0 0 0 1 1 ? 2098")]))))
          (is (= (t2/select-one-fn :metadata_sync_schedule :model/Database :id db-id)
                 (trigger-schedule))))))))

(deftest normalize-dir-schedules-nothing-test
  (mt/with-temp-scheduler!
    (#'task.sync-databases/job-init)
    (testing "normalizing a new TransformJob leaves the Quartz jobs and triggers as they are"
      (let [before (quartz-tasks)]
        (is (= [] (:results (normalize-entities! [{:serdes/meta     [{:model "TransformJob"}]
                                                  :entity_id       (u/generate-nano-id)
                                                  :name            "Normalized job"
                                                  :schedule        "0 0 0 1 1 ? 2099"
                                                  :ui_display_type "cron/builder"}]))))
        (is (= before (quartz-tasks)))))
    (testing "normalizing a new Database leaves the Quartz jobs and triggers as they are"
      (let [before (quartz-tasks)]
        (is (= [] (:results (normalize-entities! [{:serdes/meta                 [{:model "Database" :id "normalized_db"}]
                                                  :name                        "normalized_db"
                                                  :engine                      "postgres"
                                                  :details                     {:let-user-control-scheduling true}
                                                  :metadata_sync_schedule      "0 0 0 1 1 ? 2099"
                                                  :cache_field_values_schedule "0 0 0 1 1 ? 2099"}]))))
        (is (= before (quartz-tasks)))))))
