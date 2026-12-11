(ns metabase-enterprise.sandbox.query-processor.middleware.sandbox-questions-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase.collections.core :as collections]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.queries.models.card :as card]
   [metabase.queries.test-util :as queries.tu]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn- create-sandbox-question!
  [query]
  (:id (first (card/create-cards! [{:creator_id             (mt/user->id :crowberto)
                                    :database_id            (mt/id)
                                    :display                :table
                                    :visualization_settings {}
                                    :name                   (mt/random-name)
                                    :collection_id          (collections/sandbox-questions-collection-id)
                                    :dataset_query          query}]))))

(defn- point-sandbox-at!
  [group top card-ids]
  (let [sandbox-id (t2/select-one-pk :model/Sandbox :group_id (:id group) :table_id (mt/id :venues))]
    (t2/update! :model/Sandbox :id sandbox-id {:card_id top})
    (t2/update! :model/Card :id [:in (conj card-ids top)] {:sandbox_id sandbox-id})))

(defn- venues-joining-card-query
  [card-id]
  (let [mp     (mt/metadata-provider)
        card   (lib.metadata/card mp card-id)
        query  (queries.tu/venues-query)
        card-id-col (some #(when (= "ID" (:name %)) %) (lib/returned-columns (lib/query mp card)))]
    (lib/join query (-> (lib/join-clause card [(lib/= (lib.metadata/field mp (mt/id :venues :id))
                                                      card-id-col)])
                        (lib/with-join-strategy :inner-join)
                        (lib/with-join-fields :none)))))

(defn- card-joining-venues-query
  [card-id]
  (let [mp          (mt/metadata-provider)
        query       (queries.tu/card-query card-id)
        card-id-col (some #(when (= "ID" (:name %)) %) (lib/returned-columns query))]
    (lib/join query (lib/join-clause (lib.metadata/table mp (mt/id :venues))
                                     [(lib/= card-id-col (lib.metadata/field mp (mt/id :venues :id)))]))))

(defn- native-card-tag-query
  [card-id]
  (lib/native-query (mt/metadata-provider)
                    (format "SELECT * FROM VENUES WHERE ID IN (SELECT ID FROM {{#%d-snapshot}})" card-id)))

(def ^:private top-question-shapes
  {:source-card queries.tu/card-query
   :join        venues-joining-card-query
   :card-tag    native-card-tag-query})

(defn- do-with-layered-sandbox!
  [top-query f]
  (mt/with-model-cleanup [:model/Card]
    (met/with-gtaps! {:gtaps {:venues {}}}
      (let [snapshot (create-sandbox-question! (queries.tu/price-venues-query 1))
            top      (create-sandbox-question! (top-query snapshot))]
        (point-sandbox-at! &group top [snapshot])
        ;; the sandboxes of the current user are cached for the binding: bind it again to read the new card_id
        (mt/with-test-user :rasta
          (f {:snapshot snapshot :top top}))))))

(defn- can-read-card?
  [card-id]
  (:can_read (t2/hydrate (t2/select-one :model/Card :id card-id) :can_read)))

(defn- venue-count-query []
  (lib/aggregate (queries.tu/venues-query) (lib/count)))

(deftest sandboxed-user-runs-layered-sandbox-test
  (doseq [[shape top-query] top-question-shapes]
    (testing shape
      (do-with-layered-sandbox!
       top-query
       (fn [{:keys [snapshot top]}]
         (testing "the sandboxed user cannot read either sandbox question"
           (is (not (can-read-card? snapshot)))
           (is (not (can-read-card? top))))
         (testing "the sandboxed user gets the rows the sandbox lets through"
           (is (= met/price-1-venues (met/venue-count))))
         (testing "through the API too"
           (is (= [[met/price-1-venues]]
                  (mt/rows (mt/user-http-request :rasta :post 202 "dataset" (venue-count-query)))))))))))

(def ^:private venues-in-categories-below-10
  31)

(defn- categories-below-10-query []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :categories)))
        (lib/filter (lib/< (lib.metadata/field mp (mt/id :categories :id)) 10)))))

(deftest native-top-sandbox-question-names-snapshot-the-user-cannot-query-test
  (testing "a native top sandbox question names, in a {{#card}} tag, a snapshot over a table on which the sandboxed group
           has view-data but no create-queries; the sandboxed user still gets the rows"
    (mt/with-model-cleanup [:model/Card]
      (met/with-gtaps! {:gtaps {:venues {}}}
        (let [snapshot (create-sandbox-question! (categories-below-10-query))
              top      (create-sandbox-question!
                        (lib/native-query (mt/metadata-provider)
                                          (format "SELECT * FROM VENUES WHERE CATEGORY_ID IN (SELECT ID FROM {{#%d-snapshot}})"
                                                  snapshot)))]
          (point-sandbox-at! &group top [snapshot])
          (mt/with-test-user :rasta
            (testing "the group views Categories but may not query it"
              (let [user-info         (perms/user-info (mt/user->id :rasta))
                    categories->db-id {(mt/id :categories) (mt/id)}]
                (is (perms/user-has-permission-for-tables? user-info :perms/view-data :unrestricted categories->db-id))
                (is (not (perms/user-has-permission-for-tables? user-info :perms/create-queries :query-builder
                                                                categories->db-id)))))
            (is (= venues-in-categories-below-10 (met/venue-count)))))))))

