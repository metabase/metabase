(ns metabase.model-persistence.events.persisted-info-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.app-db.query :as mdb.query]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.model-persistence.models.persisted-info :as persisted-info]
   [metabase.queries.core :as queries]
   [metabase.queries.models.card :as card]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(deftest model-card-is-persisted-test
  (mt/with-premium-features #{}
    (mt/with-temporary-setting-values [persisted-models-enabled true]
      (mt/with-temp [:model/Database db {:settings {:persist-models-enabled true}}
                     :model/Card     card {:database_id (u/the-id db)}]
        (testing "a question gets no PersistedInfo"
          (is (zero? (t2/count :model/PersistedInfo :card_id (u/the-id card)))))
        (testing "turning it into a model with no user creates none"
          (card/update-cards! [{:id (u/the-id card) :type :model}])
          (is (zero? (t2/count :model/PersistedInfo :card_id (u/the-id card)))))
        (testing "a user turning it into a model creates one"
          (card/update-cards! [{:id (u/the-id card) :type :question}])
          (mt/with-current-user (mt/user->id :crowberto)
            (card/update-cards! [{:id (u/the-id card) :type :model}]))
          (is (= "creating" (:state (t2/select-one :model/PersistedInfo :card_id (u/the-id card))))))))))

(deftest model-card-insert-is-persisted-test
  (mt/with-premium-features #{}
    (mt/with-temporary-setting-values [persisted-models-enabled true]
      (mt/with-temp [:model/Database db {:settings {:persist-models-enabled true}}]
        (mt/with-model-cleanup [:model/Card]
          (let [card-id (mt/with-current-user (mt/user->id :crowberto)
                          (:id (first (card/create-cards! [(assoc (mt/with-temp-defaults :model/Card)
                                                                  :database_id (u/the-id db)
                                                                  :type        :model)]))))]
            (is (= "creating" (:state (t2/select-one :model/PersistedInfo :card_id card-id))))))))))

(deftest updating-model-does-not-persist-it-test
  (mt/with-premium-features #{}
    (mt/with-temporary-setting-values [persisted-models-enabled true]
      (mt/with-temp [:model/Database db {:settings {:persist-models-enabled true}}
                     :model/Card     card {:database_id (u/the-id db) :type :model}]
        (mt/with-current-user (mt/user->id :crowberto)
          (card/update-cards! [{:id (u/the-id card) :name "Renamed model" :description "Edited"}]))
        (is (zero? (t2/count :model/PersistedInfo :card_id (u/the-id card))))))))

(deftest moving-model-to-another-database-prunes-its-persisted-info-test
  (mt/with-premium-features #{}
    (mt/with-temporary-setting-values [persisted-models-enabled true]
      (mt/with-temp [:model/Database      db-1 {:settings {:persist-models-enabled true}}
                     :model/Database      db-2 {:settings {:persist-models-enabled true}}
                     :model/Card          card {:type          :model
                                                :dataset_query (lib/native-query
                                                                (lib-be/application-database-metadata-provider (u/the-id db-1))
                                                                "SELECT 1")}
                     :model/PersistedInfo _    {:card_id (u/the-id card) :database_id (u/the-id db-1)
                                                :state   "persisted"     :active      true}]
        (testing "editing model on its own database keeps its PersistedInfo"
          (mt/with-current-user (mt/user->id :crowberto)
            (card/update-cards! [{:id            (u/the-id card)
                                  :dataset_query (lib/native-query
                                                  (lib-be/application-database-metadata-provider (u/the-id db-1))
                                                  "SELECT 2")}]))
          (is (=? {:state "persisted" :active true}
                  (t2/select-one :model/PersistedInfo :card_id (u/the-id card)))))
        (testing "moving model to another database marks its PersistedInfo for pruning"
          (mt/with-current-user (mt/user->id :crowberto)
            (card/update-cards! [{:id            (u/the-id card)
                                  :dataset_query (lib/native-query
                                                  (lib-be/application-database-metadata-provider (u/the-id db-2))
                                                  "SELECT 2")}]))
          (is (=? {:state "deletable" :active false :database_id (u/the-id db-1)}
                  (t2/select-one :model/PersistedInfo :card_id (u/the-id card)))))))))

