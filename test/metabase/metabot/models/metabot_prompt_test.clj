(ns metabase.metabot.models.metabot-prompt-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.events.test-util :as events.tu]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.models.metabot-prompt :as metabot-prompt]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn- create-prompt!
  "Create a MetabotPrompt of the Metabot `metabot-id` for the Card `card-id` and return its id."
  [metabot-id card-id]
  (:id (first (metabot-prompt/create-metabot-prompts!
               [{:metabot_id metabot-id, :card_id card-id, :prompt "How many?"}]))))

(deftest model-is-type-of-card-test
  (mt/with-temp [:model/Card    {metric-id :id} {:type :metric}
                 :model/Card    {model-id :id}  {:type :model}
                 :model/Metabot {metabot-id :id} {:name "Test Metabot"}]
    (mt/with-model-cleanup [:model/MetabotPrompt]
      (testing "create derives the model from the Card"
        (let [id (create-prompt! metabot-id metric-id)]
          (is (= :metric (t2/select-one-fn :model :model/MetabotPrompt :id id)))
          (testing "update of the Card recomputes the model"
            (metabot-prompt/update-metabot-prompts! [{:id id :card_id model-id}])
            (is (= :model (t2/select-one-fn :model :model/MetabotPrompt :id id))))
          (testing "a model in an update is ignored"
            (metabot-prompt/update-metabot-prompts! [{:id id, :model :metric, :prompt "How many now?"}])
            (is (=? {:model :model, :prompt "How many now?"}
                    (t2/select-one :model/MetabotPrompt :id id))))
          (testing "an update without a Card is refused as invalid input"
            (is (=? {:type :metabase.util.malli.fn/invalid-input}
                    (try (metabot-prompt/update-metabot-prompts! [{:id id, :card_id nil}])
                         (catch clojure.lang.ExceptionInfo e (ex-data e))))))
          (testing "an update without a Card is a 400 where schemas are not checked"
            (is (=? {:status-code 400}
                    (try (#'metabot-prompt/check-prompt-cards [{:id id, :card_id nil}])
                         (catch clojure.lang.ExceptionInfo e (ex-data e)))))
            (is (= model-id (t2/select-one-fn :card_id :model/MetabotPrompt :id id))))
          (testing "a direct write of the model alone is a 400"
            (is (=? {:status-code 400}
                    (try (t2/update! :model/MetabotPrompt :id id {:model :metric})
                         (catch clojure.lang.ExceptionInfo e (ex-data e)))))
            (is (= :model (t2/select-one-fn :model :model/MetabotPrompt :id id)))))))))

(deftest update-repeating-card-after-type-change-test
  (testing "an update that repeats the Card succeeds after the Card changed type"
    (mt/with-temp [:model/Card    {card-id :id}    {:type :model}
                   :model/Metabot {metabot-id :id} {:name "Test Metabot"}]
      (mt/with-model-cleanup [:model/MetabotPrompt]
        (let [id (create-prompt! metabot-id card-id)]
          (t2/update! :model/Card :id card-id {:type :question})
          (metabot-prompt/update-metabot-prompts! [{:id id, :card_id card-id, :prompt "How many now?"}])
          (is (=? {:model :model, :prompt "How many now?"}
                  (t2/select-one :model/MetabotPrompt :id id))))))))

(deftest update-repeating-the-stored-card-writes-the-stored-model-test
  (testing "a row repeating the stored Card carries the stored model, and a row without a Card carries none"
    (mt/with-temp [:model/Card {card-id :id} {:type :model}]
      (is (= [{:id 1, :card_id card-id, :prompt "Now?", :model :metric}
              {:id 2, :prompt "Then?"}]
             (#'metabot-prompt/prepare-prompt-updates
              [{:id 1, :card_id card-id, :prompt "Now?"}
               {:id 2, :prompt "Then?", :model :metric}
               {:id 3, :prompt "Gone?"}]
              {1 {:id 1, :card_id card-id, :model :metric}
               2 {:id 2, :card_id card-id, :model :model}}))))))

(deftest update-batch-naming-a-prompt-twice-test
  (mt/with-temp [:model/Card    {metric-id :id}  {:type :metric}
                 :model/Card    {model-id :id}   {:type :model}
                 :model/Metabot {metabot-id :id} {:name "Test Metabot"}]
    (mt/with-model-cleanup [:model/MetabotPrompt]
      (let [create! #(create-prompt! metabot-id metric-id)]
        (testing "a batch that moves a prompt to another Card and back keeps the stored Card and model"
          (let [id (create!)]
            (metabot-prompt/update-metabot-prompts! [{:id id, :card_id model-id}
                                                     {:id id, :card_id metric-id}])
            (is (=? {:card_id metric-id, :model :metric}
                    (t2/select-one :model/MetabotPrompt :id id)))))
        (testing "a batch that moves a prompt to another Card and then edits its text gives it the new Card's model"
          (let [id (create!)]
            (metabot-prompt/update-metabot-prompts! [{:id id, :card_id model-id}
                                                     {:id id, :prompt "How many now?"}])
            (is (=? {:card_id model-id, :model :model, :prompt "How many now?"}
                    (t2/select-one :model/MetabotPrompt :id id)))))))))

(deftest listing-reads-the-current-card-type-test
  (testing "the listing gives a prompt the current type of its Card, not the stored model"
    (mt/with-temp [:model/Card    {card-id :id}    {:type :metric}
                   :model/Metabot {metabot-id :id} {:name "Test Metabot"}]
      (mt/with-model-cleanup [:model/MetabotPrompt]
        (create-prompt! metabot-id card-id)
        (t2/update! :model/Card :id card-id {:type :model})
        (is (=? [{:model_id card-id, :model :model}]
                (metabot.db/prompts metabot-id nil nil false nil nil)))))))

(deftest write-function-statement-counts-do-not-grow-with-rows-test
  (mt/with-temp [:model/Card    {card-id :id}    {:type :metric}
                 :model/Metabot {metabot-id :id} {:name "Test Metabot"}]
    (let [rows    (fn [n] (vec (repeatedly n #(hash-map :metabot_id metabot-id :card_id card-id :prompt (mt/random-name)))))
          created (atom [])
          create! (fn [n]
                    (events.tu/statement-count! (fn [] (swap! created into (map :id (metabot-prompt/create-metabot-prompts! (rows n)))))))]
      (try
        (testing "creating prompts"
          (create! 1)
          (is (= (create! 2) (create! 6))))
        (testing "deleting prompts"
          (let [[warm small large] (map vec [(take 1 @created) (take 2 (drop 1 @created)) (drop 3 @created)])
                delete!            (fn [ids]
                                     (events.tu/statement-count! (fn [] (metabot-prompt/delete-metabot-prompts! ids))))]
            (delete! warm)
            (is (= (delete! small) (delete! large)))))
        (testing "deleting the prompts of Metabots"
          (let [delete! (fn [n]
                          (swap! created into (map :id (metabot-prompt/create-metabot-prompts! (rows n))))
                          (events.tu/statement-count! #(metabot-prompt/delete-metabot-prompts! (metabot.db/prompt-ids-for-metabots [metabot-id]))))]
            (delete! 1)
            (is (= (delete! 2) (delete! 6)))
            (is (zero? (t2/count :model/MetabotPrompt :metabot_id metabot-id)))))
        (finally
          (t2/delete! :model/MetabotPrompt :metabot_id metabot-id))))))

(deftest update-metabot-prompts-test
  (mt/with-temp [:model/Card    {metric-id :id}   {:type :metric}
                 :model/Card    {model-id :id}    {:type :model}
                 :model/Metabot {metabot-id :id} {:name "Test Metabot"}]
    (mt/with-model-cleanup [:model/MetabotPrompt]
      (let [[a b] (mapv :id (metabot-prompt/create-metabot-prompts!
                             [{:metabot_id metabot-id :card_id metric-id :prompt "one"}
                              {:metabot_id metabot-id :card_id metric-id :prompt "two"}]))]
        (metabot-prompt/update-metabot-prompts! [{:id a :card_id model-id :prompt "same"}
                                                 {:id b :prompt "other"}])
        (is (= [[:model "same"] [:metric "other"]]
               (mapv (comp (juxt :model :prompt) #(t2/select-one :model/MetabotPrompt :id %)) [a b])))))))

(deftest create-metabot-prompts!-refuses-worktree-card-test
  (when config/ee-available?
    (mt/with-temp [:model/Metabot             {metabot-id :id}  {:name "Test Metabot"}
                   :model/RemoteSyncWorktree {worktree-id :id} {:branch "test-branch"}]
      (mdb/with-worktree-scope {:type :worktree :worktree-id worktree-id}
        (mt/with-temp [:model/Card {card-id :id} {}]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can only use an existing Card of the default worktree"
                                (metabot-prompt/create-metabot-prompts! [{:metabot_id metabot-id
                                                                          :card_id    card-id
                                                                          :prompt     "Test prompt"}]))))))))
