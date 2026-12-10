(ns metabase-enterprise.sandbox.db-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.db :as sandbox.db]
   [metabase.collections.core :as collections]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest partitioned-reads-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                 :model/Card             {card-a :id}   {}
                 :model/Card             {card-b :id}   {}
                 :model/Sandbox          {sandbox-a :id} {:group_id group-id :table_id (mt/id :venues) :card_id card-a}
                 :model/Sandbox          {sandbox-b :id} {:group_id group-id :table_id (mt/id :users) :card_id card-a}
                 :model/Sandbox          {sandbox-c :id} {:group_id group-id :table_id (mt/id :checkins) :card_id card-b}]
    (let [table-ids (map mt/id [:venues :users :checkins :categories :orders])
          reads     (fn []
                      {:by-card   (update-vals (sandbox.db/sandboxes-using-cards [card-a card-b Integer/MAX_VALUE])
                                               #(set (map :id %)))
                       :by-id     (update-vals (sandbox.db/sandboxes-by-ids [sandbox-a sandbox-b sandbox-c]) :table_id)
                       :databases (sandbox.db/table-database-ids table-ids)})
          single    (reads)]
      (is (= {card-a #{sandbox-a sandbox-b} card-b #{sandbox-c}} (:by-card single)))
      (is (= 3 (count (:by-id single))))
      (is (= 5 (count (:databases single))))
      (is (= single (mt/with-partition-size 2 (reads)))))))

(deftest sandbox-question-reads-over-partitions-match-whole-reads-test
  (let [collection-id (collections/sandbox-questions-collection-id)]
    (mt/with-temp [:model/PermissionsGroup {group-1 :id}   {}
                   :model/PermissionsGroup {group-2 :id}   {}
                   :model/PermissionsGroup {group-3 :id}   {}
                   :model/Sandbox          {sandbox-a :id} {:group_id group-1 :table_id (mt/id :venues)}
                   :model/Sandbox          {sandbox-b :id} {:group_id group-2 :table_id (mt/id :venues)}
                   :model/Sandbox          {sandbox-c :id} {:group_id group-3 :table_id (mt/id :venues)}
                   :model/Card             {ordinary-1 :id} {}
                   :model/Card             {ordinary-2 :id} {}
                   :model/Card             {ordinary-3 :id} {}
                   :model/Card             {owned-a-1 :id} {:collection_id      collection-id
                                                            :sandbox_id         sandbox-a
                                                            :source_question_id ordinary-1}
                   :model/Card             {owned-a-2 :id} {:collection_id      collection-id
                                                            :sandbox_id         sandbox-a
                                                            :source_question_id ordinary-2}
                   :model/Card             {owned-a-3 :id} {:collection_id collection-id :sandbox_id sandbox-a}
                   :model/Card             {owned-b :id}   {:collection_id collection-id :sandbox_id sandbox-b}
                   :model/Card             {owned-c :id}   {:collection_id collection-id :sandbox_id sandbox-c}]
      (let [sandbox-ids [sandbox-a sandbox-b sandbox-c]
            card-ids    [ordinary-1 ordinary-2 ordinary-3 owned-a-1 owned-a-2 owned-a-3 owned-b owned-c]
            reads       {:sandbox-question-ids               #(set (sandbox.db/sandbox-question-ids sandbox-ids))
                         :owned-sandbox-question-ids         #(sandbox.db/owned-sandbox-question-ids
                                                               sandbox-a collection-id card-ids)
                         :sandbox-questions-of-sandboxes     #(mapv :id (sandbox.db/sandbox-questions-of-sandboxes
                                                                         sandbox-ids))
                         :card-rows-by-ids                   #(update-vals (sandbox.db/card-rows-by-ids card-ids)
                                                                           :sandbox_id)
                         :sandbox-ids-of-groups              #(set (sandbox.db/sandbox-ids-of-groups
                                                                    [group-1 group-2 group-3]))
                         :sandbox-ids-of-databases           #(set (sandbox.db/sandbox-ids-of-databases
                                                                    [(mt/id) Integer/MAX_VALUE (dec Integer/MAX_VALUE)]))
                         :default-worktree-card-database-ids #(sandbox.db/default-worktree-card-database-ids card-ids)
                         :card-origins                       #(sandbox.db/card-origins card-ids)
                         :lock-unowned-card-ids              #(t2/with-transaction [_conn]
                                                                (set (sandbox.db/lock-unowned-card-ids card-ids)))}]
        (doseq [[read-name read-fn] reads]
          (testing read-name
            (let [whole (read-fn)]
              (is (seq whole))
              (is (= whole (mt/with-partition-size 2
                             (read-fn)))))))
        (testing "premise: the reads span more than one partition of 2"
          (is (= #{owned-a-1 owned-a-2 owned-a-3}
                 (sandbox.db/owned-sandbox-question-ids sandbox-a collection-id card-ids)))
          (is (= #{ordinary-1 ordinary-2 ordinary-3}
                 (t2/with-transaction [_conn]
                   (set (sandbox.db/lock-unowned-card-ids card-ids))))))))))
