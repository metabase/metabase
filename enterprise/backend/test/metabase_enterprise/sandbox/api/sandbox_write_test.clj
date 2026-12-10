(ns metabase-enterprise.sandbox.api.sandbox-write-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.sandbox.downgrade :as sandbox.downgrade]
   [metabase-enterprise.sandbox.models.params.field-values :as sandbox.field-values]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase.app-db.core :as mdb]
   [metabase.collections.core :as collections]
   [metabase.events.test-util :as events.tu]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.queries.core :as queries]
   [metabase.queries.models.card :as card]
   [metabase.queries.models.card.metadata :as card.metadata]
   [metabase.queries.test-util :as queries.tu]
   [metabase.query-processor :as qp]
   [metabase.revisions.test-util :as revisions.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent CountDownLatch TimeUnit)))

(set! *warn-on-reflection* true)

(defn- copy!
  ([card-ids]
   (copy! card-ids nil))
  ([card-ids snapshot-ids]
   (mt/user-http-request :crowberto :post 200 "mt/gtap/copy" (cond-> {:card_ids card-ids}
                                                               snapshot-ids (assoc :snapshot_ids snapshot-ids)))))

(defn- put-gtap!
  ([sandbox-id body]
   (put-gtap! sandbox-id body 200))
  ([sandbox-id body status]
   (mt/user-http-request :crowberto :put status (str "mt/gtap/" sandbox-id) body)))

(defn- put-graph!
  ([sandbox-id body]
   (put-graph! sandbox-id body 200))
  ([sandbox-id body status]
   (let [response (mt/user-http-request :crowberto :put status "permissions/graph"
                                        {:groups    {}
                                         :revision  (perms/latest-permissions-revision-id)
                                         :sandboxes [(cond-> body sandbox-id (assoc :id sandbox-id))]})]
     (if (= 200 status)
       (first (:sandboxes response))
       response))))

(def ^:private writers
  {"PUT /api/mt/gtap/:id"       put-gtap!
   "PUT /api/permissions/graph" put-graph!})

(defn- stored [sandbox-id]
  (t2/select-one :model/Sandbox :id sandbox-id))

