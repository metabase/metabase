(ns metabase-enterprise.sandbox.conversion-test
  "Tests for card sandbox conversion."
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase-enterprise.sandbox.closed-query :as closed-query]
   [metabase-enterprise.sandbox.conversion :as conversion]
   [metabase-enterprise.sandbox.init :as sandbox.init]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.query-processor :as qp]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.request.core :as request]
   [metabase.startup.core :as startup]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- with-sandboxed-rasta! [attributes f]
  (mt/with-model-cleanup [:model/Sandbox]
    (met/with-gtaps! {:gtaps {}, :attributes attributes}
      (data-perms/set-database-permission! &group (mt/id) :perms/view-data :unrestricted)
      (data-perms/set-database-permission! &group (mt/id) :perms/create-queries :query-builder)
      (f &group))))

(defn- card-sandbox!
  "A sandbox in the shape it had before sandboxes owned their query: read through the card with `card-id`."
  ([group card-id]
   (card-sandbox! group :venues card-id))
  ([group table-kw card-id]
   (t2/insert-returning-pk! :model/Sandbox {:group_id (:id group), :table_id (mt/id table-kw), :card_id card-id})))

(defn- table-query [table-kw]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id table-kw)))))

(defn- venues-query []
  (table-query :venues))

(defn- id-field [table-kw]
  (lib.metadata/field (mt/metadata-provider) (mt/id table-kw :id)))

(defn- rows-as-rasta
  "In a fresh request scope, so sandboxes written since are read again."
  [table-kw]
  (mt/with-test-user :rasta
    (mt/rows (qp/process-query (lib/order-by (table-query table-kw) (id-field table-kw))))))

(defn- venues-rows []
  (rows-as-rasta :venues))

(defn- card-rows [card-id]
  (mt/with-test-user :crowberto
    (sort-by first (mt/rows (qp/process-query (t2/select-one-fn :dataset_query :model/Card :id card-id))))))

(def ^:private blocked-message
  #"Ask your admin for help - there is a problem with permissions configuration\.")

(defn- check-unconverted-sandbox-denies! []
  (testing "before conversion, the sandbox denies access"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo blocked-message (venues-rows)))))

(defn- categories-below-query [n]
  (lib/filter (table-query :categories) (lib/< (id-field :categories) n)))

(defn- id-above-query [n]
  (lib/filter (venues-query) (lib/> (id-field :venues) n)))

(deftest mbql-card-sandbox-is-converted-test
  (testing "A sandbox read through an MBQL card owns the card's query after conversion"
    (with-sandboxed-rasta! {}
      (fn [group]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (id-above-query 95)}]
          (let [sandbox-id (card-sandbox! group card-id)
                before     (card-rows card-id)]
            (is (= [96 97 98 99 100] (map first before)))
            (check-unconverted-sandbox-denies!)
            (testing "at startup"
              (startup/def-startup-logic! ::sandbox.init/ConvertCardSandboxes))
            (is (=? {:conversion_state :closed
                     :card_id          card-id
                     :dataset_query    some?
                     :content_hash     string?}
                    (t2/select-one :model/Sandbox :id sandbox-id)))
            (is (= before (venues-rows)))
            (testing "and no longer reads the card"
              (t2/update! :model/Card :id card-id {:dataset_query (id-above-query 90)})
              (is (= before (venues-rows))))))))))

(defn- check-converted! [group card-id]
  (let [sandbox-id (card-sandbox! group card-id)
        before     (card-rows card-id)]
    (is (= [96 97 98 99 100] (map first before)))
    (check-unconverted-sandbox-denies!)
    (conversion/convert-card-sandboxes!)
    (let [{query :dataset_query, :as sandbox} (t2/select-one :model/Sandbox :id sandbox-id)]
      (is (=? {:conversion_state :closed, :card_id card-id} sandbox))
      (is (= {} (into {} (filter (comp seq val)) (dissoc (lib/all-referenced-entity-ids [query]) :table)))))
    (is (= before (venues-rows)))))

