(ns metabase-enterprise.audit-app.api.collection-test
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase-enterprise.audit-app.audit-test :as audit-test]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.test :as mt]
   [metabase.test.data.users :as test.users]
   [metabase.util :as u]
   [metabase.util.match :as match]
   [toucan2.core :as t2]))

(deftest list-collections-instance-analytics-test
  (mt/with-premium-features #{:audit-app}
    (audit-test/with-audit-db-restoration!
      (mt/with-temp [:model/Collection _ {:name "Zippy"}]
        (testing "Instance Analytics Collection should be the last collection."
          (testing "GET /api/collection"
            (is (= "instance-analytics"
                   (->> (mt/user-http-request :crowberto :get 200 "collection")
                        last
                        :type))))
          (testing "GET /api/collection/test"
            (is (= "instance-analytics"
                   (->> (mt/user-http-request :crowberto :get 200 "collection/tree")
                        last
                        :type))))))))
  (mt/with-premium-features #{}
    (audit-test/with-audit-db-restoration!
      (mt/with-temp [:model/Collection _ {:name "Zippy"}]
        (testing "Instance Analytics Collection should not show up when audit-app isn't enabled."
          (testing "GET /api/collection"
            (is (nil?
                 (->> (mt/user-http-request :crowberto :get 200 "collection")
                      last
                      :type))))
          (testing "GET /api/collection/test"
            (is (= collection/trash-collection-type
                   (->> (mt/user-http-request :crowberto :get 200 "collection/tree")
                        last
                        :type)))))))))

(defn instance-analytics-collection-names
  "Gather instance-analytic type collections and their children (who may or may-not have type=instance-analytics)."
  []
  (if-not config/ee-available?
    #{}
    (let [colls (->> (t2/select :model/Collection :archived false)
                     (sort-by (fn [{coll-type :type coll-name :name coll-id :id}]
                                [coll-type ((fnil u/lower-case-en "") coll-name) coll-id]))
                     (mapv #(select-keys % [:id :name :location :type])))

          id->coll (m/index-by :id colls)
          collection-tree (collection/collections->tree {} colls)]
      (->> (loop [[tree & coll-tree] collection-tree
                  ia-ids #{}]
             (cond (not tree) ia-ids
                   (= "instance-analytics" (:type tree)) (recur coll-tree (into ia-ids (match/match-all tree {:id id} id)))
                   ;; TODO: put my children onto the end of the coll-tree, then recur like normal
                   :else (recur (concat coll-tree (:children tree)) ia-ids)))
           (mapv (comp :name id->coll))))))

(deftest list-collections-visible-collections-test
  (testing "GET /api/collection"
    (testing "You should only see your collection and public collections"
      ;; Set audit-app feature so that we can assert that audit collections are also visible when running EE
      (mt/with-premium-features #{:audit-app}
        (audit-test/with-audit-db-restoration!
          (let [admin-user-id  (u/the-id (test.users/fetch-user :crowberto))
                crowberto-root (t2/select-one :model/Collection :personal_owner_id admin-user-id)]
            (mt/with-model-cleanup [:model/Collection]
              (let [[collection {collection-id :id}] (collection/create-collections! [{:name (mt/random-name)}
                                                                                      {:name "Collection with Items"}])]
                (collection/create-collections! [{:name            "subcollection"
                                                  :location        (format "/%d/" collection-id)
                                                  :authority_level "official"}])
                (mt/with-temp [:model/Collection _ {:name     "Crowberto's Child Collection"
                                                    :location (collection/location-path crowberto-root)}]
                  (let [public-collection-names  #{"Our analytics"
                                                   (:name collection)
                                                   "Collection with Items"
                                                   "subcollection"}
                        luckys                   (set (map :name (mt/user-http-request :lucky :get 200 "collection")))
                        crowbertos               (set (map :name (mt/user-http-request :crowberto :get 200 "collection")))
                        crowbertos-with-excludes (set (map :name (mt/user-http-request :crowberto :get 200 "collection" :exclude-other-user-collections true)))]
                    (is (= (into #{}
                                 (concat (instance-analytics-collection-names)
                                         public-collection-names
                                         (t2/select-fn-set :name :model/Collection {:where [:and
                                                                                            [:= :type nil]
                                                                                            [:= :archived false]
                                                                                            [:or [:= :namespace nil] [:not= :namespace "sandbox-questions"]]]})))
                           crowbertos))
                    (is (= (into #{"Crowberto Corv's Personal Collection" "Crowberto's Child Collection"}
                                 (concat (instance-analytics-collection-names) public-collection-names))
                           crowbertos-with-excludes))
                    (is (true? (contains? crowbertos "Lucky Pigeon's Personal Collection")))
                    (is (false? (contains? crowbertos-with-excludes "Lucky Pigeon's Personal Collection")))
                    (is (= (conj public-collection-names (:name collection) "Lucky Pigeon's Personal Collection")
                           luckys))
                    (is (false? (contains? luckys "Crowberto Corv's Personal Collection")))))))))))))

(deftest v-content-omits-sandbox-questions-test
  (testing "The Usage analytics view v_content lists neither sandbox questions nor the Collection of sandbox questions"
    (mt/with-temp [:model/Card {ordinary-id :id} {}]
      (let [sandbox-questions-coll-id (collection/sandbox-questions-collection-id)]
        (mt/with-temp [:model/Card {sandbox-question-id :id} {:collection_id sandbox-questions-coll-id}]
          (let [v-content-ids (fn [entity-type]
                                (set (map :entity_id (t2/query {:select [:entity_id]
                                                                :from   [:v_content]
                                                                :where  [:= :entity_type entity-type]}))))
                question-ids  (v-content-ids "question")]
            (testing "an ordinary card is listed"
              (is (contains? question-ids ordinary-id)))
            (testing "a sandbox question is not listed"
              (is (not (contains? question-ids sandbox-question-id))))
            (testing "the Collection of sandbox questions is not listed"
              (is (some? sandbox-questions-coll-id))
              (is (not (contains? (v-content-ids "collection") sandbox-questions-coll-id))))))))))
