(ns metabase-enterprise.sandbox.downgrade-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.downgrade :as sandbox.downgrade]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase.collections.core :as collections]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.queries.core :as queries]
   [metabase.queries.models.card :as card]
   [metabase.queries.test-util :as queries.tu]
   [metabase.request.core :as request]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn- checkins-query []
  (let [mp (mt/metadata-provider)]
    (lib/limit (lib/query mp (lib.metadata/table mp (mt/id :checkins))) 10)))

(defn- downgrade! []
  (request/with-current-user nil
    (sandbox.downgrade/downgrade-sandboxes!)))

(defn- sandbox-question-count []
  (t2/count :model/Card :collection_id (collections/sandbox-questions-collection-id)))

(defn- view-data [group table-kw]
  (get (perms/table-permissions-for-groups #{(:id group)} :perms/view-data {(mt/id table-kw) (mt/id)})
       (mt/id table-kw)))

(deftest unchanged-sandbox-goes-back-to-its-source-question-test
  (mt/with-model-cleanup [:model/Card]
    (met/with-gtaps! {:old-shape? true, :gtaps {:venues {:query (queries.tu/price-venues-query 1)}}}
      (let [original-id (:card_id (met/sandbox-of &group :venues))]
        (met/convert-sandboxes!)
        (is (not= original-id (:card_id (met/sandbox-of &group :venues))))
        (testing "nothing is listed to be blocked"
          (is (= [] (sandbox.downgrade/sandboxes-to-block))))
        (downgrade!)
        (testing "the sandbox reads its source question again, and no sandbox question remains"
          (is (=? {:card_id original-id, :upgrade_failure nil} (met/sandbox-of &group :venues)))
          (is (zero? (sandbox-question-count))))
        (testing "the group keeps its access; this version does not enforce a sandbox over an ordinary question, so
                 the queries fail here until the older version runs"
          (is (= :unrestricted (view-data &group :venues)))
          (mt/with-test-user :rasta
            (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                  #"there is a problem with permissions configuration"
                                  (met/count-of :venues)))))))))

(defn- blocked? [group table-kw]
  (and (nil? (met/sandbox-of group table-kw))
       (= :blocked (view-data group table-kw))))