(deftest card-sandboxes-reading-saved-content-are-converted-test
  (testing "A sandbox read through a card that reads saved content returns the same rows after conversion"
    (testing "a native card using a snippet"
      (with-sandboxed-rasta! {}
        (fn [group]
          (let [snippet-name (mt/random-name)]
            (mt/with-temp [:model/NativeQuerySnippet _ {:name snippet-name, :content "ID > 95"}
                           :model/Card {card-id :id} {:dataset_query
                                                      (lib/native-query
                                                       (mt/metadata-provider)
                                                       (format "SELECT ID, NAME FROM VENUES WHERE {{snippet: %s}}"
                                                               snippet-name))}]
              (check-converted! group card-id))))))
    (testing "a native card using a card tag"
      (with-sandboxed-rasta! {}
        (fn [group]
          (mt/with-temp [:model/Card {inner-id :id} {:dataset_query (id-above-query 95)}
                         :model/Card {card-id :id}  {:dataset_query
                                                     (lib/native-query
                                                      (mt/metadata-provider)
                                                      (format "SELECT ID, NAME FROM {{#%d}} AS v ORDER BY ID"
                                                              inner-id))}]
            (check-converted! group card-id)))))
    (testing "a card using a segment"
      (with-sandboxed-rasta! {}
        (fn [group]
          (mt/with-temp [:model/Segment {segment-id :id} {:table_id   (mt/id :venues)
                                                          :definition (id-above-query 95)}
                         :model/Card    {card-id :id}    {:dataset_query (lib/filter (venues-query)
                                                                                     (lib.metadata/segment
                                                                                      (mt/metadata-provider)
                                                                                      segment-id))}]
            (check-converted! group card-id)))))))

(defn- categories-rows []
  (rows-as-rasta :categories))

(deftest unclosable-card-sandbox-fails-conversion-test
  (testing "A sandbox whose card has a broken reference fails conversion, and other sandboxes still convert"
    (with-sandboxed-rasta! {}
      (fn [group]
        (mt/with-temp [:model/Segment {segment-id :id} {:table_id   (mt/id :venues)
                                                        :definition (id-above-query 95)}
                       :model/Card    {card-id :id}    {:dataset_query (lib/filter (venues-query)
                                                                                   (lib.metadata/segment
                                                                                    (mt/metadata-provider)
                                                                                    segment-id))}
                       :model/Card    {other-id :id}   {:dataset_query (categories-below-query 3)}]
          (let [broken-id (card-sandbox! group card-id)
                other-sbx (card-sandbox! group :categories other-id)]
            (request/as-admin (t2/delete! :model/Segment :id segment-id))
            (conversion/convert-card-sandboxes!)
            (is (=? {:conversion_state :failed, :card_id card-id, :dataset_query nil}
                    (t2/select-one :model/Sandbox :id broken-id)))
            (is (=? {:conversion_state :closed} (t2/select-one :model/Sandbox :id other-sbx)))
            (testing "a query on its table as a sandboxed user errors"
              (is (thrown-with-msg? clojure.lang.ExceptionInfo blocked-message (venues-rows))))
            (testing "the other sandbox still works"
              (is (= [[1 "African"] [2 "American"]] (categories-rows))))
            (testing "the read API reports the state"
              (is (=? {:conversion_state "failed"}
                      (mt/user-http-request :crowberto :get 200 (str "mt/gtap/" broken-id)))))))))))

