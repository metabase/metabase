(ns metabase.driver.events.driver-notifications-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.driver :as driver]
   [metabase.driver.events.driver-notifications]
   [metabase.test :as mt]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(deftest database-writes-notify-driver-test
  (mt/with-temp [:model/Database {id :id} {:engine :h2 :details {:db "mem:hooks-test"}}]
    (let [notified (atom [])]
      (with-redefs [driver/notify-database-updated (fn [engine db] (swap! notified conj [engine (:id db)]))]
        (testing "a write that changes the details notifies the driver once"
          (database/update-databases! [{:id id :details {:db "mem:hooks-test-2"}}])
          (is (= [[:h2 id]] @notified)))
        (testing "a write that changes what the driver does not depend on does not"
          (reset! notified [])
          (database/update-databases! [{:id id :name "renamed"}])
          (is (empty? @notified)))
        (testing "a write of the schema that a workspace writes to does not"
          (database/update-databases! [{:id id :settings (assoc (t2/select-one-fn :settings :model/Database :id id)
                                                                :database-workspace-schema "ws_schema")}])
          (is (empty? @notified)))
        (testing "a write of the table remapping settings does not"
          (database/update-databases!
           [{:id id :settings (assoc (t2/select-one-fn :settings :model/Database :id id)
                                     :database-transform-table-remapping-enabled true
                                     :database-transform-table-remapping-schema  "mb__isolation__dev")}])
          (is (empty? @notified)))))))

(deftest other-setting-writes-notify-driver-test
  (mt/with-temp [:model/Database {id :id} {:engine :h2 :details {:db "mem:hooks-settings-test"}}]
    (let [notified (atom [])]
      (with-redefs [driver/notify-database-updated (fn [engine db] (swap! notified conj [engine (:id db)]))]
        (testing "a write of a setting that the driver may depend on notifies the driver once"
          (database/update-databases! [{:id id :settings {:persist-models-enabled true}}])
          (is (= [[:h2 id]] @notified)))
        (testing "a write of such a setting together with a table remapping setting notifies the driver once"
          (reset! notified [])
          (database/update-databases! [{:id id :settings {:persist-models-enabled                     false
                                                          :database-transform-table-remapping-enabled true}}])
          (is (= [[:h2 id]] @notified)))))))
