(ns metabase-enterprise.sandbox.upgrade-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase.collections.core :as collections]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.queries.models.card.metadata :as card.metadata]
   [metabase.queries.test-util :as queries.tu]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn- missing-snippet-query
  []
  (let [query (lib/native-query (mt/metadata-provider) "SELECT * FROM CHECKINS WHERE {{snippet: gone}}")]
    (lib/with-template-tags query (mapv #(assoc % :snippet-id Integer/MAX_VALUE) (lib/template-tags query)))))

(defn- card-count []
  (t2/count :model/Card))

(defn- upgrade!
  "Runs the backfill, then binds Rasta again, since the sandboxes of the current user are cached for the binding."
  [f]
  (met/convert-sandboxes!)
  (mt/with-test-user :rasta (f)))

(deftest converted-sandbox-keeps-its-rows-test
  (mt/with-model-cleanup [:model/Card]
    (met/with-gtaps! {:old-shape? true, :gtaps {:venues {:query (queries.tu/price-venues-query 1)}}}
      (let [original-id (:card_id (met/sandbox-of &group :venues))
            _           (testing "before the upgrade the sandbox is not enforced, and its queries fail"
                          (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                                #"there is a problem with permissions configuration"
                                                (met/count-of :venues))))
            ;; running a card stamps its last use
            stored      #(dissoc (t2/select-one :model/Card :id original-id) :last_used_at)
            original    (stored)]
        (upgrade!
         (fn []
           (let [sandbox (met/sandbox-of &group :venues)
                 top     (t2/select-one :model/Card :id (:card_id sandbox))]
             (testing "the sandbox points at a copy it owns, whose source question is the original"
               (is (not= original-id (:id top)))
               (is (= (collections/sandbox-questions-collection-id) (:collection_id top)))
               (is (= (:id sandbox) (:sandbox_id top)))
               (is (= original-id (:source_question_id top)))
               (is (nil? (:upgrade_failure sandbox))))
             (testing "the original is unchanged"
               (is (= original (stored))))
             (testing "the sandboxed user gets the same rows"
               (is (= met/price-1-venues (met/count-of :venues))))
             (testing "editing the original does not change the sandboxed user's rows"
               (t2/update! :model/Card :id original-id {:dataset_query (queries.tu/price-venues-query 2)})
               (is (= met/price-2-venues (mt/with-test-user :crowberto
                                           (:row_count (qp/process-query (t2/select-one-fn :dataset_query :model/Card :id original-id))))))
               (is (= met/price-1-venues (met/count-of :venues))))
             (testing "the original can be deleted, and the sandboxed user's rows stay the same"
               (t2/delete! :model/Card :id original-id)
               (is (= met/price-1-venues (met/count-of :venues)))))))))))

(deftest second-run-changes-nothing-test
  (mt/with-model-cleanup [:model/Card]
    (met/with-gtaps! {:old-shape? true, :gtaps {:checkins {:query (missing-snippet-query)}
                                                :venues   {:query (queries.tu/price-venues-query 1)}}}
      (met/convert-sandboxes!)
      (let [sandboxes (t2/select :model/Sandbox :group_id (:id &group) {:order-by [:id]})
            cards     (card-count)]
        (met/convert-sandboxes!)
        (is (= sandboxes (t2/select :model/Sandbox :group_id (:id &group) {:order-by [:id]})))
        (is (= cards (card-count)))))))

(deftest failed-sandbox-test
  (mt/with-model-cleanup [:model/Card]
    (met/with-gtaps! {:old-shape? true, :gtaps {:checkins {:query (missing-snippet-query)}
                                                :venues   {:query (queries.tu/price-venues-query 1)}}}
      (let [original-id (:card_id (met/sandbox-of &group :checkins))]
        (testing "the failing sandbox comes first"
          (is (< (:id (met/sandbox-of &group :checkins)) (:id (met/sandbox-of &group :venues)))))
        (upgrade!
         (fn []
           (let [failed (met/sandbox-of &group :checkins)]
             (testing "the sandbox whose copy fails is failed, with its reason, and no longer reads the original"
               (is (=? {:card_id         nil
                        :upgrade_failure {:reason             :missing-snippet
                                          :message            string?
                                          :source_question_id original-id}}
                       failed)))
             (testing "one failing sandbox does not stop the others"
               (is (some? (:card_id (met/sandbox-of &group :venues))))
               (is (nil? (:upgrade_failure (met/sandbox-of &group :venues))))
               (is (= met/price-1-venues (met/count-of :venues))))
             (testing "its group's queries on the table fail with a configuration error and return no rows"
               (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                     #"there is a problem with permissions configuration"
                                     (met/count-of :checkins)))
               (is (=? {:status     "failed"
                        :error_type "bad-configuration"
                        :error      #".*there is a problem with permissions configuration.*"
                        :row_count  0
                        :data       {:rows []}}
                       (mt/user-http-request :rasta :post 400 "dataset"
                                             (let [mp (mt/metadata-provider)]
                                               (lib/query mp (lib.metadata/table mp (mt/id :checkins))))))))
             (testing "the original card can be deleted"
               (is (= 1 (t2/delete! :model/Card :id original-id)))))))))))

(deftest failure-endpoint-test
  (mt/with-model-cleanup [:model/Card]
    (met/with-gtaps! {:old-shape? true, :gtaps {:checkins {:query (missing-snippet-query)}
                                                :venues   {:query (queries.tu/price-venues-query 1)}}}
      (let [original-id (:card_id (met/sandbox-of &group :checkins))
            original    (t2/select-one :model/Card :id original-id)]
        (met/convert-sandboxes!)
        (let [failed    (met/sandbox-of &group :checkins)
              converted (met/sandbox-of &group :venues)]
          (testing "an admin gets the stored reason and the source question"
            (is (= {:reason          "missing-snippet"
                    :message         (get-in failed [:upgrade_failure :message])
                    :tag_name        "snippet: gone"
                    :snippet_id      Integer/MAX_VALUE
                    :source_question {:id original-id, :name (:name original)}}
                   (mt/user-http-request :crowberto :get 200 (format "mt/gtap/%d/failure" (:id failed))))))
          (testing "a sandbox that did not fail has no failure"
            (mt/user-http-request :crowberto :get 404 (format "mt/gtap/%d/failure" (:id converted))))
          (testing "the source question is null once deleted"
            (t2/delete! :model/Card :id original-id)
            (is (=? {:reason "missing-snippet", :source_question nil}
                    (mt/user-http-request :crowberto :get 200 (format "mt/gtap/%d/failure" (:id failed))))))
          (testing "a non-admin is refused"
            (mt/user-http-request :rasta :get 403 (format "mt/gtap/%d/failure" (:id failed)))))))))

(deftest sandbox-whose-card-is-on-another-database-fails-test
  (mt/with-temp [:model/Database {other-db :id} {:engine :h2 :details (:details (mt/db))}
                 :model/Card     {card-id :id}  {:database_id   other-db
                                                 :dataset_query (lib/native-query
                                                                 (lib-be/application-database-metadata-provider other-db)
                                                                 "SELECT ID, NAME FROM VENUES")}]
    (mt/with-model-cleanup [:model/Card]
      (met/with-gtaps! {:old-shape? true, :gtaps {:venues {}}}
        (let [sandbox-id (:id (met/sandbox-of &group :venues))]
          (t2/update! :model/Sandbox :id sandbox-id {:card_id card-id})
          (met/convert-sandboxes!)
          (testing "a sandbox whose card queries another database than its table's is failed, with its own reason"
            (is (=? {:card_id         nil
                     :upgrade_failure {:reason             :other-database
                                       :message            string?
                                       :source_question_id card-id}}
                    (met/sandbox-of &group :venues)))))))))

(deftest failed-sandbox-shows-no-column-it-hid-test
  (mt/with-model-cleanup [:model/Card]
    (met/with-gtaps! {:old-shape? true
                      :gtaps      {:venues {:query (let [query (lib/native-query
                                                                (mt/metadata-provider)
                                                                "SELECT ID, NAME, CATEGORY_ID FROM VENUES WHERE {{snippet: gone}}")]
                                                     (lib/with-template-tags
                                                       query
                                                       (mapv #(assoc % :snippet-id Integer/MAX_VALUE) (lib/template-tags query))))}}}
      (let [hidden   #{"LATITUDE" "LONGITUDE" "PRICE"}
            columns  (fn [url fields]
                       (set (map :name (fields (mt/user-http-request :rasta :get url)))))
            table    #(columns (format "table/%d/query_metadata" (mt/id :venues)) :fields)
            database (fn []
                       (columns (format "database/%d/metadata" (mt/id))
                                (fn [body]
                                  (some #(when (= (mt/id :venues) (:id %)) (:fields %)) (:tables body)))))]
        (testing "the sandbox's question has the columns it returned before its snippet was deleted"
          (t2/update! :model/Card :id (:card_id (met/sandbox-of &group :venues))
                      {:result_metadata (for [column [:id :name :category_id]]
                                          (select-keys (t2/select-one :model/Field :id (mt/id :venues column))
                                                       [:id :name :display_name :base_type]))}))
        (testing "control: before the upgrade the sandboxed user is shown the columns of the sandbox's question"
          (is (= #{"ID" "NAME" "CATEGORY_ID"} (table)))
          (is (= #{"ID" "NAME" "CATEGORY_ID"} (database))))
        (testing "premise: the upgrade fails the sandbox"
          (met/convert-sandboxes!)
          (is (=? {:card_id nil, :upgrade_failure {:reason :missing-snippet}} (met/sandbox-of &group :venues))))
        (testing "the sandboxed user is shown no column that the sandbox hid"
          (is (= #{} (set (filter hidden (table)))))
          (is (= #{} (set (filter hidden (database))))))))))

(deftest failed-sandbox-offers-no-metric-dimension-it-hid-test
  (mt/with-model-cleanup [:model/Card]
    (met/with-gtaps! {:old-shape? true
                      :gtaps      {:venues {:query (let [query (lib/native-query
                                                                (mt/metadata-provider)
                                                                "SELECT ID, NAME, CATEGORY_ID FROM VENUES WHERE {{snippet: gone}}")]
                                                     (lib/with-template-tags
                                                       query
                                                       (mapv #(assoc % :snippet-id Integer/MAX_VALUE) (lib/template-tags query))))}}}
      (mt/with-temp [:model/Card {metric-id :id} {:type          :metric
                                                  :dataset_query (let [mp (mt/metadata-provider)]
                                                                   (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                                       (lib/aggregate (lib/count))))}]
        (let [hidden     #{"LATITUDE" "LONGITUDE" "PRICE"}
              dimensions #(set (map :name (:dimensions (mt/user-http-request :rasta :get 200 (format "metric/%d" metric-id)))))]
          (testing "the sandbox's question has the columns it returned before its snippet was deleted"
            (t2/update! :model/Card :id (:card_id (met/sandbox-of &group :venues))
                        {:result_metadata (for [column [:id :name :category_id]]
                                            (select-keys (t2/select-one :model/Field :id (mt/id :venues column))
                                                         [:id :name :display_name :base_type]))}))
          (testing "control: before the upgrade the sandboxed user is offered the columns of the sandbox's question"
            (is (= #{"ID" "NAME" "CATEGORY_ID"} (dimensions))))
          (testing "premise: the upgrade fails the sandbox"
            (met/convert-sandboxes!)
            (is (=? {:card_id nil, :upgrade_failure {:reason :missing-snippet}} (met/sandbox-of &group :venues))))
          (testing "the sandboxed user is offered no metric dimension that the sandbox hid"
            (is (= #{} (set (filter hidden (dimensions)))))))))))

(deftest convert-card-sandboxes-never-contacts-warehouse-test
  (mt/with-model-cleanup [:model/Card]
    (let [calls (atom 0)
          orig  (mt/original-fn #'card.metadata/maybe-async-recomputed-metadata)]
      (met/with-gtaps! {:old-shape? true
                        :gtaps      {:checkins {:query (lib/native-query (mt/metadata-provider) "SELECT ID FROM CHECKINS")}
                                     :venues   {:query (lib/native-query (mt/metadata-provider) "SELECT ID, NAME FROM VENUES")}}}
        (let [checkins-card-id (:card_id (met/sandbox-of &group :checkins))
              venues-card-id   (:card_id (met/sandbox-of &group :venues))]
          (t2/update! :model/Card :id checkins-card-id
                      {:result_metadata [{:name "ID", :display_name "ID", :base_type :type/Integer}]})
          (t2/update! :model/Card :id venues-card-id {:result_metadata nil})
          (is (some? (t2/select-one-fn :result_metadata :model/Card :id checkins-card-id))
              "premise: control card has stored result_metadata")
          (is (nil? (t2/select-one-fn :result_metadata :model/Card :id venues-card-id))
              "premise: target card has nil result_metadata")
          (mt/with-dynamic-fn-redefs [card.metadata/maybe-async-recomputed-metadata
                                      (fn [& args]
                                        (swap! calls inc)
                                        (apply orig args))]
            (met/convert-sandboxes!))
          (is (not= venues-card-id (:card_id (met/sandbox-of &group :venues)))
              "premise: venues sandbox was converted")
          (is (= 0 @calls)
              "convert-card-sandboxes! must not contact the warehouse for native cards without result_metadata"))))))