(defn- create-ordinary-question!
  [query]
  (:id (first (card/create-cards! [{:creator_id             (mt/user->id :crowberto)
                                    :database_id            (mt/id)
                                    :display                :table
                                    :visualization_settings {}
                                    :name                   (mt/random-name)
                                    :collection_id          nil
                                    :dataset_query          query}]))))

(defn- insert-ordinary-question!
  "An ordinary question of `query`, inserted with no write check, as one saved before the card write refused an
  ordinary question that reads a sandbox question."
  [query]
  (t2/insert-returning-pk! :model/Card (merge (mt/with-temp-defaults :model/Card)
                                              {:database_id (mt/id), :collection_id nil, :dataset_query query})))

(defn- forge-sandbox-mark
  [query]
  (update query :stages (fn [stages] (mapv #(assoc % :query-permissions/sandboxed-table (mt/id :venues)) stages))))

(def ^:private user-query-shapes
  "`:native?` shapes need native permissions, which a sandboxed user never has."
  {:source-card               {:query queries.tu/card-query}
   :source-card-joining-table {:query card-joining-venues-query}
   :join                      {:query venues-joining-card-query}
   :nested-in-readable-card   {:query (fn [card-id] (queries.tu/card-query (insert-ordinary-question! (queries.tu/card-query card-id))))}
   :card-tag                  {:query native-card-tag-query, :native? true}
   :forged-mark-source-card   {:query (comp forge-sandbox-mark queries.tu/card-query)}
   :forged-mark-join          {:query (comp forge-sandbox-mark venues-joining-card-query)}})

(defn- refused?
  [query]
  (try
    (qp/process-query query)
    false
    (catch clojure.lang.ExceptionInfo e
      (boolean (re-find #"(?i)permission" (ex-message e))))))

(defn- check-user-queries
  [{:keys [sandbox-question ordinary native-allowed?]}]
  (doseq [[shape {:keys [query native?]}] user-query-shapes]
    (testing shape
      (when (or native-allowed? (not native?))
        (testing "control: the same query naming an ordinary question runs"
          (is (not (refused? (query ordinary))))))
      (testing "the query naming a sandbox question is refused"
        (is (refused? (query sandbox-question)))))))

(deftest sandboxed-user-query-naming-sandbox-question-is-refused-test
  (do-with-layered-sandbox!
   queries.tu/card-query
   (fn [{:keys [snapshot top]}]
     (let [ordinary (create-ordinary-question! (queries.tu/price-venues-query 1))]
       (doseq [[label sandbox-question] {"a snapshot" snapshot, "the top sandbox question" top}]
         (testing label
           (check-user-queries {:sandbox-question sandbox-question
                                :ordinary         ordinary
                                :native-allowed?  false})))
       (testing "an ordinary question built on a sandbox question is refused when the user runs it as a saved question"
         (let [wrapper (insert-ordinary-question! (queries.tu/card-query snapshot))]
           (is (= (format "You do not have permissions to view Card %d." snapshot)
                  (:error (mt/user-http-request :rasta :post 403 (format "card/%d/query" wrapper)))))
           (testing "control: an ordinary question built on an ordinary question runs"
             (is (= "completed" (:status (mt/user-http-request :rasta :post 202
                                                               (format "card/%d/query" (create-ordinary-question! (queries.tu/card-query ordinary))))))))))
       (testing "a forged mark sent through the API is refused"
         (mt/user-http-request :rasta :post 403 "dataset" (forge-sandbox-mark (venues-joining-card-query snapshot))))))))

(deftest non-sandboxed-user-query-naming-sandbox-question-is-refused-test
  (mt/with-model-cleanup [:model/Card]
    (let [sandbox-question (create-sandbox-question! (queries.tu/price-venues-query 1))
          ordinary         (create-ordinary-question! (queries.tu/price-venues-query 1))]
      (mt/with-test-user :rasta
        (testing "Rasta is not sandboxed and has native access"
          (is (not (perms/sandboxed-user-for-db? (mt/id))))
          (is (not (refused? (lib/native-query (mt/metadata-provider) "SELECT 1")))))
        (check-user-queries {:sandbox-question sandbox-question
                             :ordinary         ordinary
                             :native-allowed?  true})))))
