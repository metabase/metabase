(ns ^:synchronized metabase-enterprise.dependencies.serialization-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [environ.core :as env]
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.serialization :as deps.serialization]
   [metabase-enterprise.dependencies.serialized-entities :as serialized-entities]
   [metabase.queries.models.card :as card]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.timeline.models.timeline-event :as timeline-event]
   [metabase.users.models.user :as user]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- cached-yaml!
  "The YAML the SerializedEntity of the row of `model` with `id` holds after the jobs drain."
  [model id]
  (serialized-entities/drain!)
  (t2/select-one-fn :yaml :model/SerializedEntity :entity_type (name model) :entity_id id))

(deftest writes-reach-cached-yaml!-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/User       creator  {:email "creator@example.com"}
                   :model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Card       question {:name "Question" :collection_id (:id synced) :creator_id (:id creator)}
                   :model/Timeline   timeline {:name "Releases" :collection_id (:id synced)}]
      (is (str/includes? (cached-yaml! :model/Card (:id question)) "name: Question"))
      (testing "own row"
        (card/update-cards! [{:id (:id question) :name "Renamed question"}])
        (is (str/includes? (cached-yaml! :model/Card (:id question)) "name: Renamed question")))
      (testing "child row marks its parent"
        (timeline-event/create-timeline-events! [{:timeline_id  (:id timeline)
                                                  :name         "Launch"
                                                  :timestamp    #t "2026-12-01T00:00Z"
                                                  :timezone     "UTC"
                                                  :time_matters false
                                                  :creator_id   (:id creator)}])
        (is (str/includes? (cached-yaml! :model/Timeline (:id timeline)) "name: Launch")))
      (testing "email of user that exports refer to marks every row"
        (user/update-users! [{:id (:id creator) :email "renamed@example.com"}])
        (is (str/includes? (cached-yaml! :model/Card (:id question)) "renamed@example.com")))
      (testing "row that is no longer synced loses its SerializedEntity"
        (mt/with-temp [:model/Collection unsynced {:name "Unsynced" :location "/"}]
          (card/update-cards! [{:id (:id question) :collection_id (:id unsynced)}])
          (is (nil? (cached-yaml! :model/Card (:id question)))))))))

(deftest write-during-export-keeps-row-stale-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Card       question {:name "Question" :collection_id (:id synced)}]
      (serialized-entities/drain!)
      (card/update-cards! [{:id (:id question) :name "First"}])
      (let [serialized-rows (mt/original-fn #'dependencies.db/serialized-rows)]
        (mt/with-dynamic-fn-redefs [dependencies.db/serialized-rows
                                    (fn [model ids]
                                      (let [rows (serialized-rows model ids)]
                                        (card/update-cards! [{:id (:id question) :name "Second"}])
                                        rows))]
          (deps.serialization/export-serialized-entities! 100)))
      (testing "export that a write overtakes keeps the row stale, so the next export stores the write"
        (is (pos? (t2/select-one-fn :stale :model/SerializedEntity :entity_type "Card" :entity_id (:id question))))
        (is (str/includes? (cached-yaml! :model/Card (:id question)) "name: Second"))))))

(deftest failing-export-gives-up-until-write-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Card       question {:name "Question" :collection_id (:id synced)}]
      (serialized-entities/drain!)
      (card/update-cards! [{:id (:id question) :name "Renamed"}])
      (let [status #(t2/select-one [:model/SerializedEntity :fail_count :terminal]
                                   :entity_type "Card" :entity_id (:id question))]
        (mt/with-dynamic-fn-redefs [serialization/export-batch (fn [_model rows] (mapv (fn [_] (ex-info "boom" {})) rows))]
          (dotimes [_ 5] (deps.serialization/export-serialized-entities! 100))
          (testing "export that keeps failing is given up"
            (is (=? {:terminal true} (status)))))
        (testing "write tries it again"
          (card/update-cards! [{:id (:id question) :name "Renamed again"}])
          (is (=? {:fail_count 0 :terminal false} (status)))
          (is (str/includes? (cached-yaml! :model/Card (:id question)) "name: Renamed again")))))))

(deftest serialized-entities-exports-rows-job-left-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Card       question {:name "Question" :collection_id (:id synced)}]
      (with-redefs [env/env (assoc env/env :mb-dependency-serialization-batch-size "0")]
        (serialized-entities/drain!)
        (testing "row the disabled job did not export is exported in place"
          (is (nil? (t2/select-one :model/SerializedEntity :entity_type "Card" :entity_id (:id question))))
          (is (str/includes? (some #(when (= (:id question) (:id (:row %))) (:yaml %))
                                   (serialized-entities/serialized-entities :model/Card []))
                             "name: Question")))))))