(deftest card-sandbox-of-another-worktree-fails-conversion-test
  (testing "A sandbox whose card is outside the default worktree fails conversion"
    (worktree.tu/with-worktree [worktree-id]
      (with-sandboxed-rasta! {}
        (fn [group]
          (let [{card-id :id} (mt/user-http-request :crowberto :post 200 "card"
                                                    (worktree.tu/worktree-request-options worktree-id)
                                                    {:name                   "Worktree card"
                                                     :display                "table"
                                                     :visualization_settings {}
                                                     :dataset_query          (id-above-query 95)})
                sandbox-id    (card-sandbox! group card-id)]
            (conversion/convert-card-sandboxes!)
            (is (=? {:conversion_state :failed, :card_id card-id, :dataset_query nil}
                    (t2/select-one :model/Sandbox :id sandbox-id)))
            (testing "a query on its table as a sandboxed user errors"
              (is (thrown-with-msg? clojure.lang.ExceptionInfo blocked-message (venues-rows))))))))))

(deftest card-on-another-database-fails-conversion-test
  (testing "A sandbox whose card is on a different database from its table fails conversion"
    (with-sandboxed-rasta! {}
      (fn [group]
        (mt/with-temp [:model/Database {db-id :id}   {:engine :h2}
                       :model/Card     {card-id :id} {:dataset_query (lib/native-query
                                                                      (lib-be/application-database-metadata-provider db-id)
                                                                      "SELECT 1 AS ID")}]
          (let [sandbox-id (card-sandbox! group card-id)]
            (conversion/convert-card-sandboxes!)
            (is (=? {:conversion_state :failed, :card_id card-id, :dataset_query nil}
                    (t2/select-one :model/Sandbox :id sandbox-id)))
            (testing "a query on its table as a sandboxed user errors"
              (is (thrown-with-msg? clojure.lang.ExceptionInfo blocked-message (venues-rows))))))))))

