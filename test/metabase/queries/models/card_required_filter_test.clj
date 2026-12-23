(ns metabase.queries.models.card-required-filter-test
  "Saving a question whose query starts from a Table with a required filter. The shared setup is the Table `orders`
  with a required filter on `created_at`, and `Orders by month`, a question on `orders` with no date filter saved
  before the rule."
  {:clj-kondo/config '{:lint-as {metabase.queries.models.card-required-filter-test/with-rule clojure.core/fn}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.documents.prose-mirror :as prose-mirror]
   [metabase.events.test-util :as events.tu]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   ;; Register the MCP tools these tests call.
   [metabase.mcp.v2.tools.duplicate]
   [metabase.mcp.v2.tools.question]
   [metabase.metabot.test-util :as metabot.tu]
   [metabase.metabot.tools.save-entity :as save-entity]
   [metabase.metabot.tools.shared :as shared]
   [metabase.queries.models.card :as card]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(comment metabase.mcp.v2.tools.duplicate/keep-me metabase.mcp.v2.tools.question/keep-me)

(defn- mp [] (lib-be/application-database-metadata-provider (mt/id)))

(defn- orders [] (lib/query (mp) (lib.metadata/table (mp) (mt/id :orders))))

(defn- orders-column [query column-name]
  (m/find-first #(and (= column-name (:name %)) (= :source/table-defaults (:lib/source %)))
                (lib/filterable-columns query)))

(defn- with-filter
  "`query` with a first-stage filter on its `CREATED_AT` column."
  [query]
  (lib/filter query 0 (lib/> (orders-column query "CREATED_AT") "1900-01-01")))

(defn- orders-by-month
  "An `orders` query with no date filter."
  []
  (-> (orders)
      (lib/aggregate (lib/count))
      (lib/breakout (lib/with-temporal-bucket (orders-column (orders) "CREATED_AT") :month))))

(defn- body-query [query] (dissoc query :lib/metadata))

(defn- legacy-orders
  "An unfiltered `orders` query in the legacy form that API clients can still send."
  []
  {:database (mt/id) :type :query :query {:source-table (mt/id :orders)}})

(defn- card-body [query & {:as extra}]
  (merge {:name                   (mt/random-name)
          :type                   "question"
          :display                "table"
          :visualization_settings {}
          :dataset_query          (body-query query)}
         extra))

(defn- rule-set-at
  "When the tests set a rule: a minute ago. A Card's `created_at` comes from the app DB's clock and the rule's time
  from the JVM's, so a Card created right after a rule set now can read as created before it."
  []
  (t/minus (t/offset-date-time) (t/minutes 1)))

(defn- do-with-rule!
  "Run `thunk` with a required filter on the Field `column` of `orders` set at `set-at`."
  [column set-at thunk]
  (mt/with-temp-vals-in-db :model/Table (mt/id :orders) {:required_filter_field_id (mt/id :orders column)
                                                         :required_filter_set_at   set-at}
    (thunk)))

(defmacro ^:private with-rule
  "Run `body` with the required filter of `orders` on `created_at`, set a minute ago, and `card-id` bound to the id of
  `Orders by month`, a question on `orders` with no date filter saved before the rule."
  [[card-id] & body]
  `(mt/with-model-cleanup [:model/Card :model/Dashboard :model/Document]
     (mt/with-temp [:model/Card {~card-id :id} {:name          "Orders by month"
                                                :dataset_query (orders-by-month)
                                                :created_at    (t/minus (t/offset-date-time) (t/days 1))}]
       (do-with-rule! :created_at (rule-set-at) (fn [] ~@body)))))

(def ^:private violation-message "Queries on Orders need a filter.")

(defn- violation-of-orders?
  "Whether `body`, the body of a 400 response, is the message that names `orders`."
  [body]
  (= violation-message body))

(defn- names-the-violation? [text] (str/includes? text violation-message))

;;; ------------------------------------------- A question saved before the rule ------------------------------------

(deftest ^:synchronized pre-existing-question-edits-save-test
  (with-rule [card-id]
    (testing "a change of its query with no date filter saves"
      (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                            {:dataset_query (body-query (lib/limit (orders-by-month) 10))}))
    (testing "adding a date filter and then removing it saves"
      (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                            {:dataset_query (body-query (with-filter (orders-by-month)))})
      (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                            {:dataset_query (body-query (orders-by-month))}))))

(deftest ^:synchronized copy-after-rule-is-new-test
  (with-rule [card-id]
    (let [copy (mt/user-http-request :crowberto :post 200 (format "card/%d/copy" card-id))]
      (testing "a change of the copy's query with no date filter is rejected"
        (is (violation-of-orders?
             (mt/user-http-request :crowberto :put 400 (str "card/" (:id copy))
                                   {:dataset_query (body-query (lib/limit (orders-by-month) 10))}))))
      (testing "a change of the copy that leaves its query alone saves"
        (mt/user-http-request :crowberto :put 200 (str "card/" (:id copy)) {:name "Renamed copy"})
        (let [stored (mt/user-http-request :crowberto :get 200 (str "card/" (:id copy)))]
          (mt/user-http-request :crowberto :put 200 (str "card/" (:id copy))
                                {:name "Renamed again" :dataset_query (:dataset_query stored)}))))))

(deftest ^:synchronized old-question-moved-onto-the-table-test
  (with-rule [_]
    (testing "an old question that joins `orders`, changed to start from `orders` with no date filter, is rejected"
      (let [joined (lib/join (lib/query (mp) (lib.metadata/table (mp) (mt/id :products)))
                             (lib/join-clause (lib.metadata/table (mp) (mt/id :orders))
                                              [(lib/= (lib.metadata/field (mp) (mt/id :products :id))
                                                      (lib.metadata/field (mp) (mt/id :orders :product_id)))]))]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query joined
                                                  :created_at    (t/minus (t/offset-date-time) (t/days 1))}]
          (is (violation-of-orders?
               (mt/user-http-request :crowberto :put 400 (str "card/" card-id)
                                     {:dataset_query (body-query (orders))}))))))))

;;; ---------------------------------------------------- New queries -----------------------------------------------

(deftest ^:synchronized unfiltered-create-is-rejected-test
  (with-rule [_]
    (let [before (t2/count :model/Card)]
      (testing "the 400 names the Table"
        (is (violation-of-orders? (mt/user-http-request :crowberto :post 400 "card" (card-body (orders))))))
      (testing "a legacy query is rejected the same way"
        (is (violation-of-orders? (mt/user-http-request :crowberto :post 400 "card" (card-body (legacy-orders))))))
      (testing "no question is saved"
        (is (= before (t2/count :model/Card)))))))

(deftest ^:synchronized removing-the-filter-from-a-new-question-test
  (with-rule [_]
    (let [created (mt/user-http-request :crowberto :post 200 "card" (card-body (with-filter (orders))))]
      (is (violation-of-orders?
           (mt/user-http-request :crowberto :put 400 (str "card/" (:id created))
                                 {:dataset_query (body-query (orders))}))))))

(deftest ^:synchronized question-on-a-pre-existing-question-saves-test
  (with-rule [card-id]
    (testing "a new question with no date filter saves when it starts from a question saved before the rule"
      (let [query   (lib/query (mp) (lib.metadata/card (mp) card-id))
            created (mt/user-http-request :crowberto :post 200 "card" (card-body query))]
        (testing "a change of its query saves"
          (mt/user-http-request :crowberto :put 200 (str "card/" (:id created))
                                {:dataset_query (body-query (lib/limit query 10))}))))))

(deftest ^:synchronized any-first-stage-filter-runs-and-saves-test
  (mt/with-temp [:model/Segment {segment-id :id} {:name       "Big orders"
                                                  :table_id   (mt/id :orders)
                                                  :definition
                                                  (let [query (orders)]
                                                    (lib/filter query (lib/> (orders-column query "QUANTITY") 4)))}]
    (with-rule [_]
      (doseq [[description query] [["a filter on another column"
                                    (lib/filter (orders) (lib/> (orders-column (orders) "TOTAL") 0))]
                                   ["only a segment"
                                    (lib/filter (orders) (lib.metadata/segment (mp) segment-id))]]]
        (testing description
          (is (=? {:status "completed"}
                  (mt/user-http-request :crowberto :post 202 "dataset" (body-query (lib/limit query 1)))))
          (is (=? {:id pos-int?}
                  (mt/user-http-request :crowberto :post 200 "card" (card-body query)))))))))

;;; ---------------------------------------------------- Write paths -----------------------------------------------

(deftest ^:synchronized write-paths-reject-an-unfiltered-question-test
  (with-rule [_]
    (let [before (t2/count :model/Card)]
      (testing "the Metabot save tool"
        (let [query (orders)
              chart {:chart_id               "c-1"
                     :query_id               "q-1"
                     :queries                [query]
                     :visualization_settings {:chart_type :table}}]
          (binding [shared/*memory-atom* (atom {:state   {:queries {"q-1" query}
                                                          :charts  {"c-1" chart}}
                                                :context {}})]
            (mt/with-current-user (mt/user->id :crowberto)
              (is (=? {:class :recoverable
                       :text  names-the-violation?}
                      (metabot.tu/tool-failure save-entity/save-entity-tool
                                               {:chart_id    "c-1"
                                                :name        "Metabot question"
                                                :description "Orders"
                                                :destination {:target_type "collection"}})))))))
      (testing "the MCP question tool"
        (mt/with-current-user (mt/user->id :crowberto)
          (is (=? {:isError true
                   :content [{:text names-the-violation?}]}
                  (:result (registry/call-tool v2.tu/all-scopes (str (random-uuid)) "question_write"
                                               {:method "create"
                                                :name   "MCP question"
                                                :query  {:database (mt/id)
                                                         :stages   [{:source-table (mt/id :orders)}]}}))))))
      (mt/with-temp [:model/Collection {coll-id :id} {}]
        (testing "a dashboard that creates a filtered question and then an unfiltered one"
          (is (violation-of-orders?
               (mt/user-http-request :crowberto :post 400 (str "dashboard/save/collection/" coll-id)
                                     {:name      "Transient dashboard"
                                      :dashcards [{:row 0 :col 0 :size_x 4 :size_y 4
                                                   :card (card-body (with-filter (orders)))}
                                                  {:row 4 :col 0 :size_x 4 :size_y 4
                                                   :card (card-body (orders))}]}))))
        (testing "a document that creates a question"
          (is (violation-of-orders?
               (mt/user-http-request :crowberto :post 400 "document/"
                                     {:name          "Document with a new question"
                                      :document      {:type    "doc"
                                                      :content [{:type "cardEmbed" :attrs {:id -1 :name nil}}]}
                                      :collection_id coll-id
                                      :cards         {-1 (card-body (orders))}})))))
      (testing "no question is saved"
        (is (= before (t2/count :model/Card)))))))

(deftest ^:synchronized source-card-id-does-not-make-a-copy-test
  (with-rule [card-id]
    (is (violation-of-orders?
         (mt/user-http-request :crowberto :post 400 "card" (card-body (orders) :source_card_id card-id))))))

(deftest ^:synchronized source-card-id-with-the-stored-query-makes-a-copy-test
  (with-rule [card-id]
    (mt/with-temp [:model/Collection {coll-id :id} {}]
      (let [source (mt/user-http-request :crowberto :get 200 (str "card/" card-id))
            copy   (mt/user-http-request :crowberto :post 200 "card"
                                         (card-body (:dataset_query source)
                                                    :source_card_id card-id
                                                    :name           "Copy of Orders by month"
                                                    :description    "A copy"
                                                    :collection_id  coll-id))]
        (testing "the copy keeps the name, description and Collection of the request"
          (is (=? {:name "Copy of Orders by month" :description "A copy" :collection_id coll-id} copy)))
        (testing "the copy is a new question: a change of its query with no date filter is rejected"
          (is (violation-of-orders?
               (mt/user-http-request :crowberto :put 400 (str "card/" (:id copy))
                                     {:dataset_query (body-query (lib/limit (orders-by-month) 10))}))))))))

;;; ------------------------------------------------------ Copies --------------------------------------------------

(deftest ^:synchronized copies-are-not-checked-test
  (with-rule [card-id]
    (testing "a question copy"
      (mt/user-http-request :crowberto :post 200 (format "card/%d/copy" card-id)))
    (testing "an MCP duplicate"
      (mt/with-current-user (mt/user->id :crowberto)
        (is (not (:isError (:result (registry/call-tool v2.tu/all-scopes nil "duplicate_content"
                                                        {:type "question" :id card-id})))))))
    (testing "the questions that a dashboard copy duplicates"
      (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                     :model/DashboardCard _                  {:dashboard_id dashboard-id :card_id card-id}]
        (let [copy (mt/user-http-request :crowberto :post 200 (format "dashboard/%d/copy" dashboard-id)
                                         {:is_deep_copy true})]
          (is (not= card-id (t2/select-one-fn :card_id :model/DashboardCard :dashboard_id (:id copy)))))))
    (testing "the questions that a document copy duplicates"
      (mt/with-temp [:model/Document {doc-id :id} {:name         "Source"
                                                   :content_type prose-mirror/prose-mirror-content-type}
                     :model/Card     {in-doc :id} {:name          "In the document"
                                                   :document_id   doc-id
                                                   :dataset_query (orders-by-month)
                                                   :created_at    (t/minus (t/offset-date-time) (t/days 1))}]
        (t2/update! :model/Document :id doc-id
                    {:document {:type "doc" :content [{:type "cardEmbed" :attrs {:id in-doc :name nil}}]}})
        (let [copy (mt/user-http-request :crowberto :post 200 (format "document/%d/copy" doc-id) {})]
          (is (= 1 (t2/count :model/Card :document_id (:id copy)))))))
    (testing "the copy a document makes of an embedded saved question"
      (let [doc (mt/user-http-request :crowberto :post 200 "document/"
                                      {:name     "Document with an embedded question"
                                       :document {:type    "doc"
                                                  :content [{:type "cardEmbed" :attrs {:id card-id :name nil}}]}})]
        (is (= 1 (t2/count :model/Card :document_id (:id doc))))))))

;;; --------------------------------------------- Writes Metabase makes itself -------------------------------------

(deftest ^:synchronized writer-writes-are-not-checked-test
  (with-rule [_]
    (mt/with-current-user (mt/user->id :crowberto)
      (let [row (card/new-card-row (card-body (orders) :type :question :display :table) (mt/user->id :crowberto))]
        (testing "an import creates an unfiltered question"
          (is (= 1 (count (card/create-cards! [row] {:writer :import})))))
        (testing "a revert sets an unfiltered query on a question created after the rule"
          (let [[created] (card/create-cards! [(assoc row :dataset_query (with-filter (orders)))])]
            (card/update-cards! [{:id (:id created) :dataset_query (orders)}] {:writer :revert})
            (is (empty? (-> (t2/select-one-fn :dataset_query :model/Card :id (:id created))
                            lib-be/query-first-stage
                            :filters)))))))))

;;; -------------------------------------------------- Statement counts --------------------------------------------

(defn- statement-counts!
  "The statements of a create of `n` Cards with `query`, and of the update of their query to `new-query`."
  [n query new-query]
  (mt/with-current-user (mt/user->id :crowberto)
    (let [rows    (vec (repeatedly n #(card/new-card-row (card-body query :type :question :display :table)
                                                         (mt/user->id :crowberto))))
          cards   (volatile! nil)
          created (events.tu/statement-count! #(vreset! cards (card/create-cards! rows)))
          updated (events.tu/statement-count!
                   #(card/update-cards! (mapv (fn [c] {:id (:id c) :dataset_query new-query}) @cards)))]
      {:create created :update updated})))

(deftest ^:synchronized statement-counts-do-not-grow-with-rows-test
  (mt/with-model-cleanup [:model/Card]
    (doseq [[description with-rule?] [["with no rule" false] ["on a Table with a rule" true]]]
      (testing description
        (let [counted #(statement-counts! % (with-filter (orders)) (lib/limit (with-filter (orders)) 10))
              run     (fn [thunk]
                        (if with-rule?
                          (do-with-rule! :created_at (rule-set-at) thunk)
                          (thunk)))]
          (run (fn []
                 (counted 1)
                 (is (= (counted 2) (counted 6))))))))))

(deftest ^:synchronized no-rule-save-runs-no-extra-statement-test
  (testing "with no rule, the check adds no app DB statement to POST /api/card or PUT /api/card/:id"
    (mt/with-model-cleanup [:model/Card]
      (let [counts (fn []
                     (let [card    (volatile! nil)
                           created (t2/with-call-count [call-count]
                                     (vreset! card (mt/user-http-request :crowberto :post 200 "card"
                                                                         (card-body (orders) :type :question :display :table)))
                                     (call-count))
                           updated (t2/with-call-count [call-count]
                                     (mt/user-http-request :crowberto :put 200 (str "card/" (:id @card))
                                                           {:dataset_query (body-query (lib/limit (orders) 10))})
                                     (call-count))]
                       {:create created :update updated}))]
        (counts)
        (is (= (mt/with-dynamic-fn-redefs [card/check-required-filters (constantly nil)]
                 (counts))
               (counts)))))))
