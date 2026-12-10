(ns metabase-enterprise.sandbox.task.sweep-sandbox-questions-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase.collections.core :as collections]
   [metabase.events.test-util :as events.tu]
   [metabase.queries.models.card :as card]
   [metabase.queries.test-util :as queries.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- create-card!
  [hours-old props]
  (let [id (:id (first (card/create-cards! [(merge {:creator_id             (mt/user->id :crowberto)
                                                    :database_id            (mt/id)
                                                    :display                :table
                                                    :visualization_settings {}
                                                    :name                   (mt/random-name)
                                                    :dataset_query          (queries.tu/venues-query)}
                                                   props)])))]
    (t2/update! (t2/table-name :model/Card) :id id {:created_at (t/minus (t/offset-date-time) (t/hours hours-old))})
    id))

(defn- create-sandbox-question!
  ([hours-old sandbox-id]
   (create-sandbox-question! hours-old sandbox-id nil))
  ([hours-old sandbox-id reads]
   (create-card! hours-old (cond-> {:collection_id (collections/sandbox-questions-collection-id)
                                    :sandbox_id    sandbox-id}
                             reads (assoc :dataset_query (queries.tu/card-query reads))))))

(defn- exists? [id]
  (t2/exists? :model/Card :id id))

(deftest sweep-deletes-only-unused-copies-older-than-a-day-test
  (met/do-with-venues-sandbox!
   (fn [sandbox-id _group-id]
     (let [old-unused        (create-sandbox-question! 25 nil)
           old-unused-parent (create-sandbox-question! 25 nil)
           old-unused-child  (create-sandbox-question! 25 nil old-unused-parent)
           recent-unused     (create-sandbox-question! 1 nil)
           read-by-recent    (create-sandbox-question! 25 nil)
           recent-reader     (create-sandbox-question! 1 nil read-by-recent)
           read-by-in-use    (create-sandbox-question! 25 nil)
           read-transitively (create-sandbox-question! 25 nil)
           middle            (create-sandbox-question! 25 nil read-transitively)
           in-use            (create-sandbox-question! 25 sandbox-id read-by-in-use)
           top               (create-sandbox-question! 25 nil middle)
           ordinary          (create-card! 25 {})]
       (testing "a sandbox whose top sandbox question has a null sandbox_id, as the upgrade can leave it"
         (t2/update! :model/Sandbox :id sandbox-id {:card_id top}))
       (sandbox/delete-unused-sandbox-questions!)
       (testing "unused copies older than a day are deleted, with whatever they read that nothing else does"
         (is (not (exists? old-unused)))
         (is (not (exists? old-unused-parent)))
         (is (not (exists? old-unused-child))))
       (testing "a recent unused copy is kept, with the old copy it reads"
         (is (exists? recent-unused))
         (is (exists? recent-reader))
         (is (exists? read-by-recent)))
       (testing "a sandbox question a sandbox uses is kept, with what it reads"
         (is (exists? in-use))
         (is (exists? read-by-in-use)))
       (testing "a sandbox's top question with a null sandbox_id is kept, with what it reads at any depth"
         (is (exists? top))
         (is (exists? middle))
         (is (exists? read-transitively)))
       (testing "an ordinary question is never swept"
         (is (exists? ordinary)))))))

(deftest save-that-names-a-swept-copy-is-refused-test
  (mt/with-premium-features #{:sandboxes}
    (met/do-with-venues-sandbox!
     (fn [sandbox-id _group-id]
       (let [copy  (create-sandbox-question! 25 nil)
             query (queries.tu/card-query copy)]
         (sandbox/delete-unused-sandbox-questions!)
         (is (not (exists? copy)))
         (is (=? {:error-code "missing-question"}
                 (mt/user-http-request :crowberto :put 400 (str "mt/gtap/" sandbox-id) {:query query})))
         (is (nil? (t2/select-one-fn :card_id :model/Sandbox :id sandbox-id))))))))

(deftest sweep-keeps-a-copy-that-a-save-adopts-while-the-sweep-runs-test
  (mt/with-premium-features #{:sandboxes}
    (met/do-with-venues-sandbox!
     (fn [sandbox-id _group-id]
       (let [copy       (create-sandbox-question! 25 nil)
             candidates (atom nil)
             read-ids   (mt/original-fn #'sandbox/unused-sandbox-question-ids)
             save!      #(mt/user-http-request :crowberto :put 200 (str "mt/gtap/" sandbox-id) {:query (queries.tu/card-query copy)})]
         (testing "a copy saved between the sweep's read of its candidates and its delete is kept"
           (mt/with-dynamic-fn-redefs [sandbox/unused-sandbox-question-ids (fn [& args]
                                                                             (let [ids (apply read-ids args)]
                                                                               (reset! candidates ids)
                                                                               (save!)
                                                                               ids))]
             (sandbox/delete-unused-sandbox-questions!))
           (is (some #{copy} @candidates))
           (is (= sandbox-id (t2/select-one-fn :sandbox_id :model/Card :id copy)))))))))

(deftest sweep-statement-count-does-not-grow-with-rows-test
  (met/do-with-venues-sandbox!
   (fn [sandbox-id _group-id]
     (create-sandbox-question! 25 sandbox-id)
     (let [counted (fn [n]
                     (dotimes [_ n] (create-sandbox-question! 25 nil))
                     (events.tu/statement-count! sandbox/delete-unused-sandbox-questions!))]
       (counted 1)
       (is (= (counted 2) (counted 6)))))))