(deftest exception-converting-one-sandbox-is-recorded-test
  (testing "An error while converting one sandbox, even one that is not an Exception, is recorded as a failed conversion, and the rest convert"
    (with-sandboxed-rasta! {}
      (fn [group]
        (mt/with-temp [:model/Card {card-id :id}  {:dataset_query (id-above-query 95)}
                       :model/Card {other-id :id} {:dataset_query (categories-below-query 3)}]
          (let [first-id  (card-sandbox! group card-id)
                second-id (card-sandbox! group :categories other-id)
                close     (mt/original-fn #'closed-query/close)
                calls     (atom 0)]
            (mt/with-dynamic-fn-redefs [closed-query/close (fn [query]
                                                             (if (= 1 (swap! calls inc))
                                                               (throw (StackOverflowError.))
                                                               (close query)))]
              (conversion/convert-card-sandboxes!))
            (is (=? {:conversion_state :failed} (t2/select-one :model/Sandbox :id first-id)))
            (testing "and denies access to its table with a configuration error, though its card still works"
              (is (=? {:error_type "bad-configuration"
                       :error      "Ask your admin for help - there is a problem with permissions configuration."}
                      (mt/user-http-request :rasta :post 400 "dataset" (venues-query)))))
            (is (=? {:conversion_state :closed} (t2/select-one :model/Sandbox :id second-id)))))))))

(deftest second-run-changes-nothing-test
  (testing "Converting again changes no sandbox, converted or failed"
    (with-sandboxed-rasta! {}
      (fn [group]
        (mt/with-temp [:model/Card {card-id :id}  {:dataset_query (id-above-query 95)}
                       :model/Card {other-id :id} {:dataset_query (categories-below-query 3)}]
          (card-sandbox! group card-id)
          (card-sandbox! group :categories other-id)
          (conversion/convert-card-sandboxes!)
          (t2/update! :model/Sandbox :table_id (mt/id :categories) {:conversion_state :failed})
          (let [before (t2/select :model/Sandbox {:order-by [:id]})]
            (conversion/convert-card-sandboxes!)
            (is (= before (t2/select :model/Sandbox {:order-by [:id]})))))))))

(deftest attribute-only-sandboxes-are-left-alone-test
  (testing "An attribute-only sandbox is not converted and not marked failed"
    (with-sandboxed-rasta! {"cat" "11"}
      (fn [group]
        (let [id     (t2/insert-returning-pk! :model/Sandbox
                                              {:group_id             (:id group)
                                               :table_id             (mt/id :venues)
                                               :attribute_remappings {"cat" [:dimension
                                                                             (mt/$ids venues $category_id)]}})
              before (t2/select-one :model/Sandbox :id id)
              rows   (venues-rows)]
          (conversion/convert-card-sandboxes!)
          (is (= before (t2/select-one :model/Sandbox :id id)))
          (is (nil? (:conversion_state before)))
          (is (= rows (venues-rows))))))))

(defn- native-card-query [sql]
  (lib/native-query (mt/metadata-provider) sql))

(deftest conversion-makes-no-warehouse-connection-test
  (testing "Converting opens no warehouse connection"
    (with-sandboxed-rasta! {}
      (fn [group]
        (mt/with-temp [:model/Card {mbql-id :id}   {:dataset_query (id-above-query 95)}
                       :model/Card {tag-id :id}    {:dataset_query (native-card-query
                                                                    (format "SELECT ID, NAME FROM {{#%d}} AS v" mbql-id))}
                       :model/Card {native-id :id} {:dataset_query (native-card-query
                                                                    "SELECT ID, NAME FROM VENUES WHERE ID > 95")}]
          (let [ids [(card-sandbox! group mbql-id)
                     (card-sandbox! group :categories tag-id)
                     (card-sandbox! group :checkins native-id)]]
            (mt/with-dynamic-fn-redefs [sql-jdbc.conn/db->pooled-connection-spec
                                        (fn [& _] (throw (ex-info "Connected to the warehouse" {})))]
              (testing "running a query does connect"
                (is (thrown-with-msg? Exception #"Connected to the warehouse" (card-rows mbql-id))))
              (conversion/convert-card-sandboxes!))
            (is (= [:closed :closed :closed]
                   (map #(t2/select-one-fn :conversion_state :model/Sandbox :id %) ids)))))))))

(deftest native-sandbox-columns-are-filled-on-first-use-test
  (testing "A converted native sandbox whose card had no columns has them filled in on first use, on the sandbox"
    (with-sandboxed-rasta! {}
      (fn [group]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (native-card-query
                                                                  "SELECT ID, NAME FROM VENUES WHERE ID > 95")}]
          (let [id (card-sandbox! group card-id)]
            (conversion/convert-card-sandboxes!)
            (is (=? {:conversion_state :closed, :result_metadata nil} (t2/select-one :model/Sandbox :id id)))
            (is (= [96 97 98 99 100] (map first (venues-rows))))
            (is (= ["ID" "NAME"] (map :name (t2/select-one-fn :result_metadata :model/Sandbox :id id))))
            (is (nil? (t2/select-one-fn :result_metadata :model/Card :id card-id)))))))))

(defn- save-columns! [card-id]
  (let [result (mt/with-test-user :crowberto
                 (qp/process-query (t2/select-one-fn :dataset_query :model/Card :id card-id)))]
    (t2/update! :model/Card :id card-id {:result_metadata (-> result :data :results_metadata :columns)})))

(defn- query-on-card [card-id & {:keys [join?]}]
  (if join?
    ;; Legacy: Lib cannot join on a column of a native card with no saved columns.
    {:database (mt/id)
     :type     :query
     :query    {:source-table (str "card__" card-id)
                :joins        [{:source-table (mt/id :categories)
                                :alias        "c"
                                :fields       :all
                                :condition    [:= [:field "CATEGORY_ID" {:base-type :type/Integer}]
                                               [:field (mt/id :categories :id) {:join-alias "c"}]]}]}}
    (let [mp (mt/metadata-provider)]
      (lib/query mp (lib.metadata/card mp card-id)))))

(defn- do-with-question-on-native-question! [{:keys [join? native-columns? mbql-columns?]} f]
  (mt/with-temp [:model/Card {native-id :id} {:dataset_query (native-card-query
                                                              "SELECT ID, NAME, CATEGORY_ID FROM VENUES WHERE ID > 95")}
                 :model/Card {card-id :id}   {:dataset_query (query-on-card native-id :join? join?)}]
    (when native-columns?
      (save-columns! native-id))
    (when mbql-columns?
      (save-columns! card-id))
    (f card-id)))

(def ^:private venues-above-95
  [[96 "Busby's West" 48]
   [97 "Barney's Beanery" 46]
   [98 "Lucky Baldwin's Pub" 7]
   [99 "Golden Road Brewing" 10]
   [100 "Mohawk Bend" 46]])

(defn- check-converted-question-on-native-question! [options check!]
  (with-sandboxed-rasta! {}
    (fn [group]
      (do-with-question-on-native-question!
       options
       (fn [card-id]
         (let [id (card-sandbox! group card-id)]
           (conversion/convert-card-sandboxes!)
           (is (= :closed (t2/select-one-fn :conversion_state :model/Sandbox :id id)))
           (check! id)))))))

(defn- check-returns-venues-above-95! [_id]
  (is (= venues-above-95 (venues-rows))))

(defn- check-fails-closed! [id]
  (is (not (sandbox/attribute-only? (t2/select-one :model/Sandbox :id id))))
  (is (thrown? clojure.lang.ExceptionInfo (venues-rows))))

(deftest question-on-native-question-is-converted-test
  (testing "A sandbox read through an MBQL question on a native question returns the rows of its query"
    (testing "when only the MBQL question has saved columns"
      (check-converted-question-on-native-question! {:mbql-columns? true} check-returns-venues-above-95!))
    (testing "when both questions have saved columns"
      (check-converted-question-on-native-question! {:native-columns? true, :mbql-columns? true}
                                                    check-returns-venues-above-95!)
      (testing "with a join selecting all fields"
        (check-converted-question-on-native-question! {:native-columns? true, :mbql-columns? true, :join? true}
                                                      check-returns-venues-above-95!)))))

(deftest question-on-native-question-without-native-columns-fails-closed-test
  (testing "A converted sandbox that stores none of its native question's columns denies its table"
    (testing "when neither question has saved columns"
      (check-converted-question-on-native-question! {} check-fails-closed!)
      (testing "with a join selecting all fields"
        (check-converted-question-on-native-question! {:join? true} check-fails-closed!)))
    (testing "when the MBQL question's saved columns are only those of its join"
      (check-converted-question-on-native-question! {:mbql-columns? true, :join? true} check-fails-closed!))))

(defn- card-query [card-id]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/card mp card-id))))

(defn- do-with-native-venues-question! [f & {:keys [card-type], :or {card-type :question}}]
  (mt/with-temp [:model/Card {native-id :id} {:type          card-type
                                              :dataset_query (native-card-query
                                                              "SELECT ID, NAME, CATEGORY_ID FROM VENUES WHERE ID > 95")}]
    (save-columns! native-id)
    (f native-id)))

(defn- do-with-question! [query f]
  (mt/with-temp [:model/Card {card-id :id} {:dataset_query query}]
    (save-columns! card-id)
    (f card-id)))

(defn- check-converted-rows! [group card-id expected-rows]
  (card-sandbox! group card-id)
  (conversion/convert-card-sandboxes!)
  (is (= expected-rows (venues-rows))))

(defn- do-with-question-on-question-on-native-question! [f & options]
  (apply do-with-native-venues-question!
         (fn [native-id]
           (do-with-question!
            (card-query native-id)
            (fn [middle-id]
              (do-with-question! (card-query middle-id) f))))
         options))

(deftest question-on-question-on-native-question-is-converted-test
  (testing "A sandbox read through a question on a question on a native question, all with saved columns, works converted"
    (doseq [card-type [:question :model]]
      (testing (str "on a native " (name card-type))
        (with-sandboxed-rasta! {}
          (fn [group]
            (do-with-question-on-question-on-native-question!
             (fn [card-id]
               (check-converted-rows! group card-id venues-above-95))
             :card-type card-type)))))))

(deftest sandbox-saved-from-question-on-question-on-native-question-works-test
  (testing "A sandbox an admin saves from a question on a question on a native question returns the rows of its query"
    (with-sandboxed-rasta! {}
      (fn [group]
        (do-with-question-on-question-on-native-question!
         (fn [card-id]
           (mt/user-http-request :crowberto :post 200 "mt/gtap" {:table_id           (mt/id :venues)
                                                                 :group_id           (:id group)
                                                                 :source_question_id card-id})
           (is (= venues-above-95 (venues-rows)))))))))

(deftest native-stage-columns-survive-a-read-and-re-save-test
  (testing "A sandbox query keeps its native stage's columns when read, and an unchanged re-save keeps its content hash"
    (with-sandboxed-rasta! {}
      (fn [group]
        (do-with-question-on-question-on-native-question!
         (fn [card-id]
           (let [id                                     (card-sandbox! group card-id)
                 _                                      (conversion/convert-card-sandboxes!)
                 {query :dataset_query, hash :content_hash} (t2/select-one :model/Sandbox :id id)]
             (is (= ["ID" "NAME" "CATEGORY_ID"]
                    (map :name (get-in query [:stages 0 :lib/stage-metadata :columns]))))
             (testing "re-saving the query an admin reads back"
               (let [{api-query :dataset_query} (mt/user-http-request :crowberto :get 200 (str "mt/gtap/" id))]
                 (mt/user-http-request :crowberto :put 200 (str "mt/gtap/" id) {:dataset_query api-query}))
               (is (= hash (t2/select-one-fn :content_hash :model/Sandbox :id id)))
               (is (= venues-above-95 (venues-rows))))
             (testing "re-hashing the query as read, by changing and restoring the remappings"
               (sandbox/update-sandboxes! [{:id id, :attribute_remappings {"cat" [:dimension [:field (mt/id :venues :id) nil]]}}])
               (is (not= hash (t2/select-one-fn :content_hash :model/Sandbox :id id)))
               (sandbox/update-sandboxes! [{:id id, :attribute_remappings {}}])
               (is (= hash (t2/select-one-fn :content_hash :model/Sandbox :id id)))))))))))

(defn- rows-as-admin [query]
  (mt/with-test-user :crowberto
    (mt/rows (qp/process-query (lib/order-by query (id-field :venues))))))

(defn- venues-join-question [native-id]
  (let [mp     (mt/metadata-provider)
        native (lib.metadata/card mp native-id)
        query  (venues-query)
        rhs    (m/find-first #(= "ID" (:name %)) (lib/join-condition-rhs-columns query native nil nil))]
    (lib/join query (lib/with-join-strategy (lib/join-clause native [(lib/= (id-field :venues) rhs)]) :inner-join))))

(deftest question-joining-a-native-question-is-converted-test
  (testing "A sandbox read through an MBQL question joining a native question with saved columns works converted"
    (with-sandboxed-rasta! {}
      (fn [group]
        (do-with-native-venues-question!
         (fn [native-id]
           (do-with-question!
            (venues-join-question native-id)
            (fn [card-id]
              (check-converted-rows! group card-id (rows-as-admin (id-above-query 95)))))))))))

(deftest sandbox-saved-during-conversion-is-not-overwritten-test
  (testing "A sandbox an admin saves while conversion is running keeps what the admin saved"
    (with-sandboxed-rasta! {}
      (fn [group]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (id-above-query 95)}]
          (let [id    (card-sandbox! group card-id)
                close (mt/original-fn #'closed-query/close)]
            (mt/with-dynamic-fn-redefs [closed-query/close (fn [query]
                                                             (mt/user-http-request :crowberto :put 200
                                                                                   (str "mt/gtap/" id)
                                                                                   {:dataset_query nil})
                                                             (close query))]
              (conversion/convert-card-sandboxes!))
            (is (=? {:conversion_state :closed, :dataset_query nil, :card_id nil}
                    (t2/select-one :model/Sandbox :id id)))))))))