(deftest turning-on-moved-model-waits-for-prune-test
  (doseq [[features state] [[#{} "persisted"] [#{:cache-granular-controls} "off"]]]
    (testing (str "PersistedInfo " state)
      (mt/with-premium-features features
        (mt/with-temporary-setting-values [persisted-models-enabled true]
          (mt/with-temp [:model/Database      db-1 {:settings {:persist-models-enabled true}}
                         :model/Database      db-2 {:settings {:persist-models-enabled true}}
                         :model/Card          card {:type          :model
                                                    :dataset_query (lib/native-query
                                                                    (lib-be/application-database-metadata-provider (u/the-id db-1))
                                                                    "SELECT 1")}
                         :model/PersistedInfo pi   {:card_id (u/the-id card) :database_id (u/the-id db-1)
                                                    :state   state           :active      (= state "persisted")}]
            (mt/with-current-user (mt/user->id :crowberto)
              (card/update-cards! [{:id            (u/the-id card)
                                    :dataset_query (lib/native-query
                                                    (lib-be/application-database-metadata-provider (u/the-id db-2))
                                                    "SELECT 1")}]))
            (testing "turning model on before prune keeps its PersistedInfo deletable on old database"
              (is (nil? (persisted-info/turn-on-model! (mt/user->id :crowberto)
                                                       (t2/select-one :model/Card :id (u/the-id card)))))
              (is (=? {:state "deletable" :active false :database_id (u/the-id db-1)}
                      (t2/select-one :model/PersistedInfo :card_id (u/the-id card)))))
            (testing "turning model on after prune persists it on new database"
              (persisted-info/delete-persisted-infos! [(u/the-id pi)])
              (is (=? {:database_id (u/the-id db-2)}
                      (persisted-info/turn-on-model! (mt/user->id :crowberto)
                                                     (t2/select-one :model/Card :id (u/the-id card))))))))))))

(deftest ^:synchronized model-cards-across-partitions-are-persisted-test
  (testing "an event with more model Cards than one batch persists every one of them"
    (mt/with-premium-features #{}
      (mt/with-temporary-setting-values [persisted-models-enabled true]
        (mt/with-temp [:model/Database db {:settings {:persist-models-enabled true}}
                       :model/Card     c1 {:database_id (u/the-id db)}
                       :model/Card     c2 {:database_id (u/the-id db)}
                       :model/Card     c3 {:database_id (u/the-id db)}
                       :model/Card     c4 {:database_id (u/the-id db)}
                       :model/Card     c5 {:database_id (u/the-id db)}]
          (mt/with-model-cleanup [:model/PersistedInfo]
            (let [card-ids (mapv u/the-id [c1 c2 c3 c4 c5])
                  batches  (atom 0)
                  turn-on! persisted-info/turn-on-models!]
              (with-redefs [mdb.query/create-partition-size 2
                            persisted-info/turn-on-models!  (fn [& args]
                                                              (swap! batches inc)
                                                              (apply turn-on! args))]
                (mt/with-current-user (mt/user->id :crowberto)
                  (card/update-cards! (vec (for [id card-ids] {:id id :type :model})))))
              (testing "the Cards are handled in batches of two"
                (is (= 3 @batches)))
              (is (= 5 (t2/count :model/PersistedInfo :card_id [:in card-ids]))))))))))

(deftest sandbox-questions-of-type-model-are-not-persisted-test
  (testing "a sandbox question copied from a model gets no PersistedInfo, when created or when its database is readied"
    (mt/with-premium-features #{}
      (mt/with-temporary-setting-values [persisted-models-enabled true]
        (mt/with-temp [:model/Database db {:settings {:persist-models-enabled true}}]
          (mt/with-model-cleanup [:model/Card :model/PersistedInfo]
            (mt/with-current-user (mt/user->id :crowberto)
              (let [model-id (:id (first (card/create-cards! [(assoc (mt/with-temp-defaults :model/Card)
                                                                     :database_id   (u/the-id db)
                                                                     :type          :model
                                                                     :dataset_query (lib/native-query
                                                                                     (lib-be/application-database-metadata-provider (u/the-id db))
                                                                                     "SELECT 1"))])))
                    copy-id  (get-in (queries/copy-questions! [model-id] nil) [:copy-ids model-id])]
                (testing "the copy is a sandbox question of type model"
                  (is (card/sandbox-question? (t2/select-one :model/Card :id copy-id)))
                  (is (= :model (t2/select-one-fn :type :model/Card :id copy-id))))
                (testing "the original model is persisted"
                  (is (t2/exists? :model/PersistedInfo :card_id model-id)))
                (is (not (t2/exists? :model/PersistedInfo :card_id copy-id)))
                (testing "readying the database persists its unpersisted models other than the copy"
                  (t2/delete! :model/PersistedInfo :card_id [:in [model-id copy-id]])
                  (persisted-info/ready-database! (u/the-id db))
                  (is (t2/exists? :model/PersistedInfo :card_id model-id))
                  (is (not (t2/exists? :model/PersistedInfo :card_id copy-id))))
                (testing "an admin cannot turn on the persistence of the copy"
                  (mt/with-premium-features #{:cache-granular-controls}
                    (is (re-find #"sandbox question"
                                 (str (mt/user-http-request :crowberto :post 400
                                                            (format "persist/card/%d/persist" copy-id)))))))))))))))