(deftest differing-sandboxes-are-blocked-test
  (mt/with-model-cleanup [:model/Card]
    (met/with-gtaps! {:old-shape? true, :gtaps {:venues     {:query (queries.tu/price-venues-query 1)}
                                                :checkins   {:query (checkins-query)}
                                                :users      {:query (let [mp (mt/metadata-provider)]
                                                                      (lib/query mp (lib.metadata/table mp (mt/id :users))))}
                                                :categories {:query (let [mp (mt/metadata-provider)]
                                                                      (lib/query mp (lib.metadata/table mp (mt/id :categories))))}
                                                :reviews    {:remappings {"user" [:dimension [:field (mt/id :reviews :id) nil]]}}}}
      (let [original (fn [table-kw] (:card_id (met/sandbox-of &group table-kw)))
            venues   (original :venues)
            checkins (original :checkins)
            users    (original :users)]
        (met/convert-sandboxes!)
        (testing "a source question that changed since the copy"
          (card/update-cards! [{:id venues, :dataset_query (queries.tu/price-venues-query 2)}] nil))
        (testing "a top sandbox question an admin edited"
          (card/update-cards! [{:id            (:card_id (met/sandbox-of &group :checkins))
                                :dataset_query (lib/limit (checkins-query) 5)}]
                              {:writer :sandbox}))
        (testing "a deleted source question"
          (t2/delete! :model/Card :id users))
        (testing "a failed sandbox"
          (t2/update! :model/Sandbox :id (:id (met/sandbox-of &group :categories))
                      {:card_id         nil
                       :upgrade_failure {:reason :unexpected-error, :message "Boom", :source_question_id checkins}}))
        (let [listed (sandbox.downgrade/sandboxes-to-block)]
          (testing "the list names each sandbox that will be blocked, with its reason"
            (is (= #{[(mt/id :venues) :changed]
                     [(mt/id :checkins) :changed]
                     [(mt/id :users) :missing-question]
                     [(mt/id :categories) :upgrade-failed]}
                   (set (map (juxt :table_id :reason) listed))))
            (is (every? #(= (:id &group) (:group_id %)) listed)))
          (downgrade!)
          (testing "the downgrade blocks exactly the listed sandboxes"
            (is (= (set (map :table_id listed))
                   (into #{}
                         (keep #(when (blocked? &group %) (mt/id %)))
                         [:venues :checkins :users :categories :reviews]))))
          (testing "an attribute-only sandbox is left as it is"
            (is (=? {:card_id nil} (met/sandbox-of &group :reviews))))
          (testing "no sandbox question remains"
            (is (zero? (sandbox-question-count))))
          (testing "the group's queries on a blocked table are refused"
            (mt/with-test-user :rasta
              (is (thrown? clojure.lang.ExceptionInfo (met/count-of :venues))))))))))

(deftest mismatched-columns-block-one-sandbox-test
  (mt/with-model-cleanup [:model/Card]
    (met/with-gtaps! {:old-shape? true, :gtaps {:venues   {:query (queries.tu/price-venues-query 1)}
                                                :checkins {:query (checkins-query)}}}
      (let [venues (:card_id (met/sandbox-of &group :venues))]
        (met/convert-sandboxes!)
        (testing "a source question whose columns stopped matching the table, with its query unchanged"
          (t2/update! :model/Card :id venues
                      {:result_metadata (mapv #(cond-> % (= "PRICE" (:name %)) (assoc :base_type :type/Text))
                                              (t2/select-one-fn :result_metadata :model/Card :id venues))}))
        (is (= [[(mt/id :venues) :column-types-mismatch]]
               (map (juxt :table_id :reason) (sandbox.downgrade/sandboxes-to-block))))
        (downgrade!)
        (testing "that sandbox is blocked, and the downgrade goes on for the others"
          (is (blocked? &group :venues))
          (is (some? (met/sandbox-of &group :checkins)))
          (is (zero? (sandbox-question-count))))))))

(deftest archived-source-question-blocks-its-sandbox-test
  (mt/with-model-cleanup [:model/Card]
    (met/with-gtaps! {:old-shape? true, :gtaps {:venues   {:query (queries.tu/price-venues-query 1)}
                                                :checkins {:query (checkins-query)}}}
      (let [venues (:card_id (met/sandbox-of &group :venues))]
        (met/convert-sandboxes!)
        (testing "a source question that is archived, with its query unchanged"
          (t2/update! :model/Card :id venues {:archived true}))
        (is (= [[(mt/id :venues) :archived-question]]
               (map (juxt :table_id :reason) (sandbox.downgrade/sandboxes-to-block))))
        (downgrade!)
        (testing "that sandbox is removed and its table blocked, and the other reads its source question again"
          (is (blocked? &group :venues))
          (is (nil? (met/sandbox-of &group :venues)))
          (is (zero? (sandbox-question-count)))
          (is (t2/exists? :model/Card :id (:card_id (met/sandbox-of &group :checkins)))))))))

(deftest sandboxes-to-block-endpoint-test
  (mt/with-model-cleanup [:model/Card]
    (met/with-gtaps! {:old-shape? true, :gtaps {:venues   {:query (queries.tu/price-venues-query 1)}
                                                :checkins {:query (checkins-query)}}}
      (met/convert-sandboxes!)
      (card/update-cards! [{:id (:card_id (met/sandbox-of &group :venues)), :dataset_query (queries.tu/price-venues-query 2)}]
                          {:writer :sandbox})
      (testing "an admin lists the sandboxes the downgrade will block"
        (is (= [{:id       (:id (met/sandbox-of &group :venues))
                 :group_id (:id &group)
                 :table_id (mt/id :venues)
                 :reason   "changed"}]
               (mt/user-http-request :crowberto :get 200 "mt/gtap/downgrade"))))
      (testing "a non-admin is refused"
        (mt/user-http-request :rasta :get 403 "mt/gtap/downgrade"))
      (testing "the downgrade blocks the listed sandbox and restores the other"
        (downgrade!)
        (is (blocked? &group :venues))
        (is (some? (met/sandbox-of &group :checkins)))))))

(deftest unused-copies-are-deleted-test
  (mt/with-model-cleanup [:model/Card]
    (met/with-gtaps! {:old-shape? true, :gtaps {:venues {:query (queries.tu/price-venues-query 1)}}}
      (met/convert-sandboxes!)
      (let [original (:source_question_id (t2/select-one :model/Card :id (:card_id (met/sandbox-of &group :venues))))]
        (queries/copy-questions! [original] nil)
        (is (= 2 (sandbox-question-count)))
        (downgrade!)
        (is (zero? (sandbox-question-count)))
        (is (= original (:card_id (met/sandbox-of &group :venues))))))))

(deftest sandbox-whose-column-check-fails-is-blocked-test
  (testing "a sandbox whose column check throws is blocked alone, and the others go back to their source question"
    (mt/with-model-cleanup [:model/Card]
      (met/with-gtaps! {:old-shape? true, :gtaps {:venues   {:query (queries.tu/price-venues-query 1)}
                                                  :checkins {:query (checkins-query)}}}
        (let [checkins-card-id (:card_id (met/sandbox-of &group :checkins))
              original         (mt/original-fn #'sandbox/table-field-names->cols)]
          (met/convert-sandboxes!)
          (mt/with-dynamic-fn-redefs [sandbox/table-field-names->cols
                                      (fn [database-id table-id]
                                        (if (= table-id (mt/id :venues))
                                          (throw (ex-info "No driver" {}))
                                          (original database-id table-id)))]
            (is (=? [{:table_id (mt/id :venues), :reason :unexpected-error}]
                    (sandbox.downgrade/sandboxes-to-block)))
            (downgrade!))
          (is (blocked? &group :venues))
          (is (=? {:card_id checkins-card-id} (met/sandbox-of &group :checkins))))))))