(deftest copy-from-question-test
  (doseq [[label write!] writers]
    (testing label
      (met/do-with-venues-sandbox!
       (fn [sandbox-id _group-id]
         (let [x                    (met/create-question! (queries.tu/price-venues-query 1))
               {[copy] :questions
                copy-ids :copy_ids} (copy! [x])]
           (testing "the copy action returns a sandbox question that no sandbox uses"
             (is (= {:name (t2/select-one-fn :name :model/Card :id x) :source_question_id x}
                    (select-keys copy [:name :source_question_id])))
             (is (= {x (:id copy)} copy-ids))
             (is (= {:collection_id (collections/sandbox-questions-collection-id) :sandbox_id nil}
                    (t2/select-one [:model/Card :collection_id :sandbox_id] :id (:id copy)))))
           (testing "nothing enforced changes until the write"
             (is (= 100 (met/venue-count))))
           (let [saved (write! sandbox-id {:query (:query copy) :source_question_id x})
                 top   (:card_id saved)]
             (testing "the write saves the query in a new top sandbox question that records X as its source"
               (is (pos-int? top))
               (is (not= (:id copy) top))
               (is (= [{:id top :source_question_id x}]
                      (map #(select-keys % [:id :source_question_id]) (:questions saved))))
               (is (= {:collection_id      (collections/sandbox-questions-collection-id)
                       :sandbox_id         sandbox-id
                       :source_question_id x}
                      (t2/select-one [:model/Card :collection_id :sandbox_id :source_question_id] :id top))))
             (is (= met/price-1-venues (met/venue-count)))
             (testing "editing, archiving and deleting the source question leaves the sandboxed user's rows alone"
               (mt/user-http-request :rasta :put 200 (str "card/" x) {:dataset_query (queries.tu/price-venues-query 2)})
               (is (= met/price-1-venues (met/venue-count)))
               (mt/user-http-request :rasta :put 200 (str "card/" x) {:archived true})
               (is (= met/price-1-venues (met/venue-count)))
               (mt/user-http-request :crowberto :delete 204 (str "card/" x))
               (is (= met/price-1-venues (met/venue-count)))))))))))

(deftest copy-from-question-on-new-sandbox-test
  (met/do-with-venues-sandbox!
   (fn [old-sandbox-id group-id]
     (mt/user-http-request :crowberto :delete 204 (str "mt/gtap/" old-sandbox-id))
     (let [x       (met/create-question! (queries.tu/price-venues-query 1))
           copy    (first (:questions (copy! [x])))
           created (mt/user-http-request :crowberto :post 200 "mt/gtap"
                                         {:group_id           group-id
                                          :table_id           (mt/id :venues)
                                          :query              (:query copy)
                                          :source_question_id x})]
       (is (= x (:source_question_id (t2/select-one :model/Card :id (:card_id created)))))
       (is (= #{(:card_id created)} (met/sandbox-question-ids (:id created))))
       (is (= met/price-1-venues (met/venue-count)))))))

(deftest copy-from-question-keeps-its-type-test
  (doseq [[label write!] writers]
    (testing label
      (met/do-with-venues-sandbox!
       (fn [sandbox-id _group-id]
         (let [model (:id (mt/user-http-request :crowberto :post 200 "card"
                                                {:name                   (mt/random-name)
                                                 :type                   "model"
                                                 :display                :table
                                                 :visualization_settings {}
                                                 :dataset_query          (queries.tu/price-venues-query 1)}))
               copy  (first (:questions (copy! [model])))
               saved (write! sandbox-id {:query (:query copy) :source_question_id model})]
           (testing "the top sandbox question takes the type of the question it was copied from"
             (is (= "model" (:type (first (:questions saved)))))
             (is (= met/price-1-venues (met/venue-count))))
           (testing "so that it equals a copy of that question taken now, and a downgrade would not block the sandbox"
             (is (= {:changed #{}, :added #{}, :dropped #{}}
                    (get (queries/fresh-copy-differences [(:card_id saved)]) (:card_id saved))))
             (is (not-any? #(= sandbox-id (:id %)) (sandbox.downgrade/sandboxes-to-block))))
           (testing "a query written without a source question is a plain question again"
             (is (= "question" (-> (write! sandbox-id {:query (queries.tu/price-venues-query 2) :source_question_id nil})
                                   :questions first :type))))))))))

(deftest metric-reference-test
  (met/do-with-venues-sandbox!
   (fn [sandbox-id _group-id]
     (let [mp           (mt/metadata-provider)
           price        (lib.metadata/field mp (mt/id :venues :price))
           metric       (:id (mt/user-http-request :crowberto :post 200 "card"
                                                   {:name                   (mt/random-name)
                                                    :type                   "metric"
                                                    :display                :scalar
                                                    :visualization_settings {}
                                                    :dataset_query          (lib/aggregate (queries.tu/venues-query) (lib/count))}))
           by-price     (met/create-question! (-> (queries.tu/venues-query)
                                                  (lib/aggregate (lib.metadata/metric (mt/metadata-provider) metric))
                                                  (lib/breakout price)))
           question     (met/create-question! (let [query (queries.tu/card-query by-price)]
                                                (lib/filter query (lib/> (first (filter #(= "count" (:name %))
                                                                                        (lib/filterable-columns query)))
                                                                         20))))
           {[copy] :questions
            copy-ids :copy_ids} (copy! [question])
           prices       (fn []
                          (mt/with-test-user :rasta
                            (mt/formatted-rows [int] (qp/process-query (lib/order-by (queries.tu/venues-query) price)))))]
       (put-gtap! sandbox-id {:query (:query copy) :source_question_id question})
       (testing "the metric is copied with the questions, and the sandbox reads the copy"
         (is (= "metric" (t2/select-one-fn (comp name :type) :model/Card :id (copy-ids metric))))
         (is (contains? (met/sandbox-question-ids sandbox-id) (copy-ids metric))))
       (testing "the sandboxed user gets rows through the metric reference: the prices of more than 20 venues"
         (is (= [[1] [2]] (prices))))
       (testing "a non-admin's edit of the metric leaves the sandboxed user's rows alone"
         (mt/user-http-request :rasta :put 200 (str "card/" metric)
                               {:dataset_query (lib/aggregate (queries.tu/price-venues-query 1) (lib/count))})
         (testing "control: the question that reads the metric live changed"
           (is (= [[1 met/price-1-venues]]
                  (mt/formatted-rows [int int]
                                     (mt/user-http-request :crowberto :post 202 (format "card/%d/query" question))))))
         (is (= [[1] [2]] (prices))))))))

(deftest new-sandbox-reads-copy-test
  (doseq [[label create!] {"POST /api/mt/gtap"          #(mt/user-http-request :crowberto :post 200 "mt/gtap" %)
                           "PUT /api/permissions/graph" #(put-graph! nil %)}]
    (testing label
      (met/do-with-venues-sandbox!
       (fn [old-sandbox-id group-id]
         (mt/user-http-request :crowberto :delete 204 (str "mt/gtap/" old-sandbox-id))
         (let [x       (met/create-question! (queries.tu/price-venues-query 1))
               copy    (first (:questions (copy! [x])))
               created (create! {:group_id group-id
                                 :table_id (mt/id :venues)
                                 :query    (queries.tu/card-query (:id copy))})]
           (is (= #{(:card_id created) (:id copy)} (met/sandbox-question-ids (:id created))))
           (is (= met/price-1-venues (met/venue-count)))))))))

(deftest write-without-query-leaves-sandbox-questions-test
  (doseq [[label write!] writers]
    (testing label
      (met/do-with-venues-sandbox!
       (fn [sandbox-id _group-id]
         (let [x         (met/create-question! (queries.tu/price-venues-query 1))
               copy      (first (:questions (copy! [x])))
               top       (:card_id (write! sandbox-id {:query (queries.tu/card-query (:id copy))}))
               questions (met/sandbox-question-ids sandbox-id)]
           (is (= #{top (:id copy)} questions))
           (testing "a write of the attribute remappings alone leaves the sandbox questions alone"
             (write! sandbox-id {:attribute_remappings {"cat" ["dimension" ["field" (mt/id :venues :category_id) nil]]}})
             (is (=? {"cat" [:dimension [:field (mt/id :venues :category_id) nil]]}
                     (:attribute_remappings (stored sandbox-id))))
             (is (= top (:card_id (stored sandbox-id))))
             (is (= questions (met/sandbox-question-ids sandbox-id))))
           (testing "a write with a card_id of null is a write without one"
             (write! sandbox-id {:card_id nil :attribute_remappings nil})
             (is (= top (:card_id (stored sandbox-id))))
             (is (= questions (met/sandbox-question-ids sandbox-id)))
             (is (= met/price-1-venues (met/venue-count))))
           (testing "a write that changes the query keeps the top sandbox question"
             (let [copy2 (first (:questions (copy! [(met/create-question! (queries.tu/price-venues-query 2))])))]
               (write! sandbox-id {:query (queries.tu/card-query (:id copy2))})
               (is (= top (:card_id (stored sandbox-id))))
               (testing "the copy the query no longer reaches is deleted, the one it reaches is the sandbox's"
                 (is (= #{top (:id copy2)} (met/sandbox-question-ids sandbox-id)))
                 (is (not (t2/exists? :model/Card :id (:id copy)))))
               (is (= met/price-2-venues (met/venue-count)))))
           (testing "an explicit null query makes the sandbox attribute-only and deletes its sandbox questions"
             (write! sandbox-id {:query nil})
             (is (nil? (:card_id (stored sandbox-id))))
             (is (= #{} (met/sandbox-question-ids sandbox-id)))
             (is (not (t2/exists? :model/Card :id top)))
             (is (= 100 (met/venue-count))))))))))

(deftest fingerprint-test
  (mt/with-premium-features #{:sandboxes}
    (mt/with-model-cleanup [:model/Sandbox :model/Card :model/PermissionsGroup]
      (let [group-id    (t2/insert-returning-pk! :model/PermissionsGroup {:name (mt/random-name)})
            _           (t2/insert! :model/PermissionsGroupMembership {:group_id group-id :user_id (mt/user->id :rasta)})
            sandbox-id  (t2/insert-returning-pk! :model/Sandbox {:group_id group-id :table_id (mt/id :venues)})
            fingerprint (fn []
                          (mt/with-test-user :rasta
                            (#'sandbox.field-values/field->sandbox-attributes-for-current-user
                             {:table_id (mt/id :venues)})))
            copy-of!    (fn [price] (first (:questions (copy! [(met/create-question! (queries.tu/price-venues-query price))]))))]
        (doseq [[label write!] writers]
          (testing label
            (write! sandbox-id {:query (queries.tu/card-query (:id (copy-of! 1)))
                                :attribute_remappings {"cat" ["dimension" ["field" (mt/id :venues :category_id) nil]]}})
            (met/backdate-top-question! sandbox-id)
            (let [before (fingerprint)]
              (testing "a save of the attribute remappings alone leaves the fingerprint alone"
                (write! sandbox-id {:attribute_remappings {"cat" ["dimension" ["field" (mt/id :venues :name) nil]]}})
                (is (= before (fingerprint))))
              (testing "a save that changes the query changes it, through the top sandbox question's updated_at"
                (write! sandbox-id {:query (queries.tu/card-query (:id (copy-of! 2)))})
                (let [after (fingerprint)]
                  (is (= (first before) (first after)))
                  (is (not= (second before) (second after))))))))))))

(deftest card-id-is-refused-test
  (doseq [[label write!] writers]
    (testing label
      (met/do-with-venues-sandbox!
       (fn [sandbox-id _group-id]
         (let [x (met/create-question! (queries.tu/price-venues-query 1))]
           (is (=? {:message #"(?s).*no longer takes card_id.*query.*POST /api/mt/gtap/copy.*"}
                   (write! sandbox-id {:card_id x} 400)))
           (is (nil? (:card_id (stored sandbox-id))))
           (is (= 100 (met/venue-count)))))))
    (testing "POST /api/mt/gtap"
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
        (mt/with-premium-features #{:sandboxes}
          (mt/with-model-cleanup [:model/Sandbox]
            (is (=? {:message #"(?s).*no longer takes card_id.*"}
                    (mt/user-http-request :crowberto :post 400 "mt/gtap" {:group_id group-id
                                                                          :table_id (mt/id :venues)
                                                                          :card_id  1})))
            (is (not (t2/exists? :model/Sandbox :group_id group-id)))))))))

(defn- text-price-query
  []
  (let [mp    (mt/metadata-provider)
        query (-> (lib/query mp (lib.metadata/table mp (mt/id :categories)))
                  (lib/expression "PRICE" (lib/concat "a" "b")))]
    (lib/with-fields query [(lib/expression-ref query "PRICE")])))

(deftest refused-writes-change-nothing-test
  (doseq [[label write!] writers]
    (testing label
      (mt/with-model-cleanup [:model/Card]
        (met/with-gtaps! {:gtaps {:venues {} :checkins {}}}
          (let [sandbox-id   (:id (met/sandbox-of &group))
                other-id     (t2/select-one-pk :model/Sandbox :group_id (:id &group) :table_id (mt/id :checkins))
                x            (met/create-question! (queries.tu/price-venues-query 1))
                copy         (first (:questions (copy! [x])))
                saved        (write! sandbox-id {:query (queries.tu/card-query (:id copy))})
                questions    (met/sandbox-question-ids sandbox-id)
                other-copy   (first (:questions (copy! [(met/create-question! (queries.tu/venues-query))])))
                _            (write! other-id {:query (queries.tu/card-query (:id other-copy))})
                gone         (first (:questions (copy! [x])))
                gone-query   {:lib/type :mbql/query
                              :database (mt/id)
                              :stages   [{:lib/type :mbql.stage/mbql :source-card (:id gone)}]}
                _            (t2/delete! :model/Card :id (:id gone))
                unchanged?   (fn []
                               (and (= (:card_id saved) (:card_id (stored sandbox-id)))
                                    (= questions (met/sandbox-question-ids sandbox-id))
                                    (= met/price-1-venues (met/venue-count))))]
            (doseq [[case-label query reason] [["an ordinary question" (queries.tu/card-query x) "foreign-reference"]
                                               ["another sandbox's question" (queries.tu/card-query (:id other-copy)) "foreign-reference"]
                                               ["a copy that is gone" gone-query "missing-question"]
                                               ["its own top sandbox question" (queries.tu/card-query (:card_id saved)) "circular-reference"]
                                               ["incompatible columns" (text-price-query) nil]]]
              (testing case-label
                (let [response (write! sandbox-id {:query query} 400)]
                  (if reason
                    (is (=? {:error-code reason} response))
                    (is (=? {:message #"(?s).*different types than the Table.*"} response))))
                (is (unchanged?))))))))))

(deftest query-on-another-database-is-refused-test
  (mt/with-temp [:model/Database {other-db :id} {:engine :h2 :details (:details (mt/db))}]
    (doseq [[label write!] writers]
      (testing label
        (met/do-with-venues-sandbox!
         (fn [sandbox-id _group-id]
           (let [cards (t2/count :model/Card)]
             (is (=? {:error-code "other-database"}
                     (write! sandbox-id {:query (lib/native-query (lib-be/application-database-metadata-provider other-db)
                                                                  "SELECT ID, NAME FROM VENUES")}
                             400)))
             (is (nil? (:card_id (stored sandbox-id))))
             (is (= cards (t2/count :model/Card))))
           (testing "control: the same query on the database of the table is saved"
             (is (some? (:card_id (write! sandbox-id {:query (lib/native-query (mt/metadata-provider)
                                                                               "SELECT ID, NAME FROM VENUES")})))))))))))

(defn- native-question!
  "An ordinary native question of `sql`, with the result metadata of a run of it."
  [sql]
  (let [query (lib/native-query (mt/metadata-provider) sql)]
    (:id (first (card/create-cards!
                 [{:name                   (mt/random-name)
                   :display                :table
                   :visualization_settings {}
                   :creator_id             (mt/user->id :crowberto)
                   :database_id            (mt/id)
                   :dataset_query          query
                   :result_metadata        (mt/with-test-user :crowberto
                                             (-> (qp/process-query query) :data :results_metadata :columns))}])))))

(defn- stored-card-query [card-id]
  (lib/query (mt/metadata-provider) (t2/select-one-fn :dataset_query :model/Card :id card-id)))

(deftest native-copy-columns-are-checked-test
  (testing "a new native query of a sandbox that has a top sandbox question"
    (met/do-with-venues-sandbox!
     (fn [sandbox-id _group-id]
       (let [top (:card_id (put-gtap! sandbox-id {:query (lib/native-query (mt/metadata-provider)
                                                                           "SELECT ID, NAME FROM VENUES")}))]
         (testing "is checked against the stored columns of the source question it was copied from, unedited"
           (let [text-id (native-question! "SELECT CAST(ID AS VARCHAR) AS ID, NAME FROM VENUES")
                 copy    (:id (first (:questions (copy! [text-id]))))]
             (is (=? {:message #"(?s).*different types than the Table.*"}
                     (put-gtap! sandbox-id {:query (stored-card-query copy), :source_question_id text-id} 400)))
             (is (= top (:card_id (stored sandbox-id))))
             (is (= 100 (met/venue-count)))))
         (testing "control: a copy whose stored columns match is saved, and the top question takes them"
           (let [plain-id (native-question! "SELECT ID, NAME, PRICE FROM VENUES")
                 copy     (:id (first (:questions (copy! [plain-id]))))]
             (put-gtap! sandbox-id {:query (stored-card-query copy), :source_question_id plain-id})
             (is (= ["ID" "NAME" "PRICE"]
                    (map :name (t2/select-one-fn :result_metadata :model/Card :id top))))))
         (testing "is not checked when it was written or edited in the editor: its first run fails instead"
           (put-gtap! sandbox-id {:query (lib/native-query (mt/metadata-provider)
                                                           "SELECT CAST(ID AS VARCHAR) AS ID, NAME FROM VENUES")})
           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"different types than the Table"
                                 (met/venue-count)))))))))

(deftest read-returns-snapshot-tree-test
  (met/do-with-venues-sandbox!
   (fn [sandbox-id group-id]
     (let [y            (met/create-question! (queries.tu/price-venues-query 1))
           x            (met/create-question! (queries.tu/card-query y))
           {[x-copy] :questions
            copy-ids :copy_ids} (copy! [x])
           y-copy       (get copy-ids y)
           saved        (put-gtap! sandbox-id {:query (queries.tu/card-query (:id x-copy))})
           top          (:card_id saved)
           expected     [{:id top           :type "question" :source_question_id nil :question_ids [(:id x-copy)]}
                         {:id (:id x-copy)  :type "question" :source_question_id x   :question_ids [y-copy]}
                         {:id y-copy        :type "question" :source_question_id y   :question_ids []}]]
       (doseq [[label response] {"PUT /api/mt/gtap/:id" saved
                                 "GET /api/mt/gtap/:id" (mt/user-http-request :crowberto :get 200 (str "mt/gtap/" sandbox-id))
                                 "GET /api/mt/gtap"     (mt/user-http-request :crowberto :get 200 "mt/gtap"
                                                                              :group_id group-id :table_id (mt/id :venues))}]
         (testing label
           (is (=? expected (:questions response)))
           (is (every? (comp string? :copied_at) (:questions response)))
           (is (every? (comp map? :query) (:questions response)))
           (is (every? (comp string? :name) (:questions response)))))
       (is (= met/price-1-venues (met/venue-count)))))))

(deftest one-copy-of-each-original-test
  (met/do-with-venues-sandbox!
   (fn [sandbox-id _group-id]
     (let [y          (met/create-question! (queries.tu/price-venues-query 1))
           x          (met/create-question! (queries.tu/card-query y))
           {[x-copy] :questions
            copy-ids :copy_ids} (copy! [x])
           y-copy     (get copy-ids y)
           draft      (queries.tu/card-query (:id x-copy))
           saved      (put-gtap! sandbox-id {:query draft})
           top        (:card_id saved)]
       (mt/user-http-request :crowberto :put 200 (str "card/" y) {:dataset_query (queries.tu/price-venues-query 2)})
       (testing "picking a question the draft already has a copy of reuses that copy, as it is, and copies nothing"
         (is (= {:questions [] :copy_ids {y y-copy}} (copy! [y] [(:id x-copy)]))))
       (testing "a question that reads an original the draft has a copy of is copied to read that copy"
         (let [w (met/create-question! (queries.tu/card-query y))]
           (doseq [snapshot-ids [[(:id x-copy)] [(:id x-copy) y-copy]]]
             (let [{[w-copy] :questions, :keys [copy_ids]} (copy! [w] snapshot-ids)]
               (is (= {w (:id w-copy), y y-copy} copy_ids))
               (is (= [y-copy] (:question_ids w-copy)))))))
       (testing "nothing stored changes"
         (is (= #{top (:id x-copy) y-copy} (met/sandbox-question-ids sandbox-id)))
         (is (= met/price-1-venues (met/venue-count))))
       (testing "a write of a draft that reads two copies of one original is refused"
         (let [mp         (mt/metadata-provider)
               y-copy2    (get (:copy_ids (copy! [y])) y)
               two-copies (lib/join draft (lib/join-clause (lib.metadata/card mp y-copy2)
                                                           [(lib/= (lib.metadata/field mp (mt/id :venues :id))
                                                                   (lib.metadata/field mp (mt/id :venues :id)))]))]
           (is (=? {:error-code "duplicate-snapshot"} (put-gtap! sandbox-id {:query two-copies} 400)))))))))

(deftest admins-load-and-run-sandbox-questions-test
  (met/do-with-venues-sandbox!
   (fn [sandbox-id _group-id]
     (let [copy (first (:questions (copy! [(met/create-question! (queries.tu/price-venues-query 1))])))
           top  (:card_id (put-gtap! sandbox-id {:query (queries.tu/card-query (:id copy))}))]
       (doseq [card-id [top (:id copy)]]
         (testing "GET /api/card/:id"
           (is (= card-id (:id (mt/user-http-request :crowberto :get 200 (str "card/" card-id)))))
           (mt/user-http-request :rasta :get 403 (str "card/" card-id)))
         (testing "POST /api/dataset"
           (is (= met/price-1-venues
                  (count (mt/rows (mt/user-http-request :crowberto :post 202 "dataset" (queries.tu/card-query card-id)))))))
         (testing "POST /api/dataset/query_metadata"
           (is (=? {:databases [{:id (mt/id)}]}
                   (mt/user-http-request :crowberto :post 200 "dataset/query_metadata" (queries.tu/card-query card-id)))))
         (testing "POST /api/dataset/native"
           (is (=? {:query string?}
                   (mt/user-http-request :crowberto :post 200 "dataset/native" (queries.tu/card-query card-id))))))))))

(deftest only-the-sandbox-changes-the-query-or-type-of-its-questions-test
  (met/do-with-venues-sandbox!
   (fn [sandbox-id _group-id]
     (let [top   (:card_id (put-gtap! sandbox-id {:query (queries.tu/price-venues-query 1)}))
           query (t2/select-one-fn :dataset_query :model/Card :id top)]
       (testing "an admin's PUT /api/card/:id cannot change the query of a sandbox question"
         (is (= "The query of a sandbox question changes only through its sandbox."
                (mt/user-http-request :crowberto :put 400 (str "card/" top)
                                      {:dataset_query (queries.tu/price-venues-query 2)}))))
       (testing "nor its result metadata"
         (mt/user-http-request :crowberto :put 400 (str "card/" top) {:result_metadata []}))
       (testing "nor its type"
         (is (= "The type of a sandbox question changes only through its sandbox."
                (mt/user-http-request :crowberto :put 400 (str "card/" top) {:type "model"})))
         (is (= :question (t2/select-one-fn :type :model/Card :id top))))
       (testing "control: an admin may still rename it, with its type unchanged"
         (mt/user-http-request :crowberto :put 200 (str "card/" top) {:name "Renamed", :type "question"}))
       (testing "a revision revert of a sandbox question is refused"
         (revisions.tu/push-revision! {:object       (assoc (t2/select-one :model/Card :id top)
                                                            :dataset_query (queries.tu/price-venues-query 2))
                                       :entity       :model/Card
                                       :id           top
                                       :user-id      (mt/user->id :crowberto)
                                       :is-creation? false})
         (let [revision-id (:id (first (mt/user-http-request :crowberto :get 200 (str "revision/card/" top))))]
           (is (pos-int? revision-id))
           (mt/user-http-request :crowberto :post 400 "revision/revert"
                                 {:entity "card" :id top :revision_id revision-id})))
       (is (= query (t2/select-one-fn :dataset_query :model/Card :id top)))
       (is (= met/price-1-venues (met/venue-count)))))))

(deftest save-sandboxes-statement-count-test
  ;; A write that saves a query grows by sandbox only through what the model rules accept: one UPDATE per distinct
  ;; change (each Sandbox's card_id, each sandbox question's sandbox_id, each top sandbox question's query) and the
  ;; metadata that lib and the query processor load for each query.
  (mt/with-premium-features #{:sandboxes}
    (mt/with-model-cleanup [:model/Sandbox :model/Card :model/PermissionsGroup]
      (let [sandbox-ids (vec (for [_ (range 6)]
                               (let [group-id (t2/insert-returning-pk! :model/PermissionsGroup {:name (mt/random-name)})]
                                 (t2/insert-returning-pk! :model/Sandbox {:group_id group-id :table_id (mt/id :venues)}))))
            save!       (fn [n write]
                          (mt/with-test-user :crowberto
                            (events.tu/statement-count!
                             #(sandbox/save-sandboxes! (mapv (fn [id] (assoc write :id id)) (take n sandbox-ids))
                                                       {:creator-id (mt/user->id :crowberto)}))))]
        (doseq [[label write] {"the attribute remappings alone" {:attribute_remappings {"cat" (mt/id :venues :category_id)}}
                               "an attribute-only sandbox"      {:query nil}}]
          (testing label
            (save! 1 write)
            (is (= (save! 2 write) (save! 6 write)))))))))

(defn- new-sandboxes! [n]
  (vec (for [_ (range n)]
         (let [group-id (t2/insert-returning-pk! :model/PermissionsGroup {:name (mt/random-name)})]
           (t2/insert-returning-pk! :model/Sandbox {:group_id group-id :table_id (mt/id :venues)})))))

(defn- accepted-updates-statement-count!
  "The statements of the UPDATEs that the model rules accept for each Sandbox: each of `n` new Sandboxes gets its own
  `card_id`, and each of their sandbox questions its own `sandbox_id`."
  [n]
  (let [sandbox-ids (new-sandboxes! n)
        card-ids    (mapv :id (card/create-cards! (vec (for [_ sandbox-ids]
                                                         {:creator_id             (mt/user->id :crowberto)
                                                          :database_id            (mt/id)
                                                          :collection_id          (collections/sandbox-questions-collection-id)
                                                          :display                :table
                                                          :visualization_settings {}
                                                          :name                   (mt/random-name)
                                                          :dataset_query          (queries.tu/venues-query)}))))]
    (mt/with-test-user :crowberto
      (events.tu/statement-count!
       (fn []
         (card/update-cards! (mapv (fn [sandbox-id card-id] {:id card-id :sandbox_id sandbox-id}) sandbox-ids card-ids)
                             {:writer :cascade})
         (sandbox/update-sandboxes! (mapv (fn [sandbox-id card-id] {:id sandbox-id :card_id card-id})
                                          sandbox-ids card-ids)))))))

(deftest save-sandboxes-with-queries-statement-count-test
  ;; Beyond the UPDATEs the model rules accept, a write whose Sandboxes each give a query runs one statement for each
  ;; query: the query processor's lookup of workspace remappings when it infers the columns.
  (mt/with-premium-features #{:sandboxes}
    (mt/with-model-cleanup [:model/Sandbox :model/Card :model/PermissionsGroup]
      (let [save!           (fn [n]
                              (let [writes (mapv (fn [id] {:id id :query (queries.tu/venues-query)}) (new-sandboxes! n))]
                                (mt/with-test-user :crowberto
                                  (events.tu/statement-count!
                                   #(sandbox/save-sandboxes! writes {:creator-id (mt/user->id :crowberto)})))))
            beyond-accepted (fn [n] (- (save! n) (accepted-updates-statement-count! n)))]
        (beyond-accepted 1)
        (testing "a write whose sandboxes each give a query over the same Table"
          (is (= 4 (- (beyond-accepted 6) (beyond-accepted 2)))))))))

(deftest write-repairs-failed-sandbox-test
  (doseq [[label write!] writers]
    (testing label
      (met/do-with-venues-sandbox!
       (fn [sandbox-id _group-id]
         (let [x       (met/create-question! (queries.tu/price-venues-query 1))
               failure {:reason :unexpected-error :message "boom" :source_question_id x}]
           (t2/update! :model/Sandbox :id sandbox-id {:upgrade_failure failure})
           (testing "a write of the attribute remappings alone leaves the sandbox failed"
             (write! sandbox-id {:attribute_remappings nil})
             (is (=? {:reason :unexpected-error} (:upgrade_failure (stored sandbox-id)))))
           (testing "a write with a query repairs it"
             (write! sandbox-id {:query (queries.tu/card-query (:id (first (:questions (copy! [x])))))})
             (is (=? {:upgrade_failure nil :card_id pos-int?} (stored sandbox-id)))
             (is (= met/price-1-venues (met/venue-count))))
           (t2/update! :model/Sandbox :id sandbox-id {:upgrade_failure failure})
           (testing "a write with a null query repairs it as an attribute-only sandbox"
             (write! sandbox-id {:query nil})
             (is (=? {:upgrade_failure nil :card_id nil} (stored sandbox-id))))))))))

;;; ------------------------------------------ Original ids in the editor ------------------------------------------

(defn- translate!
  ([query snapshot-ids to]
   (translate! query snapshot-ids to 200))
  ([query snapshot-ids to status]
   (mt/user-http-request :crowberto :post status "mt/gtap/translate"
                         {:query query, :snapshot_ids snapshot-ids, :to to})))

(defn- response-query [response]
  (lib/query (mt/metadata-provider) (:query response)))

(defn- card-ids-of [response]
  (lib/all-source-card-ids (response-query response)))

(defn- join-card [query card-id]
  (let [mp (mt/metadata-provider)]
    (lib/join query (lib/join-clause (lib.metadata/card mp card-id)
                                     [(lib/= (lib.metadata/field mp (mt/id :venues :id))
                                             (lib.metadata/field mp (mt/id :venues :id)))]))))

(defn- do-with-saved-snapshots!
  "Calls `f` with a sandbox on Venues whose query reads the snapshots of x, built on y (venues of price 1), and of y."
  [f]
  (met/do-with-venues-sandbox!
   (fn [sandbox-id _group-id]
     (let [y        (met/create-question! (queries.tu/price-venues-query 1))
           x        (met/create-question! (queries.tu/card-query y))
           {[{x-copy :id}] :questions, copy-ids :copy_ids} (copy! [x])
           y-copy   (copy-ids y)
           query    (join-card (queries.tu/card-query x-copy) y-copy)
           top      (:card_id (put-gtap! sandbox-id {:query query}))]
       (f {:sandbox sandbox-id, :top top, :x x, :y y, :x-copy x-copy, :y-copy y-copy
           :stored  (stored-card-query top)})))))

(deftest translate-shows-original-ids-test
  (do-with-saved-snapshots!
   (fn [{:keys [sandbox top x y x-copy y-copy stored]}]
     (let [snapshots [x-copy y-copy]
           shown     (translate! stored snapshots "originals")
           originals (join-card (queries.tu/card-query x) y)]
       (testing "the editor is shown the id of each snapshot's original"
         (is (= #{x y} (card-ids-of shown))))
       (testing "with the snapshot's metadata under the original's id and name"
         (t2/update! :model/Card :id y {:name "Renamed"})
         (t2/update! :model/Card :id y-copy {:result_metadata (take 2 (t2/select-one-fn :result_metadata :model/Card :id y-copy))})
         (let [cards (m/index-by :id (:cards (translate! stored snapshots "originals")))]
           (is (= #{x y} (set (keys cards))))
           (is (= (t2/select-one-fn :name :model/Card :id x) (:name (cards x))))
           (is (= "Renamed" (:name (cards y))))
           (is (= ["ID" "NAME"] (map :name (:result_metadata (cards y)))))))
       (testing "translated back, it is the stored query, which is still the query of the top question"
         (let [back (translate! (:query shown) snapshots "snapshots")]
           (is (= #{x-copy y-copy} (card-ids-of back)))
           (is (queries/query-of-card? (response-query back) (t2/select-one :model/Card :id top) {}))))
       (testing "a snapshot named by its own id is kept"
         (is (= #{x-copy y-copy} (card-ids-of (translate! (join-card (queries.tu/card-query x-copy) y)
                                                          snapshots "snapshots")))))
       (testing "an archived original is shown by its id"
         (mt/user-http-request :crowberto :put 200 (str "card/" x) {:archived true})
         (is (= #{x y} (card-ids-of (translate! stored snapshots "originals")))))
       (testing "a deleted original: the snapshot is shown by its own id, and the original's id still maps to it"
         (mt/user-http-request :crowberto :delete 204 (str "card/" y))
         (let [shown (translate! stored snapshots "originals")]
           (is (= #{x y-copy} (card-ids-of shown)))
           (is (= [x] (map :id (:cards shown)))))
         (is (= #{x-copy y-copy} (card-ids-of (translate! originals snapshots "snapshots")))))
       (testing "nothing is written"
         (is (= #{top x-copy y-copy} (met/sandbox-question-ids sandbox))))))))

(deftest translate-refuses-sandbox-questions-the-draft-does-not-hold-test
  (do-with-saved-snapshots!
   (fn [{:keys [top x x-copy y-copy]}]
     (let [snapshots [x-copy y-copy]
           w         (met/create-question! (queries.tu/price-venues-query 2))
           w-copy    (get (:copy_ids (copy! [w])) w)]
       (testing "a copy the draft does not hold is refused, naming the original to use"
         (is (=? {:error-code "foreign-reference"
                  :message    (format "Question %d is a private copy of question %d in a sandbox. Use question %d instead." w-copy w w)}
                 (translate! (queries.tu/card-query w-copy) snapshots "snapshots" 400))))
       (testing "so is a question of another sandbox"
         (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                        :model/Sandbox          {other :id}    {:group_id group-id :table_id (mt/id :venues)}]
           (put-gtap! other {:query (queries.tu/card-query w-copy)})
           (is (=? {:error-code "foreign-reference", :message (re-pattern (format ".* Use question %d instead\\." w))}
                   (translate! (queries.tu/card-query w-copy) snapshots "snapshots" 400)))))
       (testing "and the top question of the sandbox"
         (is (=? {:error-code "foreign-reference"
                  :message    (format "Question %d is the query of a sandbox or a copy in another sandbox, so it cannot be used here." top)}
                 (translate! (queries.tu/card-query top) snapshots "snapshots" 400))))
       (testing "control: the original of a snapshot the draft holds is accepted"
         (is (= #{x-copy} (card-ids-of (translate! (queries.tu/card-query x) snapshots "snapshots")))))))))

(deftest remapping-to-a-column-the-query-lacks-is-refused-test
  (met/do-with-venues-sandbox!
   (fn [sandbox-id _group-id]
     (let [mp      (mt/metadata-provider)
           field   #(lib.metadata/field mp (mt/id :venues %))
           x       (met/create-question! (lib/with-fields (queries.tu/venues-query) [(field :id) (field :name)]))
           x-copy  (get (:copy_ids (copy! [x])) x)
           query   (queries.tu/card-query x-copy)
           remap   (fn [column] {"cat" [:dimension [:field (mt/id :venues column) nil]]})
           top     (:card_id (put-gtap! sandbox-id {:query query, :attribute_remappings (remap :name)}))
           refused {:error-code "missing-remapping-column"
                    :message    "The attribute cat is remapped to a column that the query of the sandbox does not return."}]
       (testing "the original gains a column its snapshot does not have, which the editor could offer"
         (mt/user-http-request :crowberto :put 200 (str "card/" x)
                               {:dataset_query (lib/with-fields (queries.tu/venues-query) (mapv field [:id :name :price]))}))
       (doseq [[label write!] (assoc writers
                                     "POST /api/mt/gtap/validate"
                                     (fn [sandbox-id body status]
                                       (mt/user-http-request :crowberto :post status "mt/gtap/validate"
                                                             (assoc body :id sandbox-id))))]
         (testing label
           (testing "a remapping to that column is refused, with the query and alone"
             (is (=? refused (write! sandbox-id {:query query, :attribute_remappings (remap :price)} 400)))
             (is (=? refused (write! sandbox-id {:attribute_remappings (remap :price)} 400)))
             (is (=? refused (write! sandbox-id {:attribute_remappings {"cat" [:dimension [:field "PRICE" {:base-type :type/Integer}]]}}
                                     400))))))
       (testing "nothing changed"
         (is (=? {:card_id top, :attribute_remappings (remap :name)} (stored sandbox-id))))
       (testing "control: a remapping to a column the snapshot has is saved"
         (is (some? (put-gtap! sandbox-id {:attribute_remappings (remap :id)}))))))))

(deftest translate-native-round-trip-test
  (met/do-with-venues-sandbox!
   (fn [sandbox-id _group-id]
     (let [y      (met/create-question! (queries.tu/price-venues-query 1))
           y-copy (get (:copy_ids (copy! [y])) y)
           native (lib/native-query (mt/metadata-provider)
                                    (format "SELECT *\n  FROM {{ #%d-price-one }}\n WHERE ID > 0 [[AND ID < {{ max }}]]" y-copy))
           top    (:card_id (put-gtap! sandbox-id {:query native}))
           stored (stored-card-query top)
           shown  (translate! stored [y-copy] "originals")
           back   (translate! (:query shown) [y-copy] "snapshots")]
       (testing "the editor shows the original's id, and nothing else of the SQL changes"
         (is (= (format "SELECT *\n  FROM {{ #%d-price-one }}\n WHERE ID > 0 [[AND ID < {{ max }}]]" y)
                (lib/raw-native-query (response-query shown)))))
       (testing "back in snapshot ids, the SQL and the tags are as stored, so it is still the top question's query"
         (is (= (lib/raw-native-query stored) (lib/raw-native-query (response-query back))))
         (is (= (lib/template-tags stored) (lib/template-tags (response-query back))))
         (is (queries/query-of-card? (response-query back) (t2/select-one :model/Card :id top) {})))))))

(deftest validate-refuses-a-new-sandbox-without-a-group-test
  (met/do-with-venues-sandbox!
   (fn [old-sandbox-id group-id]
     (mt/user-http-request :crowberto :delete 204 (str "mt/gtap/" old-sandbox-id))
     (let [write    {:table_id (mt/id :venues), :query (queries.tu/price-venues-query 1)}
           status   (fn [method url body]
                      (:status (mt/user-http-request-full-response :crowberto method url body)))
           validate #(status :post "mt/gtap/validate" %)
           graph    (fn [write]
                      {:groups {}, :revision (perms/latest-permissions-revision-id), :sandboxes [write]})]
       (testing "premise: both saves refuse a new sandbox without a group_id"
         (is (= 400 (status :post "mt/gtap" write)))
         (is (= 400 (status :put "permissions/graph" (graph write)))))
       (testing "the validation refuses it as the saves do"
         (is (= 400 (validate write))))
       (testing "control: with its group_id, the validation and the save accept it"
         (is (= 204 (validate (assoc write :group_id group-id))))
         (is (= 200 (status :put "permissions/graph" (graph (assoc write :group_id group-id))))))))))

(deftest save-without-sandbox-questions-collection-is-refused-test
  (met/do-with-venues-sandbox!
   (fn [sandbox-id _group-id]
     (let [x (met/create-question! (queries.tu/price-venues-query 1))]
       (mt/with-dynamic-fn-redefs [collections/sandbox-questions-collection-id (constantly nil)]
         (testing "control: copy-questions! refuses with :no-sandbox-questions when the collection is absent"
           (is (=? {:error-code "no-sandbox-questions"}
                   (mt/user-http-request :crowberto :post 400 "mt/gtap/copy" {:card_ids [x]}))))
         (testing "saving a sandbox query refuses with :no-sandbox-questions instead of creating a root-collection Card"
           (let [resp (mt/user-http-request-full-response :crowberto :put (str "mt/gtap/" sandbox-id)
                                                          {:query (queries.tu/price-venues-query 1)})]
             (is (= 400 (:status resp)))
             (is (=? {:error-code "no-sandbox-questions"} (:body resp)))
             (is (nil? (:card_id (stored sandbox-id)))))))))))

(deftest concurrent-sweep-and-save-cannot-orphan-or-steal-snapshot-test
  (mt/test-helpers-set-global-values!
    (let [orig-save #'sandbox/save-top-questions!
          orig-fn   @orig-save]
      (testing "control: a non-racing save of an unowned snapshot succeeds and owns it"
        (met/do-with-venues-sandbox!
         (fn [sandbox-id _group-id]
           (let [snap (:id (first (:questions (copy! [(met/create-question! (queries.tu/price-venues-query 1))]))))
                 resp (mt/user-http-request-full-response :crowberto :put (str "mt/gtap/" sandbox-id)
                                                          {:query (join-card (queries.tu/venues-query) snap)})]
             (is (= 200 (:status resp)))
             (is (= sandbox-id (t2/select-one-fn :sandbox_id :model/Card :id snap)))))))
      (testing "sweep racing with save cannot leave a 200 save referencing a deleted snapshot"
        (met/do-with-venues-sandbox!
         (fn [sandbox-id _group-id]
           (let [x          (met/create-question! (queries.tu/price-venues-query 1))
                 snap       (:id (first (:questions (copy! [x]))))
                 _          (t2/update! (t2/table-name :model/Card) :id snap
                                        {:created_at (t/minus (t/offset-date-time) (t/hours 25))})
                 entered    (promise)
                 sweep-done (promise)
                 sweep-fut  (future
                              @entered
                              (try
                                (sandbox/delete-unused-sandbox-questions!)
                                :swept
                                (finally
                                  (deliver sweep-done true))))
                 resp       (with-redefs-fn {orig-save (fn [& args]
                                                         (deliver entered true)
                                                         (deref sweep-done 1000 :blocked)
                                                         (apply orig-fn args))}
                              #(mt/user-http-request-full-response
                                :crowberto :put (str "mt/gtap/" sandbox-id)
                                {:query (join-card (queries.tu/venues-query) snap)}))]
             (is (= :swept (deref sweep-fut 5000 :timeout)))
             (if (= 200 (:status resp))
               (is (= sandbox-id (t2/select-one-fn :sandbox_id :model/Card :id snap))
                   "a 200 save must leave the referenced snapshot existing and owned by the sandbox")
               (is (#{400 409} (:status resp))))))))
      (testing "two concurrent saves racing on the same unowned snapshot cannot both succeed"
        (mt/with-model-cleanup [:model/Card]
          (met/with-gtaps! {:gtaps {:venues {} :checkins {}}}
            (let [s1       (:id (met/sandbox-of &group :venues))
                  s2       (:id (met/sandbox-of &group :checkins))
                  x        (met/create-question! (queries.tu/price-venues-query 1))
                  snap     (:id (first (:questions (copy! [x]))))
                  q-venues (join-card (queries.tu/venues-query) snap)
                  mp       (mt/metadata-provider)
                  q-checks (lib/join (queries.tu/table-query :checkins)
                                     (lib/join-clause (lib.metadata/card mp snap)
                                                      [(lib/= (lib.metadata/field mp (mt/id :checkins :venue_id))
                                                              (lib.metadata/field mp (mt/id :venues :id)))]))
                  ^CountDownLatch latch (CountDownLatch. 2)]
              (with-redefs-fn {orig-save (fn [& args]
                                           (.countDown latch)
                                           (.await latch 1000 TimeUnit/MILLISECONDS)
                                           (apply orig-fn args))}
                (fn []
                  (let [f1 (future (mt/user-http-request-full-response :crowberto :put (str "mt/gtap/" s1) {:query q-venues}))
                        f2 (future (mt/user-http-request-full-response :crowberto :put (str "mt/gtap/" s2) {:query q-checks}))
                        r1 (deref f1 10000 :timeout)
                        r2 (deref f2 10000 :timeout)]
                    (is (not= :timeout r1))
                    (is (not= :timeout r2))
                    (is (<= (count (filter #(= 200 (:status %)) [r1 r2])) 1)
                        "at most one concurrent save may claim an unowned snapshot")
                    (when (= 200 (:status r1))
                      (is (= s1 (t2/select-one-fn :sandbox_id :model/Card :id snap))))
                    (when (= 200 (:status r2))
                      (is (= s2 (t2/select-one-fn :sandbox_id :model/Card :id snap))))))))))))))

(deftest validate-checks-columns-of-copied-native-card-with-card-tag-test
  (met/do-with-venues-sandbox!
   (fn [sandbox-id _group-id]
     (let [plain-id   (native-question! "SELECT CAST(ID AS VARCHAR) AS ID, NAME FROM VENUES")
           plain-copy (first (:questions (copy! [plain-id])))
           child-id   (met/create-question! (queries.tu/price-venues-query 1))
           nested-id  (native-question! (format "SELECT CAST(ID AS VARCHAR) AS ID, NAME FROM {{ #%d-child }}" child-id))
           nested-copy (first (:questions (copy! [nested-id])))]
       (testing "premise: both native originals store mismatched Text metadata for ID"
         (is (= :type/Text (:base_type (first (filter #(= "ID" (:name %))
                                                      (t2/select-one-fn :result_metadata :model/Card :id plain-id))))))
         (is (= :type/Text (:base_type (first (filter #(= "ID" (:name %))
                                                      (t2/select-one-fn :result_metadata :model/Card :id nested-id)))))))
       (testing "control: POST /api/mt/gtap/validate refuses a plain copied native card with mismatched columns"
         (let [resp (mt/user-http-request-full-response
                     :crowberto :post "mt/gtap/validate"
                     {:id sandbox-id, :query (:query plain-copy), :source_question_id plain-id})]
           (is (= 400 (:status resp)))
           (is (=? {:message #"(?s).*different types than the Table.*"} (:body resp)))))
       (testing "POST /api/mt/gtap/validate refuses a copied native card with a {{#card}} tag and mismatched columns"
         (let [resp (mt/user-http-request-full-response
                     :crowberto :post "mt/gtap/validate"
                     {:id sandbox-id, :query (:query nested-copy), :source_question_id nested-id})]
           (is (= 400 (:status resp)))
           (is (=? {:message #"(?s).*different types than the Table.*"} (:body resp)))))))))

(deftest editing-top-question-to-native-with-required-param-clears-stale-metadata-test
  (mt/with-model-cleanup [:model/Card]
    (met/with-gtaps! {:gtaps {:venues {} :checkins {}}}
      (let [s1             (:id (met/sandbox-of &group :venues))
            s2             (:id (met/sandbox-of &group :checkins))
            base-native    (lib/native-query (mt/metadata-provider) "SELECT ID, NAME FROM VENUES WHERE PRICE = {{p}}")
            req-native     (lib/with-template-tags base-native
                             (mapv #(assoc % :type :number :required true) (lib/template-tags base-native)))]
        (testing "control: a new top sandbox question with a required parameter stores no stale result_metadata"
          (let [fresh-top (:card_id (put-gtap! s2 {:query req-native}))]
            (is (empty? (t2/select-one-fn :result_metadata :model/Card :id fresh-top)))))
        (testing "updating an existing MBQL top sandbox question to a native query with a required param drops stale MBQL result_metadata"
          (let [top         (:card_id (put-gtap! s1 {:query (queries.tu/price-venues-query 1)}))
                meta-before (t2/select-one-fn :result_metadata :model/Card :id top)]
            (is (seq meta-before) "premise: MBQL top question has stored result_metadata")
            (put-gtap! s1 {:query req-native})
            (is (empty? (t2/select-one-fn :result_metadata :model/Card :id top))
                "stale MBQL result_metadata must not be retained when native metadata recomputation fails")))))))

(deftest save-runs-native-query-outside-its-transaction-test
  (mt/test-helpers-set-global-values!
    (testing "the native query of a sandbox write runs for its columns before the transaction of the save, not in it"
      (doseq [[label write!] writers]
        (testing label
          (met/do-with-venues-sandbox!
           (fn [sandbox-id _group-id]
             (let [in-transaction (atom [])
                   original       (mt/original-fn #'card.metadata/maybe-async-recomputed-metadata)
                   save!          (fn [sql]
                                    (reset! in-transaction [])
                                    (mt/with-dynamic-fn-redefs [card.metadata/maybe-async-recomputed-metadata
                                                                (fn [& args]
                                                                  (swap! in-transaction conj (mdb/in-transaction?))
                                                                  (apply original args))]
                                      (write! sandbox-id {:query (lib/native-query (mt/metadata-provider) sql)}))
                                    (map :name (t2/select-one-fn :result_metadata :model/Card
                                                                 :id (:card_id (stored sandbox-id)))))]
               (testing "a new top sandbox question"
                 (is (= ["ID" "NAME"] (save! "SELECT ID, NAME FROM VENUES")))
                 (is (= [false] @in-transaction)))
               (testing "an edited one"
                 (is (= ["ID"] (save! "SELECT ID FROM VENUES")))
                 (is (= [false] @in-transaction)))))))))))

(deftest slow-native-query-columns-are-saved-later-test
  (mt/test-helpers-set-global-values!
    (testing "the columns of a native query that is still running when the save begins are saved once they are there"
      (met/do-with-venues-sandbox!
       (fn [sandbox-id _group-id]
         (let [columns (promise)]
           (mt/with-dynamic-fn-redefs [card.metadata/maybe-async-recomputed-metadata
                                       (fn [& _] {:metadata-future (future @columns)})]
             (put-gtap! sandbox-id {:query (lib/native-query (mt/metadata-provider) "SELECT ID FROM VENUES")}))
           (let [top-id  (:card_id (stored sandbox-id))
                 columns-of-top #(map :name (t2/select-one-fn :result_metadata :model/Card :id top-id))]
             (is (empty? (columns-of-top)))
             (deliver columns [{:name "ID", :display_name "ID", :base_type :type/BigInteger}])
             (is (= ["ID"] (u/poll {:thunk       columns-of-top
                                    :done?       seq
                                    :timeout-ms  5000
                                    :interval-ms 50}))))))))))
