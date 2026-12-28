(ns ^:mb/driver-tests metabase.queries-rest.api.card-test
  "Tests for /api/card endpoints."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.queries-rest.api.card-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.queries-rest.api.card-test]}}}}}}
  (:require
   [buddy.sign.jwt :as jwt]
   [clojure.data.csv :as csv]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojure.tools.macro :as tools.macro]
   [dk.ative.docjure.spreadsheet :as spreadsheet]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.api.macros :as api.macros]
   [metabase.api.open-api :as open-api]
   [metabase.api.response :as api.response]
   [metabase.api.test-util :as api.test-util]
   [metabase.audit-app.core :as audit]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.content-verification.models.moderation-review :as moderation-review]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.events.core :as events]
   [metabase.events.test-util :as events.tu]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.analysis :as lib.analysis]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.column :as lib.metadata.column]
   [metabase.models.interface :as mi]
   [metabase.native-query-snippets.models.native-query-snippet :as snippet]
   [metabase.notification.api.notification-test :as api.notification-test]
   [metabase.notification.test-util :as notification.tu]
   [metabase.parameters.custom-values :as custom-values]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.public-sharing.test-util :as public-sharing.test-util]
   [metabase.queries-rest.api.card :as api.card]
   [metabase.queries.card :as queries.card]
   [metabase.queries.models.card :as card]
   [metabase.queries.models.card.metadata :as card.metadata]
   [metabase.queries.schema :as queries.schema]
   [metabase.query-processor.card :as qp.card]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.core :as qp]
   [metabase.query-processor.middleware.constraints :as qp.constraints]
   [metabase.query-processor.parameters.dates :as params.dates]
   [metabase.query-processor.pivot.test-util :as api.pivots]
   [metabase.revisions.models.revision :as revision]
   [metabase.revisions.test-util :as revisions.tu]
   [metabase.test :as mt]
   [metabase.test.data.users :as test.users]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr]
   [metabase.util.random :as u.random]
   [metabase.warehouses.models.database :as database]
   [ring.util.codec :as codec]
   [toucan2.core :as t2])
  (:import
   (java.io ByteArrayInputStream)
   (org.apache.poi.ss.usermodel DataFormatter)))

(set! *warn-on-reflection* true)

(comment api.card/keep-me)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              Helper Fns & Macros                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- count-base-type []
  (-> (mt/run-mbql-query venues {:aggregation [[:count]]}) :data :cols first :base_type))

(def card-defaults
  "The default card params."
  {:archived               false
   :collection_id          nil
   :collection_position    nil
   :dataset_query          {}
   :type                   "question"
   :description            nil
   :display                "scalar"
   :enable_embedding       false
   :embedding_type         nil
   :initially_published_at nil
   :entity_id              nil
   :embedding_params       nil
   :made_public_by_id      nil
   :parameters             []
   :parameter_mappings     []
   :moderation_reviews     ()
   :public_uuid            nil
   :query_type             nil
   :cache_ttl              nil
   :average_query_time     nil
   :last_query_start       nil
   :result_metadata        nil
   :cache_invalidated_at   nil
   :view_count             0
   :archived_directly      false})

;; Used in dashboard tests
(def card-defaults-no-hydrate
  (dissoc card-defaults :average_query_time :last_query_start))

(defn mbql-count-query
  ([]
   (mbql-count-query (mt/id) (mt/id :venues)))

  ([db-or-id table-or-id]
   {:database (u/the-id db-or-id)
    :type     :query
    :query    {:source-table (u/the-id table-or-id)
               :aggregation  [[:count]]}}))

(defn mbql5-count-query
  ([]
   (mbql5-count-query (mt/id) (mt/id :venues)))

  ([db-or-id table-or-id]
   (let [metadata-provider (lib-be/application-database-metadata-provider (u/the-id db-or-id))
         venues            (lib.metadata/table metadata-provider (u/the-id table-or-id))
         query             (lib/query metadata-provider venues)]
     (lib/aggregate query (lib/count)))))

(defn card-with-name-and-query
  ([]
   (card-with-name-and-query (mt/random-name)))

  ([card-name]
   (card-with-name-and-query card-name (mbql-count-query)))

  ([card-name query]
   {:name                   card-name
    :display                "scalar"
    :dataset_query          query
    :visualization_settings {:global {:title nil}}}))

(defn- do-with-temp-native-card
  [f]
  (mt/with-temp [:model/Database   db    {:details (:details (mt/db)), :engine :h2}
                 :model/Table      _     {:db_id (u/the-id db), :name "CATEGORIES"}
                 :model/Card      card  {:dataset_query {:database (u/the-id db)
                                                         :type     :native
                                                         :native   {:query "SELECT COUNT(*) FROM CATEGORIES;"}}}]
    (f db card)))

(defmacro ^:private with-temp-native-card
  {:style/indent 1}
  [[db-binding card-binding] & body]
  `(do-with-temp-native-card (fn [~(or db-binding '_) ~(or card-binding '_)]
                               ~@body)))

(defn do-with-cards-in-a-collection! [card-or-cards-or-ids grant-perms-fn! f]
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection collection]
      ;; put all the Card(s) in our temp `collection`
      (doseq [card-or-id (if (sequential? card-or-cards-or-ids)
                           card-or-cards-or-ids
                           [card-or-cards-or-ids])]
        (t2/update! :model/Card :id (u/the-id card-or-id) {:collection_id (u/the-id collection)}))
      ;; now use `grant-perms-fn!` to grant appropriate perms
      (grant-perms-fn! (perms-group/all-users) collection)
      ;; call (f)
      (f))))

(defmacro with-cards-in-readable-collection!
  "Execute `body` with `card-or-cards-or-ids` added to a temporary Collection that All Users have read permissions for."
  {:style/indent 1}
  [card-or-cards-or-ids & body]
  `(do-with-cards-in-a-collection! ~card-or-cards-or-ids perms/grant-collection-read-permissions! (fn [] ~@body)))

(defmacro with-cards-in-writeable-collection!
  "Execute `body` with `card-or-cards-or-ids` added to a temporary Collection that All Users have *write* permissions
  for."
  {:style/indent 1}
  [card-or-cards-or-ids & body]
  `(do-with-cards-in-a-collection! ~card-or-cards-or-ids perms/grant-collection-readwrite-permissions! (fn [] ~@body)))

(defn- do-with-temp-native-card-with-params [f]
  (mt/with-temp
    [:model/Database   db    {:details (:details (mt/db)), :engine :h2}
     :model/Table      _     {:db_id (u/the-id db), :name "VENUES"}
     :model/Card      card  {:dataset_query
                             {:database (u/the-id db)
                              :type     :native
                              :native   {:query         "SELECT COUNT(*) FROM VENUES WHERE CATEGORY_ID = {{category}};"
                                         :template-tags {:category {:id           "_CATEGORY_ID_"
                                                                    :name         "category"
                                                                    :display_name "Category"
                                                                    :type         "number"
                                                                    :required     true}}}}}]
    (f db card)))

(defmacro ^:private with-temp-native-card-with-params {:style/indent 1} [[db-binding card-binding] & body]
  `(do-with-temp-native-card-with-params (fn [~(or db-binding '_) ~(or card-binding '_)] ~@body)))

(deftest blank-card-name-test
  (testing "a whitespace-only name is refused on create and update"
    (is (contains? (:errors (mt/user-http-request :crowberto :post 400 "card" {:name "   "})) :name))
    (mt/with-temp [:model/Card {:keys [id]} {}]
      (is (contains? (:errors (mt/user-http-request :crowberto :put 400 (str "card/" id) {:name "   "})) :name))
      (is (=? {:name "Renamed"}
              (mt/user-http-request :crowberto :put 200 (str "card/" id) {:name "Renamed"}))))))

(deftest ^:parallel run-query-with-parameters-test
  (testing "POST /api/card/:id/query"
    (testing "should respect `:parameters`"
      (with-temp-native-card-with-params [{db-id :id} {card-id :id}]
        (is (=? {:database_id db-id
                 :row_count   1
                 :data        {:rows [[8]]}}
                (mt/user-http-request
                 :rasta :post 202 (format "card/%d/query" card-id)
                 {:parameters [{:id     "_CATEGORY_ID_"
                                :type   :number
                                :target [:variable [:template-tag :category]]
                                :value  2}]})))))))

(defn- venues-count-query
  "A count over venues. Built with Lib rather than `mt/mbql-query`, which is deprecated for new
  tests in favour of generating MBQL through Lib."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/aggregate (lib/count)))))

(deftest ^:parallel card-query-cached-stored-result-pairing-test
  (testing "POST /api/card/:card-id/query with `stored_result_id`"
    (let [result-bytes (qp/do-with-serialization
                        (fn [in result-fn]
                          (in {:data {:cols [{:name "count"}] :rows [[7]]} :row_count 1 :status :completed})
                          (result-fn)))
          count-query  (venues-count-query)]
      (mt/with-temp [:model/Card card {:dataset_query count-query}
                     :model/Card other-card {:dataset_query count-query}
                     :model/StoredResult sr {:result_data       result-bytes
                                             :creator_id        (mt/user->id :crowberto)
                                             :database_id       (mt/id)
                                             :dataset_query     count-query
                                             :data_access_token {}}
                     :model/StoredResultUse _ {:stored_result_id (:id sr) :card_id (:id card)}]
        (testing "serves the cached snapshot when the (card, stored_result) pairing exists in stored_result_use"
          (is (=? {:status    "completed"
                   :row_count 1
                   :data      {:rows [[7]]}}
                  (mt/user-http-request :rasta :post 200 (format "card/%d/query" (:id card))
                                        {:stored_result_id (:id sr)}))))
        (testing "404s when the stored result is not paired with the read-checked card — a readable card must
                  not serve as a skeleton key for arbitrary snapshot ids"
          (is (= "Not found."
                 (mt/user-http-request :rasta :post 404 (format "card/%d/query" (:id other-card))
                                       {:stored_result_id (:id sr)}))))
        (testing "404s for a nonexistent stored result id"
          (is (= "Not found."
                 (mt/user-http-request :rasta :post 404 (format "card/%d/query" (:id card))
                                       {:stored_result_id Integer/MAX_VALUE}))))))))

(deftest ^:parallel card-query-cached-stored-result-gates-the-creator-too-test
  (testing "POST /api/card/:card-id/query applies the cached-read gate to the snapshot's own creator —
            having created a snapshot is not a permanent pass to it, since the creator's own permissions
            may have narrowed since it was taken"
    (let [result-bytes (qp/do-with-serialization
                        (fn [in result-fn]
                          (in {:data {:cols [{:name "count"}] :rows [[7]]} :row_count 1 :status :completed})
                          (result-fn)))
          count-query  (venues-count-query)]
      (mt/with-temp [:model/Card card {:dataset_query count-query}
                     ;; A nil token is what the gate treats as "lens unknowable" and denies.
                     :model/StoredResult sr {:result_data       result-bytes
                                             :creator_id        (mt/user->id :rasta)
                                             :database_id       (mt/id)
                                             :dataset_query     count-query
                                             :data_access_token nil}
                     :model/StoredResultUse _ {:stored_result_id (:id sr) :card_id (:id card)}]
        (is (mt/user-http-request :rasta :post 403 (format "card/%d/query" (:id card))
                                  {:stored_result_id (:id sr)})
            "the creator is gated like any other viewer")))))

(deftest ^:parallel card-query-cached-stored-result-gates-every-paired-snapshot-test
  (testing "POST /api/card/:card-id/query gates every snapshot the card renders from, not just the requested one —
            a composite blob draws its rows from all of them, while describing itself with only the first source's
            query and lens"
    (let [result-bytes (qp/do-with-serialization
                        (fn [in result-fn]
                          (in {:data {:cols [{:name "count"}] :rows [[7]]} :row_count 1 :status :completed})
                          (result-fn)))
          count-query  (venues-count-query)
          snapshot     {:result_data       result-bytes
                        :creator_id        (mt/user->id :crowberto)
                        :database_id       (mt/id)
                        :dataset_query     count-query
                        :data_access_token {}}]
      (mt/with-temp [:model/Card card {:dataset_query count-query}
                     :model/StoredResult composite snapshot
                     :model/StoredResult source    (assoc snapshot :data_access_token nil)
                     :model/StoredResultUse _ {:stored_result_id (:id composite) :card_id (:id card)}
                     :model/StoredResultUse _ {:stored_result_id (:id source)    :card_id (:id card)}]
        (is (mt/user-http-request :rasta :post 403 (format "card/%d/query" (:id card))
                                  {:stored_result_id (:id composite)})
            "denied because one of the card's source snapshots is not viewable, even though the requested row is")))))
(deftest dashboard-context-metric-query-uses-default-dimension-test
  (testing "POST card query endpoints use the metric's default dimension on dashboards (UXW-4769, UXW-4771, UXW-4958)"
    (mt/dataset test-data
      (let [mp           (mt/metadata-provider)
            orders       (lib.metadata/table mp (mt/id :orders))
            created-at   (lib.metadata/field mp (mt/id :orders :created_at))
            product-id   (lib.metadata/field mp (mt/id :orders :product_id))
            dimension-id (str (random-uuid))
            dimension    {:id             dimension-id
                          :display-name   "Product ID"
                          :effective-type :type/Integer
                          :semantic-type  :type/FK
                          :status         :status/active
                          :sources        [{:type :field, :field-id (mt/id :orders :product_id)}]}]
        (mt/with-temp [:model/Card {metric-id :id}
                       {:name               "Orders metric"
                        :type               :metric
                        :display            :line
                        :database_id        (mt/id)
                        :table_id           (mt/id :orders)
                        :dataset_query      (-> (lib/query mp orders)
                                                (lib/aggregate (lib/count))
                                                (lib/breakout (lib/with-temporal-bucket created-at :month)))
                        :dimensions         [dimension]
                        :dimension_mappings [{:type         :table
                                              :table-id     (mt/id :orders)
                                              :dimension-id dimension-id
                                              :target       (lib/ref product-id)}]}
                       :model/Dashboard {dashboard-id :id} {}]
          (let [path            (format "card/%d/query" metric-id)
                canonical      (mt/user-http-request :crowberto :post 202 path)
                stored-metadata (t2/select-one-fn :result_metadata :model/Card :id metric-id)]
            (is (= "CREATED_AT" (-> canonical mt/cols first :name)))
            (testing "without a curated default, dashboards keep the saved breakout"
              (is (= "CREATED_AT" (-> (mt/user-http-request :crowberto :post 202 path {:dashboard_id dashboard-id})
                                      mt/cols first :name))))
            (t2/update! :model/Card :id metric-id {:dimensions [(assoc dimension :default true)]})
            (doseq [query-path [path (format "card/pivot/%d/query" metric-id)]]
              (let [result (mt/user-http-request :crowberto :post 202 query-path {:dashboard_id dashboard-id})]
                (is (= "PRODUCT_ID" (-> result mt/cols first :name)))
                (is (= stored-metadata
                       (t2/select-one-fn :result_metadata :model/Card :id metric-id)))))
            (testing "the removed collection preview flag is ignored, so the query keeps its saved breakout"
              (is (= "CREATED_AT" (-> (mt/user-http-request :crowberto :post 202 path {:collection_preview true})
                                      mt/cols first :name))))
            (t2/update! :model/Card :id metric-id {:dimensions [(assoc dimension
                                                                       :default true
                                                                       :status :status/orphaned)]})
            (testing "an orphaned default keeps the saved dashboard breakout"
              (is (= "CREATED_AT" (-> (mt/user-http-request :crowberto :post 202 path {:dashboard_id dashboard-id})
                                      mt/cols first :name))))
            (is (= stored-metadata
                   (t2/select-one-fn :result_metadata :model/Card :id metric-id)))
            (mt/user-http-request :crowberto :post 404 path {:dashboard_id Integer/MAX_VALUE})))))))

(deftest execute-card-with-default-parameters-test
  (testing "GET /api/card/:id/query with parameters with default values"
    (mt/with-temp
      [:model/Card card {:dataset_query
                         {:database (mt/id)
                          :type     :native
                          :native   {:query         "SELECT id FROM venues where {{venue_id}}"
                                     :template-tags {"venue_id" {:field-id (mt/id :venues :id),
                                                                 :display-name "Venue ID",
                                                                 :id           "_VENUE_ID_",
                                                                 :name         "venue_id",
                                                                 :required     false,
                                                                 :default      [1]
                                                                 :type         :dimension,
                                                                 :widget-type  :id}}}}}]
      (let [request (fn [body]
                      (mt/user-http-request :rasta :post 202 (format "card/%d/query" (:id card)) body))]
        (testing "the default can be overridden"
          (is (= [[2]]
                 (mt/rows (request {:parameters [{:id    "_VENUE_ID_"
                                                  :target ["dimension" ["template-tag" "venue_id"]],
                                                  :type  "id"
                                                  :value 2}]})))))
        (testing "the default should apply if no param value is provided"
          (is (= [[1]]
                 (mt/rows (request {:parameters []}))))
          (testing "check this is the same result as when the default value is provided"
            (is (= [[1]]
                   (mt/rows (request {:parameters [{:id     "_VENUE_ID_",
                                                    :target ["dimension" ["template-tag" "venue_id"]],
                                                    :type   "id",
                                                    :value  1}]}))))))
        (testing "the field filter should not apply if the parameter has a nil value"
          (is (= 100 (count (mt/rows (request {:parameters [{:id     "_VENUE_ID_",
                                                             :target ["dimension" ["template-tag" "venue_id"]],
                                                             :type   "id",
                                                             :value  nil}]}))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                           FETCHING CARDS & FILTERING                                           |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- card-returned? [model object-or-id card-or-id]
  (contains? (set (for [card (mt/user-http-request :rasta :get 200 "card", :f model, :model_id (u/the-id object-or-id))]
                    (u/the-id card)))
             (u/the-id card-or-id)))

(deftest filter-cards-by-db-test
  (mt/with-temp [:model/Database db {}
                 :model/Card     card-1 {:database_id (mt/id)}
                 :model/Card     card-2 {:database_id (u/the-id db)}]
    (with-cards-in-readable-collection! [card-1 card-2]
      (is (true?
           (card-returned? :database (mt/id) card-1)))
      (is (= false
             (card-returned? :database db      card-1)))
      (is (true?
           (card-returned? :database db      card-2))))))

(deftest ^:parallel authentication-test
  (is (= (get api.response/response-unauthentic :body) (client/client :get 401 "card")))
  (is (= (get api.response/response-unauthentic :body) (client/client :put 401 "card/13"))))

(deftest ^:parallel model-id-requied-when-f-is-database-test
  (is (= {:errors {:model_id "model_id is a required parameter when filter mode is 'database'"}}
         (mt/user-http-request :crowberto :get 400 "card" :f :database))))

(deftest filter-cards-by-table-test
  (testing "Filter cards by table"
    (mt/with-temp [:model/Database db {}
                   :model/Table    table-1  {:db_id (u/the-id db)}
                   :model/Table    table-2  {:db_id (u/the-id db)}
                   :model/Card     card-1   {:table_id (u/the-id table-1)}
                   :model/Card     card-2   {:table_id (u/the-id table-2)}]
      (with-cards-in-readable-collection! [card-1 card-2]
        (is (true?
             (card-returned? :table (u/the-id table-1) (u/the-id card-1))))
        (is (= false
               (card-returned? :table (u/the-id table-2) (u/the-id card-1))))
        (is (true?
             (card-returned? :table (u/the-id table-2) (u/the-id card-2))))))))

;; Make sure `model_id` is required when `f` is :table
(deftest ^:parallel model_id-requied-when-f-is-table
  (is (= {:errors {:model_id "model_id is a required parameter when filter mode is 'table'"}}
         (mt/user-http-request :crowberto :get 400 "card", :f :table))))

(deftest filter-by-archived-test
  (testing "GET /api/card?f=archived"
    (mt/with-temp [:model/Card card-1 {:name "Card 1"}
                   :model/Card card-2 {:name "Card 2"}
                   :model/Card card-3 {:name "Card 3"}]
      (with-cards-in-readable-collection! [card-1 card-2 card-3]
        (mt/user-http-request :crowberto :put 200 (format "card/%d" (u/the-id card-2)) {:archived true})
        (mt/user-http-request :crowberto :put 200 (format "card/%d" (u/the-id card-3)) {:archived true})
        (is (= #{"Card 2" "Card 3"}
               (set (map :name (mt/user-http-request :rasta :get 200 "card", :f :archived))))
            "The set of Card returned with f=archived should be equal to the set of archived cards")))))

(deftest embedding-sdk-info-saves-view-log
  (testing "GET /api/card/query with embedding headers set"
    (let [;; any strings will work here (must be shorter than 254 chars), but these are semi-relaistic:
          client-string (mt/random-name)
          version-string (str "1." (rand-int 1000) "." (rand-int 1000))]
      (mt/with-temp [:model/Card card-1 {:name "Card 1"
                                         :dataset_query (mt/mbql-query venues {:limit 1})}]
        (mt/with-temporary-setting-values [synchronous-batch-updates true]
          (mt/with-premium-features #{:audit-app}
            (mt/user-http-request :crowberto :post 202 (str "card/" (u/the-id card-1) "/query")
                                  {:request-options {:headers {"x-metabase-client" client-string
                                                               "x-metabase-client-version" version-string}}})))
        (is (= {:embedding_client client-string, :embedding_sdk_version version-string}
               (t2/select-one [:model/ViewLog :embedding_client :embedding_sdk_version] :model "card" :model_id (u/the-id card-1))))))))

(deftest embedding-sdk-info-saves-query-execution-test
  (testing "GET /api/card with embedding headers set"
    ;; QueryExecutions are saved in async batches by default; save them synchronously so we can assert on them
    (mt/with-temporary-setting-values [synchronous-batch-updates true]
      (mt/with-temp [:model/Card card-1 {:name "Card 1"
                                         ;; This query is just to make sure the card actually runs a query, otherwise
                                         ;; there won't be a QueryExecution record to check!
                                         :dataset_query {:database (mt/id)
                                                         :type     :native
                                                         :native   {:query "select (TIMESTAMP '2023-01-01 12:34:56') as T"}}}]
        (mt/user-http-request :crowberto :post 202 (format "card/%d/query" (u/the-id card-1))
                              {:request-options {:headers {"x-metabase-client" "client-B"
                                                           "x-metabase-client-version" "2"}}})
        (is (=? {:embedding_client "client-B", :embedding_sdk_version "2"}
                (t2/select-one [:model/QueryExecution :embedding_client :embedding_sdk_version]
                               :card_id (u/the-id card-1))))))))

(deftest filter-by-bookmarked-test
  (testing "Filter by `bookmarked`"
    (mt/with-temp [:model/Card         card-1 {:name "Card 1"}
                   :model/Card         card-2 {:name "Card 2"}
                   :model/Card         card-3 {:name "Card 3"}
                   :model/CardBookmark _ {:card_id (u/the-id card-1), :user_id (mt/user->id :rasta)}
                   :model/CardBookmark _ {:card_id (u/the-id card-2), :user_id (mt/user->id :crowberto)}]
      (with-cards-in-readable-collection! [card-1 card-2 card-3]
        (is (= [{:name "Card 1"}]
               (for [card (mt/user-http-request :rasta :get 200 "card", :f :bookmarked)]
                 (select-keys card [:name]))))))))

(deftest filter-by-using-model-segment-metric
  (mt/with-temp [:model/Segment {segment-id :id} {}
                 :model/Card {model-id :id :as model} {:name "Model"
                                                       :type :model
                                                       :dataset_query {:database (mt/id)
                                                                       :type     :query
                                                                       :query    {:source-table (mt/id :venues)
                                                                                  :filter       [:= [:field 1 nil] "1"]}}}
                 ;; matching question
                 :model/Card card-1 {:name "Card 1"
                                     :dataset_query {:query {:source-table (str "card__" model-id)
                                                             :filter [:segment segment-id]}
                                                     :database (mt/id)
                                                     :type :query}}
                 :model/Card {other-card-id :id} {}
                 ;; matching join
                 :model/Card card-3 {:name "Card 3"
                                     :dataset_query (let [alias (str "Question " model-id)]
                                                      (mt/mbql-query nil
                                                        {:joins [{:fields [[:field 35 {:join-alias alias}]]
                                                                  :source-table (str "card__" model-id)
                                                                  :condition [:=
                                                                              [:field 5 nil]
                                                                              [:field 33 {:join-alias alias}]]
                                                                  :alias alias
                                                                  :strategy :inner-join}
                                                                 {:fields       :all
                                                                  :alias        "__alias__"
                                                                  :condition    [:=
                                                                                 [:field 1 nil]
                                                                                 [:field 2 {:join-alias "__alias__"}]]
                                                                  :source-query {:source-table 1
                                                                                 :filter [:or
                                                                                          [:> [:field 1 nil] 3]
                                                                                          [:segment segment-id]]
                                                                                 :aggregation  [[:+ [:count] 1]]
                                                                                 :breakout     [[:field 4 nil]]}}]
                                                         :fields [[:field 9 nil]]
                                                         :source-table (str "card__" other-card-id)}))}
                 ;; matching native query
                 :model/Card card-4 {:name "Card 4"
                                     :dataset_query {:type :native
                                                     :native (let [model-ref (format "#%d-q1" model-id)]
                                                               {:query (format "select o.id from orders o join {{%s}} q1 on o.PRODUCT_ID = q1.PRODUCT_ID"
                                                                               model-ref)
                                                                :template-tags {model-ref
                                                                                {:id           "2185b98b-20b3-65e6-8623-4fb56acb0ca7"
                                                                                 :name         model-ref
                                                                                 :display-name model-ref
                                                                                 :type         :card
                                                                                 :card-id      model-id}}})
                                                     :database (mt/id)}}
                 ;; native query reference doesn't match
                 :model/Card card-5 {:name "Card 5"
                                     :dataset_query {:type :native
                                                     :native (let [model-ref (str "card__" model-id)
                                                                   card-id other-card-id
                                                                   card-ref (format "#%d-q1" card-id)]
                                                               {:query (format "select o.id %s from orders o join {{%s}} q1 on o.PRODUCT_ID = q1.PRODUCT_ID"
                                                                               model-ref card-ref)
                                                                :template-tags {card-ref
                                                                                {:id           "2185b98b-20b3-65e6-8623-4fb56acb0ca7"
                                                                                 :name         card-ref
                                                                                 :display-name card-ref
                                                                                 :type         :card
                                                                                 :card-id      card-id}}})
                                                     :database (mt/id)}}
                 :model/Database {other-database-id :id} {}
                 ;; same as matching question, but archived
                 :model/Card card-7 {:name "Card 7"
                                     :archived true
                                     :dataset_query {:database (mt/id)
                                                     :type     :query
                                                     :query    {:source-table (str "card__" model-id)}}}]
    (mt/with-model-cleanup [:model/Card]
      (let [[card-6] (card/create-cards!
                      [{:name                   "Card 6"
                        :creator_id             (mt/user->id :rasta)
                        :database_id            other-database-id
                        :display                :table
                        :visualization_settings {}
                        :dataset_query          (let [mp (mt/metadata-provider)]
                                                  (lib/query mp (lib.metadata/card mp model-id)))}])]
        (testing "When saving Card 6, we should correct the database_id to the same ID used by the source card"
          (is (= (mt/id)
                 (:database_id card-6))))
        (testing "list cards using a model"
          (with-cards-in-readable-collection! [model card-1 card-3 card-4 card-5 card-6 card-7]
            (is (= #{"Card 1"
                     "Card 3"
                     "Card 4"
                     "Card 6"}
                   (into #{} (map :name) (mt/user-http-request :rasta :get 200 "card"
                                                               :f :using_model :model_id model-id))))
            (is (= #{"Card 1" "Card 3"}
                   (into #{} (map :name) (mt/user-http-request :rasta :get 200 "card"
                                                               :f :using_segment :model_id segment-id))))))))))

(deftest get-cards-with-last-edit-info-test
  (mt/with-temp [:model/Card {card-1-id :id} {:name "Card 1"}
                 :model/Card {card-2-id :id} {:name "Card 2"}]
    (with-cards-in-readable-collection! [card-1-id card-2-id]
      (doseq [user-id [(mt/user->id :rasta) (mt/user->id :crowberto)]]
        (revisions.tu/push-revision!
         {:entity       :model/Card
          :id           card-1-id
          :user-id      user-id
          :is-creation? true
          :object {:id card-1-id}}))
      (doseq [user-id [(mt/user->id :crowberto) (mt/user->id :rasta)]]
        (revisions.tu/push-revision!
         {:entity       :model/Card
          :id           card-2-id
          :user-id      user-id
          :is-creation? true
          :object {:id card-2-id}}))
      (let [results (m/index-by :id (mt/user-http-request :rasta :get 200 "card"))]
        (is (=? {:name           "Card 1"
                 :last-edit-info {:id         (mt/user->id :rasta)
                                  :email      "rasta@metabase.com"
                                  :first_name "Rasta"
                                  :last_name  "Toucan"
                                  :timestamp  some?}}
                (get results card-1-id)))
        (is (=? {:name           "Card 2"
                 :last-edit-info {:id         (mt/user->id :crowberto)
                                  :email      "crowberto@metabase.com"
                                  :first_name "Crowberto"
                                  :last_name  "Corv"
                                  :timestamp  some?}}
                (get results card-2-id)))))))

(deftest get-series-for-card-permission-test
  (mt/with-temp
    [:model/Card {card-id :id} {:name          "Card"
                                :display       "line"
                                :dataset_query (mt/mbql-query venues)
                                ;; Use get-or-create because the Personal Collection may not exist yet. A nil
                                ;; `collection_id` would place the Card in the root Collection, which Rasta can read.
                                :collection_id (u/the-id (collection/user->personal-collection (mt/user->id :crowberto)))}]
    (is (= "You don't have permissions to do that."
           (mt/user-http-request :rasta :get 403 (format "card/%d/series" card-id))))
    (is (seq? (mt/user-http-request :crowberto :get 200 (format "card/%d/series" card-id))))))

(deftest get-series-for-card-type-check-test
  (testing "400 if the card's display is not comptaible"
    (mt/with-temp
      [:model/Card {card-id :id} {:name    "Card"
                                  :display "table"}]
      (is (= "Card with type table is not compatible to have series"
             (mt/user-http-request :crowberto :get 400 (format "card/%d/series" card-id))))))
  (testing "404 if the card does not exsits"
    (is (= "Not found."
           (mt/user-http-request :crowberto :get 404 (format "card/%d/series" Integer/MAX_VALUE))))))

(deftest get-series-check-compatibility-test
  (let [simple-mbql-chart-query (fn [attrs]
                                  (merge (mt/card-with-source-metadata-for-query
                                          (mt/mbql-query venues {:aggregation [[:sum $venues.price]]
                                                                 :breakout    [$venues.category_id]}))
                                         {:visualization_settings {:graph.metrics    ["sum"]
                                                                   :graph.dimensions ["CATEGORY_ID"]}}
                                         attrs))]
    (mt/with-temp
      [;; comptaible cards
       :model/Card line    (simple-mbql-chart-query {:name "A Line"   :display :line})
       :model/Card bar     (simple-mbql-chart-query {:name "A Bar"    :display :bar})
       :model/Card area    (simple-mbql-chart-query {:name "An Area"  :display :area})
       :model/Card scalar  (merge (mt/card-with-source-metadata-for-query
                                   (mt/mbql-query venues {:aggregation [[:count]]}))
                                  {:name "A Scalar 1" :display :scalar})
       :model/Card scalar-2 (merge (mt/card-with-source-metadata-for-query
                                    (mt/mbql-query venues {:aggregation [[:count]]}))
                                   {:name "A Scalar 2" :display :scalar})
       :model/Card native  (merge (mt/card-with-source-metadata-for-query (mt/native-query {:query "select sum(price) from venues;"}))
                                  {:name       "A Native query"
                                   :display    :scalar
                                   :query_type "native"})
       :model/Card metric  (simple-mbql-chart-query {:name "A Metric" :type :metric :visualization_settings {} :display :line})
       :model/Card metric-2 (merge (mt/card-with-source-metadata-for-query
                                    (mt/mbql-query venues {:aggregation [[:sum $venues.price]]}))
                                   {:name "Another Metric" :type :metric :display :scalar})
       ;; compatible but user doesn't have access so should not be readble
       :model/Card _       (simple-mbql-chart-query {:name "A Line with no access"   :display :line})
       ;; incomptabile cards
       :model/Card pie     (simple-mbql-chart-query {:name "A pie" :display :pie})
       :model/Card table   (simple-mbql-chart-query {:name "A table" :display :table})
       :model/Card native-2 (merge (mt/card-with-source-metadata-for-query (mt/native-query {:query "select sum(price) from venues;"}))
                                   {:name       "A Native query table"
                                    :display    :table
                                    :query_type "native"})]
      (with-cards-in-readable-collection! [line bar area scalar scalar-2 native pie table native-2 metric metric-2]
        (doseq [:let [excluded #{"A Scalar 2" "Another Metric" "A Line with no access" "A pie" "A table" "A Native query table"}]
                [card-id display-type expected excluded]
                [[(:id line)   :line   #{"A Native query" "An Area" "A Bar" "A Metric"} excluded]
                 [(:id bar)    :bar    #{"A Native query" "An Area" "A Line" "A Metric"} excluded]
                 [(:id area)   :area   #{"A Native query" "A Bar" "A Line" "A Metric"} excluded]
                 [(:id scalar) :scalar #{"A Native query" "A Scalar 2" "Another Metric"} (disj excluded "A Scalar 2" "Another Metric")]]]
          (testing (format "Card with display-type=%s should have compatible cards correctly returned" display-type)
            (let [returned-card-names (set (map :name (mt/user-http-request :rasta :get 200 (format "/card/%d/series" card-id))))]
              (is (set/subset? expected returned-card-names))
              (is (empty? (set/intersection excluded returned-card-names)))
              (is (not (contains? returned-card-names #{"A pie" "A table" "A Line with no access"}))))))))))

(deftest paging-and-filtering-works-for-series-card-test
  (let [simple-mbql-chart-query (fn [attrs]
                                  (merge (mt/card-with-source-metadata-for-query
                                          (mt/mbql-query venues {:aggregation [[:sum $venues.price]]
                                                                 :breakout    [$venues.category_id]}))
                                         {:visualization_settings {:graph.metrics    ["sum"]
                                                                   :graph.dimensions ["CATEGORY_ID"]}}
                                         attrs))]
    (mt/with-temp
      [:model/Card card   (simple-mbql-chart-query {:name "Captain Toad" :display :line})
       :model/Card card1  (simple-mbql-chart-query {:name "Luigi 1"  :display :line})
       :model/Card _      (simple-mbql-chart-query {:name "Luigi 2"  :display :line})
       :model/Card _      (simple-mbql-chart-query {:name "Luigi 3"  :display :line})
       :model/Card card4  (simple-mbql-chart-query {:name "Luigi 4"  :display :line})
       :model/Card _      (simple-mbql-chart-query {:name "Luigi 5"  :display :line})
       :model/Card _      (simple-mbql-chart-query {:name "Luigi 6"  :display :line})
       :model/Card card7  (simple-mbql-chart-query {:name "Luigi 7"  :display :line})
       :model/Card card8  (simple-mbql-chart-query {:name "Luigi 8"  :display :line})]
      (testing "filter by name works"
        (is (true? (every? #(str/includes? % "Toad")
                           (->> (mt/user-http-request :crowberto :get 200 (format "/card/%d/series" (:id card)) :query "toad")
                                (map :name)))))
        (testing "exclude ids works"
          (testing "with single id"
            (is (true?
                 (every?
                  #(not (#{(:id card) (:id card8)} %))
                  (->> (mt/user-http-request :crowberto :get 200 (format "/card/%d/series" (:id card))
                                             :query "luigi" :exclude_ids (:id card8))
                       (map :id))))))
          (testing "with multiple ids"
            (is (true?
                 (every?
                  #(not (#{(:id card) (:id card7) (:id card8)} %))
                  (->> (mt/user-http-request :crowberto :get 200 (format "/card/%d/series" (:id card))
                                             :query "luigi" :exclude_ids (:id card7) :exclude_ids (:id card8))
                       (map :id)))))))
        (testing "with limit and sort by id descending"
          (is (= ["Luigi 8" "Luigi 7" "Luigi 6" "Luigi 5"]
                 (->> (mt/user-http-request :crowberto :get 200 (format "/card/%d/series" (:id card))
                                            :query "luigi" :limit 4)
                      (map :name))))
          (testing "and paging works too"
            (is (= ["Luigi 3" "Luigi 2" "Luigi 1"]
                   (->> (mt/user-http-request :crowberto :get 200 (format "/card/%d/series" (:id card))
                                              :query "luigi" :limit 10 :last_cursor (:id card4))
                        (map :name)))))
          (testing "And returning empty list if reaches there are nothing..."
            (is (= []
                   (->> (mt/user-http-request :crowberto :get 200 (format "/card/%d/series" (:id card))
                                              :query "luigi" :limit 10 :last_cursor (:id card1))
                        (map :name))))))))))

(def ^:private millisecond-card
  {:name                   "Card with dimension is unixtimestmap"
   :visualization_settings {:graph.dimensions ["timestamp"]
                            :graph.metrics ["severity"]}
   :display                :line
   :result_metadata        [{:base_type :type/BigInteger
                             :coercion_strategy :Coercion/UNIXMilliSeconds->DateTime
                             :effective_type :type/DateTime
                             :display_name "Timestamp"
                             :name "timestamp"
                             :unit :week}
                            {:base_type :type/Integer
                             :display_name "count"
                             :name "severity"}]})

(deftest series-are-compatible-test
  (testing "area-line-bar charts"
    (mt/with-temp
      [:model/Card datetime-card       (merge (mt/card-with-source-metadata-for-query
                                               (mt/mbql-query orders {:aggregation [[:sum $orders.total]]
                                                                      :breakout    [!month.orders.created_at]}))
                                              {:visualization_settings {:graph.metrics    ["sum"]
                                                                        :graph.dimensions ["CREATED_AT"]}}
                                              {:name    "datetime card"
                                               :display :line})
       :model/Card number-card         (merge (mt/card-with-source-metadata-for-query
                                               (mt/mbql-query orders {:aggregation [:count]
                                                                      :breakout    [$orders.quantity]}))
                                              {:visualization_settings {:graph.metrics    ["count"]
                                                                        :graph.dimensions ["QUANTITY"]}}
                                              {:name    "number card"
                                               :display :line})
       :model/Card without-metric-card (merge (mt/card-with-source-metadata-for-query
                                               (mt/mbql-query orders {:breakout    [!month.orders.created_at]}))
                                              {:visualization_settings {:graph.dimensions ["CREATED_AT"]}}
                                              {:name    "card has no metric"
                                               :display :line})
       :model/Card combo-card          (merge (mt/card-with-source-metadata-for-query
                                               (mt/mbql-query orders {:aggregation [[:sum $orders.total]]
                                                                      :breakout    [!month.orders.created_at]}))
                                              {:visualization_settings {:graph.metrics    ["sum"]
                                                                        :graph.dimensions ["CREATED_AT"]}}
                                              {:name    "table card"
                                               :display :combo})]
      (testing "2 datetime cards can be combined"
        (is (true? (api.card/series-are-compatible? datetime-card datetime-card))))
      (testing "2 number cards can be combined"
        (is (true? (api.card/series-are-compatible? number-card number-card))))
      (testing "number card can't be combined with datetime cards"
        (is (false? (api.card/series-are-compatible? number-card datetime-card)))
        (is (false? (api.card/series-are-compatible? datetime-card number-card))))
      (testing "can combine series with UNIX millisecond timestamp and datetime"
        (is (true? (api.card/series-are-compatible? millisecond-card datetime-card)))
        (is (true? (api.card/series-are-compatible? datetime-card millisecond-card))))
      (testing "can't combines series with UNIX milliseceond timestamp and number"
        (is (false? (api.card/series-are-compatible? millisecond-card number-card)))
        (is (false? (api.card/series-are-compatible? number-card millisecond-card))))
      (testing "second card must has a metric"
        (is (false? (api.card/series-are-compatible? datetime-card without-metric-card))))
      (testing "can't combine card of any other types rather than line/bar/area"
        (is (nil? (api.card/series-are-compatible? datetime-card combo-card)))))))

(deftest series-are-compatible-test-2
  (testing "scalar test"
    (mt/with-temp
      [:model/Card scalar-1       (merge (mt/card-with-source-metadata-for-query
                                          (mt/mbql-query venues {:aggregation [[:count]]}))
                                         {:name "A Scalar 1" :display :scalar})
       :model/Card scalar-2       (merge (mt/card-with-source-metadata-for-query
                                          (mt/mbql-query venues {:aggregation [[:count]]}))
                                         {:name "A Scalar 2" :display :scalar})
       :model/Card scalar-2-cols  (merge (mt/card-with-source-metadata-for-query
                                          (mt/mbql-query venues {:aggregation [[:count]
                                                                               [:sum $venues.price]]}))
                                         {:name "A Scalar with 2 columns" :display :scalar})
       :model/Card line-card       (merge (mt/card-with-source-metadata-for-query
                                           (mt/mbql-query venues {:aggregation [[:sum $venues.price]]
                                                                  :breakout    [$venues.category_id]}))
                                          {:visualization_settings {:graph.metrics    ["sum"]
                                                                    :graph.dimensions ["CATEGORY_ID"]}}
                                          {:name "Line card" :display :line})]
      (testing "2 scalars with 1 column can be combined"
        (is (true? (api.card/series-are-compatible? scalar-1 scalar-2))))
      (testing "can't be combined if either one of 2 cards has more than one column"
        (is (false? (api.card/series-are-compatible? scalar-1 scalar-2-cols)))
        (is (false? (api.card/series-are-compatible? scalar-2-cols scalar-2))))
      (testing "can only be cominbed with scalar cards"
        (is (false? (api.card/series-are-compatible? scalar-1 line-card)))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                        CREATING A CARD (POST /api/card)                                        |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest ^:parallel doc-test
  (testing "Make sure generated docstring resolves Malli schemas in the registry correctly (#46799)"
    (let [openapi-object         (open-api/open-api-spec (api.macros/ns-handler 'metabase.queries-rest.api.card) "/api/card")
          schemas                (get-in openapi-object [:components :schemas])
          body-properties        (get-in openapi-object [:paths "/api/card" :post :requestBody :content "application/json" :schema :properties])
          _                      (is (some? body-properties))
          resolve-schema         (fn resolve-schema [schema]
                                   (or (some-> schema
                                               :$ref
                                               (str/replace #"^#/components/schemas/" "")
                                               (->> (get schemas))
                                               resolve-schema)
                                       schema))
          type-schema            (resolve-schema (get body-properties "type"))
          result-metadata-schema (resolve-schema (get body-properties "result_metadata"))]
      (testing 'type
        (is (=? {:anyOf [{:$ref "#/components/schemas/metabase.queries.schema..card.type"} {:type :null}]}
                type-schema)))
      (testing 'result_metadata
        (is (=? {:anyOf [{:$ref "#/components/schemas/metabase.lib.schema.metadata..card.result-metadata"} {:type :null}]}
                result-metadata-schema))))))

(deftest create-a-card
  (testing "POST /api/card"
    (testing "Test that we can create a new Card"
      (mt/with-full-data-perms-for-all-users!
        (mt/with-non-admin-groups-no-root-collection-perms
          (mt/with-temp [:model/Collection collection]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
            (mt/with-model-cleanup [:model/Card]
              (doseq [[mbql-version query] {"MBQL" (mbql-count-query)
                                            "MBQL 5" (mbql5-count-query)}]
                (testing mbql-version
                  (let [card (assoc (card-with-name-and-query (mt/random-name) query)
                                    :collection_id (u/the-id collection)
                                    :parameters [{:id "abc123", :name "test", :type "date"}]
                                    :parameter_mappings [{:parameter_id "abc123", :card_id 10,
                                                          :target       [:dimension [:template-tag "category"]]}])]
                    (is (=? (merge
                             card-defaults
                             {:name                   (:name card)
                              :collection_id          true
                              :collection             (assoc collection :is_personal false)
                              :creator_id             (mt/user->id :rasta)
                              :parameters             [{:id "abc123", :name "test", :type "date"}]
                              :parameter_mappings     [{:parameter_id "abc123", :card_id 10,
                                                        :target       ["dimension" ["template-tag" "category"]]}]
                              :dataset_query          true
                              :query_type             "query"
                              :visualization_settings {:global {:title nil}}
                              :database_id            true
                              :table_id               true
                              :entity_id              true
                              :can_write              true
                              :dashboard_count        0
                              :result_metadata        true
                              :last-edit-info         {:timestamp true :id true :first_name "Rasta"
                                                       :last_name "Toucan" :email "rasta@metabase.com"}
                              :creator                (merge
                                                       (select-keys (mt/fetch-user :rasta) [:id])
                                                       {:common_name  "Rasta Toucan"
                                                        :last_name    "Toucan"
                                                        :first_name   "Rasta"
                                                        :email        "rasta@metabase.com"})
                              :metabase_version       config/mb-version-string})
                            (-> (mt/user-http-request :rasta :post 200 "card" card)
                                (dissoc :created_at :updated_at :id)
                                (update :table_id integer?)
                                (update :database_id integer?)
                                (update :collection_id integer?)
                                (update :dataset_query map?)
                                (update :entity_id string?)
                                (update :result_metadata (partial every? map?))
                                (update :last-edit-info (fn [edit-info]
                                                          (-> edit-info
                                                              (update :id boolean)
                                                              (update :timestamp boolean)))))))))))))))))

(deftest create-a-card-with-result-metadata-updates-recents-test
  (testing "POST /api/card adds user-created questions to recents (UXW-3171)"
    (mt/with-temporary-setting-values [synchronous-batch-updates true]
      (mt/with-full-data-perms-for-all-users!
        (mt/with-model-cleanup [:model/Card]
          (t2/delete! :model/RecentViews :user_id (mt/user->id :rasta))
          (let [card    (assoc (card-with-name-and-query) :result_metadata [])
                card-id (:id (mt/user-http-request :rasta :post 200 "card" card))]
            (is (= {:user_id  (mt/user->id :rasta)
                    :model    "card"
                    :model_id card-id}
                   (t2/select-one [:model/RecentViews :user_id :model :model_id]
                                  :user_id  (mt/user->id :rasta)
                                  :model_id card-id
                                  :model    "card"))))
          (testing "Cards saved without result metadata are not treated as viewed"
            (let [card-id (:id (mt/user-http-request :rasta :post 200 "card" (card-with-name-and-query)))]
              (is (nil? (t2/select-one :model/RecentViews
                                       :user_id  (mt/user->id :rasta)
                                       :model_id card-id
                                       :model    "card"))))))))))

(deftest ^:parallel create-card-validation-test
  (testing "POST /api/card"
    (is (=? {:errors {:name                   "value must be a non-blank string."
                      :display                "value must be a non-blank string."
                      :visualization_settings "Value must be a map."}
             :specific-errors {:name                   ["missing required key, received: nil"]
                               :display                ["missing required key, received: nil"]
                               :visualization_settings ["Value must be a map., received: \"ABC\""]}}
            (mt/user-http-request :crowberto :post 400 "card" {:visualization_settings "ABC"})))))

(deftest ^:parallel create-card-blank-display-test
  (testing "POST /api/card refuses a blank display"
    (is (=? {:errors {:display "value must be a non-blank string."}}
            (mt/user-http-request :crowberto :post 400 "card" {:name                   "Blank display"
                                                               :display                ""
                                                               :dataset_query          (mt/mbql-query venues)
                                                               :visualization_settings {}})))))

(deftest ^:parallel create-card-validation-test-1b
  (testing "POST /api/card"
    (is (=? {:errors {:name          "value must be a non-blank string."
                      :parameters    "nullable sequence of parameter must be a map with :id and :type keys"
                      :display       "value must be a non-blank string."}
             :specific-errors {:name          ["missing required key, received: nil"]
                               :parameters    ["invalid type, received: \"abc\""]
                               :display       ["missing required key, received: nil"]}}
            (mt/user-http-request :crowberto :post 400 "card" {:visualization_settings {:global {:title nil}}
                                                               :parameters             "abc"})))))

(deftest ^:parallel update-card-refuses-invalid-parameters-test
  (testing "PUT /api/card/:id refuses parameters and parameter mappings of the wrong shape"
    (mt/with-temp [:model/Card {card-id :id} {}]
      (is (=? {:errors {:parameters some?}}
              (mt/user-http-request :crowberto :put 400 (str "card/" card-id) {:parameters [{:id 100}]})))
      (is (=? {:errors {:parameter_mappings some?}}
              (mt/user-http-request :crowberto :put 400 (str "card/" card-id) {:parameter_mappings [{:parameter_id 100}]})))
      (is (=? {:parameters [{:id "new-valid-id", :type "id"}]}
              (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:parameters [{:id "new-valid-id", :type "id"}]}))))))

(deftest card-timeline-selection-validation-test
  (testing "POST and PUT /api/card refuse timeline selections that are not sequences of positive ids"
    (mt/with-temp [:model/Card {card-id :id} {}]
      (doseq [invalid-ids [false 1 "1" [0] [-1] ["1"] [nil]]
              [k message]   {:timeline.selected_timeline_ids       "Selected timeline IDs must be"
                             :timeline.excluded_timeline_event_ids "Excluded timeline event IDs must be"}]
        (testing (pr-str k invalid-ids)
          (is (str/includes? (pr-str (mt/user-http-request :crowberto :put 400 (str "card/" card-id)
                                                           {:visualization_settings {k invalid-ids}}))
                             message))
          (is (str/includes? (pr-str (mt/user-http-request :crowberto :post 400 "card"
                                                           (assoc (card-with-name-and-query)
                                                                  :display                :line
                                                                  :visualization_settings {k invalid-ids})))
                             message)))))))

(deftest update-card-keeps-funnel-rows-with-numeric-keys-test
  (testing "PUT /api/card/:id keeps funnel rows keyed by numbers in its response and in the stored card"
    (mt/with-temp [:model/Card {card-id :id} {:display :funnel}]
      (let [rows [{:key 2 :name 2 :enabled true}
                  {:key 1 :name 1 :enabled false}]]
        (is (=? {:visualization_settings {:funnel.rows rows}}
                (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                                      {:visualization_settings {:funnel.dimension "STEP"
                                                                :funnel.metric    "count"
                                                                :funnel.rows      rows}})))
        (is (= rows
               (:funnel.rows (t2/select-one-fn :visualization_settings :model/Card :id card-id))))))))

(deftest create-card-refuses-native-audit-query-test
  (testing "POST /api/card refuses a native query on the audit database, whether or not the audit database is installed"
    (let [body     (assoc (card-with-name-and-query)
                          :dataset_query {:database audit/audit-db-id
                                          :type     :native
                                          :native   {:query "SELECT 1"}})
          refused? (fn []
                     (str/includes? (pr-str (mt/user-http-request :crowberto :post 400 "card" body))
                                    "You cannot save a native query that targets the audit database."))]
      (is (if (t2/exists? :model/Database :id audit/audit-db-id)
            (refused?)
            (mt/with-temp [:model/Database _ {:id audit/audit-db-id, :engine :h2, :details {}}]
              (refused?)))))))

(defn- malformed-native-dataset-query
  "Legacy-envelope native query whose template-tag `:field-id` is not a Field ID (#74615)."
  []
  {:type     :native
   :database (mt/id)
   :native   {:query         "SELECT COUNT(*) FROM ORDERS WHERE {{df}}"
              :template-tags {"df" {:id           (str (random-uuid))
                                    :name         "df"
                                    :display-name "DF"
                                    :type         :dimension
                                    :widget-type  :date/range
                                    :field-id     "created_at"}}}})

(deftest ^:parallel post-card-with-malformed-dataset-query-returns-400-test
  (testing "POST /api/card with structurally malformed :dataset_query returns 400 with the specific error, not 500 (#74615)"
    (let [response (mt/user-http-request
                    :crowberto :post 400 "card"
                    (assoc (card-with-name-and-query)
                           :dataset_query (malformed-native-dataset-query)))]
      (is (string? response))
      (is (not (str/blank? response))))))

(deftest ^:parallel put-card-with-malformed-dataset-query-returns-400-test
  (testing "PUT /api/card/:id with structurally malformed :dataset_query returns 400, not 200 with silent data loss (#74615)"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mbql-count-query)}]
      (let [response (mt/user-http-request
                      :crowberto :put 400 (str "card/" card-id)
                      {:dataset_query (malformed-native-dataset-query)})]
        (is (string? response))
        (is (not (str/blank? response))))
      (testing "the existing dataset_query is preserved (not silently coerced to {})"
        (is (= :mbql/query
               (:lib/type (t2/select-one-fn :dataset_query :model/Card :id card-id))))))))

(deftest create-card-validation-test-2
  (testing "POST /api/card"
    (with-temp-native-card-with-params [db card]
      (testing "You cannot create a card with variables as a model"
        (is (= "A model made from a native SQL question cannot have a variable or field filter."
               (mt/user-http-request :rasta :post 400 "card"
                                     (merge
                                      (mt/with-temp-defaults :model/Card)
                                      {:type          :model
                                       :query_type    "native"
                                       :dataset_query (:dataset_query card)})))))
      (testing "You can create a card with a saved question CTE as a model"
        (mt/with-model-cleanup [:model/Card]
          (let [card-tag-name (str "#" (u/the-id card))
                dataset-query {:dataset_query {:database (u/the-id db)
                                               :type     :native
                                               :native   {:query         (format "SELECT * FROM {{%s}};" card-tag-name)
                                                          :template-tags {card-tag-name {:card-id      (u/the-id card),
                                                                                         :display-name card-tag-name,
                                                                                         :id           (str (random-uuid))
                                                                                         :name         card-tag-name,
                                                                                         :type         :card}}}}}
                {card-id :id
                 :as     created} (mt/user-http-request :rasta :post 200 "card"
                                                        (merge
                                                         (mt/with-temp-defaults :model/Card)
                                                         dataset-query))
                retrieved     (mt/user-http-request :rasta :get 200 (str "card/" card-id))]
            (is (pos-int? card-id))
            (testing "A POST returns the newly created object, so no follow-on GET is required (#34828)"
              (is (=
                   (-> created
                       (update :last-edit-info dissoc :timestamp)
                       (dissoc :collection))
                   (-> retrieved
                       (update :last-edit-info dissoc :timestamp)
                       (dissoc :collection)))))))))))

(deftest create-and-update-metric-card-validation-test
  (testing "POST /api/card"
    (let [query (mbql5-count-query)
          card-name (mt/random-name)
          card (-> (card-with-name-and-query card-name query)
                   (assoc :type :metric))
          updated-card (-> card-name
                           (card-with-name-and-query
                            (-> query
                                (lib/filter (lib/= (lib.metadata/field query (mt/id :venues :id)) 1))))
                           (assoc :type :metric))
          invalid-card (-> card-name
                           (card-with-name-and-query
                            (-> query (lib/aggregate (lib/sum (lib.metadata/field query (mt/id :venues :id))))))
                           (assoc :type :metric))]
      (mt/with-full-data-perms-for-all-users!
        (mt/with-model-cleanup [:model/Card]
          (testing "Can create a card defining a metric"
            (let [{card-id :id} (mt/user-http-request :rasta :post 200 "card"
                                                      (merge
                                                       (mt/with-temp-defaults :model/Card)
                                                       card))]
              (is (pos-int? card-id))
              (testing "Can update a card defining a metric"
                (mt/user-http-request :rasta :put 200 (str "card/" card-id)
                                      (merge
                                       (mt/with-temp-defaults :model/Card)
                                       updated-card)))
              (testing "Update fails if there are multiple aggregations"
                (let [response (mt/user-http-request :rasta :put 400 (str "card/" card-id)
                                                     (merge
                                                      (mt/with-temp-defaults :model/Card)
                                                      invalid-card))]
                  (is (= "Card of type metric is invalid, cannot be saved." response))))))
          (testing "Creation fails if there are multiple aggregations"
            (let [response (mt/user-http-request :rasta :post 400 "card"
                                                 (merge
                                                  (mt/with-temp-defaults :model/Card)
                                                  invalid-card))]
              (is (= "Card of type metric is invalid, cannot be saved." response)))))))))

(deftest update-native-card-to-metric-is-refused-test
  (testing "PUT /api/card/:id refuses turning native question into metric (#82218)"
    (mt/with-temp [:model/Card card {:dataset_query (lib/native-query (mt/metadata-provider) "SELECT count(*) AS c FROM orders")}]
      (is (= "Card of type metric is invalid, cannot be saved."
             (mt/user-http-request :crowberto :put 400 (str "card/" (:id card)) {:type :metric})))
      (is (= :question (t2/select-one-fn :type :model/Card :id (:id card)))))))

(deftest create-card-disallow-setting-enable-embedding-test
  (testing "POST /api/card"
    (testing "Ignore values of `enable_embedding` while creating a Card (this must be done via `PUT /api/card/:id` instead)"
      ;; should be ignored regardless of the value of the `enable-embedding` Setting.
      (doseq [enable-embedding? [true false]]
        (mt/with-temporary-setting-values [enable-embedding-modular enable-embedding?]
          (mt/with-model-cleanup [:model/Card]
            (is (=? {:enable_embedding false}
                    (mt/user-http-request :crowberto :post 200 "card" {:name                   "My Card"
                                                                       :display                :table
                                                                       :dataset_query          (mt/mbql-query venues)
                                                                       :visualization_settings {}
                                                                       :enable_embedding       true})))))))))

(deftest create-card-disallow-setting-embedding-type-test
  (testing "POST /api/card"
    (testing "Ignore values of `embedding_type` while creating a Card (this must be done via `PUT /api/card/:id` instead)"
      ;; should be ignored regardless of the value of the `embedding-type` Setting.
      (doseq [embedding-type [true false]]
        (mt/with-temporary-setting-values [enable-embedding-modular embedding-type]
          (mt/with-model-cleanup [:model/Card]
            (is (=? {:embedding_type nil}
                    (mt/user-http-request :crowberto :post 200 "card" {:name                   "My Card"
                                                                       :display                :table
                                                                       :dataset_query          (mt/mbql-query venues)
                                                                       :visualization_settings {}
                                                                       :enable_embedding       true
                                                                       :embedding_type       "static-legacy"})))))))))

(deftest save-empty-card-test
  (testing "POST /api/card"
    (testing "Should be able to save an empty Card"
      (doseq [[query-description query] {"native query"
                                         (mt/native-query {:query "SELECT * FROM VENUES WHERE false;"})

                                         "MBQL query"
                                         (mt/mbql-query venues {:filter [:= $id 0]})}]
        (testing query-description
          (mt/with-model-cleanup [:model/Card]
            (testing "without result metadata"
              (is (=? {:id pos-int?}
                      (mt/user-http-request :crowberto :post 200 "card"
                                            (merge (mt/with-temp-defaults :model/Card)
                                                   {:dataset_query query})))))
            (let [card     (mt/card-with-metadata
                            (merge (mt/with-temp-defaults :model/Card)
                                   {:dataset_query query}))
                  metadata (:result_metadata card)]
              (testing (format "with result metadata\n%s" (u/pprint-to-str metadata))
                (is (some? metadata))
                (is (=? {:id pos-int?}
                        (mt/user-http-request :crowberto :post 200 "card" card)))))))))))

(deftest card-writes-need-real-query-test
  (let [mp    (mt/metadata-provider)
        query (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
    (testing "POST /api/card refuses an empty query"
      (mt/with-model-cleanup [:model/Card]
        (mt/user-http-request :crowberto :post 400 "card"
                              (assoc (mt/with-temp-defaults :model/Card) :name "Empty query" :dataset_query {}))))
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query query}]
      (testing "PUT /api/card/:id refuses an empty query"
        (mt/user-http-request :crowberto :put 400 (str "card/" card-id) {:dataset_query {}}))
      (testing "a Card whose stored query is empty reads as a stored row and takes edits of its other columns"
        (t2/query-one {:update (t2/table-name :model/Card) :set {:dataset_query "{}"} :where [:= :id card-id]})
        (is (mr/validate ::queries.schema/card (t2/select-one :model/Card :id card-id)))
        (is (mr/validate ::queries.schema/card.update {:id 1 :dataset_query {}}))
        (is (=? {:name "Renamed"}
                (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:name "Renamed"})))))))

(deftest save-card-with-empty-result-metadata-test
  (testing "we should be able to save a Card if the `result_metadata` is *empty* (but not nil) (#9286)"
    (mt/with-model-cleanup [:model/Card]
      (let [card (card-with-name-and-query)]
        (is (=? {:id pos-int?}
                (mt/user-http-request :crowberto
                                      :post
                                      200
                                      "card"
                                      (assoc card :result_metadata []))))))))

(deftest cache-ttl-save-1
  (testing "POST /api/card/:id"
    (testing "saving cache ttl by post actually saves it"
      (mt/with-model-cleanup [:model/Card]
        (let [card (card-with-name-and-query)]
          (is (= 1234
                 (:cache_ttl (mt/user-http-request :crowberto
                                                   :post
                                                   200
                                                   "card"
                                                   (assoc card :cache_ttl 1234))))))))))

(deftest cache-ttl-save-2
  (testing "PUT /api/card/:id"
    (testing "saving cache ttl by put actually saves it"
      (mt/with-temp [:model/Card card]
        (is (= 1234
               (:cache_ttl (mt/user-http-request :crowberto
                                                 :put
                                                 200
                                                 (str "card/" (u/the-id card))
                                                 {:cache_ttl 1234}))))))))

(deftest cache-ttl-save-3
  (testing "PUT /api/card/:id"
    (testing "nilling out cache ttl works"
      (mt/with-temp [:model/Card card]
        (is (= nil
               (do
                 (mt/user-http-request :crowberto :put 200 (str "card/" (u/the-id card)) {:cache_ttl 1234})
                 (mt/user-http-request :crowberto :put 200 (str "card/" (u/the-id card)) {:cache_ttl nil})
                 (:cache_ttl (mt/user-http-request :crowberto :get 200 (str "card/" (u/the-id card)))))))))))

(deftest saving-card-fetches-correct-metadata
  (testing "make sure when saving a Card the correct query metadata is fetched (if incorrect)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (let [card-name (mt/random-name)]
        (mt/with-temp [:model/Collection collection]
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
          (mt/with-model-cleanup [:model/Card]
            (mt/user-http-request :crowberto :post 200 "card"
                                  (assoc (card-with-name-and-query card-name)
                                         :collection_id      (u/the-id collection)))
            (testing "check the correct metadata was fetched and was saved in the DB"
              (is (=? [{:base_type     :type/Integer
                        :display_name  "Count"
                        :name          "count"
                        :semantic_type :type/Quantity
                        :source        :aggregation
                        :field_ref     [:aggregation 0]}]
                      (t2/select-one-fn :result_metadata :model/Card :name card-name))))))))))

(defn- updating-card-updates-metadata-query []
  (mt/mbql-query venues {:fields [$id $name]}))

(defn- norm [s]
  (u/upper-case-en (:name s)))

(defn- to-native [query]
  {:database (:database query)
   :type     :native
   :native   (qp.compile/compile query)})

(deftest updating-card-updates-metadata
  (let [query          (updating-card-updates-metadata-query)
        modified-query (mt/mbql-query venues {:fields [$id $name $price]})]
    (testing "Updating query updates metadata"
      (doseq [[query-type query modified-query] [["mbql" query modified-query]
                                                 ["native" (to-native query) (to-native modified-query)]]]
        (testing (str "For: " query-type)
          (mt/with-model-cleanup [:model/Card]
            (let [{metadata :result_metadata
                   card-id  :id :as card} (mt/user-http-request
                                           :crowberto :post 200
                                           "card"
                                           (card-with-name-and-query "card-name"
                                                                     query))
                  ;; simulate a user changing the query without rerunning the query
                  updated   (mt/user-http-request
                             :crowberto :put 200 (str "card/" card-id)
                             (assoc card :dataset_query modified-query))
                  retrieved (mt/user-http-request :crowberto :get 200 (str "card/" card-id))]
              (is (= ["ID" "NAME"] (map norm metadata)))
              (is (= ["ID" "NAME" "PRICE"]
                     (map norm (t2/select-one-fn :result_metadata :model/Card :id card-id))))
              (testing "A PUT returns the updated object, so no follow-on GET is required (#34828)"
                (is (=
                     (-> updated
                         (update :last-edit-info dissoc :timestamp)
                         (dissoc :collection))
                     (-> retrieved
                         (update :last-edit-info dissoc :timestamp)
                         (dissoc :collection))))))))))))

(deftest updating-card-updates-metadata-2
  (let [query (updating-card-updates-metadata-query)]
    (testing "Updating other parts but not query does not update the metadata"
      (let [orig   (mt/original-fn #'card.metadata/legacy-result-metadata-future)
            called (atom 0)]
        (mt/with-dynamic-fn-redefs [card.metadata/legacy-result-metadata-future (fn [q]
                                                                                  (swap! called inc)
                                                                                  (orig q))]
          (mt/with-model-cleanup [:model/Card]
            (let [card (mt/user-http-request :crowberto :post 200 "card"
                                             (card-with-name-and-query "card-name"
                                                                       query))]
              (is (= 1
                     @called))
              (is (=? {:result_metadata #(= ["ID" "NAME"] (map norm %))}
                      card))
              (mt/user-http-request
               :crowberto :put 200 (str "card/" (u/the-id card))
               (assoc card
                      :description "a change that doesn't change the query"
                      :name "compelling title"
                      :cache_ttl 20000
                      :display "table"
                      :collection_position 1))
              (is (= 1
                     @called)))))))))

(deftest save-card-metadata-asynchronously-test
  (testing "POST and PUT /api/card save result metadata that is not ready within the sync wait once it is computed"
    (let [orig    (mt/original-fn #'card.metadata/legacy-result-metadata-future)
          release (atom (promise))
          mp      (mt/metadata-provider)]
      (mt/with-dynamic-fn-redefs [card.metadata/legacy-result-metadata-future (fn [query]
                                                                                (let [gate     @release
                                                                                      metadata (orig query)]
                                                                                  (future @gate @metadata)))]
        (mt/with-model-cleanup [:model/Card]
          (let [saved-names (fn [card-id n]
                              (map norm (u/poll {:thunk       #(t2/select-one-fn :result_metadata :model/Card :id card-id)
                                                 :done?       #(= n (count %))
                                                 :timeout-ms  10000
                                                 :interval-ms 50})))
                card        (mt/user-http-request :crowberto :post 200 "card"
                                                  (card-with-name-and-query (mt/random-name)
                                                                            (lib/native-query mp "SELECT count(*) AS n FROM venues")))]
            (is (empty? (:result_metadata card)))
            (deliver @release true)
            (is (= ["N"] (saved-names (:id card) 1)))
            (reset! release (promise))
            (mt/user-http-request :crowberto :put 200 (str "card/" (:id card))
                                  {:dataset_query (lib/native-query mp "SELECT count(*) AS n, max(price) AS p FROM venues")})
            (deliver @release true)
            (is (= ["N" "P"] (saved-names (:id card) 2)))))))))

(deftest ^:parallel updating-card-updates-metadata-3
  (let [query (updating-card-updates-metadata-query)]
    (testing "Patching the card _without_ the query does not clear the metadata"
      ;; in practice the application does not do this. But cypress does and it poisons the state of the frontend
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [card (mt/user-http-request :crowberto :post 200 "card"
                                         (card-with-name-and-query "card-name"
                                                                   query))]
          (is (= ["ID" "NAME"] (map norm (:result_metadata card))))
          (let [updated (mt/user-http-request :crowberto :put 200 (str "card/" (:id card))
                                              {:description "I'm innocently updating the description"
                                               :type        :model})]
            (is (= ["ID" "NAME"] (map norm (:result_metadata updated))))))))))

(deftest ^:parallel updating-card-updates-metadata-4
  (let [query (updating-card-updates-metadata-query)]
    (testing "You can update just the metadata"
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [card (mt/user-http-request :crowberto :post 200 "card"
                                         (card-with-name-and-query "card-name"
                                                                   query))]
          (is (= ["ID" "NAME"] (map norm (:result_metadata card))))
          (let [new-metadata (map #(assoc % :display_name "UPDATED") (:result_metadata card))
                updated      (mt/user-http-request :crowberto :put 200 (str "card/" (:id card))
                                                   {:result_metadata new-metadata})]
            (is (= ["UPDATED" "UPDATED"]
                   (map :display_name (:result_metadata updated))))))))))

(deftest model-aggregation-metadata-preserved-on-query-test
  (testing "Custom display_name on aggregation columns should be preserved when querying a model (#26755)"
    (let [mp    (mt/metadata-provider)
          query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                    (lib/aggregate (lib/count))
                    (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :quantity))))
                    (lib/breakout (lib.metadata/field mp (mt/id :orders :product_id)))
                    (lib/breakout (lib/with-temporal-bucket
                                    (lib.metadata/field mp (mt/id :orders :created_at))
                                    :year)))]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [card    (mt/user-http-request :crowberto :post 200 "card"
                                            {:name                   "model-metadata-test"
                                             :type                   "model"
                                             :display                "table"
                                             :dataset_query          query
                                             :visualization_settings {}})
              card-id (:id card)]
          ;; Verify initial metadata has default display names
          (is (= ["Product ID" "Created At: Year" "Count" "Sum of Quantity"]
                 (map :display_name (:result_metadata card))))
          ;; Rename all columns
          (let [renames         {"PRODUCT_ID"  "Termekazonosito"
                                 "CREATED_AT"  "Keszites eve"
                                 "count"       "Darabszam"
                                 "sum"         "Osszes mennyiseg"}
                new-metadata    (mapv (fn [col]
                                        (if-let [new-name (get renames (:name col))]
                                          (assoc col :display_name new-name)
                                          col))
                                      (:result_metadata card))
                expected-names  ["Termekazonosito" "Keszites eve" "Darabszam" "Osszes mennyiseg"]
                updated-card    (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                                                      {:result_metadata new-metadata})]
            ;; Verify the PUT response has the custom display names.
            ;; ": Year" should NOT be re-appended to a user-customized temporal column name.
            (is (= expected-names
                   (map :display_name (:result_metadata updated-card))))
            ;; Now query the model and verify custom display names are preserved in the response
            (let [query-response (mt/user-http-request :crowberto :post 202 (format "card/%d/query" card-id))]
              (is (= expected-names
                     (map :display_name (get-in query-response [:data :results_metadata :columns]))))
              ;; Also verify the card's stored metadata in DB wasn't overwritten
              (is (= expected-names
                     (map :display_name (t2/select-one-fn :result_metadata :model/Card :id card-id)))))))))))

(deftest updating-model-query-does-not-shift-metadata-overrides-test
  (testing "Metadata should not shift to another column with the same name when the query changes (#60930)"
    ;; Clean up Revisions explicitly. Direct Card cleanup bypasses the hook that would normally delete the
    ;; Revisions created by this test's POST and PUT requests.
    (mt/with-model-cleanup [:model/Card :model/Revision]
      (let [mp                 (mt/metadata-provider)
            orders-table       (lib.metadata/table mp (mt/id :orders))
            products-table     (lib.metadata/table mp (mt/id :products))
            reviews-table      (lib.metadata/table mp (mt/id :reviews))
            orders-id          (lib.metadata/field mp (mt/id :orders :id))
            orders-user-id     (lib.metadata/field mp (mt/id :orders :user_id))
            orders-product-id  (lib.metadata/field mp (mt/id :orders :product_id))
            orders-created-at  (lib.metadata/field mp (mt/id :orders :created_at))
            products-id        (lib.metadata/field mp (mt/id :products :id))
            products-created   (lib.metadata/field mp (mt/id :products :created_at))
            reviews-id         (lib.metadata/field mp (mt/id :reviews :id))
            reviews-product-id (lib.metadata/field mp (mt/id :reviews :product_id))
            reviews-created-at (lib.metadata/field mp (mt/id :reviews :created_at))
            join-query (fn [products-fields]
                         (-> (lib/query mp orders-table)
                             (lib/with-fields [orders-id orders-user-id orders-product-id orders-created-at])
                             (lib/join (-> (lib/join-clause products-table
                                                            [(lib/= orders-product-id products-id)])
                                           (lib/with-join-alias "Products")
                                           (lib/with-join-fields products-fields)))
                             (lib/join (-> (lib/join-clause reviews-table
                                                            [(lib/= orders-product-id reviews-product-id)])
                                           (lib/with-join-alias "Reviews")
                                           (lib/with-join-fields [reviews-id reviews-product-id reviews-created-at])))))
            with-products (mt/user-http-request :crowberto :post 200 "card"
                                                {:name                   "model 60930"
                                                 :type                   :model
                                                 :display                :table
                                                 :dataset_query          (join-query [products-id products-created])
                                                 :visualization_settings {}})
            card-id (:id with-products)
            without-products (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                                                   {:dataset_query   (join-query :none)})]
        (testing "columns get the correct display name after columns with the same name are removed"
          (is (= ["ID" "User ID" "Product ID" "Created At"
                  "Reviews → ID" "Reviews → Product ID" "Reviews → Created At"]
                 (map :display_name (:result_metadata without-products))
                 (map :display_name (t2/select-one-fn :result_metadata :model/Card :id card-id)))))
        (let [with-products-again (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                                                        {:dataset_query   (join-query [products-id products-created])})]
          (testing "columns get the correct display name after columns with the same name are added"
            (is (= ["ID" "User ID" "Product ID" "Created At"
                    "Products → ID" "Products → Created At"
                    "Reviews → ID" "Reviews → Product ID" "Reviews → Created At"]
                   (map :display_name (:result_metadata with-products-again))
                   (map :display_name (t2/select-one-fn :result_metadata :model/Card :id card-id))))))))))

(deftest ^:parallel updating-native-card-preserves-metadata
  (testing "A trivial change in a native question should not remove result_metadata (#37009)"
    (let [query (to-native (updating-card-updates-metadata-query))
          updated-query (update-in query [:native :query] str/replace #"\d+$" "1000")]
      ;; sanity check
      (is (not= query updated-query))
      ;; the actual test
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [card (mt/user-http-request :rasta :post 200 "card"
                                         (card-with-name-and-query "card-name"
                                                                   query))
              metadata (:result_metadata card)]
          (is (some? metadata))
          (let [updated (mt/user-http-request :rasta :put 200 (str "card/" (:id card))
                                              {:dataset_query updated-query})]
            (is (= metadata (:result_metadata updated)))))))))

(deftest fetch-results-metadata-test
  (testing "Check that the generated query to fetch the query result metadata includes user information in the generated query"
    (mt/with-non-admin-groups-no-root-collection-perms
      (let [card-name (mt/random-name)]
        (mt/with-temp [:model/Collection collection]
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
          (mt/with-model-cleanup [:model/Card]
            ;; Rebind the `execute-statement!` function so that we can capture the generated SQL and inspect it
            (let [orig       sql-jdbc.execute/execute-statement!
                  sql-result (atom nil)]
              (with-redefs [sql-jdbc.execute/execute-statement! (fn [driver stmt sql]
                                                                  (reset! sql-result sql)
                                                                  (orig driver stmt sql))
                            driver/query-result-metadata        (get-method driver/query-result-metadata :default)
                            card.metadata/metadata-sync-wait-ms 30000]
                (mt/user-http-request
                 :crowberto :post 200 "card"
                 (assoc (card-with-name-and-query card-name)
                        :dataset_query      (mt/native-query {:query "SELECT count(*) AS \"count\" FROM VENUES"})
                        :collection_id      (u/the-id collection))))
              (testing "check the correct metadata was fetched and was saved in the DB"
                (is (=? [{:base_type      (count-base-type)
                          :display_name   "count"
                          :name           "count"}]
                        (t2/select-one-fn :result_metadata :model/Card :name card-name))))
              (testing "Was the user id found in the generated SQL?"
                (is (string? @sql-result))
                (when-some [s @sql-result]
                  (is (re-find (re-pattern (str "userID: " (mt/user->id :crowberto)))
                               s)))))))))))

(deftest create-card-with-collection-position
  (testing "Make sure we can create a Card with a Collection position"
    (mt/with-non-admin-groups-no-root-collection-perms
      (let [card-name (mt/random-name)]
        (mt/with-temp [:model/Collection collection]
          (mt/with-model-cleanup [:model/Card]
            (is (=? {:collection_id       (u/the-id collection)
                     :collection_position 1
                     :name                card-name}
                    (mt/user-http-request :crowberto :post 200 "card"
                                          (assoc (card-with-name-and-query card-name)
                                                 :collection_id (u/the-id collection), :collection_position 1))))
            (is (=? {:collection_id       (u/the-id collection)
                     :collection_position 1}
                    (t2/select-one :model/Card :name card-name)))))))))

(deftest create-card-with-entity-id-as-collection-id-test
  (testing "POST /api/card with entity ID as collection_id"
    (testing "Should be able to create a Card using collection entity ID"
      (mt/with-non-admin-groups-no-root-collection-perms
        (let [card-name (mt/random-name)]
          (mt/with-temp [:model/Collection collection {}]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
            (mt/with-model-cleanup [:model/Card]
              (let [collection-entity-id (:entity_id collection)
                    created-card (mt/user-http-request :rasta :post 200 "card"
                                                       (assoc (card-with-name-and-query card-name)
                                                              :collection_id collection-entity-id))]
                (testing "Card should be created successfully"
                  (is (=? {:collection_id (u/the-id collection)
                           :name          card-name}
                          created-card)))
                (testing "Card should be saved with numeric collection_id in database"
                  (is (=? {:collection_id (u/the-id collection)}
                          (t2/select-one :model/Card :name card-name))))))))))))

(deftest create-card-with-entity-id-and-nil-collection-id-test
  (testing "POST /api/card with nil collection_id should work (root collection)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (let [card-name (mt/random-name)]
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection/root-collection)
        (mt/with-model-cleanup [:model/Card]
          (let [created-card (mt/user-http-request :rasta :post 200 "card"
                                                   (assoc (card-with-name-and-query card-name)
                                                          :collection_id nil))]
            (testing "Card should be created successfully in root collection"
              (is (=? {:collection_id nil
                       :name          card-name}
                      created-card)))
            (testing "Card should be saved with nil collection_id in database"
              (is (=? {:collection_id nil}
                      (t2/select-one :model/Card :name card-name))))))))))

(deftest create-card-with-entity-id-and-position-test
  (testing "POST /api/card with entity ID as collection_id and collection_position"
    (mt/with-non-admin-groups-no-root-collection-perms
      (let [card-name (mt/random-name)]
        (mt/with-temp [:model/Collection collection {}]
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
          (mt/with-model-cleanup [:model/Card]
            (let [collection-entity-id (:entity_id collection)
                  created-card (mt/user-http-request :rasta :post 200 "card"
                                                     (assoc (card-with-name-and-query card-name)
                                                            :collection_id collection-entity-id
                                                            :collection_position 1))]
              (testing "Card should be created with correct collection and position"
                (is (=? {:collection_id       (u/the-id collection)
                         :collection_position 1
                         :name                card-name}
                        created-card)))
              (testing "Card should be saved correctly in database"
                (is (=? {:collection_id       (u/the-id collection)
                         :collection_position 1}
                        (t2/select-one :model/Card :name card-name)))))))))))

(deftest create-card-with-invalid-entity-id-test
  (testing "POST /api/card with invalid entity ID should return 400"
    (mt/with-model-cleanup [:model/Card]
      (let [invalid-entity-id "invalid_entity_id_12345"
            response (mt/user-http-request :crowberto :post 400 "card"
                                           (assoc (card-with-name-and-query)
                                                  :collection_id invalid-entity-id))]
        (testing "Should get 400 for malformed entity ID"
          (is (contains? (:errors response) :collection_id)))))))

(deftest need-permission-for-collection
  (testing "You need to have Collection permissions to create a Card in a Collection"
    (mt/with-non-admin-groups-no-root-collection-perms
      (let [card-name (mt/random-name)]
        (mt/with-temp [:model/Collection collection]
          (mt/with-model-cleanup [:model/Card]
            (mt/user-http-request :rasta :post 403 "card"
                                  (assoc (card-with-name-and-query card-name)
                                         :collection_id (u/the-id collection)
                                         :collection_position 1))
            (is (nil? (some-> (t2/select-one [:model/Card :collection_id :collection_position] :name card-name)
                              (update :collection_id (partial = (u/the-id collection))))))))))))

(deftest create-card-check-adhoc-query-permissions-test
  (testing (str "Ad-hoc query perms should be required to save a Card -- otherwise people could save arbitrary "
                "queries, then run them.")
    ;; create a copy of the test data warehouse DB, then revoke permissions to it for All Users. Only admins should be
    ;; able to ad-hoc query it now.
    (mt/with-temp-copy-of-db
      (mt/with-no-data-perms-for-all-users!
        (let [query        (mt/mbql-query venues)
              create-card! (fn [test-user expected-status-code]
                             (mt/with-model-cleanup [:model/Card]
                               (mt/user-http-request test-user :post expected-status-code "card"
                                                     (merge (mt/with-temp-defaults :model/Card) {:dataset_query query}))))]
          (testing "admin should be able to save a Card if All Users doesn't have ad-hoc data perms"
            (is (some? (create-card! :crowberto 200))))
          (testing "non-admin should get an error"
            (testing "Permissions errors keep their meaningful message (#14931)"
              (testing "but not the ex-data: the (preprocessed) query inlines source Cards the user may not read (SEC-1173)"
                (is (= "You cannot save this Question because you do not have permissions to run its query."
                       (create-card! :rasta 403)))))))))))

(deftest create-card-nested-unreadable-card-403-does-not-leak-definition-test
  (testing "POST /api/card"
    (testing "the 403 for a query nesting a Card the caller cannot read does not echo that Card's definition"
      (mt/with-temp [:model/Card {secret-id :id} {:collection_id (u/the-id (collection/user->personal-collection
                                                                            (mt/user->id :crowberto)))
                                                  :dataset_query (mt/native-query {:query "SELECT 1 AS sec_1173_marker"})}]
        (let [body (mt/with-model-cleanup [:model/Card]
                     (mt/user-http-request :rasta :post 403 "card"
                                           (merge (mt/with-temp-defaults :model/Card)
                                                  {:dataset_query (mt/mbql-query nil {:source-table (str "card__" secret-id)})
                                                   :collection_id (-> :rasta mt/user->id collection/user->personal-collection u/the-id)})))]
          (is (= "You cannot save this Question because you do not have permissions to run its query."
                 body)))))))

(deftest save-card-with-sensitive-field-test
  (testing "non-admins can't save a query that references a :sensitive column (SEC-829)"
    (let [sensitive-query (mt/mbql-query users {:fields [$id $password]})]
      (mt/with-model-cleanup [:model/Card]
        (testing "POST /api/card"
          (let [body (mt/user-http-request :rasta :post 400 "card"
                                           (card-with-name-and-query (mt/random-name) sensitive-query))]
            (is (=? #".*not available for querying.*" body))
            (testing "without naming the column"
              (is (not (re-find #"(?i)password" (pr-str body))))))
          (is (some? (mt/user-http-request :crowberto :post 200 "card"
                                           (card-with-name-and-query (mt/random-name) sensitive-query))))))
      (mt/with-temp [:model/Card card {:creator_id    (mt/user->id :crowberto)
                                       :dataset_query sensitive-query}]
        (testing "PUT /api/card/:id without changing the query still works on a card an admin saved"
          (is (=? {:name "Renamed"}
                  (mt/user-http-request :rasta :put 200 (format "card/%d" (:id card)) {:name "Renamed"}))))
        (testing "PUT /api/card/:id changing the query to another one that references the column is rejected"
          (is (=? #".*not available for querying.*"
                  (mt/user-http-request :rasta :put 400 (format "card/%d" (:id card))
                                        {:dataset_query (mt/mbql-query users {:fields [$password]})})))))
      (mt/with-temp [:model/Card card {:dataset_query (mt/mbql-query users)}]
        (testing "PUT /api/card/:id adding the column to a query is rejected"
          (is (=? #".*not available for querying.*"
                  (mt/user-http-request :rasta :put 400 (format "card/%d" (:id card))
                                        {:dataset_query sensitive-query}))))))))

(deftest sensitive-field-in-saved-content-test
  (testing "content someone else saved that uses a :sensitive column keeps working for non-admins who can see it"
    (mt/with-temp [:model/Card    card    {:creator_id    (mt/user->id :crowberto)
                                           :dataset_query (mt/mbql-query users
                                                            {:fields   [$id $password]
                                                             :filter   [:not-null $password]
                                                             :order-by [[:asc $id]]
                                                             :limit    1})}
                   :model/Segment segment {:definition (let [mp (mt/metadata-provider)]
                                                         (-> (lib/query mp (lib.metadata/table mp (mt/id :users)))
                                                             (lib/filter (lib/starts-with (lib.metadata/field mp (mt/id :users :password)) "4"))))}]
      (testing "running the saved card"
        (is (= [[1 "4be68cda-6fd5-4ba7-944e-2b475600bda5"]]
               (mt/rows (mt/user-http-request :rasta :post 202 (format "card/%d/query" (:id card)))))))
      (testing "an ad-hoc query built on top of the saved card"
        (is (= [["4be68cda-6fd5-4ba7-944e-2b475600bda5"]]
               (mt/rows (mt/user-http-request :rasta :post 202 "dataset"
                                              {:database (mt/id)
                                               :type     :query
                                               :query    {:source-table (str "card__" (:id card))
                                                          :fields       [[:field "PASSWORD" {:base-type :type/Text}]]}})))))
      (testing "an ad-hoc query using a segment defined on the column"
        (is (= [[1]]
               (mt/rows (mt/user-http-request :rasta :post 202 "dataset"
                                              (mt/mbql-query users
                                                {:fields   [$id]
                                                 :filter   [:segment (:id segment)]
                                                 :order-by [[:asc $id]]
                                                 :limit    1})))))))))

(deftest create-card-parameter-permissions-generic-error-test
  (testing "POST /api/card"
    (testing "the 403 for a parameter field the user cannot query names neither the table nor its ids"
      (mt/with-temp-copy-of-db
        (mt/with-no-data-perms-for-all-users!
          ;; the entire response body is the generic message
          (is (= "You must have data permissions to add a parameter referencing this Field."
                 (mt/user-http-request :rasta :post 403 "card"
                                       (assoc (card-with-name-and-query)
                                              :parameters [{:id     "abc123"
                                                            :type   "category"
                                                            :name   "x"
                                                            :slug   "x"
                                                            :target [:dimension [:field (mt/id :venues :name) nil]]}])))))))))

(deftest ^:parallel create-card-with-type-and-dataset-test
  ;; Use `:rollback-only` like the sibling tests below. Otherwise, the two Cards created through the API
  ;; commit and leak into later tests that scan the Card table.
  (t2/with-transaction [_ nil {:rollback-only true}]
    (testing "can create a model using type"
      (is (=? {:type "model"}
              (mt/user-http-request :crowberto :post 200 "card" (assoc (card-with-name-and-query (mt/random-name))
                                                                       :type :model)))))
    (testing "default is a question"
      (is (=? {:type "question"}
              (mt/user-http-request :crowberto :post 200 "card" (card-with-name-and-query (mt/random-name))))))))

(deftest create-card-with-metric-type
  (mt/with-model-cleanup [:model/Card]
    (testing "can create a metric card"
      (is (=? {:type "metric"}
              (mt/user-http-request :crowberto :post 200 "card" (assoc (card-with-name-and-query (mt/random-name))
                                                                       :type "metric")))))))

(deftest update-card-with-type-and-dataset-test
  (testing "can toggle model using only type"
    (mt/with-temp [:model/Card card (mt/card-with-metadata
                                     {:dataset_query (mt/mbql-query orders
                                                       {:fields [$id $subtotal $created_at]})})]
      (let [base-metadata [{:id    (mt/id :orders :id)
                            :name  "ID"}
                           {:id    (mt/id :orders :subtotal)
                            :name  "SUBTOTAL"}
                           {:id    (mt/id :orders :created_at)
                            :name  "CREATED_AT"}]]
        (is (=? {:type            "question"
                 :result_metadata base-metadata}
                (mt/user-http-request :crowberto :get 200 (str "card/" (:id card))))
            "initial result_metadata is inferred correctly")
        (is (=? {:type            "model"
                 :result_metadata base-metadata}
                (mt/user-http-request :crowberto :put 200 (str "card/" (:id card)) {:type "model"})))
        (is (=? {:type            "question"
                 :result_metadata base-metadata}
                (mt/user-http-request :crowberto :put 200 (str "card/" (:id card)) {:type "question"})))))))

(deftest update-card-with-type-and-dataset-test-2-native-query
  (testing "can toggle model using only type for a native query"
    (mt/with-temp [:model/Card card (mt/card-with-metadata
                                     {:dataset_query
                                      (mt/native-query {:query "SELECT id, subtotal, created_at FROM orders"})})]
      (let [base-metadata [{:name      "ID"
                            :field_ref ["field" "ID" {:base-type "type/BigInteger"}]}
                           {:name      "SUBTOTAL"
                            :field_ref ["field" "SUBTOTAL" {:base-type "type/Float"}]}
                           {:name      "CREATED_AT"
                            :field_ref ["field" "CREATED_AT" {:base-type string?}]}]]
        (is (=? {:type            "question"
                 :result_metadata base-metadata}
                (mt/user-http-request :crowberto :get 200 (str "card/" (:id card))))
            "initial result_metadata is inferred correctly")
        (is (=? {:type            "model"
                 :result_metadata base-metadata}
                (mt/user-http-request :crowberto :put 200 (str "card/" (:id card)) {:type "model"})))
        (is (=? {:type            "question"
                 :result_metadata base-metadata}
                (mt/user-http-request :crowberto :put 200 (str "card/" (:id card)) {:type "question"})))))))

(deftest update-native-card-with-changed-columns-test
  (testing "metadata is recomputed correctly when the query changes"
    (mt/with-temp [:model/Card card (mt/card-with-metadata
                                     {:dataset_query
                                      (mt/native-query {:query "SELECT id, subtotal, created_at FROM orders"})})]
      (let [base-metadata [{:name      "ID"
                            :field_ref ["field" "ID" {:base-type "type/BigInteger"}]}
                           {:name      "SUBTOTAL"
                            :field_ref ["field" "SUBTOTAL" {:base-type "type/Float"}]}
                           {:name      "CREATED_AT"
                            :field_ref ["field" "CREATED_AT" {:base-type string?}]}]]
        (is (=? {:type            "question"
                 :result_metadata base-metadata}
                (mt/user-http-request :crowberto :get 200 (str "card/" (:id card))))
            "initial result_metadata is inferred correctly")
        (is (=? {:type            "model"
                 :result_metadata base-metadata}
                (mt/user-http-request :crowberto :put 200 (str "card/" (:id card))
                                      (assoc card :type "model"))))
        (is (=? {:type            "question"
                 :result_metadata base-metadata}
                (mt/user-http-request :crowberto :put 200 (str "card/" (:id card)) {:type "question"})))))))

(deftest update-card-with-metric-type
  (testing "can update a metric"
    (mt/with-temp [:model/Card card {:dataset_query (mbql-count-query)
                                     :type "metric"}]
      (is (=? {:dataset_query {:stages [{:source-table (mt/id :checkins)}]}
               :type    "metric"}
              (mt/user-http-request :crowberto :put 200 (str "card/" (:id card))
                                    {:dataset_query (mbql-count-query (mt/id) (mt/id :checkins))}))))))

(deftest card-referencing-card-without-permission-should-fail
  (testing "POST /api/card"
    (testing "Make sure if we don't have access to table, creatings a query on query on the table should fail"
      (mt/with-premium-features #{:advanced-permissions}
        (mt/with-no-data-perms-for-all-users!
          (mt/with-non-admin-groups-no-root-collection-perms
            (mt/with-temp [:model/Card card {:database_id   (mt/id)
                                             :dataset_query {:query    {:source-table (mt/id :venues)}
                                                             :type     :query
                                                             :database (mt/id)}}]
              (mt/user-http-request :rasta :post 403 (format "card/%d/query" (u/the-id card)))
              (mt/user-http-request :rasta :post 403 "card" {:name "DUPLICATE"
                                                             :display "table"
                                                             :visualization_settings {}
                                                             :database_id (mt/id)
                                                             :dataset_query {:query    {:source-table (format "card__%s" (u/the-id card))}
                                                                             :type     :query
                                                                             :database (mt/id)}
                                                             :collection_id (-> :rasta mt/user->id collection/user->personal-collection u/the-id)}))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                    COPYING A CARD (POST /api/card/:id/copy)                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest copy-card
  (testing "POST /api/card/:id/copy"
    (testing "Test that we can copy a Card"
      (mt/with-full-data-perms-for-all-users!
        (mt/with-non-admin-groups-no-root-collection-perms
          (mt/with-temp [:model/Collection collection]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
            (mt/with-model-cleanup [:model/Card]
              (let [card    (assoc (card-with-name-and-query (mt/random-name)
                                                             (mbql-count-query (mt/id) (mt/id :venues)))
                                   :collection_id (u/the-id collection))
                    card    (mt/user-http-request :rasta :post 200 "card" card)
                    newcard (mt/user-http-request :rasta :post 200 (format "card/%d/copy" (u/the-id card)))]
                (is (= (:name newcard) (str "Copy of " (:name card))))
                (is (= (:display newcard) (:display card)))
                (is (not= (:id newcard) (:id card)))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                            FETCHING A SPECIFIC CARD                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest fetch-card-test
  (testing "GET /api/card/:id"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card       card {:collection_id (u/the-id collection)
                                             :dataset_query (mt/mbql-query venues)}]
        (testing "You have to have Collection perms to fetch a Card"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 (str "card/" (u/the-id card))))))
        (testing "Should be able to fetch the Card if you have Collection read perms"
          (perms/grant-collection-read-permissions! (perms-group/all-users) collection)
          (is (=? (merge
                   card-defaults
                   (select-keys card [:id :name :entity_id :created_at :updated_at :last_used_at])
                   {:dashboard_count        0
                    :parameter_usage_count  0
                    :creator_id             (mt/user->id :rasta)
                    :creator                (merge
                                             (select-keys (mt/fetch-user :rasta) [:id])
                                             {:common_name  "Rasta Toucan"
                                              :last_name    "Toucan"
                                              :first_name   "Rasta"
                                              :email        "rasta@metabase.com"})
                    :dataset_query          (-> (:dataset_query card)
                                                (dissoc :lib/metadata)
                                                mt/obj->json->obj)
                    :display                "table"
                    :query_type             "query"
                    :visualization_settings {}
                    :can_write              false
                    :database_id            (mt/id) ; these should be inferred from the dataset_query
                    :table_id               (mt/id :venues)
                    :collection_id          (u/the-id collection)
                    :collection             (into {:is_personal false} collection)
                    :result_metadata        (mt/obj->json->obj (:result_metadata card))
                    :metabase_version       config/mb-version-string})
                  (mt/user-http-request :rasta :get 200 (str "card/" (u/the-id card))))))
        (testing "Card should include last edit info if available"
          (mt/with-temp [:model/User     {user-id :id} {:first_name "Test" :last_name "User" :email "user@test.com"}
                         :model/Revision _             {:model    "Card"
                                                        :model_id (:id card)
                                                        :user_id  user-id
                                                        :object   (revision/snapshot :model/Card card)}]
            (is (= {:id true :email "user@test.com" :first_name "Test" :last_name "User" :timestamp true}
                   (-> (mt/user-http-request :rasta :get 200 (str "card/" (u/the-id card)))
                       mt/boolean-ids-and-timestamps
                       :last-edit-info)))))
        (testing "Card should include moderation reviews"
          (letfn [(clean [mr] (-> mr
                                  (update :user #(select-keys % [:id]))
                                  (select-keys [:status :text :user])))]
            (mt/with-temp [:model/ModerationReview review {:moderated_item_id   (:id card)
                                                           :moderated_item_type "card"
                                                           :moderator_id        (mt/user->id :rasta)
                                                           :most_recent         true
                                                           :status              "verified"
                                                           :text                "lookin' good"}]
              (is (= [(clean (assoc review :user {:id true}))]
                     (->> (mt/user-http-request :rasta :get 200 (str "card/" (u/the-id card)))
                          mt/boolean-ids-and-timestamps
                          :moderation_reviews
                          (map clean)))))))))))

(deftest fetch-card-entity-id-test
  (testing "GET /api/card/:id with entity ID"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card       card {:collection_id (u/the-id collection)
                                             :dataset_query (mt/mbql-query venues)}]
        (testing "Should be able to fetch a Card using entity ID when you have Collection read perms"
          (perms/grant-collection-read-permissions! (perms-group/all-users) collection)
          (is (=? {:name (:name card)}
                  (mt/user-http-request :rasta :get 200 (str "card/" (:entity_id card))))))))))

(deftest card-query-metadata-entity-id-test
  (testing "GET /api/card/:id/query_metadata with entity ID"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card       card {:collection_id (u/the-id collection)
                                             :dataset_query (mt/mbql-query venues)}]
        (testing "Should be able to get query metadata using entity ID when you have Collection read perms"
          (perms/grant-collection-read-permissions! (perms-group/all-users) collection)
          (is (map? (mt/user-http-request :rasta :get 200 (str "card/" (:entity_id card) "/query_metadata")))))))))

(deftest run-query-entity-id-test
  (testing "POST /api/card/:card-id/query with entity ID"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card       card {:collection_id (u/the-id collection)
                                             :dataset_query (mt/mbql-query venues)}]
        (testing "Should be able to run query using entity ID when you have Collection read perms"
          (perms/grant-collection-read-permissions! (perms-group/all-users) collection)
          (is (map? (mt/user-http-request :rasta :post 202 (str "card/" (:entity_id card) "/query")))))))))

(deftest ^:parallel fetch-card-404-test
  (testing "GET /api/card/:id"
    (is (= "Not found."
           (mt/user-http-request :crowberto :get 404 (format "card/%d" Integer/MAX_VALUE))))))

(deftest fetch-card-with-metric-type
  (testing "can fetch a metric card"
    (mt/with-temp [:model/Card card {:dataset_query (mbql-count-query)
                                     :type "metric"}]
      (is (=? {:type "metric"}
              (mt/user-http-request :crowberto :get 200 (str "card/" (u/the-id card))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                       UPDATING A CARD (PUT /api/card/:id)
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest ^:parallel updating-a-card-that-doesnt-exist-should-give-a-404
  (is (= "Not found."
         (mt/user-http-request :crowberto :put 404 (format "card/%d" Integer/MAX_VALUE) {}))))

(deftest test-that-we-can-edit-a-card
  (mt/with-temp [:model/Card card {:name "Original Name"}]
    (with-cards-in-writeable-collection! card
      (is (= "Original Name"
             (t2/select-one-fn :name :model/Card, :id (u/the-id card))))
      (is (= {:timestamp true, :first_name "Rasta", :last_name "Toucan", :email "rasta@metabase.com", :id true}
             (-> (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card)) {:name "Updated Name"})
                 mt/boolean-ids-and-timestamps
                 :last-edit-info)))
      (is (= "Updated Name"
             (t2/select-one-fn :name :model/Card, :id (u/the-id card)))))))

(deftest can-we-update-a-card-s-archived-status-
  (mt/with-temp [:model/Card card]
    (with-cards-in-writeable-collection! card
      (let [archived?     (fn [] (:archived (t2/select-one :model/Card :id (u/the-id card))))
            set-archived! (fn [archived]
                            (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card)) {:archived archived})
                            (archived?))]
        (is (= false
               (archived?)))
        (is (true?
             (set-archived! true)))
        (is (= false
               (set-archived! false)))))))

(deftest we-shouldn-t-be-able-to-archive-cards-if-we-don-t-have-collection--write--perms
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection  collection {}
                   :model/Card card {:collection_id (u/the-id collection)}]
      (perms/grant-collection-read-permissions! (perms-group/all-users) collection)
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :put 403 (str "card/" (u/the-id card)) {:archived true}))))))

(deftest we-shouldn-t-be-able-to-unarchive-cards-if-we-don-t-have-collection--write--perms
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection  collection {}
                   :model/Card card {:collection_id (u/the-id collection) :archived true}]
      (perms/grant-collection-read-permissions! (perms-group/all-users) collection)
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :put 403 (str "card/" (u/the-id card)) {:archived false}))))))

(deftest clear-description-test
  (testing "Can we clear the description of a Card? (#4738)"
    (mt/with-temp [:model/Card card {:description "What a nice Card"}]
      (with-cards-in-writeable-collection! card
        (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card)) {:description nil})
        (is (nil? (t2/select-one-fn :description :model/Card :id (u/the-id card))))))))

(deftest description-should-be-blankable-as-well
  (mt/with-temp [:model/Card card {:description "What a nice Card"}]
    (with-cards-in-writeable-collection! card
      (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card)) {:description ""})
      (is (= ""
             (t2/select-one-fn :description :model/Card :id (u/the-id card)))))))

(deftest update-card-parameters-test
  (testing "PUT /api/card/:id"
    (mt/with-temp [:model/Card card]
      (testing "successfully update with valid parameters"
        (is (partial= {:parameters [{:id   "random-id"
                                     :type "number"}]}
                      (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card))
                                            {:parameters [{:id   "random-id"
                                                           :type "number"}]})))))
    (mt/with-temp [:model/Card card {:parameters [{:id   "random-id"
                                                   :type "number"}]}]
      (testing "nil parameters will no-op"
        (is (partial= {:parameters [{:id   "random-id"
                                     :type "number"}]}
                      (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card))
                                            {:parameters nil}))))
      (testing "an empty list will remove parameters"
        (is (partial= {:parameters []}
                      (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card))
                                            {:parameters []})))))))

(deftest update-card-parameter-mappings-test
  (testing "PUT /api/card/:id"
    (mt/with-temp [:model/Card card]
      (testing "successfully update with valid parameter_mappings"
        (is (partial= {:parameter_mappings [{:parameter_id "abc123", :card_id 10,
                                             :target ["dimension" ["template-tag" "category"]]}]}
                      (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card))
                                            {:parameter_mappings [{:parameter_id "abc123", :card_id 10,
                                                                   :target ["dimension" ["template-tag" "category"]]}]})))))))

(deftest update-card-parameter-mappings-test-2
  (testing "PUT /api/card/:id"
    (mt/with-temp [:model/Card card {:parameter_mappings [{:parameter_id "abc123", :card_id 10,
                                                           :target ["dimension" ["template-tag" "category"]]}]}]
      (testing "nil parameters will no-op"
        (is (partial= {:parameter_mappings [{:parameter_id "abc123", :card_id 10,
                                             :target ["dimension" ["template-tag" "category"]]}]}
                      (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card))
                                            {:parameters nil}))))
      (testing "an empty list will remove parameter_mappings"
        (is (partial= {:parameter_mappings []}
                      (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card))
                                            {:parameter_mappings []})))))))

(deftest update-embedding-params-test
  (testing "PUT /api/card/:id"
    (mt/with-temp [:model/Card card]
      (testing "If embedding is disabled, even an admin should not be allowed to update embedding params"
        (mt/with-temporary-setting-values [enable-embedding-modular false]
          (is (= "Embedding is not enabled."
                 (mt/user-http-request :crowberto :put 400 (str "card/" (u/the-id card))
                                       {:embedding_params {:abc "enabled"}})))))
      (mt/with-temporary-setting-values [enable-embedding-modular true]
        (testing "Non-admin should not be allowed to update Card's embedding parms"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :put 403 (str "card/" (u/the-id card))
                                       {:embedding_params {:abc "enabled"}}))))
        (testing "Admin should be able to update Card's embedding params"
          (mt/user-http-request :crowberto :put 200 (str "card/" (u/the-id card))
                                {:embedding_params {:abc "enabled"}})
          (is (= {"abc" "enabled"}
                 (t2/select-one-fn :embedding_params :model/Card :id (u/the-id card)))))))))

(deftest update-embedding-type-to-nil-test
  (testing "PUT /api/card/:id"
    (testing "Admin should be able to set embedding_type to nil to clear it"
      (mt/with-temporary-setting-values [enable-embedding-modular true]
        (mt/with-temp [:model/Card card {:enable_embedding true
                                         :embedding_type "static-legacy"}]
          (testing "Verify initial state has embedding_type set"
            (is (= "static-legacy"
                   (t2/select-one-fn :embedding_type :model/Card :id (u/the-id card)))))
          (testing "Setting embedding_type to nil should clear it"
            (let [response (mt/user-http-request :crowberto :put 200 (str "card/" (u/the-id card))
                                                 {:embedding_type nil})]
              (testing "Response should contain nil embedding_type"
                (is (= nil (:embedding_type response))))
              (testing "Database should contain nil embedding_type"
                (is (= nil
                       (t2/select-one-fn :embedding_type :model/Card :id (u/the-id card))))))))))))

(deftest can-we-change-the-collection-position-of-a-card-
  (mt/with-temp [:model/Card card]
    (with-cards-in-writeable-collection! card
      (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card))
                            {:collection_position 1})
      (is (= 1
             (t2/select-one-fn :collection_position :model/Card :id (u/the-id card)))))))

(deftest collection-preview-is-ignored-on-card-update-test
  (testing "PUT /api/card/:id ignores the removed collection preview flag"
    (mt/with-temp [:model/Card card]
      (with-cards-in-writeable-collection! card
        (is (not (contains? (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card))
                                                  {:collection_preview false})
                            :collection_preview)))))))

(deftest collection-preview-is-ignored-on-card-create-test
  (testing "POST /api/card ignores the removed collection preview flag"
    (mt/with-model-cleanup [:model/Card]
      (is (not (contains? (mt/user-http-request :crowberto :post 200 "card"
                                                (assoc (card-with-name-and-query "Preview card")
                                                       :collection_preview true))
                          :collection_preview))))))

(deftest card-responses-omit-collection-preview-test
  (testing "GET /api/card/:id no longer returns the removed collection preview flag"
    (mt/with-temp [:model/Card card]
      (is (not (contains? (mt/user-http-request :crowberto :get 200 (str "card/" (u/the-id card)))
                          :collection_preview))))))

(deftest ---and-unset--unpin--it-as-well-
  (mt/with-temp [:model/Card card {:collection_position 1}]
    (with-cards-in-writeable-collection! card
      (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card))
                            {:collection_position nil})
      (is (= nil
             (t2/select-one-fn :collection_position :model/Card :id (u/the-id card)))))))

(deftest ---we-shouldn-t-be-able-to-if-we-don-t-have-permissions-for-the-collection
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection  collection {}
                   :model/Card card {:collection_id (u/the-id collection)}]
      (mt/user-http-request :rasta :put 403 (str "card/" (u/the-id card))
                            {:collection_position 1})
      (is (= nil
             (t2/select-one-fn :collection_position :model/Card :id (u/the-id card)))))))

(deftest gets-a-card
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection  collection {}
                   :model/Card card {:collection_id (u/the-id collection), :collection_position 1}]
      (mt/user-http-request :rasta :put 403 (str "card/" (u/the-id card))
                            {:collection_position nil})
      (is (= 1
             (t2/select-one-fn :collection_position :model/Card :id (u/the-id card)))))))

(deftest update-card-validation-test
  (testing "PUT /api/card"
    (with-temp-native-card-with-params [_db card]
      (testing  "You cannot update a model to have variables"
        (is (= "A model made from a native SQL question cannot have a variable or field filter."
               (mt/user-http-request :rasta :put 400 (format "card/%d" (:id card)) {:type :model})))))))

(deftest ^:parallel turn-card-to-model-change-display-test
  (mt/with-temp [:model/Card card {:display :line}]
    (is (=? {:display "table"}
            (mt/user-http-request :crowberto :put 200 (str "card/" (:id card))
                                  {:type :model}))))
  (mt/with-temp [:model/Card card {:display :line}]
    (is (=? {:display "table"}
            (mt/user-http-request :crowberto :put 200 (str "card/" (:id card))
                                  {:type "model"})))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                        Updating the positions of stuff                                         |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- name->position [results]
  (zipmap (map :name results)
          (map :collection_position results)))

(defn get-name->collection-position
  "Call the collection endpoint for `collection-id` as `user-kwd`. Will return a map with the names of the items as
  keys and their position as the value"
  [user-kwd collection-or-collection-id]
  (name->position (:data (mt/user-http-request user-kwd :get 200
                                               (format "collection/%s/items" (u/the-id collection-or-collection-id))))))

(defmacro with-ordered-items
  "Macro for creating many sequetial collection_position model instances, putting each in `collection`"
  {:style/indent :defn}
  [collection model-and-name-syms & body]
  `(mt/with-temp ~(vec (mapcat (fn [idx [model-instance name-sym]]
                                 [model-instance name-sym {:name                (name name-sym)
                                                           :collection_id       `(u/the-id ~collection)
                                                           :collection_position idx}])
                               (iterate inc 1)
                               (partition-all 2 model-and-name-syms)))
     (testing (format "\nWith ordered items in Collection %d: %s"
                      (u/the-id ~collection)
                      ~(str/join ", " (for [[model symb] (partition-all 2 model-and-name-syms)]
                                        (format "%s %s" (name model) (name symb)))))
       ~@body)))

(deftest check-to-make-sure-we-can-move-a-card-in-a-collection-of-just-cards
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection collection]
      (with-ordered-items collection [:model/Card a
                                      :model/Card b
                                      :model/Card c
                                      :model/Card d]
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
        (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id c))
                              {:collection_position 1})
        (is (= {"c" 1
                "a" 2
                "b" 3
                "d" 4}
               (get-name->collection-position :rasta collection)))))))

(deftest add-new-card-update-positions-test
  (testing "POST /api/card"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection]
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
        (doseq [{:keys [message position expected]}
                [{:message  (str "Add a new card to an existing collection at position 1, will cause all existing "
                                 "positions to increment by 1")
                  :position 1
                  :expected {"d" 1
                             "a" 2
                             "b" 3
                             "c" 4}}
                 {:message  "Add new card in the middle, should only increment positions of objects that come after"
                  :position 2
                  :expected {"a" 1
                             "d" 2
                             "b" 3
                             "c" 4}}
                 {:message  "Add new card to end, shouldn't affect positions of other objects"
                  :position 4
                  :expected {"a" 1
                             "b" 2
                             "c" 3
                             "d" 4}}
                 {:message  (str "When adding a new Card to a Collection that does not have a position, it should not "
                                 "change positions of other objects")
                  :position nil
                  :expected {"a" 1
                             "b" 2
                             "c" 3
                             "d" nil}}]]
          (testing (str "\n" message)
            (with-ordered-items collection [:model/Dashboard a
                                            :model/Pulse     b
                                            :model/Card      c]
              (testing "Original collection, before adding the new card"
                (is (= {"a" 1
                        "b" 2
                        "c" 3}
                       (get-name->collection-position :crowberto collection))))
              (mt/with-model-cleanup [:model/Card]
                (mt/user-http-request :crowberto :post 200 "card"
                                      (merge (card-with-name-and-query "d")
                                             {:collection_id       (u/the-id collection)
                                              :collection_position position}))
                (is (= expected
                       (get-name->collection-position :rasta collection)))))))))))

(deftest move-existing-card-update-positions-test
  (testing "PUT /api/card/:id"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection]
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
        (doseq [{:keys [message position expected]}
                [{:message  "Move existing Card to front"
                  :position 1
                  :expected {"d" 1
                             "a" 2
                             "b" 3
                             "c" 4
                             "e" 5
                             "f" 6}}
                 {:message  "Move existing Card to end"
                  :position 6
                  :expected {"a" 1
                             "b" 2
                             "c" 3
                             "e" 4
                             "f" 5
                             "d" 6}}
                 {:message  (str "When setting Collection position to nil, positions of other things should be adjusted "
                                 "accordingly")
                  :position nil
                  :expected {"a" 1
                             "b" 2
                             "c" 3
                             "e" 4
                             "f" 5
                             "d" nil}}]]
          (testing (str "\n" message)
            (with-ordered-items collection [:model/Dashboard a
                                            :model/Dashboard b
                                            :model/Card      c
                                            :model/Card      d
                                            :model/Pulse     e
                                            :model/Pulse     f]
              (testing "Original collection, before moving the Card"
                (is (= {"a" 1
                        "b" 2
                        "c" 3
                        "d" 4
                        "e" 5
                        "f" 6}
                       (get-name->collection-position :crowberto collection))))
              (mt/user-http-request :crowberto :put 200 (str "card/" (u/the-id d))
                                    {:collection_position position, :collection_id (u/the-id collection)})
              (is (= expected
                     (get-name->collection-position :rasta collection))))))))))

(deftest give-existing-card-a-position-test
  (testing "Give an existing Card without a `:collection_position` a position, and things should be adjusted accordingly"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection  {coll-id :id :as collection} {}
                     :model/Card _ {:name "a", :collection_id coll-id, :collection_position 1}
                     ;; Card b does not start with a collection_position
                     :model/Card b {:name "b", :collection_id coll-id}
                     :model/Dashboard   _ {:name "c", :collection_id coll-id, :collection_position 2}
                     :model/Card _ {:name "d", :collection_id coll-id, :collection_position 3}]
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
        (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id b))
                              {:collection_position 2})
        (is (= {"a" 1
                "b" 2
                "c" 3
                "d" 4}
               (get-name->collection-position :rasta coll-id)))))))

(deftest change-collections-update-positions-test
  (testing (str "Change the Collection the Card is in, leave the position, should cause old and new collection to have "
                "their positions updated")
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection-1 {}
                     :model/Collection collection-2] {}
        (with-ordered-items collection-1 [:model/Dashboard a
                                          :model/Card      b
                                          :model/Pulse     c
                                          :model/Dashboard d]
          (with-ordered-items collection-2 [:model/Pulse     e
                                            :model/Card      f
                                            :model/Card      g
                                            :model/Dashboard h]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-1)
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-2)
            (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id f))
                                  {:collection_id (u/the-id collection-1)})
            (testing "Dest collection should get updated positions"
              (is (= {"a" 1
                      "f" 2
                      "b" 3
                      "c" 4
                      "d" 5}
                     (get-name->collection-position :rasta collection-1))))
            (testing "Original collection should get updated positions"
              (is (= {"e" 1
                      "g" 2
                      "h" 3}
                     (get-name->collection-position :rasta collection-2))))))))))

(deftest change-both-collection-and-position-test
  (testing "Change the collection and the position, causing both collections and the updated card to have their order changed"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection-1 {}
                     :model/Collection collection-2] {}
        (with-ordered-items collection-1 [:model/Pulse     a
                                          :model/Pulse     b
                                          :model/Dashboard c
                                          :model/Dashboard d]
          (with-ordered-items collection-2 [:model/Dashboard e
                                            :model/Dashboard f
                                            :model/Pulse     g
                                            :model/Card      h]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-1)
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-2)
            (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id h))
                                  {:collection_position 1, :collection_id (u/the-id collection-1)})
            (is (= {"h" 1
                    "a" 2
                    "b" 3
                    "c" 4
                    "d" 5}
                   (get-name->collection-position :rasta collection-1)))
            (is (= {"e" 1
                    "f" 2
                    "g" 3}
                   (get-name->collection-position :rasta collection-2)))))))))

(deftest update-card-check-adhoc-query-permissions-test
  (testing (str "Ad-hoc query perms should be required to update the query for a Card -- otherwise people could save "
                "arbitrary queries, then run them.")
    ;; create a copy of the test data warehouse DB, then revoke permissions to it for All Users. Only admins should be
    ;; able to ad-hoc query it now.
    (mt/with-temp-copy-of-db
      (mt/with-no-data-perms-for-all-users!
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
          (let [update-card! (fn [test-user expected-status-code request-body]
                               (mt/user-http-request test-user :put expected-status-code (format "card/%d" card-id)
                                                     request-body))]
            (testing "\nadmin"
              (testing "*should* be allowed to update query"
                (is (=? {:id            card-id
                         :dataset_query {:lib/type "mbql/query"
                                         :stages   [{:source-table (mt/id :checkins)}]}}
                        (update-card! :crowberto 200 {:dataset_query (mt/mbql-query checkins)})))))
            (testing "\nnon-admin"
              (testing "should be allowed to update fields besides query"
                (is (=? {:id   card-id
                         :name "Updated name"}
                        (update-card! :rasta 200 {:name "Updated name"}))))
              (testing "should *not* be allowed to update query"
                (testing "Permissions errors keep their meaningful message (#14931)"
                  (testing "but not the ex-data: the (preprocessed) query inlines source Cards the user may not read (SEC-1173)"
                    (is (= "You cannot save this Question because you do not have permissions to run its query."
                           (update-card! :rasta 403 {:dataset_query (mt/mbql-query users)})))))
                (testing "make sure query hasn't changed in the DB"
                  (is (=? {:lib/type :mbql/query
                           :stages   [{:source-table (mt/id :checkins)}]}
                          (t2/select-one-fn :dataset_query :model/Card :id card-id)))))
              (testing "should be allowed to update other fields if query is passed in but hasn't changed (##11719)"
                (is (=? {:id            card-id
                         :name          "Another new name"
                         :dataset_query {:lib/type "mbql/query"
                                         :stages   [{:source-table (mt/id :checkins)}]}}
                        (update-card! :rasta 200 {:name "Another new name", :dataset_query (t2/select-one-fn :dataset_query :model/Card :id card-id)})))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                        Card updates that impact alerts                                         |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- test-alert-deletion! [{:keys [message card deleted? disable-links? expected-email-re should-re-not-match? f]}]
  (testing message
    (notification.tu/with-channel-fixtures [:channel/email]
      (api.notification-test/with-send-messages-sync!
        (notification.tu/with-card-notification
          [notification {:card     (merge {:name "YOLO"} card)
                         :handlers [{:channel_type :channel/email
                                     :recipients  [{:type    :notification-recipient/user
                                                    :user_id (mt/user->id :crowberto)}
                                                   {:type    :notification-recipient/user
                                                    :user_id (mt/user->id :rasta)}
                                                   {:type    :notification-recipient/raw-value
                                                    :details {:value "ngoc@metabase.com"}}]}]
                         :notification-card {:disable_links (boolean disable-links?)}}]
          (when deleted?
            (let [[email] (notification.tu/with-mock-inbox-email!
                            (notification.tu/do-with-after-commit-now
                             #(f (t2/select-one :model/Card :id (-> notification :payload :card_id)))))]
              (is (=? {:bcc     #{"rasta@metabase.com" "crowberto@metabase.com" "ngoc@metabase.com"}
                       :subject "One of your alerts has stopped working"
                       :body    [{(str expected-email-re) (not should-re-not-match?)}]}
                      (mt/summarize-multipart-single-email email expected-email-re)))))
          (if deleted?
            (is (not (t2/exists? :model/Notification :id (:id notification)))
                "Alert should have been deleted")
            (is (t2/exists? :model/Notification :id (:id notification))
                "Alert should not have been deleted")))))))

(deftest alert-deletion-test
  (test-alert-deletion!
   {:message           "Archiving a Card should trigger Alert deletion"
    :deleted?          true
    :expected-email-re #"Alerts about [A-Za-z]+ \(#\d+\) have stopped because the question was archived by Rasta Toucan"
    :f                 (fn [card]
                         (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card)) {:archived true}))})
  (test-alert-deletion!
   {:message              "Archiving a Card should trigger Alert deletion with email links when disable_links: false"
    :deleted?             true
    :disable-links?       false
    :expected-email-re    #"If you want to restore the alert, go to the <a href=\".*\">trash</a>"
    :should-re-not-match? false
    :f                    (fn [card]
                            (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card)) {:archived true}))})
  (test-alert-deletion!
   {:message              "Archiving a Card should trigger Alert deletion without email links when disable_links: true"
    :deleted?             true
    :disable-links?       true
    :expected-email-re    #"If you want to restore the alert, go to the <a href=\".*\">trash</a>"
    :should-re-not-match? true
    :f                    (fn [card]
                            (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card)) {:archived true}))}))

(deftest alert-deletion-test-2
  (test-alert-deletion!
   {:message           "Validate changing a display type triggers alert deletion"
    :card              {:display :table}
    :deleted?          true
    :expected-email-re #"Alerts about <a href=\"https?://[^\/]+\/question/\d+\">([^<]+)<\/a> have stopped because the question was edited by Rasta Toucan"
    :f                 (fn [card]
                         (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card)) {:display :line}))})
  (test-alert-deletion!
   {:message              "Validate changing display type triggers alert deletion without email links when disable_links: true"
    :card                 {:display :table}
    :deleted?             true
    :disable-links?       true
    :expected-email-re    #"Alerts about <a href=\"https?://[^\/]+\/question/\d+\">([^<]+)<\/a> have stopped because the question was edited by Rasta Toucan"
    :should-re-not-match? true
    :f                    (fn [card]
                            (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card)) {:display :line}))}))

(deftest alert-deletion-test-3
  (test-alert-deletion!
   {:message           "Changing the display type from line to table should force a delete"
    :card              {:display :line}
    :deleted?          true
    :expected-email-re #"Alerts about <a href=\"https?://[^\/]+\/question/\d+\">([^<]+)<\/a> have stopped because the question was edited by Rasta Toucan"
    :f                 (fn [card]
                         (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card)) {:display :table}))}))

(deftest alert-deletion-test-4
  (test-alert-deletion!
   {:message           "Removing the goal value will trigger the alert to be deleted"
    :card              {:display                :line
                        :visualization_settings {:graph.goal_value 10}}
    :deleted?          true
    :expected-email-re #"Alerts about <a href=\"https?://[^\/]+\/question/\d+\">([^<]+)<\/a> have stopped because the question was edited by Rasta Toucan"
    :f                 (fn [card]
                         (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card)) {:visualization_settings {:something "else"}}))}))

(deftest alert-deletion-test-5
  (test-alert-deletion!
   {:message  "Adding an additional breakout does not cause the alert to be removed if no goal is set"
    :card     {:display                :line
               :visualization_settings {}
               :dataset_query          (assoc-in
                                        (mbql-count-query (mt/id) (mt/id :checkins))
                                        [:query :breakout]
                                        [[:field
                                          (mt/id :checkins :date)
                                          {:temporal-unit :month}]])}
    :deleted? false
    :f        (fn [card]
                (mt/user-http-request :crowberto :put 200 (str "card/" (u/the-id card))
                                      {:dataset_query (assoc-in (mbql-count-query (mt/id) (mt/id :checkins))
                                                                [:query :breakout] [[:field (mt/id :checkins :date) {:temporal-unit :month}]
                                                                                    [:field (mt/id :checkins :date) {:temporal-unit :year}]])}))}))

(deftest alert-deletion-test-6
  (test-alert-deletion!
   {:message           "Adding an additional breakout will cause the alert to be removed if a goal is set"
    :card              {:display                :line
                        :visualization_settings {:graph.goal_value 10}
                        :dataset_query          (assoc-in
                                                 (mbql-count-query (mt/id) (mt/id :checkins))
                                                 [:query :breakout]
                                                 [[:field
                                                   (mt/id :checkins :date)
                                                   {:temporal-unit :month}]])}
    :deleted?          true
    :expected-email-re #"Alerts about <a href=\"https?://[^\/]+\/question/\d+\">([^<]+)<\/a> have stopped because the question was edited by Crowberto Corv"
    :f                 (fn [card]
                         (mt/user-http-request :crowberto :put 200 (str "card/" (u/the-id card))
                                               {:dataset_query (assoc-in (mbql-count-query (mt/id) (mt/id :checkins))
                                                                         [:query :breakout] [[:field (mt/id :checkins :date) {:temporal-unit :month}]
                                                                                             [:field (mt/id :checkins :date) {:temporal-unit :year}]])}))}))

(defn- do-with-goal-alert!
  "Calls `f` with the id of a line Card with a goal and two breakouts, overridden by `card`, and its email alert."
  [card f]
  (notification.tu/with-channel-fixtures [:channel/email]
    (api.notification-test/with-send-messages-sync!
      (notification.tu/with-card-notification
        [notification {:card     (merge {:name                   "YOLO"
                                         :display                :line
                                         :visualization_settings {:graph.goal_value 10}
                                         :dataset_query          (assoc-in (mbql-count-query (mt/id) (mt/id :checkins))
                                                                           [:query :breakout]
                                                                           [[:field (mt/id :checkins :date) {:temporal-unit :month}]
                                                                            [:field (mt/id :checkins :date) {:temporal-unit :year}]])}
                                        card)
                       :handlers [{:channel_type :channel/email
                                   :recipients   [{:type    :notification-recipient/user
                                                   :user_id (mt/user->id :rasta)}]}]}]
        (f (-> notification :payload :card_id) (:id notification))))))

(deftest restoring-a-card-keeps-its-alert-without-an-email-test
  (testing "Restoring a Card archived with its container leaves its alert active and emails nobody"
    (do-with-goal-alert!
     {:archived true, :archived_directly false}
     (fn [card-id notification-id]
       (mt/with-test-user :crowberto
         (is (empty? (notification.tu/with-mock-inbox-email!
                       (notification.tu/do-with-after-commit-now
                        #(card/update-cards! [{:id card-id, :archived false}]))))))
       (is (t2/exists? :model/Notification :id notification-id))))))

(deftest alert-stopped-email-waits-for-the-commit-test
  (testing "The email for a change that deletes an alert waits for the outermost commit; a rollback keeps the alert"
    (do-with-goal-alert!
     nil
     (fn [card-id notification-id]
       (mt/with-test-user :crowberto
         (is (empty? (notification.tu/with-mock-inbox-email!
                       (try
                         (t2/with-transaction [_conn]
                           (card/update-cards! [{:id card-id, :display :table}])
                           (throw (ex-info "Roll back" {})))
                         (catch clojure.lang.ExceptionInfo _
                           nil))))))
       (is (t2/exists? :model/Notification :id notification-id))))))

(deftest alert-stopped-email-goes-out-once-the-change-commits-test
  (testing "Archiving a Card outside any test transaction emails its alert's recipients after the commit"
    ;; Not `mt/with-temp`, which wraps its body in a transaction that never commits, so the email would never go out.
    (mt/with-model-cleanup [:model/Card :model/Revision]
      (notification.tu/with-channel-fixtures [:channel/email]
        (api.notification-test/with-send-messages-sync!
          (let [query   (mbql-count-query (mt/id) (mt/id :checkins))
                card-id (t2/insert-returning-pk! :model/Card {:name                   "YOLO"
                                                              :display                :table
                                                              :creator_id             (mt/user->id :crowberto)
                                                              :database_id            (mt/id)
                                                              :visualization_settings {}
                                                              :dataset_query          query})]
            (notification.tu/with-temp-notification
              [notification {:notification {:payload      {:card_id card-id}
                                            :payload_type :notification/card
                                            :creator_id   (mt/user->id :crowberto)}
                             :handlers     [{:channel_type :channel/email
                                             :recipients   [{:type    :notification-recipient/user
                                                             :user_id (mt/user->id :rasta)}]}]}]
              (let [[email] (mt/with-test-user :crowberto
                              (notification.tu/with-mock-inbox-email!
                                (card/update-cards! [{:id card-id, :archived true}])))]
                (is (=? {:bcc     #{"rasta@metabase.com"}
                         :subject "One of your alerts has stopped working"
                         :body    [{"archived by Crowberto Corv" true}]}
                        (mt/summarize-multipart-single-email email #"archived by Crowberto Corv")))
                (is (not (t2/exists? :model/Notification :id (:id notification))))))))))))

(deftest changing-the-display-type-from-line-to-area-bar-is-fine-and-doesnt-delete-the-alert
  (doseq [{:keys [message display]}
          [{:message "Changing display type from line to area should not delete alert"
            :display :area}
           {:message "Changing display type from line to bar should not delete alert"
            :display :bar}]]
    (testing message
      (notification.tu/with-channel-fixtures [:channel/email]
        (api.notification-test/with-send-messages-sync!
          (notification.tu/with-card-notification
            [notification {:card     {:name "Test Card"
                                      :display :line
                                      :visualization_settings {:graph.goal_value 10}}
                           :handlers [{:channel_type :channel/email
                                       :recipients   [{:type    :notification-recipient/user
                                                       :user_id (mt/user->id :crowberto)}
                                                      {:type    :notification-recipient/user
                                                       :user_id (mt/user->id :rasta)}
                                                      {:type    :notification-recipient/raw-value
                                                       :details {:value "ngoc@metabase.com"}}]}]}]
            (mt/with-temporary-setting-values [site-url "https://metabase.com"]
              (mt/user-http-request :rasta :put 200 (str "card/" (->> notification :payload :card_id)) {:display display})
              (is (t2/exists? :model/Notification :id (:id notification))
                  "Alert should not have been deleted"))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          DELETING A CARD (DEPRECATED)                                          |
;;; +----------------------------------------------------------------------------------------------------------------+
;; Deprecated because you're not supposed to delete cards anymore. Archive them instead

(deftest check-that-we-can-delete-a-card
  (is (nil? (mt/with-temp [:model/Card card]
              (with-cards-in-writeable-collection! card
                (mt/user-http-request :rasta :delete 204 (str "card/" (u/the-id card)))
                (t2/select-one :model/Card :id (u/the-id card)))))))

(deftest delete-model-publishes-action-delete-events-test
  (testing "GHY-4722: deleting a model announces the deletion of each of its actions, which the database removes with it"
    (mt/with-temp [:model/Card   {model-id :id} {:type :model :dataset_query (mt/mbql-query venues)}
                   :model/Action {query :id}    {:type :query :name "Rename" :model_id model-id}
                   :model/Action {archived :id} {:type :query :name "Old" :model_id model-id :archived true}]
      (let [published (atom #{})]
        (with-redefs [events/publish-event! (fn [topic {:keys [changes]}]
                                              (when (= :event/action-delete topic)
                                                (swap! published into (map (comp :id :previous-object) changes))))]
          (mt/user-http-request :crowberto :delete 204 (str "card/" model-id)))
        (is (= #{query archived} @published))))))

;; deleting a card that doesn't exist should return a 404 (#1957)
(deftest deleting-a-card-that-doesnt-exist-should-return-a-404---1957-
  (is (= "Not found."
         (mt/user-http-request :crowberto :delete 404 "card/12345"))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                            CSV/JSON/XLSX DOWNLOADS                                             |
;;; +----------------------------------------------------------------------------------------------------------------+

;;; Test GET /api/card/:id/query/csv & GET /api/card/:id/json & GET /api/card/:id/query/xlsx **WITH PARAMETERS**
(def ^:private test-params
  [{:id     "_CATEGORY_ID_"
    :type   :number
    :target [:variable [:template-tag :category]]
    :value  2}])

(deftest csv-download-test
  (testing "no parameters"
    (with-temp-native-card [_ card]
      (with-cards-in-readable-collection! card
        (let [response (mt/user-http-request :rasta :post 200 (format "card/%d/query/csv" (u/the-id card)))]
          (is (= ["COUNT(*)"
                  "75"]
                 (cond-> response
                   (string? response) (-> u/strip-bom str/split-lines)))))))))

(deftest csv-download-test-2
  (testing "with parameters"
    (with-temp-native-card-with-params [_ card]
      (with-cards-in-readable-collection! card
        (let [response (mt/user-http-request :rasta :post 200 (format "card/%d/query/csv" (u/the-id card))
                                             {:parameters test-params})]
          (is (= ["COUNT(*)"
                  "8"]
                 (cond-> response
                   (string? response) (-> u/strip-bom str/split-lines)))))))))

(deftest csv-download-pivot-results-on-non-pivot-card-test
  (testing "pivot_results is ignored on non-pivot cards (#81323)"
    (with-temp-native-card [_ card]
      (let [response (mt/user-http-request :crowberto :post 200 (format "card/%d/query/csv" (u/the-id card))
                                           {:pivot_results true})]
        (is (= ["COUNT(*)"
                "75"]
               (cond-> response
                 (string? response) (-> u/strip-bom str/split-lines))))))))

(deftest json-download-test
  (testing "no parameters"
    (with-temp-native-card [_ card]
      (with-cards-in-readable-collection! card
        (is (= [{(keyword "COUNT(*)") "75"}]
               (mt/user-http-request :rasta :post 200 (format "card/%d/query/json" (u/the-id card)) {:format_rows true})))))))

(deftest json-download-test-2
  (testing "with parameters"
    (with-temp-native-card-with-params [_ card]
      (with-cards-in-readable-collection! card
        (is (= [{(keyword "COUNT(*)") "8"}]
               (mt/user-http-request :rasta :post 200 (format "card/%d/query/json" (u/the-id card))
                                     {:format_rows true, :parameters test-params})))))))

(deftest renamed-column-names-are-applied-to-json-test
  (testing "JSON downloads should have the same columns as displayed in Metabase (#18572)"
    (mt/with-temporary-setting-values [custom-formatting nil]
      (let [query        {:source-table (mt/id :orders)
                          :fields       [[:field (mt/id :orders :id) {:base-type :type/BigInteger}]
                                         [:field (mt/id :orders :tax) {:base-type :type/Float}]
                                         [:field (mt/id :orders :total) {:base-type :type/Float}]
                                         [:field (mt/id :orders :discount) {:base-type :type/Float}]
                                         [:field (mt/id :orders :quantity) {:base-type :type/Integer}]
                                         [:expression "Tax Rate"]],
                          :expressions  {"Tax Rate" [:/
                                                     [:field (mt/id :orders :tax) {:base-type :type/Float}]
                                                     [:field (mt/id :orders :total) {:base-type :type/Float}]]},
                          :limit        10}
            viz-settings {:table.cell_column "TAX",
                          :column_settings   {(format "[\"ref\",[\"field\",%s,null]]" (mt/id :orders :id))
                                              {:column_title "THE_ID"}
                                              (format "[\"ref\",[\"field\",%s,{\"base-type\":\"type/Float\"}]]"
                                                      (mt/id :orders :tax))
                                              {:column_title "ORDER TAX"}
                                              (format "[\"ref\",[\"field\",%s,{\"base-type\":\"type/Float\"}]]"
                                                      (mt/id :orders :total))
                                              {:column_title "Total Amount"},
                                              (format "[\"ref\",[\"field\",%s,{\"base-type\":\"type/Float\"}]]"
                                                      (mt/id :orders :discount))
                                              {:column_title "Discount Applied"}
                                              (format "[\"ref\",[\"field\",%s,{\"base-type\":\"type/Integer\"}]]"
                                                      (mt/id :orders :quantity))
                                              {:column_title "Amount Ordered"}
                                              "[\"ref\",[\"expression\",\"Tax Rate\"]]"
                                              {:column_title "Effective Tax Rate"}}}]
        (mt/with-temp [:model/Card {base-card-id :id} {:dataset_query          {:database (mt/id)
                                                                                :type     :query
                                                                                :query    query}
                                                       :visualization_settings viz-settings}
                       :model/Card {model-card-id  :id
                                    model-metadata :result_metadata} (mt/card-with-metadata
                                                                      {:type          :model
                                                                       :dataset_query {:database (mt/id)
                                                                                       :type     :query
                                                                                       :query    {:source-table
                                                                                                  (format "card__%s" base-card-id)}}})
                       :model/Card {meta-model-card-id :id} {:type            :model
                                                             :dataset_query   {:database (mt/id)
                                                                               :type     :query
                                                                               :query    {:source-table
                                                                                          (format "card__%s" model-card-id)}}
                                                             :result_metadata (mapv
                                                                               (fn [{column-name :name :as col}]
                                                                                 (cond-> col
                                                                                   (= "DISCOUNT" column-name)
                                                                                   (assoc :display_name "Amount of Discount")
                                                                                   (= "TOTAL" column-name)
                                                                                   (assoc :display_name "Grand Total")
                                                                                   (= "QUANTITY" column-name)
                                                                                   (assoc :display_name "N")))
                                                                               model-metadata)}
                       :model/Card {question-card-id :id} {:dataset_query          {:database (mt/id)
                                                                                    :type     :query
                                                                                    :query    {:source-table
                                                                                               (format "card__%s" meta-model-card-id)}}
                                                           :visualization_settings {:table.pivot_column "DISCOUNT",
                                                                                    :table.cell_column  "TAX",
                                                                                    :column_settings    {(format
                                                                                                          "[\"ref\",[\"field\",%s,{\"base-type\":\"type/Integer\"}]]"
                                                                                                          (mt/id :orders :quantity))
                                                                                                         {:column_title "Count"}
                                                                                                         (format
                                                                                                          "[\"ref\",[\"field\",%s,{\"base-type\":\"type/BigInteger\"}]]"
                                                                                                          (mt/id :orders :id))
                                                                                                         {:column_title "IDENTIFIER"}}}}]
          (letfn [(col-names [card-id]
                    (->> (mt/user-http-request :crowberto :post 200
                                               (format "card/%d/query/json" card-id)
                                               {:format_rows true})
                         first keys (map name) set))]
            (testing "Renaming columns via viz settings is correctly applied to the CSV export"
              (is (= #{"THE_ID" "ORDER TAX" "Total Amount" "Discount Applied ($)" "Amount Ordered" "Effective Tax Rate"}
                     (col-names base-card-id))))
            (testing "A question derived from another question does not bring forward any renames"
              (is (= #{"ID" "Tax" "Total" "Discount ($)" "Quantity" "Tax Rate"}
                     (col-names model-card-id))))
            (testing "A model with custom metadata shows the renamed metadata columns"
              (is (= #{"ID" "Tax" "Grand Total" "Amount of Discount ($)" "N" "Tax Rate"}
                     (col-names meta-model-card-id))))
            (testing "A question based on a model retains the curated metadata column names but overrides these with any existing visualization_settings"
              (is (= #{"IDENTIFIER" "Tax" "Grand Total" "Amount of Discount ($)" "Count" "Tax Rate"}
                     (col-names question-card-id))))))))))

(defn- parse-xlsx-results [results]
  (->> results
       ByteArrayInputStream.
       spreadsheet/load-workbook
       (spreadsheet/select-sheet "Query result")
       (spreadsheet/select-columns {:A :col})))

(deftest xlsx-download-test
  (testing "no parameters"
    (with-temp-native-card [_ card]
      (with-cards-in-readable-collection! card
        (is (= [{:col "COUNT(*)"} {:col 75.0}]
               (parse-xlsx-results
                (mt/user-http-request :rasta :post 200 (format "card/%d/query/xlsx" (u/the-id card))))))))))

(deftest xlsx-download-test-2
  (testing "with parameters"
    (with-temp-native-card-with-params [_ card]
      (with-cards-in-readable-collection! card
        (is (= [{:col "COUNT(*)"} {:col 8.0}]
               (parse-xlsx-results
                (mt/user-http-request :rasta :post 200 (format "card/%d/query/xlsx" (u/the-id card))
                                      {:parameters test-params}))))))))

(defn- parse-xlsx-results-to-strings
  "Parse an excel response into a 2-D array of formatted values"
  [^bytes results]
  (let [df (DataFormatter.)]
    (->> results
         ByteArrayInputStream.
         spreadsheet/load-workbook
         (spreadsheet/select-sheet "Query result")
         spreadsheet/row-seq
         (mapv (fn [row]
                 (mapv (fn [cell] (.formatCellValue df cell)) (spreadsheet/cell-seq row)))))))

(deftest ^:parallel xlsx-timestamp-formatting-test
  (testing "A timestamp should format correctly in an excel export (#14393)"
    (mt/with-temp [:model/Card card {:dataset_query {:database (mt/id)
                                                     :type     :native
                                                     :native   {:query "select (TIMESTAMP '2023-01-01 12:34:56') as T"}}
                                     :display :table
                                     :visualization_settings {:table.pivot_column "T",
                                                              :column_settings {"[\"name\",\"T\"]" {:date_style "YYYY/M/D",
                                                                                                    :date_separator "-",
                                                                                                    :time_enabled nil}}}}]
      (testing "Removing the time portion of the timestamp should only show the date"
        (is (= [["T"] ["2023-1-1"]]
               (parse-xlsx-results-to-strings
                (mt/user-http-request :rasta :post 200 (format "card/%d/query/xlsx" (u/the-id card))
                                      {:format_rows true}))))))))

(deftest ^:parallel xlsx-default-currency-formatting-test
  (testing "The default currency is USD"
    (mt/with-temp [:model/Card card {:dataset_query          {:database (mt/id)
                                                              :type     :native
                                                              :native   {:query "SELECT 123.45 AS MONEY"}}
                                     :display                :table
                                     :visualization_settings {:column_settings {"[\"name\",\"MONEY\"]"
                                                                                {:number_style       "currency"
                                                                                 :currency_in_header false}}}}]
      (is (= [["MONEY"]
              ["[$$]123.45"]]
             (parse-xlsx-results-to-strings
              (mt/user-http-request :rasta :post 200 (format "card/%d/query/xlsx" (u/the-id card))
                                    {:format_rows true})))))))

(deftest xlsx-default-currency-formatting-test-2
  (testing "Default localization settings take effect"
    (mt/with-temporary-setting-values [custom-formatting {:type/Temporal {:date_abbreviate true}
                                                          :type/Currency {:currency "EUR", :currency_style "symbol"}}]
      (mt/with-temp [:model/Card card {:dataset_query          {:database (mt/id)
                                                                :type     :native
                                                                :native   {:query "SELECT 123.45 AS MONEY"}}
                                       :display                :table
                                       :visualization_settings {:column_settings {"[\"name\",\"MONEY\"]"
                                                                                  {:number_style       "currency"
                                                                                   :currency_in_header false}}}}]
        (is (= [["MONEY"]
                ["[$€]123.45"]]
               (parse-xlsx-results-to-strings
                (mt/user-http-request :rasta :post 200 (format "card/%d/query/xlsx" (u/the-id card))
                                      {:format_rows true}))))))))

(deftest xlsx-currency-formatting-test
  (testing "Currencies are applied correctly in Excel files"
    (let [currencies ["USD" "CAD" "EUR" "JPY"]
          q (format "SELECT %s" (str/join "," (map (partial format "123.45 as %s") currencies)))
          settings (reduce (fn [acc currency]
                             (assoc acc (format "[\"name\",\"%s\"]" currency)
                                    {:number_style       "currency"
                                     :currency           currency
                                     :currency_in_header false}))
                           {}
                           currencies)]
      (mt/with-temp [:model/Card card {:dataset_query          {:database (mt/id)
                                                                :type     :native
                                                                :native   {:query q}}
                                       :display                :table
                                       :visualization_settings {:column_settings settings}}]
        (testing "Removing the time portion of the timestamp should only show the date"
          (is (= [currencies
                  ["[$$]123.45" "[$CA$]123.45" "[$€]123.45" "[$¥]123.45"]]
                 (parse-xlsx-results-to-strings
                  (mt/user-http-request :rasta :post 200 (format "card/%d/query/xlsx" (u/the-id card))
                                        {:format_rows true})))))))))

(def ^:private excel-data-query
  "with t1 as (
               select *
               FROM (
                VALUES
                  (1234.05, 1234.05, 2345.05, 4321.05, 7180.643352291768, 1234.00, 0.053010935820623994, 0.1920, TIMESTAMP '2023-01-01 12:34:56'),
                  (2345.30, 2345.30, 3456.30, 2931.30, 17180.643352291768, 0.00, 8.01623207863001, 0.00, TIMESTAMP '2023-01-01 12:34:56'),
                  (3456.00, 3456.00, 2300.00, 2250.00, 127180.643352291768, 122.00, 95.40200874663908, 0.1158, TIMESTAMP '2023-01-01 12:34:56')
                )
              ),
              t2 as (
              select
                  c1 as default_currency,
                  c2 as currency1,
                  c3 as currency2,
                  c4 as currency3,
                  c5 as scientific,
                  c6 as hide_me,
                  c7 as percent1,
                  c8 as percent2,
                  c9 as og_creation_timestamp,
                  c9 as creation_timestamp,
                  c9 as creation_timestamp_dup,
                  CAST(c9 AS DATE) as creation_date,
                  CAST(c9 AS TIME) as creation_time,
                  from t1
              )
              select * from t2")

(def ^:private excel-viz-settings
  {:table.pivot_column "SCIENTIFIC"
   :table.cell_column  "CURRENCY1"
   :table.columns      [{:name     "OG_CREATION_TIMESTAMP"
                         :fieldRef [:field "OG_CREATION_TIMESTAMP" {:base-type :type/DateTime}]
                         :enabled  true}
                        {:name     "CREATION_TIMESTAMP"
                         :fieldRef [:field "CREATION_TIMESTAMP" {:base-type :type/DateTime}]
                         :enabled  true}
                        {:name     "CREATION_TIMESTAMP_DUP"
                         :fieldRef [:field "CREATION_TIMESTAMP_DUP" {:base-type :type/DateTime}]
                         :enabled  true}
                        {:name     "CREATION_DATE"
                         :fieldRef [:field "CREATION_DATE" {:base-type :type/Date}]
                         :enabled  true}
                        {:name     "CREATION_TIME"
                         :fieldRef [:field "CREATION_TIME" {:base-type :type/Time}]
                         :enabled  true}
                        {:name     "DEFAULT_CURRENCY"
                         :fieldRef [:field "DEFAULT_CURRENCY" {:base-type :type/Decimal}]
                         :enabled  true}
                        {:name     "CURRENCY1"
                         :fieldRef [:field "CURRENCY1" {:base-type :type/Decimal}]
                         :enabled  true}
                        {:name     "CURRENCY2"
                         :fieldRef [:field "CURRENCY2" {:base-type :type/Decimal}]
                         :enabled  true}
                        {:name     "CURRENCY3"
                         :fieldRef [:field "CURRENCY3" {:base-type :type/Decimal}]
                         :enabled  true}
                        {:name     "SCIENTIFIC"
                         :fieldRef [:field "SCIENTIFIC" {:base-type :type/Decimal}]
                         :enabled  true}
                        {:name     "HIDE_ME"
                         :fieldRef [:field "HIDE_ME" {:base-type :type/Decimal}]
                         :enabled  false}
                        {:name     "PERCENT1"
                         :fieldRef [:field "PERCENT1" {:base-type :type/Decimal}]
                         :enabled  true}
                        {:name     "PERCENT2"
                         :fieldRef [:field "PERCENT2" {:base-type :type/Decimal}]
                         :enabled  true}]
   :column_settings    {"[\"name\",\"OG_CREATION_TIMESTAMP\"]"  {:column_title "No Formatting TS"}
                        "[\"name\",\"SCIENTIFIC\"]"             {:number_style "scientific"
                                                                 :column_title "EXPO"}
                        "[\"name\",\"CREATION_TIME\"]"          {:column_title "Time"}
                        "[\"name\",\"CURRENCY3\"]"              {:number_style       "currency"
                                                                 :currency_style     "name"
                                                                 :number_separators  ".’"
                                                                 :column_title       "DOL Col"
                                                                 :currency_in_header false}
                        "[\"name\",\"PERCENT2\"]"               {:number_style "percent"
                                                                 :column_title "3D PCT"
                                                                 :decimals     3}
                        "[\"name\",\"CURRENCY1\"]"              {:number_style       "currency"
                                                                 :currency_in_header false
                                                                 :column_title       "Col $"}
                        "[\"name\",\"CREATION_TIMESTAMP\"]"     {:time_enabled   nil
                                                                 :time_style     "HH:mm"
                                                                 :date_style     "YYYY/M/D"
                                                                 :date_separator "-"
                                                                 :column_title   "DATE-ONLY TS"}
                        "[\"name\",\"CREATION_TIMESTAMP_DUP\"]" {:time_enabled   "milliseconds",
                                                                 :time_style     "HH:mm",
                                                                 :date_style     "D/M/YYYY",
                                                                 :date_separator "-",
                                                                 :column_title   "TS W/FORMATTING"}
                        "[\"name\",\"PERCENT1\"]"               {:number_style "percent"
                                                                 :scale        0.01
                                                                 :column_title "Scaled PCT"}
                        "[\"name\",\"CURRENCY2\"]"              {:number_style       "currency"
                                                                 :currency_style     "code"
                                                                 :currency_in_header false
                                                                 :number_separators  "."
                                                                 :column_title       "USD Col"}
                        "[\"name\",\"CREATION_DATE\"]"          {:column_title "Date"}
                        "[\"name\",\"DEFAULT_CURRENCY\"]"       {:number_style "currency"
                                                                 :column_title "Plain Currency"}}})

(deftest xlsx-full-formatting-test
  (testing "Formatting should be applied correctly for all types, including numbers, currencies, exponents, and times. (relates to #14393)"
    (testing "The default settings (USD) are applied correctly"
      (mt/with-temporary-setting-values [custom-formatting {:type/Temporal {:date_abbreviate true}}]
        (mt/with-temp [:model/Card card {:dataset_query          {:database (mt/id)
                                                                  :type     :native
                                                                  :native   {:query excel-data-query}}
                                         :display                :table
                                         :visualization_settings excel-viz-settings}]
          ;; The following formatting has been applied:
          ;; - All columns renamed
          ;; - Column reordering
          ;; - Column hiding (See "HIDE_ME") above
          ;; - Base formatting ("No Formatting TS") conforms to standard datetime format
          ;; - "DATE-ONLY TS" shows only a date-formatted timestamp
          ;; - "TS W/FORMATTING" shows a timestamp with custom date and time formatting
          ;; - "Date" shows simple date formatting
          ;; - "Time" shows simple time formatting
          ;; - "Plain Currency ($)" formats numbers as regular numbers with no dollar sign in the number column
          ;; - "Col $" formats currency with leading $. Note that the strings as presented aren't as you'd see in Excel. Excel properly just adds a leading $.
          ;; - "USD Col" has a leading USD. Again, the formatting of this output is an artifact of POI rendering. It is correct in Excel as "USD 1.23"
          ;; - "DOL Col" has trailing US dollars
          ;; - "EXPO" has exponentiated values
          ;; - "Scaled PCT" multiplies values by 0.01 and presents as percentages
          ;; - "3D PCT" is a standard percentage with a customization of 3 significant digits
          (testing "All formatting is applied correctly in a complex situation."
            (is (= [["No Formatting TS" "DATE-ONLY TS" "TS W/FORMATTING" "Date" "Time" "Plain Currency ($)" "Col $" "USD Col" "DOL Col" "EXPO" "Scaled PCT" "3D PCT"]
                    ["Jan 1, 2023, 12:34 PM" "2023-1-1" "1-1-2023, 12:34:56.000" "Jan 1, 2023" "12:34 PM" "1,234.05" "[$$]1,234.05" "[$USD] 2345.05" "4,321.05 US dollars" "7180.64E+0" "0.05%" "19.200%"]
                    ["Jan 1, 2023, 12:34 PM" "2023-1-1" "1-1-2023, 12:34:56.000" "Jan 1, 2023" "12:34 PM" "2,345.30" "[$$]2,345.30" "[$USD] 3456.30" "2,931.30 US dollars" "1.71806E+4" "8.02%" "0.000%"]
                    ["Jan 1, 2023, 12:34 PM" "2023-1-1" "1-1-2023, 12:34:56.000" "Jan 1, 2023" "12:34 PM" "3,456.00" "[$$]3,456.00" "[$USD] 2300.00" "2,250.00 US dollars" "12.7181E+4" "95.40%" "11.580%"]]
                   (parse-xlsx-results-to-strings
                    (mt/user-http-request :rasta :post 200 (format "card/%d/query/xlsx" (u/the-id card))
                                          {:format_rows true}))))))))))

(deftest xlsx-full-formatting-test-2
  (testing "Formatting should be applied correctly for all types, including numbers, currencies, exponents, and times. (relates to #14393)"
    (testing "Global currency settings are applied correctly"
      (mt/with-temporary-setting-values [custom-formatting {:type/Temporal {:date_abbreviate true}
                                                            :type/Currency {:currency "EUR", :currency_style "symbol"}}]
        (mt/with-temp [:model/Card card {:dataset_query          {:database (mt/id)
                                                                  :type     :native
                                                                  :native   {:query excel-data-query}}
                                         :display                :table
                                         :visualization_settings excel-viz-settings}]
          (testing "All formatting is applied correctly in a complex situation."
            (is (= [["No Formatting TS" "DATE-ONLY TS" "TS W/FORMATTING" "Date" "Time" "Plain Currency (€)" "Col $" "USD Col" "DOL Col" "EXPO" "Scaled PCT" "3D PCT"]
                    ["Jan 1, 2023, 12:34 PM" "2023-1-1" "1-1-2023, 12:34:56.000" "Jan 1, 2023" "12:34 PM" "1,234.05" "[$€]1,234.05" "[$EUR] 2345.05" "4,321.05 euros" "7180.64E+0" "0.05%" "19.200%"]
                    ["Jan 1, 2023, 12:34 PM" "2023-1-1" "1-1-2023, 12:34:56.000" "Jan 1, 2023" "12:34 PM" "2,345.30" "[$€]2,345.30" "[$EUR] 3456.30" "2,931.30 euros" "1.71806E+4" "8.02%" "0.000%"]
                    ["Jan 1, 2023, 12:34 PM" "2023-1-1" "1-1-2023, 12:34:56.000" "Jan 1, 2023" "12:34 PM" "3,456.00" "[$€]3,456.00" "[$EUR] 2300.00" "2,250.00 euros" "12.7181E+4" "95.40%" "11.580%"]]
                   (parse-xlsx-results-to-strings
                    (mt/user-http-request :rasta :post 200 (format "card/%d/query/xlsx" (u/the-id card))
                                          {:format_rows true})))))
          (parse-xlsx-results-to-strings
           (mt/user-http-request :rasta :post 200 (format "card/%d/query/xlsx" (u/the-id card))
                                 {:format_rows true})))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(deftest download-default-constraints-test
  (mt/with-temp [:model/Card card {:dataset_query {:database   (mt/id)
                                                   :type       :query
                                                   :query      {:source-table (mt/id :venues)}
                                                   :middleware {:add-default-userland-constraints? true
                                                                :userland-query?                   true}}}]
    (with-cards-in-readable-collection! card
      (let [orig                (mt/original-fn #'qp.card/process-query-for-card)
            constraints         (atom ::not-run)
            ;; record the constraints each query runs with, then run it for real: the endpoint still has to return a
            ;; streaming response to pass its response schema
            make-run            (fn [qp export-format]
                                  (let [run (qp.card/process-query-for-card-default-run-fn qp export-format)]
                                    (fn [query info]
                                      (reset! constraints (:constraints query))
                                      (run query info))))
            request-constraints (fn [status url]
                                  (reset! constraints ::not-run)
                                  (mt/user-http-request :rasta :post status url)
                                  @constraints)]
        (mt/with-dynamic-fn-redefs [qp.card/process-query-for-card
                                    (fn [card export-format & options]
                                      (apply orig card export-format :make-run make-run options))]
          (testing "Sanity check: this CSV download should not be subject to C O N S T R A I N T S"
            (is (nil? (request-constraints 200 (format "card/%d/query/csv" (u/the-id card))))))
          (mt/with-dynamic-fn-redefs [qp.constraints/default-query-constraints (constantly {:max-results 10, :max-results-bare-rows 10})]
            (testing (str "Downloading CSV/JSON/XLSX results shouldn't be subject to the default query constraints -- even "
                          "if the query comes in with `add-default-userland-constraints` (as will be the case if the query "
                          "gets saved from one that had it -- see #9831)")
              (is (nil? (request-constraints 200 (format "card/%d/query/csv" (u/the-id card))))))
            (testing (str "non-\"download\" queries should still get the default constraints (this also is a sanity "
                          "check to make sure the `with-redefs` in the test above actually works)")
              (is (= {:max-results 10, :max-results-bare-rows 10}
                     (request-constraints 202 (format "card/%d/query" (u/the-id card))))))))))))

(defn- test-download-response-headers
  [url]
  (-> (client/client-full-response (test.users/username->token :rasta)
                                   :post 200 url
                                   :query (json/encode (mt/mbql-query checkins {:limit 1})))
      :headers
      (select-keys ["Cache-Control" "Content-Disposition" "Content-Type" "Expires" "X-Accel-Buffering"])
      (update "Content-Disposition" #(some-> % (str/replace #"my_awesome_card_.+(\.\w+)"
                                                            "my_awesome_card_<timestamp>$1")))))

(deftest ^:parallel download-response-headers-test
  (testing "Make sure CSV/etc. download requests come back with the correct headers"
    (mt/with-temp [:model/Card card {:name "My Awesome Card"
                                     :dataset_query (mt/mbql-query venues {:limit 1})}]
      (is (= {"Cache-Control"       "max-age=0, no-cache, must-revalidate, proxy-revalidate"
              "Content-Disposition" "attachment; filename=\"my_awesome_card_<timestamp>.csv\""
              "Content-Type"        "text/csv"
              "Expires"             "Tue, 03 Jul 2001 06:00:00 GMT"
              "X-Accel-Buffering"   "no"}
             (test-download-response-headers (format "card/%d/query/csv" (u/the-id card)))))
      (is (= {"Cache-Control"       "max-age=0, no-cache, must-revalidate, proxy-revalidate"
              "Content-Disposition" "attachment; filename=\"my_awesome_card_<timestamp>.json\""
              "Content-Type"        "application/json; charset=utf-8"
              "Expires"             "Tue, 03 Jul 2001 06:00:00 GMT"
              "X-Accel-Buffering"   "no"}
             (test-download-response-headers (format "card/%d/query/json" (u/the-id card)))))
      (is (= {"Cache-Control"       "max-age=0, no-cache, must-revalidate, proxy-revalidate"
              "Content-Disposition" "attachment; filename=\"my_awesome_card_<timestamp>.xlsx\""
              "Content-Type"        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
              "Expires"             "Tue, 03 Jul 2001 06:00:00 GMT"
              "X-Accel-Buffering"   "no"}
             (test-download-response-headers (format "card/%d/query/xlsx" (u/the-id card))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                  COLLECTIONS                                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest make-sure-we-can-create-a-card-and-specify-its--collection-id--at-the-same-time
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection collection]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
      (mt/with-model-cleanup [:model/Card]
        (let [card (mt/user-http-request :crowberto :post 200 "card"
                                         (assoc (card-with-name-and-query)
                                                :collection_id (u/the-id collection)))]
          (is (= (t2/select-one-fn :collection_id :model/Card :id (u/the-id card))
                 (u/the-id collection))))))))

(deftest make-sure-we-card-creation-fails-if-we-try-to-set-a--collection-id--we-don-t-have-permissions-for
  (testing "POST /api/card"
    (testing "You must have permissions for the parent Collection to create a new Card in it"
      (mt/with-full-data-perms-for-all-users!
        (mt/with-non-admin-groups-no-root-collection-perms
          (mt/with-temp [:model/Collection collection]
            (mt/with-model-cleanup [:model/Card]
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :post 403 "card"
                                           (assoc (card-with-name-and-query) :collection_id (u/the-id collection))))))))))))

(deftest set-card-collection-id-test
  (testing "Should be able to set the Collection ID of a Card in the Root Collection (i.e., `collection_id` is nil)"
    (mt/with-temp [:model/Card        card {}
                   :model/Collection  collection]
      (mt/user-http-request :crowberto :put 200 (str "card/" (u/the-id card)) {:collection_id (u/the-id collection)})
      (is (= (t2/select-one-fn :collection_id :model/Card :id (u/the-id card))
             (u/the-id collection))))))

(deftest update-card-require-parent-perms-test
  (testing "Should require perms for the parent collection to change a Card's properties"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection  collection {}
                     :model/Card card       {:collection_id (u/the-id collection)}]
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :put 403 (str "card/" (u/the-id card))
                                     {:name "Number of Blueberries Consumed Per Month"})))))))

(deftest update-card-timeline-selection-permissions-test
  (testing "PUT /api/card/:id requires read perms for the timelines selected in visualization settings"
    (mt/with-temp [:model/Collection collection {}
                   :model/Timeline timeline {:collection_id (:id collection)}
                   :model/Card card {}]
      (perms/revoke-collection-permissions! (perms-group/all-users) collection)
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :put 403 (str "card/" (:id card))
                                   {:visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}})))
      (is (not (contains? (t2/select-one-fn :visualization_settings :model/Card :id (:id card))
                          :timeline.selected_timeline_ids))))))

(deftest card-timeline-moved-to-private-collection-test
  (testing "PUT /api/card/:id after one of the card's timelines moved into a collection the editor cannot read"
    (mt/with-temp [:model/Collection restricted {}
                   :model/Timeline moved {}
                   :model/Timeline readable {}
                   :model/TimelineEvent readable-event {:timeline_id (:id readable)}
                   :model/Card card {:display                :line
                                     :dataset_query          (mt/mbql-query venues)
                                     :visualization_settings {:timeline.selected_timeline_ids       [(:id readable) (:id moved)]
                                                              :timeline.excluded_timeline_event_ids []}}]
      (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
      (t2/update! :model/Timeline :id (:id moved) {:collection_id (:id restricted)})
      (testing "an event of the timeline the editor can still read can be hidden"
        (let [settings {:timeline.selected_timeline_ids       [(:id readable) (:id moved)]
                        :timeline.excluded_timeline_event_ids [(:id readable-event)]}]
          (is (= [(:id readable-event)]
                 (get-in (mt/user-http-request :rasta :put 200 (str "card/" (:id card))
                                               {:visualization_settings settings})
                         [:visualization_settings :timeline.excluded_timeline_event_ids]))))))))

(deftest copy-card-keeps-inaccessible-timeline-selection-test
  (testing "POST /api/card/:id/copy keeps a timeline selection the user cannot read"
    (mt/with-temp [:model/Collection collection {}
                   :model/Timeline timeline {:collection_id (:id collection)}
                   :model/Card card {:dataset_query          (mt/mbql-query venues)
                                     :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}]
      (perms/revoke-collection-permissions! (perms-group/all-users) collection)
      (mt/with-model-cleanup [:model/Card]
        (is (= [(:id timeline)]
               (get-in (mt/user-http-request :rasta :post 200 (format "card/%d/copy" (:id card)))
                       [:visualization_settings :timeline.selected_timeline_ids])))))))

(deftest create-card-with-source-card-id-preserves-timeline-selection-test
  (testing "POST /api/card with source_card_id treats the new card as a copy for timeline permission purposes"
    (mt/with-temp [:model/Collection collection {}
                   :model/Timeline timeline {:collection_id (:id collection)}
                   :model/Timeline timeline-2 {:collection_id (:id collection)}
                   :model/TimelineEvent hidden-event {:timeline_id (:id timeline)}
                   :model/TimelineEvent other-event {:timeline_id (:id timeline)}
                   :model/Card source-card {:dataset_query          (mt/mbql-query venues)
                                            :display                :line
                                            :visualization_settings {:timeline.selected_timeline_ids       [(:id timeline)]
                                                                     :timeline.excluded_timeline_event_ids [(:id hidden-event)]}}]
      (perms/revoke-collection-permissions! (perms-group/all-users) collection)
      (mt/with-model-cleanup [:model/Card]
        (testing "an identical selection is preserved without a fresh read check"
          (let [card (mt/user-http-request :rasta :post 200 "card"
                                           (assoc (card-with-name-and-query)
                                                  :source_card_id (:id source-card)
                                                  :visualization_settings (:visualization_settings source-card)))]
            (is (= [(:id timeline)]
                   (get-in card [:visualization_settings :timeline.selected_timeline_ids])))))
        (testing "a selection that differs from the source card is still permission-checked"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403 "card"
                                       (assoc (card-with-name-and-query)
                                              :source_card_id (:id source-card)
                                              :visualization_settings {:timeline.selected_timeline_ids
                                                                       [(:id timeline) (:id timeline-2)]})))))
        (testing "un-hiding an event of the inaccessible timeline is still permission-checked"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403 "card"
                                       (assoc (card-with-name-and-query)
                                              :display "line"
                                              :source_card_id (:id source-card)
                                              :visualization_settings
                                              (assoc (:visualization_settings source-card)
                                                     :timeline.excluded_timeline_event_ids []))))))
        (testing "hiding one more event keeps the inherited selection"
          (is (= [(:id hidden-event) (:id other-event)]
                 (get-in (mt/user-http-request :rasta :post 200 "card"
                                               (assoc (card-with-name-and-query)
                                                      :display "line"
                                                      :source_card_id (:id source-card)
                                                      :visualization_settings
                                                      (assoc (:visualization_settings source-card)
                                                             :timeline.excluded_timeline_event_ids
                                                             [(:id hidden-event) (:id other-event)])))
                         [:visualization_settings :timeline.excluded_timeline_event_ids]))))
        (testing "source_card_id must itself be readable"
          (mt/with-temp [:model/Collection unreadable-collection {}
                         :model/Card unreadable-card {:collection_id (:id unreadable-collection)}]
            (perms/revoke-collection-permissions! (perms-group/all-users) unreadable-collection)
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :post 403 "card"
                                         (assoc (card-with-name-and-query)
                                                :source_card_id (:id unreadable-card)))))))))))

(deftest card-with-restricted-timeline-on-public-dashboard-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (mt/with-temp [:model/Collection restricted {}
                   :model/Timeline timeline {:collection_id (:id restricted)}
                   :model/Card source-card {:dataset_query          (mt/mbql-query venues)
                                            :display                :line
                                            :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                   :model/Dashboard dashboard {:public_uuid (str (random-uuid))}]
      (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
      (mt/with-model-cleanup [:model/Card]
        (testing "POST /api/card cannot copy the card into a public dashboard"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403 "card"
                                       (assoc (card-with-name-and-query)
                                              :display                "line"
                                              :source_card_id         (:id source-card)
                                              :dashboard_id           (:id dashboard)
                                              :visualization_settings (:visualization_settings source-card))))))
        (testing "PUT /api/card/:id cannot move the card into a public dashboard"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :put 403 (str "card/" (:id source-card))
                                       {:dashboard_id (:id dashboard)})))
          (is (nil? (t2/select-one-fn :dashboard_id :model/Card :id (:id source-card)))))
        (testing "a user who can read the timeline can move the card into the public dashboard"
          (is (= (:id dashboard)
                 (:dashboard_id (mt/user-http-request :crowberto :put 200 (str "card/" (:id source-card))
                                                      {:dashboard_id (:id dashboard)})))))))))

(deftest archived-card-with-restricted-timeline-on-public-dashboard-test
  (testing "PUT /api/card/:id moving an archived card onto a public dashboard unarchives and autoplaces it, so it still needs timeline read access"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Collection restricted {}
                     :model/Timeline timeline {:collection_id (:id restricted)}
                     :model/Card {card-id :id} {:dataset_query          (mt/mbql-query venues)
                                                :display                :line
                                                :archived               true
                                                :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                     :model/Dashboard {dash-id :id} {:public_uuid (str (random-uuid))}]
        (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :put 403 (str "card/" card-id) {:dashboard_id dash-id})))
        (is (=? {:archived true, :dashboard_id nil}
                (t2/select-one :model/Card :id card-id)))
        (is (empty? (t2/select :model/DashboardCard :dashboard_id dash-id)))
        (testing "a user who can read the timeline can still move it"
          (is (=? {:archived false, :dashboard_id dash-id}
                  (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:dashboard_id dash-id})))
          (is (= [card-id] (map :card_id (t2/select :model/DashboardCard :dashboard_id dash-id)))))))))

(defn- do-with-restricted-goal-viz-settings!
  "Call `f` with gauge viz settings whose goal reads a card the All Users group can't read."
  [f]
  (mt/with-temp [:model/Collection restricted {}
                 :model/Card {goal-id :id} {:collection_id (:id restricted)
                                            :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
    (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
    (f {:gauge.segments [{:min {:type "card" :id goal-id :column "count"} :max 100 :color "red"}]})))

(defn- shared-dashboard-props []
  [["public"   {:public_uuid (str (random-uuid))}]
   ["embedded" {:enable_embedding true}]])

(deftest card-with-restricted-goal-on-shared-dashboard-test
  (testing "PUT /api/card/:id cannot move a card onto a shared dashboard when its goal reads a card the user can't read"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (do-with-restricted-goal-viz-settings!
       (fn [viz-settings]
         (doseq [[sharing dashboard-props] (shared-dashboard-props)]
           (testing sharing
             (mt/with-temp [:model/Card {card-id :id} {:dataset_query          (mt/mbql-query venues {:aggregation [[:count]]})
                                                       :display                :gauge
                                                       :visualization_settings viz-settings}
                            :model/Dashboard {dash-id :id} dashboard-props]
               (is (= "You don't have permissions to do that."
                      (mt/user-http-request :rasta :put 403 (str "card/" card-id) {:dashboard_id dash-id})))
               (is (nil? (t2/select-one-fn :dashboard_id :model/Card :id card-id)))
               (testing "a user who can read the goal source can move the card"
                 (is (= dash-id
                        (:dashboard_id (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                                                             {:dashboard_id dash-id}))))))))
         (testing "private: the same user can move the card"
           (mt/with-temp [:model/Card {card-id :id} {:dataset_query          (mt/mbql-query venues {:aggregation [[:count]]})
                                                     :display                :gauge
                                                     :visualization_settings viz-settings}
                          :model/Dashboard {dash-id :id} {}]
             (is (= dash-id
                    (:dashboard_id (mt/user-http-request :rasta :put 200 (str "card/" card-id)
                                                         {:dashboard_id dash-id})))))))))))

(deftest archived-card-with-restricted-goal-on-shared-dashboard-test
  (testing "PUT /api/card/:id moving an archived card onto a shared dashboard unarchives and autoplaces it, so it still needs goal read access"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (do-with-restricted-goal-viz-settings!
       (fn [viz-settings]
         (doseq [[sharing dashboard-props] (shared-dashboard-props)]
           (testing sharing
             (mt/with-temp [:model/Card {card-id :id} {:dataset_query          (mt/mbql-query venues {:aggregation [[:count]]})
                                                       :display                :gauge
                                                       :archived               true
                                                       :visualization_settings viz-settings}
                            :model/Dashboard {dash-id :id} dashboard-props]
               (is (= "You don't have permissions to do that."
                      (mt/user-http-request :rasta :put 403 (str "card/" card-id) {:dashboard_id dash-id})))
               (is (=? {:archived true, :dashboard_id nil}
                       (t2/select-one :model/Card :id card-id)))
               (is (empty? (t2/select :model/DashboardCard :dashboard_id dash-id)))
               (testing "a user who can read the goal source can still move it"
                 (is (=? {:archived false, :dashboard_id dash-id}
                         (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:dashboard_id dash-id})))
                 (is (= [card-id] (map :card_id (t2/select :model/DashboardCard :dashboard_id dash-id))))))))
         (testing "private: the same user can move it"
           (mt/with-temp [:model/Card {card-id :id} {:dataset_query          (mt/mbql-query venues {:aggregation [[:count]]})
                                                     :display                :gauge
                                                     :archived               true
                                                     :visualization_settings viz-settings}
                          :model/Dashboard {dash-id :id} {}]
             (is (=? {:archived false, :dashboard_id dash-id}
                     (mt/user-http-request :rasta :put 200 (str "card/" card-id) {:dashboard_id dash-id})))
             (is (= [card-id] (map :card_id (t2/select :model/DashboardCard :dashboard_id dash-id)))))))))))

(deftest copy-card-onto-public-dashboard-timeline-permissions-test
  (testing "POST /api/card/:id/copy autoplaces the copy on the source's dashboard, so it needs timeline read access"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Collection restricted {}
                     :model/Timeline timeline {:collection_id (:id restricted)}
                     :model/Dashboard {dash-id :id} {:public_uuid (str (random-uuid))}
                     :model/Card {card-id :id} {:dataset_query          (mt/mbql-query venues)
                                                :display                :line
                                                :dashboard_id           dash-id
                                                :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                     ;; the source is shown by a visualizer dashcard, which never emits its card's events
                     :model/DashboardCard _ {:dashboard_id           dash-id
                                             :card_id                card-id
                                             :visualization_settings {:visualization {}}}]
        (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
        (mt/with-model-cleanup [:model/Card]
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403 (format "card/%d/copy" card-id))))
          (is (= [card-id] (map :card_id (t2/select :model/DashboardCard :dashboard_id dash-id))))
          (testing "a user who can read the timeline can copy it"
            (let [copy-id (:id (mt/user-http-request :crowberto :post 200 (format "card/%d/copy" card-id)))]
              (is (= #{card-id copy-id}
                     (set (map :card_id (t2/select :model/DashboardCard :dashboard_id dash-id))))))))))))

(deftest copy-card-onto-shared-dashboard-goal-permissions-test
  (testing "copying a dashboard question autoplaces the copy on the source's shared dashboard, so it needs goal read access"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (do-with-restricted-goal-viz-settings!
       (fn [viz-settings]
         (doseq [[sharing dashboard-props] (shared-dashboard-props)]
           (testing sharing
             (mt/with-temp [:model/Dashboard {dash-id :id} dashboard-props
                            :model/Card {card-id :id :as source-card} {:dataset_query          (mt/mbql-query venues {:aggregation [[:count]]})
                                                                       :display                :gauge
                                                                       :dashboard_id           dash-id
                                                                       :visualization_settings viz-settings}]
               (mt/with-model-cleanup [:model/Card]
                 (testing "POST /api/card/:id/copy"
                   (is (= "You don't have permissions to do that."
                          (mt/user-http-request :rasta :post 403 (format "card/%d/copy" card-id))))
                   (is (empty? (t2/select :model/DashboardCard :dashboard_id dash-id))))
                 (testing "POST /api/card with source_card_id"
                   (is (= "You don't have permissions to do that."
                          (mt/user-http-request :rasta :post 403 "card"
                                                (assoc (card-with-name-and-query)
                                                       :display                "gauge"
                                                       :source_card_id         card-id
                                                       :dashboard_id           dash-id
                                                       :visualization_settings (:visualization_settings source-card)))))
                   (is (empty? (t2/select :model/DashboardCard :dashboard_id dash-id))))
                 (testing "a user who can read the goal source can copy it"
                   (let [copy-id (:id (mt/user-http-request :crowberto :post 200 (format "card/%d/copy" card-id)))]
                     (is (= [copy-id]
                            (map :card_id (t2/select :model/DashboardCard :dashboard_id dash-id))))))))))
         (testing "private: the same user can copy it"
           (mt/with-temp [:model/Dashboard {dash-id :id} {}
                          :model/Card {card-id :id :as source-card} {:dataset_query          (mt/mbql-query venues {:aggregation [[:count]]})
                                                                     :display                :gauge
                                                                     :dashboard_id           dash-id
                                                                     :visualization_settings viz-settings}]
             (mt/with-model-cleanup [:model/Card]
               (let [copy-id    (:id (mt/user-http-request :rasta :post 200 (format "card/%d/copy" card-id)))
                     save-as-id (:id (mt/user-http-request :rasta :post 200 "card"
                                                           (assoc (card-with-name-and-query)
                                                                  :display                "gauge"
                                                                  :source_card_id         card-id
                                                                  :dashboard_id           dash-id
                                                                  :visualization_settings (:visualization_settings source-card))))]
                 (is (= #{copy-id save-as-id}
                        (set (map :card_id (t2/select :model/DashboardCard :dashboard_id dash-id))))))))))))))

(deftest update-card-keeps-numeric-column-name-segment-bound-test
  (testing "PUT /api/card/:id keeps a scalar segment bound that names a column called \"2023\" as the name, not the number"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query venues {:aggregation [[:count]]})
                                              :display       :scalar}]
      (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                            {:visualization_settings {:scalar.segments [{:min 0 :max "2023" :color "red"}
                                                                        {:min 2023 :max 3000 :color "blue"}]}})
      (is (= [{:min 0 :max "2023" :color "red"}
              {:min 2023 :max 3000 :color "blue"}]
             (:scalar.segments (t2/select-one-fn :visualization_settings :model/Card :id card-id)))))))

(deftest change-collection-permissions-test
  (testing "PUT /api/card/:id"
    (testing "\nChange the `collection_id` of a Card"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection  original-collection {}
                       :model/Collection  new-collection      {}
                       :model/Card card                {:collection_id (u/the-id original-collection)}]
          (letfn [(change-collection! [expected-status-code]
                    (mt/user-http-request :rasta :put expected-status-code (str "card/" (u/the-id card))
                                          {:collection_id (u/the-id new-collection)}))]
            (testing "requires write permissions for the new Collection"
              (is (= "You don't have permissions to do that."
                     (change-collection! 403))))
            (testing "requires write permissions for the current Collection"
              (perms/grant-collection-readwrite-permissions! (perms-group/all-users) new-collection)
              (is (= "You don't have permissions to do that."
                     (change-collection! 403))))
            (testing "Should be able to change it once you have perms for both collections"
              (perms/grant-collection-readwrite-permissions! (perms-group/all-users) original-collection)
              (change-collection! 200)
              (is (= (t2/select-one-fn :collection_id :model/Card :id (u/the-id card))
                     (u/the-id new-collection))))))))))

;;; ------------------------------ Bulk Collections Update (POST /api/card/collections) ------------------------------

(defn- collection-names
  "Given a sequences of `cards-or-card-ids`, return a corresponding sequence of names of the Collection each Card is
  in."
  [cards-or-card-ids]
  (when (seq cards-or-card-ids)
    (let [card-ids            (map u/the-id cards-or-card-ids)
          card-id->collection (t2/select-pk->fn :collection_id :model/Card :id [:in card-ids])
          collection-ids      (set (filter identity (vals card-id->collection)))
          collection-id->name (when (seq collection-ids)
                                (t2/select-pk->fn :name :model/Collection :id [:in collection-ids]))]
      (for [card-id card-ids
            :when   (contains? card-id->collection card-id)]
        (get collection-id->name (card-id->collection card-id))))))

(defn- POST-card-collections!
  "Update the Collection of `cards-or-card-ids` via the `POST /api/card/collections` endpoint using `username`; return
  the response of this API request and the latest Collection IDs from the database."
  [username expected-status-code collection-or-collection-id-or-nil cards-or-card-ids]
  (array-map
   :response
   (mt/user-http-request username :post expected-status-code "card/collections"
                         {:collection_id (when collection-or-collection-id-or-nil
                                           (u/the-id collection-or-collection-id-or-nil))
                          :card_ids      (map u/the-id cards-or-card-ids)})
   :collections
   (collection-names cards-or-card-ids)))

(deftest update-verified-card-test
  (tools.macro/macrolet
   [(with-card [verified & body]
      `(mt/with-temp ~(cond-> `[:model/Collection  ~'collection  {}
                                :model/Collection  ~'collection2 {}
                                :model/Card ~'card        {:collection_id (u/the-id ~'collection)
                                                           :dataset_query (mt/mbql-query ~'venues)}]
                        (= verified :verified)
                        (into
                         `[:model/ModerationReview
                           ~'review {:moderated_item_id   (:id ~'card)
                                     :moderated_item_type "card"
                                     :moderator_id        (mt/user->id :crowberto)
                                     :most_recent         true
                                     :status              "verified"
                                     :text                "lookin' good"}]))
         ~@body))]
    (letfn [(verified? [card]
              (-> card (t2/hydrate [:moderation_reviews :moderator_details])
                  :moderation_reviews first :status #{"verified"} boolean))
            (reviews [card]
              (t2/select :model/ModerationReview
                         :moderated_item_type "card"
                         :moderated_item_id (u/the-id card)
                         {:order-by [[:id :desc]]}))
            (update-card [card diff]
              (mt/user-http-request :crowberto :put 200 (str "card/" (u/the-id card)) (merge card diff)))]
      (testing "Changing core attributes un-verifies the card"
        (with-card :verified
          (is (verified? card))
          (is (=? {:dataset_query {:stages [{:source-table pos-int?}]}}
                  card))
          (update-card card (assoc-in card [:dataset_query :stages 0 :source-table] (mt/id :checkins)))
          (is (not (verified? card)))
          (testing "The unverification edit has explanatory text"
            (is (= "Unverified due to edit"
                   (-> (reviews card) first :text))))))
      (testing "Changing some attributes does not unverify"
        (tools.macro/macrolet [(remains-verified [& body]
                                 `(~'with-card :verified
                                               (is (~'verified? ~'card) "Not verified initially")
                                               ~@body
                                               (is (~'verified? ~'card) "Not verified after action")))]
          (testing "changing collection"
            (remains-verified
             (update-card card {:collection_id (u/the-id collection2)})))
          (testing "pinning"
            (remains-verified
             (update-card card {:collection_position 1})))
          (testing "making public"
            (remains-verified
             (update-card card {:made_public_by_id (mt/user->id :rasta)
                                :public_uuid (random-uuid)})))
          (testing "Changing description"
            (remains-verified
             (update-card card {:description "foo"})))
          (testing "Changing name"
            (remains-verified
             (update-card card {:name "foo"})))
          (testing "Changing archived"
            (remains-verified
             (update-card card {:archived true})))
          (testing "Changing display"
            (remains-verified
             (update-card card {:display :line})))
          (testing "Changing visualization settings"
            (remains-verified
             (update-card card {:visualization_settings {:table.cell_column "FOO"}})))))
      (testing "Does not add a new nil moderation review when not verified"
        (with-card :not-verified
          (is (empty? (reviews card)))
          (update-card card {:description "a new description"})
          (is (empty? (reviews card)))))
      (testing "Does not add nil moderation reviews when there are reviews but not verified"
        ;; testing that we aren't just adding a nil moderation each time we update a card
        (with-card :verified
          (is (verified? card))
          (moderation-review/create-moderation-reviews! [{:moderated_item_id   (u/the-id card)
                                                          :moderated_item_type "card"
                                                          :moderator_id        (mt/user->id :rasta)
                                                          :status              nil}])
          (is (not (verified? card)))
          (is (= 2 (count (reviews card))))
          (update-card card {:description "a new description"})
          (is (= 2 (count (reviews card)))))))))

(deftest test-that-we-can-bulk-move-some-cards-with-no-collection-into-a-collection
  (mt/with-temp [:model/Collection  collection {:name "Pog Collection"}
                 :model/Card card-1     {}
                 :model/Card card-2     {}]
    (is (= {:response    {:status "ok"}
            :collections ["Pog Collection"
                          "Pog Collection"]}
           (POST-card-collections! :crowberto 200 collection [card-1 card-2])))))

(deftest test-that-we-can-bulk-move-some-cards-from-one-collection-to-another
  (mt/with-temp [:model/Collection  old-collection {:name "Old Collection"}
                 :model/Collection  new-collection {:name "New Collection"}
                 :model/Card card-1         {:collection_id (u/the-id old-collection)}
                 :model/Card card-2         {:collection_id (u/the-id old-collection)}]
    (is (= {:response    {:status "ok"}
            :collections ["New Collection" "New Collection"]}
           (POST-card-collections! :crowberto 200 new-collection [card-1 card-2])))))

(deftest bulk-move-moves-model-actions-test
  (testing "bulk-moving models moves their actions too"
    (mt/with-temp [:model/Collection old-collection {}
                   :model/Collection new-collection {}
                   :model/Card       model-1        {:type :model :collection_id (u/the-id old-collection)}
                   :model/Card       model-2        {:type :model :collection_id (u/the-id old-collection)}
                   :model/Action     action-1       {:type :query :name "One" :model_id (u/the-id model-1)}
                   :model/Action     action-2       {:type :query :name "Two" :model_id (u/the-id model-2)}]
      (POST-card-collections! :crowberto 200 new-collection [model-1 model-2])
      (is (= #{(u/the-id new-collection)}
             (t2/select-fn-set :collection_id :model/Action :id [:in [(u/the-id action-1) (u/the-id action-2)]]))))))

(deftest test-that-we-can-bulk-remove-some-cards-from-a-collection
  (mt/with-temp [:model/Collection  collection {}
                 :model/Card card-1     {:collection_id (u/the-id collection)}
                 :model/Card card-2     {:collection_id (u/the-id collection)}]
    (is (= {:response    {:status "ok"}
            :collections [nil nil]}
           (POST-card-collections! :crowberto 200 nil [card-1 card-2])))))

(deftest check-that-we-aren-t-allowed-to-move-cards-if-we-don-t-have-permissions-for-destination-collection
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection  collection {}
                   :model/Card card-1 {}
                   :model/Card card-2 {}]
      (is (= {:response    "You don't have permissions to do that."
              :collections [nil nil]}
             (POST-card-collections! :rasta 403 collection [card-1 card-2]))))))

(deftest check-that-we-aren-t-allowed-to-move-cards-if-we-don-t-have-permissions-for-source-collection
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection  collection {:name "Horseshoe Collection"}
                   :model/Card card-1     {:collection_id (u/the-id collection)}
                   :model/Card card-2     {:collection_id (u/the-id collection)}]
      (is (= {:response    "You don't have permissions to do that."
              :collections ["Horseshoe Collection" "Horseshoe Collection"]}
             (POST-card-collections! :rasta 403 nil [card-1 card-2]))))))

(deftest bulk-move-to-or-from-root-requires-root-write-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (perms/grant-collection-read-permissions! (perms-group/all-users) collection/root-collection)
    (mt/with-temp [:model/Collection collection {:name "Writable Collection"}
                   :model/Card       card-1     {:collection_id (u/the-id collection)}
                   :model/Card       card-2     {:collection_id (u/the-id collection)}
                   :model/Card       root-card  {}]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
      (testing "moving cards into root without root write perms is forbidden"
        (is (= {:response    "You don't have permissions to do that."
                :collections ["Writable Collection" "Writable Collection"]}
               (POST-card-collections! :rasta 403 nil [card-1 card-2]))))
      (testing "moving a card out of root without root write perms is forbidden"
        (is (= {:response    "You don't have permissions to do that."
                :collections [nil]}
               (POST-card-collections! :rasta 403 collection [root-card]))))
      (testing "a user with root write perms can move cards into root"
        (is (= {:response    {:status "ok"}
                :collections [nil nil]}
               (POST-card-collections! :crowberto 200 nil [card-1 card-2])))))))

(deftest check-that-we-aren-t-allowed-to-move-cards-if-we-don-t-have-permissions-for-the-card
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection  collection {}
                   :model/Database    database   {}
                   :model/Table       table      {:db_id (u/the-id database)}
                   :model/Card card-1     {:dataset_query (mbql-count-query (u/the-id database) (u/the-id table))}
                   :model/Card card-2     {:dataset_query (mbql-count-query (u/the-id database) (u/the-id table))}]
      (mt/with-no-data-perms-for-all-users!
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
        (is (= {:response    "You don't have permissions to do that."
                :collections [nil nil]}
               (POST-card-collections! :rasta 403 collection [card-1 card-2])))))))

;; Test that we can bulk move some Cards from one collection to another, while updating the collection position of the
;; old collection and the new collection
(deftest bulk-move-cards
  (mt/with-temp [:model/Collection   {coll-id-1 :id}      {:name "Old Collection"}
                 :model/Collection   {coll-id-2 :id
                                      :as new-collection} {:name "New Collection"}
                 :model/Card  card-a               {:name "a" :collection_id coll-id-1 :collection_position 1}
                 :model/Card  card-b               {:name "b" :collection_id coll-id-1 :collection_position 2}
                 :model/Card  _                    {:name "c" :collection_id coll-id-1 :collection_position 3}
                 :model/Card  _                    {:name "d" :collection_id coll-id-2 :collection_position 1}
                 :model/Card  _                    {:name "e" :collection_id coll-id-2 :collection_position 2}
                 :model/Card  _                    {:name "f" :collection_id coll-id-2 :collection_position 3}]
    (is (= {:response    {:status "ok"}
            :collections ["New Collection" "New Collection"]}
           (POST-card-collections! :crowberto 200 new-collection [card-a card-b])))
    (is (= {"a" 4                       ;-> Moved to the new collection, gets the first slot available
            "b" 5
            "c" 1                       ;-> With a and b no longer in the collection, c is first
            "d" 1                       ;-> Existing cards in new collection are untouched and position unchanged
            "e" 2
            "f" 3}
           (merge (name->position (:data (mt/user-http-request :crowberto :get 200 (format "collection/%s/items" coll-id-1)
                                                               :model "card" :archived "false")))
                  (name->position (:data (mt/user-http-request :crowberto :get 200 (format "collection/%s/items" coll-id-2)
                                                               :model "card" :archived "false"))))))))

(deftest bulk-move-hydrates-card-permissions-once-test
  (testing "POST /api/card/collections reads the write permissions of all the cards together"
    (let [hydrations (fn [card-count]
                       (mt/with-model-cleanup [:model/Collection]
                         (let [{from-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))
                               {to-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))
                               card-ids (mapv :id (t2/insert-returning-instances!
                                                   :model/Card
                                                   (for [i (range card-count)]
                                                     (assoc (mt/with-temp-defaults :model/Card)
                                                            :collection_id from-id
                                                            :name (str "bulk move " i)))))
                               calls    (atom 0)
                               original (mt/original-fn #'collection/content-writable-collection-ids)]
                           (mt/with-dynamic-fn-redefs [collection/content-writable-collection-ids
                                                       (fn [& args]
                                                         (swap! calls inc)
                                                         (apply original args))]
                             (mt/user-http-request :rasta :post 200 "card/collections"
                                                   {:collection_id to-id, :card_ids card-ids}))
                           @calls)))]
      (is (= 1 (hydrations 2) (hydrations 8))))))

(deftest bulk-move-from-many-collections-refuses-one-unwritable-collection-test
  (testing "POST /api/card/collections moves nothing when one of the collections the cards leave is not writable"
    (mt/with-temp [:model/Collection {dest-id :id}     {:name "Destination Collection"}
                   :model/Collection {writable-1 :id}  {:name "Writable Collection 1"}
                   :model/Collection {writable-2 :id}  {:name "Writable Collection 2"}
                   :model/Collection {read-only :id}   {:name "Read Only Collection"}
                   :model/Card       card-1            {:collection_id writable-1}
                   :model/Card       card-2            {:collection_id writable-2}
                   :model/Card       card-3            {:collection_id read-only}]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) dest-id)
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) writable-1)
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) writable-2)
      (perms/grant-collection-read-permissions! (perms-group/all-users) read-only)
      (is (= {:response    "You don't have permissions to do that."
              :collections ["Writable Collection 1" "Writable Collection 2" "Read Only Collection"]}
             (POST-card-collections! :rasta 403 dest-id [card-1 card-2 card-3])))
      (is (= {:response    {:status "ok"}
              :collections ["Destination Collection" "Destination Collection"]}
             (POST-card-collections! :rasta 200 dest-id [card-1 card-2]))))))

(deftest bulk-move-pinned-cards-to-collection-without-pinned-cards-test
  (testing "POST /api/card/collections puts pinned cards first in a collection that has none"
    (mt/with-temp [:model/Collection {from-id :id} {:name "Old Collection"}
                   :model/Collection {to-id :id}   {:name "New Collection"}
                   :model/Card       card-a        {:name "a" :collection_id from-id :collection_position 1}
                   :model/Card       _             {:name "b" :collection_id from-id :collection_position 2}
                   :model/Card       card-c        {:name "c" :collection_id from-id :collection_position 3}
                   :model/Card       _             {:name "d" :collection_id from-id :collection_position 4}
                   :model/Card       _             {:name "e" :collection_id to-id}]
      (is (= {:status "ok"}
             (:response (POST-card-collections! :crowberto 200 to-id [card-c card-a]))))
      (is (= {"a" 1 "c" 2 "e" nil}
             (t2/select-fn->fn :name :collection_position :model/Card :collection_id to-id)))
      (is (= {"b" 1 "d" 2}
             (t2/select-fn->fn :name :collection_position :model/Card :collection_id from-id))))))

(defn- position-by-name
  "The `collection_position` by name of the Cards, Dashboards, Pulses and Documents in the Collection `collection-id`."
  [collection-id]
  (into {}
        (mapcat #(t2/select-fn->fn :name :collection_position % :collection_id collection-id))
        [:model/Card :model/Dashboard :model/Pulse :model/Document]))

(deftest bulk-move-pinned-cards-from-many-collections-test
  (testing "POST /api/card/collections closes the gaps of each old Collection and appends in the order of the positions"
    (mt/with-temp [:model/Collection {from-1 :id} {}
                   :model/Collection {from-2 :id} {}
                   :model/Collection {to-id :id}  {}
                   :model/Card       a1 {:name "a1" :collection_id from-1 :collection_position 1}
                   :model/Card       _  {:name "a2" :collection_id from-1 :collection_position 2}
                   :model/Card       a3 {:name "a3" :collection_id from-1 :collection_position 3}
                   :model/Card       b1 {:name "b1" :collection_id from-2 :collection_position 1}
                   :model/Card       _  {:name "b2" :collection_id from-2 :collection_position 2}
                   :model/Card       _  {:name "n"  :collection_id from-2}]
      (is (= {:status "ok"}
             (:response (POST-card-collections! :crowberto 200 to-id [a3 b1 a1]))))
      (is (= {"a2" 1} (position-by-name from-1)))
      (is (= {"b2" 1 "n" nil} (position-by-name from-2)))
      (let [dest (position-by-name to-id)]
        (is (= 3 (get dest "a3")))
        (is (= #{1 2} (set (map dest ["a1" "b1"]))))))))

(deftest bulk-move-pinned-cards-statement-count-test
  (testing "POST /api/card/collections takes no more statements for many pinned Cards than for few beyond those of giving each Card its position, permission checks included"
    (mt/with-temp [:model/Collection {to-id :id} {}]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) to-id)
      (mt/with-model-cleanup [:model/Card :model/Dashboard :model/Pulse :model/Document :model/Collection]
        (let [pinned!   (fn [n]
                          (let [from-id (t2/insert-returning-pk! :model/Collection
                                                                 (merge (mt/with-temp-defaults :model/Collection)
                                                                        {:name (str "from " (random-uuid))}))]
                            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) from-id)
                            {:from-id from-id
                             :ids     (mapv (fn [i]
                                              (t2/insert-returning-pk! :model/Card
                                                                       (merge (mt/with-temp-defaults :model/Card)
                                                                              {:name (str "pinned " i) :collection_id from-id :collection_position (inc i)})))
                                            (range n))}))
              move!     (fn [n]
                          (let [{:keys [from-id ids]} (pinned! n)]
                            (doseq [[offset model] (map-indexed vector [:model/Dashboard :model/Pulse :model/Document])]
                              (t2/insert! model (merge (mt/with-temp-defaults model)
                                                       {:collection_id from-id :collection_position (+ n offset 1)})))
                            (events.tu/real-statement-count!
                             #(mt/user-http-request :rasta :post 200 "card/collections" {:card_ids ids :collection_id to-id}))))
              position! (fn [n]
                          (let [updates (vec (map-indexed (fn [i id] {:id id :collection_position (+ n i 1)})
                                                          (:ids (pinned! n))))]
                            (mt/with-test-user :rasta
                              (events.tu/real-statement-count! #(card/update-cards! updates)))))]
          (move! 2)
          (position! 2)
          (let [few  (min (move! 10) (move! 10))
                many (min (move! 40) (move! 40))]
            (is (<= (- many few) (- (position! 40) (position! 10))))))))))

(deftest bulk-move-pinned-cards-refuses-unwritable-collection-test
  (testing "POST /api/card/collections moves nothing and keeps the positions when one pinned Card is in a Collection that is not writable"
    (mt/with-temp [:model/Collection {writable :id}  {}
                   :model/Collection {read-only :id} {}
                   :model/Collection {to-id :id}     {}
                   :model/Card       a {:name "a" :collection_id writable :collection_position 1}
                   :model/Card       _ {:name "b" :collection_id writable :collection_position 2}
                   :model/Card       c {:name "c" :collection_id read-only :collection_position 1}]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) writable)
      (perms/grant-collection-read-permissions! (perms-group/all-users) read-only)
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) to-id)
      (is (= "You don't have permissions to do that."
             (:response (POST-card-collections! :rasta 403 to-id [a c]))))
      (is (= {"a" 1 "b" 2} (position-by-name writable)))
      (is (= {"c" 1} (position-by-name read-only)))
      (is (= {} (position-by-name to-id))))))

(deftest bulk-move-from-many-collections-statement-count-test
  (testing "POST /api/card/collections takes as many statements for cards of many collections as for few, permission checks included"
    (mt/with-temp [:model/Collection {to-id :id} {}]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) to-id)
      (mt/with-model-cleanup [:model/Card :model/Collection]
        (let [move! (fn [n]
                      (let [ids (mapv (fn [i]
                                        (let [{from-id :id} (first (collection/create-collections! [{:name (str "source " i " " (random-uuid)) :location "/"}]))]
                                          (t2/insert-returning-pk! :model/Card
                                                                   (merge (mt/with-temp-defaults :model/Card)
                                                                          {:name (str "moving " i) :collection_id from-id}))))
                                      (range n))]
                        (events.tu/real-statement-count!
                         #(mt/user-http-request :rasta :post 200 "card/collections" {:card_ids ids :collection_id to-id}))))
              measure (fn [n] (min (move! n) (move! n)))]
          (move! 2)
          (let [few  (measure 10)
                many (measure 40)]
            (is (= few many))))))))

(deftest moving-a-card-without-a-collection-position-keeps-the-collection-position-nil
  (mt/with-temp [:model/Collection  {coll-id-1 :id}      {:name "Old Collection"}
                 :model/Collection  {coll-id-2 :id
                                     :as new-collection} {:name "New Collection"}
                 :model/Card card-a               {:name "a" :collection_id coll-id-1}
                 :model/Card card-b               {:name "b" :collection_id coll-id-2 :collection_position 1}
                 :model/Card _card-c              {:name "c" :collection_id coll-id-2 :collection_position 2}]
    (is (= {:response    {:status "ok"}
            :collections ["New Collection" "New Collection"]}
           (POST-card-collections! :crowberto 200 new-collection [card-a card-b])))
    (is (= {"a" nil
            "b" 1
            "c" 2}
           (merge (name->position (:data (mt/user-http-request :crowberto :get 200 (format "collection/%s/items" coll-id-1)
                                                               :model "card" :archived "false")))
                  (name->position (:data (mt/user-http-request :crowberto :get 200 (format "collection/%s/items" coll-id-2)
                                                               :model "card" :archived "false"))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                            PUBLIC SHARING ENDPOINTS                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- shared-card []
  {:public_uuid       (str (random-uuid))
   :made_public_by_id (mt/user->id :crowberto)})

(deftest share-card-test
  (testing "POST /api/card/:id/public_link"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card card]
        (let [{uuid :uuid} (mt/user-http-request :crowberto :post 200 (format "card/%d/public_link" (u/the-id card)))]
          (is (true?
               (boolean (t2/exists? :model/Card :id (u/the-id card), :public_uuid uuid)))))))))

(deftest share-card-preconditions-test
  (testing "POST /api/card/:id/public_link"
    (testing "Public sharing has to be enabled to share a Card"
      (mt/with-temporary-setting-values [enable-public-sharing false]
        (mt/with-temp [:model/Card card]
          (is (= "Public sharing is not enabled."
                 (mt/user-http-request :crowberto :post 400 (format "card/%d/public_link" (u/the-id card))))))))
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (testing "Have to be an admin to share a Card"
        (mt/with-temp [:model/Card card]
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403 (format "card/%d/public_link" (u/the-id card)))))))
      (testing "Cannot share an archived Card"
        (mt/with-temp [:model/Card card {:archived true}]
          (is (=? {:message    "The object has been archived."
                   :error_code "archived"}
                  (mt/user-http-request :crowberto :post 404 (format "card/%d/public_link" (u/the-id card)))))))
      (testing "Cannot share a Card that doesn't exist"
        (is (= "Not found."
               (mt/user-http-request :crowberto :post 404 (format "card/%d/public_link" Integer/MAX_VALUE))))))))

(deftest share-card-on-routed-database-test
  (when config/ee-available?
    (testing "POST /api/card/:id/public_link"
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/with-premium-features #{:database-routing}
          (testing "a Card on a routed database that does not allow anonymous access cannot be shared"
            (mt/with-temp [:model/DatabaseRouter _ {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Card          card {}]
              (is (= (public-sharing.test-util/anonymous-access-refused-message (:name (mt/db)))
                     (mt/user-http-request :crowberto :post 400 (format "card/%d/public_link" (u/the-id card)))))
              (is (not (t2/exists? :model/Card :id (u/the-id card), :public_uuid [:not= nil])))))
          (testing "a Card saved against another database whose filter draws its value list from the routed database
                 refuses: it reaches that database through a query it runs, not through its own `:database_id`"
            (mt/with-temp [:model/DatabaseRouter _            {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Database       other        {}
                           :model/Card           value-source {}
                           :model/Card           card
                           {:database_id (u/the-id other)
                            :parameters  [(public-sharing.test-util/card-value-source-parameter
                                           (u/the-id value-source))]}]
              (is (= (public-sharing.test-util/anonymous-access-refused-message (:name (mt/db)))
                     (mt/user-http-request :crowberto :post 400 (format "card/%d/public_link" (u/the-id card)))))
              (is (not (t2/exists? :model/Card :id (u/the-id card), :public_uuid [:not= nil])))))
          (testing "a Card reaching two refusing databases is refused naming the one with the lowest id"
            (mt/with-temp [:model/Database       other        {}
                           :model/DatabaseRouter _            {:database_id (mt/id), :user_attribute "db_name"}
                           :model/DatabaseRouter _            {:database_id (u/the-id other), :user_attribute "db_name"}
                           :model/Card           value-source {}
                           :model/Card           card
                           {:database_id (u/the-id other)
                            :parameters  [(public-sharing.test-util/card-value-source-parameter
                                           (u/the-id value-source))]}]
              (is (= (public-sharing.test-util/anonymous-access-refused-message
                      (:name (min-key u/the-id (mt/db) other)))
                     (mt/user-http-request :crowberto :post 400 (format "card/%d/public_link" (u/the-id card)))))))
          (testing "a non-admin gets a 403 that does not name the database"
            (mt/with-temp [:model/DatabaseRouter _ {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Card          card {}]
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :post 403 (format "card/%d/public_link" (u/the-id card)))))))
          (testing "once an admin allows anonymous access it can"
            (mt/with-temp [:model/DatabaseRouter _ {:database_id              (mt/id)
                                                    :user_attribute           "db_name"
                                                    :anonymous_access_granted true}
                           :model/Card          card {}]
              (is (=? {:uuid string?}
                      (mt/user-http-request :crowberto :post 200 (format "card/%d/public_link" (u/the-id card)))))))
          (testing "an already-shared Card still returns its existing link, so a dead one stays deletable"
            (mt/with-temp [:model/DatabaseRouter _ {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Card          card (shared-card)]
              (is (= (:public_uuid card)
                     (:uuid (mt/user-http-request :crowberto :post 200
                                                  (format "card/%d/public_link" (u/the-id card))))))))
          (testing "a Card on a database that is not a router can"
            (mt/with-temp [:model/Card card {}]
              (is (=? {:uuid string?}
                      (mt/user-http-request :crowberto :post 200 (format "card/%d/public_link" (u/the-id card))))))))
        (testing "without the database-routing feature it is still refused: the router refuses anonymous queries either way"
          (mt/with-premium-features #{}
            (mt/with-temp [:model/DatabaseRouter _ {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Card          card {}]
              (is (= (public-sharing.test-util/anonymous-access-refused-message (:name (mt/db)))
                     (mt/user-http-request :crowberto :post 400 (format "card/%d/public_link" (u/the-id card)))))
              (is (not (t2/exists? :model/Card :id (u/the-id card), :public_uuid [:not= nil]))))))))))

(deftest share-already-shared-card-test
  (testing "POST /api/card/:id/public_link"
    (testing "Attempting to share a Card that's already shared should return the existing public UUID"
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/with-temp [:model/Card card (shared-card)]
          (is (= (:public_uuid card)
                 (:uuid (mt/user-http-request :crowberto :post 200 (format
                                                                    "card/%d/public_link"
                                                                    (u/the-id card)))))))))))

(deftest unshare-card-test
  (testing "DELETE /api/card/:id/public_link"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card card (shared-card)]
        (testing "requires superuser"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :delete 403 (format "card/%d/public_link" (u/the-id card))))))
        (mt/user-http-request :crowberto :delete 204 (format "card/%d/public_link" (u/the-id card)))
        (is (= false
               (t2/exists? :model/Card :id (u/the-id card), :public_uuid (:public_uuid card))))))))

(deftest unshare-card-preconditions-test
  (testing "DELETE /api/card/:id/public_link\n"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (testing "Endpoint should return 404 if Card isn't shared"
        (mt/with-temp [:model/Card card]
          (is (= "Not found."
                 (mt/user-http-request :crowberto :delete 404 (format "card/%d/public_link" (u/the-id card)))))))
      (testing "You have to be an admin to unshare a Card"
        (mt/with-temp [:model/Card card (shared-card)]
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :delete 403 (format "card/%d/public_link" (u/the-id card)))))))
      (testing "Endpoint should 404 if Card doesn't exist"
        (is (= "Not found."
               (mt/user-http-request :crowberto :delete 404 (format "card/%d/public_link" Integer/MAX_VALUE)))))
      (testing "GHY-4650: Endpoint should 404 if Card is archived, as for dashboards"
        (mt/with-temp [:model/Card card (assoc (shared-card) :archived true)]
          (is (= "Not found."
                 (mt/user-http-request :crowberto :delete 404 (format "card/%d/public_link" (u/the-id card)))))
          (is (some? (t2/select-one-fn :public_uuid :model/Card :id (u/the-id card)))))))))

(deftest share-card-audit-log-test
  (testing "POST /api/card/:id/public_link creates audit log entry"
    (mt/with-premium-features #{:audit-app}
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/with-temp [:model/Card {card-id :id :as _card}]
          (mt/user-http-request :crowberto :post 200 (format "card/%d/public_link" card-id))
          (is (partial=
               {:topic :card-public-link-created
                :user_id (mt/user->id :crowberto)
                :model "Card"
                :model_id card-id}
               (mt/latest-audit-log-entry :card-public-link-created card-id)))
          (testing "Does not create duplicate audit log entry when returning existing public link"
            (let [audit-log-count-before (count (mt/all-entries-for :card-public-link-created
                                                                    :model/Card
                                                                    card-id))]
              (mt/user-http-request :crowberto :post 200 (format "card/%d/public_link" card-id))
              (is (= audit-log-count-before
                     (count (mt/all-entries-for :card-public-link-created
                                                :model/Card
                                                card-id)))
                  "Should not create additional audit log entry for existing public link"))))))))

(deftest unshare-card-audit-log-test
  (testing "DELETE /api/card/:id/public_link creates audit log entry"
    (mt/with-premium-features #{:audit-app}
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/with-temp [:model/Card {card-id :id :as _card} (shared-card)]
          (mt/user-http-request :crowberto :delete 204 (format "card/%d/public_link" card-id))
          (is (partial=
               {:topic :card-public-link-deleted
                :user_id (mt/user->id :crowberto)
                :model "Card"
                :model_id card-id}
               (mt/latest-audit-log-entry :card-public-link-deleted card-id)))
          (testing "Does not create duplicate audit entries if not public"
            (let [all-events-before (mt/all-entries-for nil :model/Card card-id)]
              (mt/user-http-request :crowberto :delete 404 (format "card/%d/public_link" card-id))
              (is (= all-events-before
                     (mt/all-entries-for nil :model/Card card-id))))))))))

(deftest test-that-we-can-fetch-a-list-of-publicly-accessible-cards
  (testing "GET /api/card/public"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card _ (shared-card)]
        (testing "Test that it requires superuser"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 "card/public"))))
        (testing "Test that superusers can fetch a list of publicly-accessible cards"
          (is (= [{:name true, :id true, :public_uuid true}]
                 (for [card (mt/user-http-request :crowberto :get 200 "card/public")]
                   (m/map-vals boolean (select-keys card [:name :id :public_uuid]))))))))))

(deftest test-that-we-can-fetch-a-list-of-embeddable-cards
  (testing "GET /api/card/embeddable"
    (mt/with-temporary-setting-values [enable-embedding-modular true]
      (mt/with-temp [:model/Card _ {:enable_embedding true}]
        (is (= [{:name true, :id true}]
               (for [card (mt/user-http-request :crowberto :get 200 "card/embeddable")]
                 (m/map-vals boolean (select-keys card [:name :id])))))))
    (testing "and that we can still see them once guest embeds are turned off"
      (mt/with-temporary-setting-values [enable-embedding-modular false]
        (mt/with-temp [:model/Card _ {:enable_embedding true}]
          (is (= [{:name true, :id true}]
                 (for [card (mt/user-http-request :crowberto :get 200 "card/embeddable")]
                   (m/map-vals boolean (select-keys card [:name :id]))))))))))

(deftest ^:parallel pivot-card-test
  (mt/test-drivers (api.pivots/applicable-drivers)
    (mt/dataset test-data
      (testing "POST /api/card/pivot/:card-id/query"
        (doseq [card-attributes [(api.pivots/pivot-card) (api.pivots/legacy-pivot-card)]]
          (mt/with-temp [:model/Card card card-attributes]
            (let [result (mt/user-http-request :rasta :post 202 (format "card/pivot/%d/query" (u/the-id card)))
                  rows   (mt/rows result)]
              (is (= 1144 (:row_count result)))
              (is (= "completed" (:status result)))
              (is (= 6 (count (get-in result [:data :cols]))))
              (is (= 1144 (count rows)))
              (is (= ["AK" "Affiliate" "Doohickey" 0 18 81] (first rows)))
              (is (= ["MS" "Organic" "Gizmo" 0 16 42] (nth rows 445)))
              (is (= [nil nil nil 7 18760 69540] (last rows))))))))))

(deftest ^:parallel pivot-card-parameters-test
  (testing "POST /api/card/pivot/:card-id/query"
    (testing "should respect `:parameters`"
      ;; the sibling assertion for the non-pivot route lives in `run-query-with-parameters-test`; the
      ;; template tag is `:required`, so a dropped `:parameters` cannot even produce a result
      (with-temp-native-card-with-params [{db-id :id} {card-id :id}]
        ;; the card's `{{category}}` tag is `:required`, so the query can only run if the value in the
        ;; request body reaches the query processor — were `:parameters` dropped, this 500s
        (is (=? {:database_id db-id
                 :status      "completed"
                 :row_count   1}
                (mt/user-http-request
                 :rasta :post 202 (format "card/pivot/%d/query" card-id)
                 {:parameters [{:id     "_CATEGORY_ID_"
                                :type   :number
                                :target [:variable [:template-tag :category]]
                                :value  2}]})))))))

(deftest ^:parallel model-card-test
  (testing "Setting a question to a dataset makes it viz type table"
    (mt/with-temp [:model/Card card {:display       :bar
                                     :dataset_query (mbql-count-query)}]
      (is (=? {:display "table" :type "model"}
              (mt/user-http-request :crowberto :put 200 (str "card/" (u/the-id card))
                                    (assoc card :type :model)))))))

;;; See also:
;;;
;;; - [[metabase.lib.field.resolution-test/preserve-model-metadata-test]]
;;;
;;; - [[metabase.lib.card-test/preserve-edited-metadata-test]]
;;;
;;; - [[metabase.lib.metadata.result-metadata-test/preserve-edited-metadata-test]]
;;;
;;; - [[metabase.query-processor.preprocess-test/preserve-edited-metadata-test]]
;;;
;;; - [[metabase.query-processor.card-test/preserve-model-metadata-test]]
(deftest model-card-test-2
  (testing "Cards preserve their edited metadata"
    (letfn [(query! [card-id] (mt/user-http-request :rasta :post 202 (format "card/%d/query" card-id)))
            (only-user-edits [col] (select-keys col [:name :description :display_name :semantic_type]))
            (refine-type [base-type] (condp #(isa? %2 %1) base-type
                                       :type/Integer :type/Quantity
                                       :type/Float :type/Cost
                                       :type/Text :type/Name
                                       base-type))
            (add-preserved [cols] (map merge
                                       cols
                                       (repeat {:description "user description"
                                                :display_name "user display name"})
                                       (map (comp
                                             (fn [x] {:semantic_type x})
                                             refine-type
                                             :base_type)
                                            cols)))]
      (mt/with-temp [:model/Card mbql-model {:name "mbql-model" ; names are for debugging purposes
                                             :dataset_query
                                             {:database (mt/id)
                                              :type     :query
                                              :query    {:source-table (mt/id :venues)}}
                                             :type :model}
                     :model/Card mbql-nested {:name "mbql-nested"
                                              :dataset_query
                                              {:database (mt/id)
                                               :type     :query
                                               :query    {:source-table
                                                          (str "card__" (u/the-id mbql-model))}}}
                     :model/Card native-model {:name "native-model"
                                               :type :model
                                               :dataset_query
                                               {:database (mt/id)
                                                :type :native
                                                :native
                                                {:query
                                                 "select * from venues"
                                                 :template-tags {}}}}
                     :model/Card native-nested {:name "native-nested"
                                                :dataset_query
                                                {:database (mt/id)
                                                 :type :query
                                                 :query {:source-table
                                                         (str "card__" (u/the-id native-model))}}}]
        (doseq [[query-type card-id nested-id] [[:mbql
                                                 (u/the-id mbql-model) (u/the-id mbql-nested)]
                                                [:native
                                                 (u/the-id native-model) (u/the-id native-nested)]]]
          (testing query-type
            (query! card-id)            ; populate metadata by running the query.
            (let [metadata (t2/select-one-fn :result_metadata :model/Card :id card-id)
                  ;; simulate updating metadat with user changed stuff
                  user-edited (add-preserved metadata)]
              (t2/update! :model/Card :id card-id {:result_metadata user-edited})
              (testing "Saved metadata preserves user edits"
                (is (= (map only-user-edits user-edited)
                       (map only-user-edits (t2/select-one-fn :result_metadata :model/Card :id card-id)))))
              (testing "API response includes user edits"
                (is (= (map only-user-edits user-edited)
                       (->> (query! card-id)
                            :data :results_metadata :columns
                            (map only-user-edits)
                            (map #(update % :semantic_type keyword))))))
              (testing "Nested queries have metadata"
                (is (= (map only-user-edits user-edited)
                       (->> (query! nested-id)
                            :data :results_metadata :columns
                            (map only-user-edits)
                            (map #(update % :semantic_type keyword)))))))))))))

(deftest model-card-test-3
  (testing "Cards preserve edits to metadata when query changes"
    (let [query          (mt/mbql-query venues {:fields [$id $name]})
          modified-query (mt/mbql-query venues {:fields [$id $name $price]})
          norm           (comp u/upper-case-en :name)
          update-card!   (fn [card]
                           (mt/user-http-request :crowberto :put 200
                                                 (str "card/" (u/the-id card)) card))]
      (doseq [[query-type query modified-query] [["mbql"   query modified-query]
                                                 ["native" (to-native query) (to-native modified-query)]]]
        (testing (str "For: " query-type)
          (mt/with-model-cleanup [:model/Card]
            (let [{metadata :result_metadata
                   card-id  :id :as card} (mt/user-http-request
                                           :crowberto :post 200
                                           "card"
                                           (assoc (card-with-name-and-query "card-name" query)
                                                  :type :model))]
              (assert (some? metadata))
              (is (= ["ID" "NAME"] (map norm metadata)))
              (is (=? {:result_metadata [{:display_name "EDITED DISPLAY"}
                                         {:display_name "EDITED DISPLAY"}]}
                      (update-card!
                       (assoc card
                              :result_metadata (map #(assoc % :display_name "EDITED DISPLAY") metadata)))))
              ;; simulate a user changing the query without rerunning the query
              (is (= ["EDITED DISPLAY" "EDITED DISPLAY" "PRICE"]
                     (->> (update-card! (assoc card
                                               :dataset_query modified-query
                                               :result_metadata (map #(assoc % :display_name "EDITED DISPLAY")
                                                                     metadata)))
                          :result_metadata
                          (map (comp u/upper-case-en :display_name)))))
              (is (= ["EDITED DISPLAY" "EDITED DISPLAY" "PRICE"]
                     (map (comp u/upper-case-en :display_name)
                          (t2/select-one-fn :result_metadata :model/Card :id card-id))))
              (testing "Even if you only send the new query and not existing metadata"
                (is (= ["EDITED DISPLAY" "EDITED DISPLAY"]
                       (->> (update-card! {:id (u/the-id card) :dataset_query query}) :result_metadata (map :display_name)))))
              (testing "Descriptions can be cleared (#20517)"
                (is (= ["foo" "foo"]
                       (->> (update-card! (update card
                                                  :result_metadata (fn [m]
                                                                     (map #(assoc % :description "foo") m))))
                            :result_metadata
                            (map :description))))
                (is (= ["" ""]
                       (->> (update-card! (update card
                                                  :result_metadata (fn [m]
                                                                     (map #(assoc % :description "") m))))
                            :result_metadata
                            (map :description))))))))))))

(deftest model-card-test-4
  (testing "Cards preserve edits to `visibility_type` (#22520)"
    (mt/with-temp [:model/Card model (mt/card-with-metadata
                                      {:dataset_query (mt/mbql-query venues
                                                        {:fields [$id $name]
                                                         :limit 2})
                                       :type          :model})]
      (let [updated-metadata (-> model :result_metadata vec
                                 (assoc-in [1 :visibility_type]
                                           :details-only))
            response         (mt/user-http-request :crowberto :put 200 (format "card/%d" (u/the-id model))
                                                   (assoc model :result_metadata updated-metadata))]
        ;; check they come back from saving the question
        (is (= "details-only" (-> response :result_metadata last :visibility_type))
            "saving metadata lacks visibility type")
        (let [query-result (mt/user-http-request :crowberto :post 202 (format "card/%d/query"
                                                                              (u/the-id model)))]
          ;; ensure future responses also include them
          (is (= "details-only" (-> query-result
                                    :data :results_metadata :columns last :visibility_type))
              "subsequent query lacks visibility type")
          (is (= "details-only" (-> query-result
                                    :data :cols last :visibility_type))
              "in cols (important for the saved metadata)"))))))

(defn param-values-url
  "Returns an URL used to get values for parameter of a card.
  Use search end point if a `query` is provided."
  ([card-or-id param-key]
   (param-values-url card-or-id param-key nil))
  ([card-or-id param-key query]
   (if query
     (format "card/%d/params/%s/search/%s" (u/the-id card-or-id) (codec/form-encode (name param-key)) query)
     (format "card/%d/params/%s/values" (u/the-id card-or-id) (codec/form-encode (name param-key))))))

(defn do-with-card-param-values-fixtures
  "Impl of `with-card-param-values-fixtures` macro."
  ([f]
   (do-with-card-param-values-fixtures nil f))

  ([card-values f]
   (mt/with-temp
     [:model/Card source-card {:database_id   (mt/id)
                               :table_id      (mt/id :venues)
                               :dataset_query (mt/mbql-query venues {})}
      :model/Card field-filter-card {:dataset_query
                                     {:database (mt/id)
                                      :type     :native
                                      :native   {:query         "SELECT COUNT(*) FROM VENUES WHERE {{NAME}}"
                                                 :template-tags {"NAME" {:id           "name_param_id"
                                                                         :name         "NAME"
                                                                         :display_name "Name"
                                                                         :type         :dimension
                                                                         :field-id     (mt/id :venues :name)
                                                                         :required     true}}}}
                                     :name       "native card with field filter"
                                     :parameters [{:id     "name_param_id"
                                                   :type   :string/=
                                                   :target [:dimension [:template-tag "NAME"]]
                                                   :name   "Name"
                                                   :slug   "NAME"}]}
      :model/Card name-mapped-card  {:dataset_query
                                     {:database (mt/id)
                                      :type     :native
                                      :native   {:query         "SELECT COUNT(*) FROM PEOPLE WHERE {{ID}}"
                                                 :template-tags {"id" {:id           "id"
                                                                       :name         "ID"
                                                                       :display_name "Id"
                                                                       :type         :dimension
                                                                       :field-id     (mt/id :people :id)
                                                                       :required     true}}}}
                                     :name       "native card with named field filter"
                                     :parameters [{:id     "id"
                                                   :type   :number/>=
                                                   :target [:dimension [:template-tag "id"]]
                                                   :name   "Id"
                                                   :slug   "id"}]}
      :model/Card card        (merge
                               {:database_id   (mt/id)
                                :dataset_query (mt/mbql-query venues)
                                :parameters    [{:name                 "Static Category"
                                                 :slug                 "static_category"
                                                 :id                   "_STATIC_CATEGORY_"
                                                 :type                 "category"
                                                 :values_source_type   "static-list"
                                                 :values_source_config {:values ["African" "American" "Asian"]}}
                                                {:name                 "Static Category label"
                                                 :slug                 "static_category_label"
                                                 :id                   "_STATIC_CATEGORY_LABEL_"
                                                 :type                 "category"
                                                 :values_source_type   "static-list"
                                                 :values_source_config {:values [["African" "Af"] ["American" "Am"] ["Asian" "As"]]}}
                                                {:name                 "Card as source"
                                                 :slug                 "card"
                                                 :id                   "_CARD_"
                                                 :type                 "category"
                                                 :values_source_type   "card"
                                                 :values_source_config {:card_id     (:id source-card)
                                                                        :value_field (mt/$ids $venues.name)}}]
                                :table_id      (mt/id :venues)}
                               card-values)]
     (f {:source-card       source-card
         :card              card
         :field-filter-card field-filter-card
         :name-mapped-card  name-mapped-card
         :param-keys        {:static-list          "_STATIC_CATEGORY_"
                             :static-list-label    "_STATIC_CATEGORY_LABEL_"
                             :card                 "_CARD_"
                             :field-values         "name_param_id"
                             :labeled-field-values "id"}}))))

(defmacro with-card-param-values-fixtures
  "Execute `body` with all needed setup to tests param values on card."
  [[binding card-values] & body]
  `(do-with-card-param-values-fixtures ~card-values (fn [~binding] ~@body)))

(deftest ^:parallel parameter-remapping-test
  (with-card-param-values-fixtures [{:keys [card field-filter-card name-mapped-card param-keys]}]
    (letfn [(request [{:keys [id] :as _card} value-source value]
              (mt/user-http-request :crowberto :get 200
                                    (format "card/%d/params/%s/remapping?value=%s" id (param-keys value-source) value)))]
      (are [card value-source value] (= [value] (request card value-source value))
        field-filter-card :field-values      "20th Century Cafe"
        field-filter-card :field-values      "Not a value in the DB"
        card              :card              "33 Taps"
        card              :card              "Not provided by the card"
        card              :static-list       "African"
        card              :static-list       "Whatever"
        card              :static-list-label "European")
      (is (= ["African" "Af"] (request card :static-list-label "African")))
      (is (= [42 "Reyes Strosin"] (request name-mapped-card :labeled-field-values "42"))))))

(deftest ^:parallel parameters-with-source-is-card-test
  (testing "getting values"
    (binding [custom-values/*max-rows* 5]
      (with-card-param-values-fixtures [{:keys [card param-keys]}]
        (testing "GET /api/card/:card-id/params/:param-key/values"
          (is (=? {:values          [["20th Century Cafe"] ["25°"] ["33 Taps"]
                                     ["800 Degrees Neapolitan Pizzeria"] ["BCD Tofu House"]]
                   :has_more_values true}
                  (mt/user-http-request :rasta :get 200 (param-values-url card (:card param-keys))))))
        (testing "GET /api/card/:card-id/params/:param-key/search/:query"
          (is (= {:values          [["Fred 62"] ["Red Medicine"]]
                  :has_more_values false}
                 (mt/user-http-request :rasta :get 200 (param-values-url card (:card param-keys) "red")))))))))

(deftest parameters-with-source-is-card-test-2
  (testing "fallback to field-values"
    (let [mock-default-result {:values          [["field-values"]]
                               :has_more_values false}]
      (mt/with-dynamic-fn-redefs [queries.card/mapping->field-values (constantly mock-default-result)]
        (testing "if value-field not found in source card"
          (mt/with-temp
            [:model/Card {source-card-id :id} {}
             :model/Card card {:parameters [{:id                   "abc"
                                             :type                 "category"
                                             :name                 "CATEGORY"
                                             :values_source_type   "card"
                                             :values_source_config {:card_id     source-card-id
                                                                    :value_field (mt/$ids $venues.name)}}]}]
            (let [url (param-values-url card "abc")]
              (is (= mock-default-result (mt/user-http-request :rasta :get 200 url))))))
        (testing "if card is archived"
          (mt/with-temp
            [:model/Card {source-card-id :id} {:archived true}
             :model/Card card {:parameters [{:id                   "abc"
                                             :type                 "category"
                                             :name                 "CATEGORY"
                                             :values_source_type   "card"
                                             :values_source_config {:card_id     source-card-id
                                                                    :value_field (mt/$ids $venues.name)}}]}]
            (let [url (param-values-url card "abc")]
              (is (= mock-default-result (mt/user-http-request :rasta :get 200 url))))))))))

(deftest parameters-with-source-is-card-test-3
  (testing "users must have permissions to read the collection that source card is in"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp
        [:model/Collection  coll1                 {:name "Source card collection"}
         :model/Card {source-card-id :id}  {:collection_id (:id coll1)
                                            :database_id   (mt/id)
                                            :table_id      (mt/id :venues)
                                            :dataset_query (mt/mbql-query venues {:limit 5})}
         :model/Collection  coll2                 {:name "Card collections"}
         :model/Card {card-id         :id} {:collection_id  (:id coll2)
                                            :database_id    (mt/id)
                                            :dataset_query  (mt/mbql-query venues)
                                            :parameters     [{:id                   "abc"
                                                              :type                 "category"
                                                              :name                 "CATEGORY"
                                                              :values_source_type   "card"
                                                              :values_source_config {:card_id     source-card-id
                                                                                     :value_field (mt/$ids $venues.name)}}]
                                            :table_id       (mt/id :venues)}]
        (testing "Fail because user doesn't have read permissions to coll1"
          (is (=? "You don't have permissions to do that."
                  (mt/user-http-request :rasta :get 403 (param-values-url card-id "abc"))))
          (is (=? "You don't have permissions to do that."
                  (mt/user-http-request :rasta :get 403 (param-values-url card-id "abc" "search-query")))))
        ;; grant permission to read the collection contains the card
        (perms/grant-collection-read-permissions! (perms-group/all-users) coll2)
        (testing "having read permissions to the card collection is not enough"
          (is (=? "You don't have permissions to do that."
                  (mt/user-http-request :rasta :get 403 (param-values-url card-id "abc"))))
          (is (=? "You don't have permissions to do that."
                  (mt/user-http-request :rasta :get 403 (param-values-url card-id "abc" "search-query")))))
        ;; grant permission to read the collection contains the source card
        (perms/grant-collection-read-permissions! (perms-group/all-users) coll1)
        (testing "success if has read permission to the source card's collection"
          (is (some? (mt/user-http-request :rasta :get 200 (param-values-url card-id "abc"))))
          (is (some? (mt/user-http-request :rasta :get 200 (param-values-url card-id "abc" "search-query")))))))))

(defn- nested-card-wrapper-query
  "A `dataset_query` for a wrapper Card that nests Card `nested-card-id`, either as an MBQL source Card or via a
  native `{{#id}}` template tag."
  [query-type nested-card-id]
  (case query-type
    :mbql   {:database (mt/id)
             :type     :query
             :query    {:source-table (str "card__" nested-card-id)}}
    :native (let [card-ref (format "#%d" nested-card-id)]
              {:database (mt/id)
               :type     :native
               :native   {:query         (format "SELECT * FROM {{%s}}" card-ref)
                          :template-tags {card-ref {:id           "6a1c4c4e-6c9a-4b8b-9f2a-1a5d0b6a1d2c"
                                                    :name         card-ref
                                                    :display-name card-ref
                                                    :type         :card
                                                    :card-id      nested-card-id}}}})))

(deftest parameters-with-source-is-card-nested-source-card-test
  (doseq [wrapper-query-type [:mbql :native]]
    (testing (format "users must have permissions to read every card the source card's %s query nests, not just the source card (SEC-1158)"
                     (name wrapper-query-type))
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp
          [:model/Collection  private-coll         {:name "Private nested card collection"}
           :model/Card {nested-card-id :id}  {:collection_id (:id private-coll)
                                              :database_id   (mt/id)
                                              :table_id      (mt/id :venues)
                                              :dataset_query (mt/mbql-query venues {:limit 5})}
           :model/Collection  wrapper-coll         {:name "Readable wrapper card collection"}
           :model/Card {wrapper-card-id :id} {:collection_id (:id wrapper-coll)
                                              :database_id   (mt/id)
                                              :dataset_query (nested-card-wrapper-query wrapper-query-type nested-card-id)}
           :model/Collection  own-coll             {:name "Attacker card collection"}
           :model/Card {card-id :id}         {:collection_id  (:id own-coll)
                                              :database_id    (mt/id)
                                              :dataset_query  (mt/mbql-query venues)
                                              :parameters     [{:id                   "abc"
                                                                :type                 "category"
                                                                :name                 "CATEGORY"
                                                                :values_source_type   "card"
                                                                :values_source_config {:card_id     wrapper-card-id
                                                                                       ;; native columns carry no Field IDs
                                                                                       :value_field (case wrapper-query-type
                                                                                                      :mbql   (mt/$ids $venues.name)
                                                                                                      :native [:field "NAME" {:base-type :type/Text}])}}]
                                              :table_id       (mt/id :venues)}]
          ;; a saved native Card carries `result_metadata`, which is what lets the value field be found on it; run
          ;; the wrapper as an admin to populate it, as saving the Card would
          (when (= wrapper-query-type :native)
            (t2/update! :model/Card :id wrapper-card-id
                        {:result_metadata (mt/with-test-user :crowberto
                                            (-> (qp/process-query (nested-card-wrapper-query :native nested-card-id))
                                                (get-in [:data :results_metadata :columns])))}))
          (perms/grant-collection-read-permissions! (perms-group/all-users) own-coll)
          (perms/grant-collection-read-permissions! (perms-group/all-users) wrapper-coll)
          (testing "sanity check: the user can read the wrapper card but cannot run it, since it nests an unreadable card"
            (mt/user-http-request :rasta :get 200 (format "card/%d" wrapper-card-id))
            (mt/user-http-request :rasta :post 403 (format "card/%d/query" wrapper-card-id)))
          (testing "read permission on the wrapper card is not enough when its query nests a card the user cannot read"
            (is (= (format "You do not have permissions to view Card %d." nested-card-id)
                   (mt/user-http-request :rasta :get 403 (param-values-url card-id "abc"))))
            (is (= (format "You do not have permissions to view Card %d." nested-card-id)
                   (mt/user-http-request :rasta :get 403 (param-values-url card-id "abc" "red")))))
          ;; grant permission to read the collection containing the nested card
          (perms/grant-collection-read-permissions! (perms-group/all-users) private-coll)
          (testing "success once the user can read the nested card too"
            (is (=? {:values seq}
                    (mt/user-http-request :rasta :get 200 (param-values-url card-id "abc"))))
            (is (=? {:values seq}
                    (mt/user-http-request :rasta :get 200 (param-values-url card-id "abc" "red"))))))))))

(deftest parameters-with-source-is-card-result-metadata-data-perms-test
  (testing "view-data perms are enforced on tables that appear only in the source Card's result_metadata (SEC-1158)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp-copy-of-db
        (mt/with-no-data-perms-for-all-users!
          (data-perms/set-table-permission! (perms-group/all-users) (mt/id :venues) :perms/view-data :unrestricted)
          (data-perms/set-table-permission! (perms-group/all-users) (mt/id :venues) :perms/create-queries :query-builder)
          (data-perms/set-table-permission! (perms-group/all-users) (mt/id :users) :perms/view-data :blocked)
          (mt/with-temp
            [:model/Collection source-coll            {:name "Source card collection"}
             :model/Card       {source-card-id :id}   {:collection_id   (:id source-coll)
                                                       :database_id     (mt/id)
                                                       :table_id        (mt/id :venues)
                                                       :dataset_query   (mt/mbql-query venues {:limit 5})
                                                       ;; hand-edited metadata claiming a column from a table the user
                                                       ;; cannot view. The query footprint never mentions USERS, so
                                                       ;; result_metadata is the only place the table shows up
                                                       :result_metadata [{:name         "NAME"
                                                                          :display_name "Name"
                                                                          :base_type    :type/Text
                                                                          :id           (mt/id :venues :name)
                                                                          :table_id     (mt/id :venues)}
                                                                         {:name         "USER_NAME"
                                                                          :display_name "User Name"
                                                                          :base_type    :type/Text
                                                                          :id           (mt/id :users :name)
                                                                          :table_id     (mt/id :users)}]}
             :model/Collection own-coll               {:name "Card collection"}
             :model/Card       {card-id :id}          {:collection_id (:id own-coll)
                                                       :database_id   (mt/id)
                                                       :table_id      (mt/id :venues)
                                                       :dataset_query (mt/mbql-query venues)
                                                       :parameters    [{:id                   "abc"
                                                                        :type                 "category"
                                                                        :name                 "CATEGORY"
                                                                        :values_source_type   "card"
                                                                        :values_source_config {:card_id     source-card-id
                                                                                               :value_field (mt/$ids $venues.name)}}]}]
            (perms/grant-collection-read-permissions! (perms-group/all-users) own-coll)
            (perms/grant-collection-read-permissions! (perms-group/all-users) source-coll)
            (testing "read permission on the source card is not enough when its result_metadata names a blocked table"
              (is (= (format "You do not have permission to view data of table %d in result_metadata." (mt/id :users))
                     (mt/user-http-request :rasta :get 403 (param-values-url card-id "abc"))))
              (is (= (format "You do not have permission to view data of table %d in result_metadata." (mt/id :users))
                     (mt/user-http-request :rasta :get 403 (param-values-url card-id "abc" "red")))))
            (testing "success once the user can view the table the result_metadata references"
              (data-perms/set-table-permission! (perms-group/all-users) (mt/id :users) :perms/view-data :unrestricted)
              (is (=? {:values seq}
                      (mt/user-http-request :rasta :get 200 (param-values-url card-id "abc"))))
              (is (=? {:values seq}
                      (mt/user-http-request :rasta :get 200 (param-values-url card-id "abc" "red")))))))))))

(deftest parameters-using-old-style-field-values
  (with-card-param-values-fixtures [{:keys [param-keys field-filter-card]}]
    (testing "GET /api/card/:card-id/params/:param-key/values for field-filter based params"
      (testing "without search query"
        (let [response (mt/user-http-request :crowberto :get 200
                                             (param-values-url field-filter-card (:field-values param-keys)))]
          (is (false? (:has_more_values response)))
          (is (set/subset? #{["20th Century Cafe"] ["33 Taps"]}
                           (-> response :values set)))))
      (testing "with search query"
        (let [response (mt/user-http-request :crowberto :get 200
                                             (param-values-url field-filter-card
                                                               (:field-values param-keys)
                                                               "bar"))]
          (is (set/subset? #{["Barney's Beanery"] ["bigmista's barbecue"]}
                           (-> response :values set)))
          (is (not ((into #{} (mapcat identity) (:values response)) "The Virgil")))))))
  (testing "Old style, inferred parameters from native template-tags"
    (with-card-param-values-fixtures [{:keys [param-keys field-filter-card]}]
      ;; e2e tests and some older cards don't have an explicit parameter and infer them from the native template tags
      (t2/update! :model/Card :id (:id field-filter-card) {:parameters []})
      (testing "GET /api/card/:card-id/params/:param-key/values for field-filter based params"
        (testing "without search query"
          (let [response (mt/user-http-request :crowberto :get 200
                                               (param-values-url field-filter-card (:field-values param-keys)))]
            (is (false? (:has_more_values response)))
            (is (set/subset? #{["20th Century Cafe"] ["33 Taps"]}
                             (-> response :values set)))))
        (testing "with search query"
          (let [response (mt/user-http-request :crowberto :get 200
                                               (param-values-url field-filter-card
                                                                 (:field-values param-keys)
                                                                 "bar"))]
            (is (set/subset? #{["Barney's Beanery"] ["bigmista's barbecue"]}
                             (-> response :values set)))
            (is (not ((into #{} (mapcat identity) (:values response)) "The Virgil")))))))))

(deftest field-filter-values-without-create-queries-permission-test
  (testing "Users without create-queries permission can still get field filter values for saved cards (#GHY-1605)"
    (with-card-param-values-fixtures [{:keys [param-keys field-filter-card]}]
      (mt/with-no-data-perms-for-all-users!
        (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
        (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :no)
        (testing "GET /api/card/:card-id/params/:param-key/values"
          (let [response (mt/user-http-request :rasta :get 200
                                               (param-values-url field-filter-card (:field-values param-keys)))]
            (is (false? (:has_more_values response)))
            (is (set/subset? #{["20th Century Cafe"] ["33 Taps"]}
                             (-> response :values set)))))
        (testing "GET /api/card/:card-id/params/:param-key/search/:query"
          (let [response (mt/user-http-request :rasta :get 200
                                               (param-values-url field-filter-card
                                                                 (:field-values param-keys)
                                                                 "bar"))]
            (is (set/subset? #{["Barney's Beanery"] ["bigmista's barbecue"]}
                             (-> response :values set)))))))))

(deftest param-fields-hydrated-test
  (testing "GET /api/card/:id hydrates :param_fields with the fields referenced by the card's template tags"
    (with-card-param-values-fixtures [{:keys [field-filter-card]}]
      (is (=? {:name_param_id [{:id           (mt/id :venues :name)
                                :table_id     (mt/id :venues)
                                :display_name "Name"}]}
              (:param_fields (mt/user-http-request :rasta :get 200 (format "card/%d" (:id field-filter-card)))))))))

(deftest param-fields-excluded-without-view-data-permission-test
  (testing "param_fields should not include fields for tables where the user lacks view-data permission"
    (with-card-param-values-fixtures [{:keys [field-filter-card]}]
      (mt/with-no-data-perms-for-all-users!
        (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :blocked)
        (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :no)
        (let [response (mt/user-http-request :rasta :get 200
                                             (format "card/%d" (:id field-filter-card)))]
          (is (every? empty? (vals (:param_fields response)))))))))

(defn- field-filters-card
  "Card attributes for a native Card with one field filter parameter on each Field of `field-ids`."
  [field-ids]
  (let [mp    (mt/metadata-provider)
        names (mapv #(str "tag" %) (range (count field-ids)))]
    {:dataset_query (-> (lib/native-query mp (str "SELECT 1 WHERE " (str/join " AND " (map #(str "{{" % "}}") names))))
                        (lib/with-template-tags (into {}
                                                      (map (fn [tag-name field-id]
                                                             [tag-name {:id           tag-name
                                                                        :name         tag-name
                                                                        :display-name tag-name
                                                                        :type         :dimension
                                                                        :field-id     field-id
                                                                        :widget-type  :string/=}])
                                                           names field-ids))))
     :parameters    (mapv (fn [tag-name]
                            {:id     tag-name
                             :type   :string/=
                             :target [:dimension [:template-tag tag-name]]
                             :name   tag-name
                             :slug   tag-name})
                          names)}))

(deftest param-fields-keep-only-viewable-tables-test
  (testing "param_fields keep the Fields of Tables the user may view and drop those of the others, from one read"
    (mt/with-temp [:model/Card {card-id :id} (field-filters-card [(mt/id :venues :name) (mt/id :categories :name)])]
      (mt/with-no-data-perms-for-all-users!
        (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :no)
        (data-perms/set-table-permission! (perms-group/all-users) (mt/id :venues) :perms/view-data :unrestricted)
        (data-perms/set-table-permission! (perms-group/all-users) (mt/id :categories) :perms/view-data :blocked)
        (is (= {:tag0 [(mt/id :venues :name)]
                :tag1 []}
               (update-vals (:param_fields (mt/user-http-request :rasta :get 200 (format "card/%d" card-id)))
                            #(mapv :id %))))))))

(deftest param-fields-statement-count-test
  (testing "GET /api/card/:id reads the view permissions of the Tables of param_fields in as many statements for 2 Tables as for 6"
    (let [field-ids [(mt/id :venues :name) (mt/id :categories :name) (mt/id :users :name)
                     (mt/id :people :name) (mt/id :products :title) (mt/id :orders :total)]
          counted   (fn [n]
                      (mt/with-temp [:model/Card {card-id :id} (field-filters-card (take n field-ids))]
                        (mt/user-http-request :rasta :get 200 (format "card/%d" card-id))
                        (t2/with-call-count [call-count]
                          (is (= n (count (:param_fields (mt/user-http-request :rasta :get 200 (format "card/%d" card-id))))))
                          (call-count))))]
      (is (= (counted 2) (counted 6))))))

(deftest parameters-with-field-to-field-remapping-test
  (let [param-key "id/param"]
    (mt/with-temp
      [:model/Card card {:dataset_query
                         {:database (mt/id)
                          :type     :native
                          :native   {:query         "SELECT COUNT(*) FROM VENUES WHERE {{ID}}"
                                     :template-tags {"ID" {:id           param-key
                                                           :name         "ID"
                                                           :display_name "ID"
                                                           :type         :dimension
                                                           :field-id     (mt/id :venues :id)
                                                           :required     true}}}}
                         :name       "native card with ID field filter"
                         :parameters [{:id     param-key,
                                       :type   :id,
                                       :target [:dimension [:template-tag "ID"]],
                                       :name   "ID",
                                       :slug   "ID"}]}]
      (testing "Get values for field-filter based params for Fields that have a Field -> Field remapping\n"
        (is (= :type/Name
               (t2/select-one-fn :semantic_type :model/Field :id (mt/id :venues :name)))
            "venues.name has semantic_type=type/Name, so it will be searched")
        (testing "without search query"
          (mt/let-url [url (param-values-url card param-key)]
            (is (partial= {:has_more_values false
                           :values [[1 "Red Medicine"] [2 "Stout Burgers & Beers"] [3 "The Apple Pan"]]}
                          (mt/user-http-request :crowberto :get 200 url)))))
        (testing "with search query"
          (mt/let-url [url (param-values-url card param-key "pan")]
            (is (partial= {:has_more_values true
                           :values [[3 "The Apple Pan"] [18 "The Original Pantry"] [62 "Hot Sauce and Panko"]]}
                          (mt/user-http-request :crowberto :get 200 url)))))))))

(deftest parameters-with-source-is-static-list-test
  (with-card-param-values-fixtures [{:keys [card param-keys]}]
    (testing "we could get the values"
      (is (= {:has_more_values false,
              :values          [["African"] ["American"] ["Asian"]]}
             (mt/user-http-request :rasta :get 200
                                   (param-values-url card (:static-list param-keys)))))
      (is (= {:has_more_values false,
              :values          [["African" "Af"] ["American" "Am"] ["Asian" "As"]]}
             (mt/user-http-request :rasta :get 200
                                   (param-values-url card (:static-list-label param-keys))))))
    (testing "we could search the values"
      (is (= {:has_more_values false,
              :values          [["African"]]}
             (mt/user-http-request :rasta :get 200
                                   (param-values-url card (:static-list param-keys) "af"))))
      (is (= {:has_more_values false,
              :values          [["African" "Af"]]}
             (mt/user-http-request :rasta :get 200
                                   (param-values-url card (:static-list-label param-keys) "af"))))
      (testing "labeled values match the label, not the value"
        (is (= {:has_more_values false,
                :values          []}
               (mt/user-http-request :rasta :get 200
                                     (param-values-url card (:static-list-label param-keys) "ican"))))))
    (testing "we could edit the values list"
      (let [card (mt/user-http-request :rasta :put 200 (str "card/" (:id card))
                                       {:parameters [{:name                  "Static Category",
                                                      :slug                  "static_category"
                                                      :id                    "_STATIC_CATEGORY_",
                                                      :type                  "category",
                                                      :values_source_type    "static-list"
                                                      :values_source_config {"values" ["BBQ" "Bakery" "Bar"]}}]})]
        (is (= [{:name                  "Static Category",
                 :slug                  "static_category"
                 :id                    "_STATIC_CATEGORY_",
                 :type                  "category",
                 :values_source_type    "static-list"
                 :values_source_config {:values ["BBQ" "Bakery" "Bar"]}}]
               (:parameters card)))))))

(deftest ^:mb/driver-tests pivot-from-model-test
  (testing "Pivot options should match fields through models (#35319)"
    (mt/test-drivers #{:h2 :postgres}
      (let [user-id (mt/format-name "user_id")
            total   (mt/format-name "total")]
        (mt/dataset test-data
          (testing "visualization_settings references field by id"
            (mt/with-temp [:model/Card model {:dataset_query (mt/mbql-query orders)
                                              :type :model}
                           :model/Card card {:dataset_query
                                             (mt/mbql-query nil
                                               {:source-table (str "card__" (u/the-id model))
                                                :breakout [[:field user-id {:base-type :type/Integer}]]
                                                :aggregation [[:sum [:field total {:base-type :type/Float}]]]})
                                             ;; The FE sometimes used a field id instead of field by name - we need
                                             ;; to handle this
                                             :visualization_settings {:pivot_table.column_split {:rows    [user-id],
                                                                                                 :columns [],
                                                                                                 :values  ["sum"]},
                                                                      :table.cell_column "sum"}}]
              (with-cards-in-readable-collection! [model card]
                (is (=?
                     {:data {:cols [{:name user-id} {:name "pivot-grouping"} {:name "sum"}]}}
                     (mt/user-http-request :rasta :post 202 (format "card/pivot/%d/query" (u/the-id card)))))))))))))

(deftest ^:mb/driver-tests pivot-from-model-test-2
  (testing "Pivot options should match fields through models (#35319)"
    (mt/test-drivers #{:h2 :postgres}
      (let [user-id (mt/format-name "user_id")
            total   (mt/format-name "total")]
        (mt/dataset test-data
          (testing "visualization_settings references field by name"
            (mt/with-temp [:model/Card model {:dataset_query (mt/mbql-query orders)
                                              :type :model}
                           :model/Card card {:dataset_query
                                             (mt/mbql-query nil
                                               {:source-table (str "card__" (u/the-id model))
                                                :breakout [[:field user-id {:base-type :type/Integer}]]
                                                :aggregation [[:sum [:field total {:base-type :type/Float}]]]})
                                             :visualization_settings {:pivot_table.column_split {:rows    [user-id],
                                                                                                 :columns [],
                                                                                                 :values  ["sum"]},
                                                                      :table.cell_column "sum"}}]
              (with-cards-in-readable-collection! [model card]
                (is (=?
                     {:data {:cols [{:name user-id} {:name "pivot-grouping"} {:name "sum"}]}}
                     (mt/user-http-request :rasta :post 202 (format "card/pivot/%d/query" (u/the-id card)))))))))))))

(defn run-based-on-upload-test!
  "Runs tests for based-on-upload `request` is a function that takes a card and returns a map which may have {:based_on_upload <table-id>}]
  This function exists to deduplicate test logic for all API endpoints that must return `based_on_upload`,
  including GET /api/collection/:id/items and GET /api/card/:id"
  [request]
  (mt/test-drivers (mt/normal-drivers-with-feature :uploads)
    (mt/with-discard-model-updates! [:model/Database] ; to restore any existing metabase_database.uploads_enabled=true
      (mt/with-model-cleanup [:model/Collection]
        (let [{collection-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
          (mt/with-temp [:model/Database {db-id :id} {:engine driver/*driver* :dbms_version (:dbms_version (mt/db))}
                         :model/Database {other-db-id :id} {:engine driver/*driver* :dbms_version (:dbms_version (mt/db))}
                         :model/Table {table-id :id} {:db_id db-id, :is_upload true}]
            (database/update-databases! [{:id other-db-id :uploads_enabled true}])
            (let [card-defaults {:collection_id collection-id
                                 :type          :model
                                 :dataset_query {:type     :query
                                                 :database db-id
                                                 :query    {:source-table table-id}}}]
              (mt/with-temp [:model/Card {card-id :id :as card} card-defaults]
                (testing "\nCards based on uploads have based_on_upload=<table-id> if they meet all the criteria"
                  (is (= table-id (:based_on_upload (request card)))))
                (testing "If one of the criteria for appends is not met, based_on_upload should be nil."
                  (testing "\nIf the card is based on another card, which is based on the table, based_on_upload should be nil"
                    (mt/with-temp [:model/Card card' (assoc card-defaults
                                                            :dataset_query
                                                            {:type     :query
                                                             :database db-id
                                                             :query    {:source-table (str "card__" card-id)}})]
                      (is (nil? (:based_on_upload (request card'))))))
                  (testing "\nIf the card has a join in the query (even to itself), based_on_upload should be nil"
                    (mt/with-temp [:model/Card card' (assoc card-defaults
                                                            :dataset_query
                                                            {:type     :query
                                                             :database db-id
                                                             :query    {:source-table table-id
                                                                        :joins [{:fields       :all
                                                                                 :source-table table-id
                                                                                 :condition    [:= 1 2] ; field-ids don't matter
                                                                                 :alias        "SomeAlias"}]}})]
                      (is (nil? (:based_on_upload (request card'))))))
                  (testing "\nIf the table is not based on uploads, based_on_upload should be nil"
                    (t2/update! :model/Table :id table-id {:is_upload false})
                    (is (nil? (:based_on_upload (request card))))
                    (t2/update! :model/Table :id table-id {:is_upload true}))
                  (testing "\nIf the user doesn't have data perms for the database, based_on_upload should be nil"
                    (mt/with-temp-copy-of-db
                      (mt/with-no-data-perms-for-all-users!
                        (is (nil? (:based_on_upload (mt/user-http-request :rasta :get 200 (str "card/" card-id))))))))
                  (testing "\nIf the card is not a model, based_on_upload should be nil"
                    (mt/with-temp [:model/Card card' (assoc card-defaults :type :question)]
                      (is (nil? (:based_on_upload (request card'))))))
                  (testing "\nIf the card is a native query, based_on_upload should be nil"
                    (mt/with-temp [:model/Card card' (assoc card-defaults
                                                            :dataset_query (mt/native-query {:query "select 1"}))]
                      (is (nil? (:based_on_upload (request card'))))))
                  (testing "\nIf uploads are disabled on all databases, based_on_upload should be nil"
                    (t2/update! :model/Database :id other-db-id {:uploads_enabled false})
                    (is (nil? (:based_on_upload (request card))))))))))))))

(deftest based-on-upload-test
  (run-based-on-upload-test!
   (fn [card]
     (mt/user-http-request :crowberto :get 200 (str "card/" (:id card))))))

(deftest save-mbql5-card-test
  (testing "POST /api/card"
    (testing "Should be able to save a Card with an MBQL 5 query (#39024)"
      (mt/with-model-cleanup [:model/Card]
        (let [metadata-provider (mt/metadata-provider)
              venues            (lib.metadata/table metadata-provider (mt/id :venues))
              query             (lib/query metadata-provider venues)
              response          (mt/user-http-request :crowberto :post 200 "card"
                                                      {:name                   "MBQL 5 Card"
                                                       :dataset_query          (dissoc query :lib/metadata)
                                                       :display                :table
                                                       :visualization_settings {}})]
          (is (=? {:dataset_query {:lib/type     "mbql/query"
                                   :lib/metadata (symbol "nil #_\"key is not present.\"") ; should be removed in JSON serialization
                                   :database     (mt/id)
                                   :stages       [{:lib/type     "mbql.stage/mbql"
                                                   :source-table (mt/id :venues)}]}}
                  response)))))))

(deftest ^:parallel run-mbql5-card-query-test
  (testing "POST /api/card/:id/query"
    (testing "Should be able to run a query for a Card with an MBQL 5 query (#39024)"
      (let [metadata-provider (mt/metadata-provider)
            venues            (lib.metadata/table metadata-provider (mt/id :venues))
            query             (-> (lib/query metadata-provider venues)
                                  (lib/order-by (lib.metadata/field metadata-provider (mt/id :venues :id)))
                                  (lib/limit 2))]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query query}]
          (is (=? {:data {:rows [[1 "Red Medicine" 4 10.0646 -165.374 3]
                                 [2 "Stout Burgers & Beers" 11 34.0996 -118.329 2]]}}
                  (mt/user-http-request :crowberto :post 202 (format "card/%d/query" card-id)))))))))

(deftest ^:parallel validate-template-tags-test
  (testing "POST /api/card"
    (testing "Disallow saving a Card with native query Field filter template tags referencing a different Database (#14145)"
      (let [bird-counts-db-id (mt/dataset daily-bird-counts (mt/id))
            card-data         {:database_id            bird-counts-db-id
                               :dataset_query          {:database bird-counts-db-id
                                                        :type     :native
                                                        :native   {:query         "SELECT COUNT(*) FROM PRODUCTS WHERE {{FILTER}}"
                                                                   :template-tags {"FILTER" {:id           "_FILTER_"
                                                                                             :name         "FILTER"
                                                                                             :display-name "Filter"
                                                                                             :type         :dimension
                                                                                             :field-id     (mt/id :venues :name)
                                                                                             :widget-type  :string/=
                                                                                             :default      nil}}}}
                               :name                   "Bad Card"
                               :display                "table"
                               :visualization_settings {}}]
        (is (=? #"Invalid Field Filter: Field \d+ \"VENUES\"\.\"NAME\" belongs to Database \d+ \"test-data \(h2\)\", but the query is against Database \d+ \"daily-bird-counts \(h2\)\".*"
                (mt/user-http-request :crowberto :post 400 "card" card-data)))))))

(deftest ^:parallel format-export-middleware-test
  (testing "The `:format-rows` query processor middleware results in formatted/unformatted rows when set to true/false."
    (let [q             {:database (mt/id)
                         :type     :native
                         :native   {:query "SELECT 2000 AS number, '2024-03-26'::DATE AS date;"}}
          output-helper {:csv  (fn [output] (->> output u/strip-bom csv/read-csv))
                         :json (fn [[row]] [(map name (keys row)) (vals row)])}]
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query q
                                                :display       :table
                                                :visualization_settings
                                                {:column_settings
                                                 {"[\"name\",\"NUMBER\"]" {:column_title "Custom Title"}
                                                  "[\"name\",\"DATE\"]"   {:column_title "Custom Title 2"}}}}]
        (doseq [[export-format apply-formatting? expected] [[:csv true [["Custom Title" "Custom Title 2"]
                                                                        ["2,000" "March 26, 2024"]]]
                                                            [:csv false [["NUMBER" "DATE"]
                                                                         ["2000" "2024-03-26"]]]
                                                            [:json true [["Custom Title" "Custom Title 2"]
                                                                         ["2,000" "March 26, 2024"]]]
                                                            [:json false [["NUMBER" "DATE"]
                                                                          [2000 "2024-03-26"]]]]]
          (testing (format "export_format %s yields expected output for %s exports." apply-formatting? export-format)
            (is (= expected
                   (->> (mt/user-http-request
                         :crowberto :post 200
                         (format "card/%s/query/%s" card-id (name export-format))
                         {:format_rows apply-formatting?})
                        ((get output-helper export-format)))))))))))

(deftest ^:parallel can-restore
  (mt/with-temp [:model/Collection collection-a {:name "A"}
                 :model/Card {card-id :id} {:name "My Card"
                                            :collection_id (u/the-id collection-a)}]
    ;; trash the card
    (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:archived true})
    ;; trash the parent collection
    (mt/user-http-request :crowberto :put 200 (str "collection/" (u/the-id collection-a)) {:archived true})
    (is (false? (:can_restore (mt/user-http-request :crowberto :get 200 (str "card/" card-id)))))))

(deftest can-manage-db-test
  (mt/with-temp [:model/Card card {:type :model}]
    (mt/with-no-data-perms-for-all-users!
      (is (=? {:can_manage_db true}
              (mt/user-http-request :crowberto :get 200 (str "card/" (:id card)))))
      (is (=? {:can_manage_db false}
              (mt/user-http-request :rasta :get 200 (str "card/" (:id card))))))))

(deftest data-and-collection-query-permissions-test
  (mt/with-temp [:model/Collection collection  {}
                 :model/Card       card        {:dataset_query {:database (mt/id)
                                                                :type     :native
                                                                :native   {:query "SELECT id FROM venues ORDER BY id ASC LIMIT 2;"}}
                                                :database_id   (mt/id)
                                                :collection_id (u/the-id collection)}]
    (letfn [(process-query []
              (mt/user-http-request :rasta :post (format "card/%d/query" (u/the-id card))))
            (blocked? [response] (= "You don't have permissions to do that." response))]
      ;;    | Data perms | Collection perms | outcome
      ;;    ------------ | ---------------- | --------
      ;;    | no         | no               | blocked
      ;;    | yes        | no               | blocked
      ;;    | no         | yes              | blocked
      ;;    | yes        | yes              | OK

      (testing "Should NOT be able to run the parent Card with :blocked data-perms and no collection perms"
        (mt/with-no-data-perms-for-all-users!
          (mt/with-non-admin-groups-no-collection-perms collection
            (data-perms/set-table-permission! (perms-group/all-users) (mt/id :venues) :perms/view-data :blocked)
            (perms/revoke-collection-permissions! (perms-group/all-users) collection)
            (mt/with-test-user :rasta
              (is (not (mi/can-read? (t2/hydrate collection :can_read))))
              (is (not (mi/can-read? (t2/hydrate card :can_read)))))
            (is (blocked? (process-query))))))
      (testing "Should NOT be able to run the parent Card with valid data-perms and no collection perms"
        (mt/with-no-data-perms-for-all-users!
          (mt/with-non-admin-groups-no-collection-perms collection
            (data-perms/set-table-permission! (perms-group/all-users) (mt/id :venues) :perms/view-data :unrestricted)
            (perms/revoke-collection-permissions! (perms-group/all-users) collection)
            (mt/with-test-user :rasta
              (is (not (mi/can-read? (t2/hydrate collection :can_read))))
              (is (not (mi/can-read? (t2/hydrate card :can_read)))))
            (is (blocked? (process-query))))))
      (testing "should NOT be able to run native queries with :blocked data-perms on any table"
        (mt/with-no-data-perms-for-all-users!
          (mt/with-non-admin-groups-no-collection-perms collection
            (data-perms/set-table-permission! (perms-group/all-users) (mt/id :venues) :perms/view-data :blocked)
            (perms/grant-collection-read-permissions! (perms-group/all-users) collection)
            (mt/with-test-user :rasta
              (is (mi/can-read? (t2/hydrate collection :can_read)))
              (is (mi/can-read? (t2/hydrate card :can_read))))
            (is (process-query)))))
      ;; delete these in place so we can reset them below, you cannot set them twice in a row
      (perms/revoke-collection-permissions! (perms-group/all-users) collection)
      (testing "should NOT be able to run the parent Card when data-perms and valid collection perms"
        (mt/with-no-data-perms-for-all-users!
          (mt/with-non-admin-groups-no-collection-perms collection
            (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
            (perms/grant-collection-read-permissions! (perms-group/all-users) collection)
            (mt/with-test-user :rasta
              (is (mi/can-read? (t2/hydrate collection :can_read)))
              (is (mi/can-read? (t2/hydrate card :can_read))))
            (is (= [[1] [2]] (mt/rows (process-query))))))))))

(deftest blocked-database-permissions-card-query-test
  (testing "POST /api/card/:id/query should return an error when the user has blocked view-data permissions on the database (OSS)"
    (mt/with-premium-features #{}
      (mt/with-temp-copy-of-db
        (mt/with-no-data-perms-for-all-users!
          (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :blocked)
          (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :no)
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query venues {:limit 1})}]
            (is (malli= [:map
                         [:status [:= "failed"]]
                         [:error_type [:= "missing-required-permissions"]]]
                        (mt/user-http-request :rasta :post 403 (format "card/%d/query" card-id))))))))))

(defn- native-card-with-template-tags []
  {:dataset_query
   {:type     :native
    :native   {:query "SELECT COUNT(*) FROM people WHERE {{id}} AND {{name}} AND {{source}} /* AND {{user_id}} */"
               :template-tags
               {"id"      {:name         "id"
                           :display-name "Id"
                           :id           "_id_"
                           :type         :dimension
                           :field-id     (mt/id :people :id)
                           :widget-type  :id
                           :default      nil}
                "name"    {:name         "name"
                           :display-name "Name"
                           :id           "_name_"
                           :type         :dimension
                           :field-id     (mt/id :people :name)
                           :widget-type  :category
                           :default      nil}
                "source"  {:name         "source"
                           :display-name "Source"
                           :id           "_soure_"
                           :type         :dimension
                           :field-id     (mt/id :people :source)
                           :widget-type  :category
                           :default      nil}
                "user_id" {:name         "user_id"
                           :display-name "User"
                           :id           "_user_id_"
                           :type         :dimension
                           :field-id     (mt/id :orders :user_id)
                           :widget-type  :id
                           :default      nil}}}
    :database (mt/id)}
   :query_type :native
   :database_id (mt/id)})

(deftest ^:parallel query-metadata-test
  (mt/with-temp
    [:model/Card {card-id-1 :id} {:dataset_query (mt/mbql-query products)
                                  :database_id (mt/id)}]
    (testing "Simple card"
      (is (=?
           {:fields empty?
            :tables (sort-by :id [{:id (mt/id :products)}])
            :databases [{:id (mt/id) :engine string?}]}
           (-> (mt/user-http-request :crowberto :get 200 (str "card/" card-id-1 "/query_metadata"))
               (api.test-util/select-query-metadata-keys-for-debugging)))))))

(deftest ^:parallel query-metadata-test-2
  (mt/with-temp
    [:model/Card {card-id-2 :id} (native-card-with-template-tags)]
    (testing "Parameterized native query"
      (is (=?
           {:fields (sort-by :id
                             [{:id (mt/id :people :id)}
                              {:id (mt/id :orders :user_id)}
                              {:id (mt/id :people :source)}
                              {:id (mt/id :people :name)}])
            :tables empty?
            :cards [{:id card-id-2}]
            :databases [{:id (mt/id) :engine string?}]}
           (-> (mt/user-http-request :crowberto :get 200 (str "card/" card-id-2 "/query_metadata"))
               (api.test-util/select-query-metadata-keys-for-debugging)))))))

(deftest card-query-metadata-with-archived-and-deleted-source-card-test
  (testing "Don't throw an error if source card is deleted (#48461)"
    (mt/with-temp
      [:model/Card {card-id-1 :id} (mt/card-with-metadata {:dataset_query (mt/mbql-query products)})
       :model/Card {card-id-2 :id} {:dataset_query {:type     :query
                                                    :database (mt/id)
                                                    :query    {:source-table (str "card__" card-id-1)}}}]
      (letfn [(query-metadata [expected-status card-id]
                (-> (mt/user-http-request :crowberto :get expected-status (str "card/" card-id "/query_metadata"))
                    (api.test-util/select-query-metadata-keys-for-debugging)))]
        (api.test-util/before-and-after-deleted-card
         card-id-1
         #(testing "Before delete"
            (is (=?
                 {:fields empty?
                  :tables [{:id (mt/id :products)}]
                  :cards empty?
                  :databases [{:id (mt/id) :engine string?}]}
                 (query-metadata 200 card-id-1)))
            (is (=?
                 {:fields empty?
                  :tables [{:id (mt/id :products)}]
                  :cards [{:id card-id-1}]
                  :databases [{:id (mt/id) :engine string?}]}
                 (query-metadata 200 card-id-2))))
         #(testing "After delete"
            ;; card-id-1 is deleted, so it should return 404
            (is (= "Not found."
                   (query-metadata 404 card-id-1)))
            ;; card-id-2 still exists but its source is gone, so it should return empty metadata
            (is (=? {:fields empty?
                     :tables empty?
                     :cards empty?
                     :databases [{:id (mt/id) :engine string?}]}
                    (query-metadata 200 card-id-2)))))))))

(deftest card-query-metadata-no-tables-test
  (testing "Don't throw an error if users doesn't have access to any tables #44043"
    (mt/with-temp [:model/Card card {:dataset_query (mt/mbql-query venues {:limit 1})}]
      (mt/with-dynamic-fn-redefs [mi/can-read? (fn [instance]
                                                 (and (not (t2/instance-of? :model/Table instance))
                                                      (:can_read (meta instance))))]
        (is (map? (mt/user-http-request :crowberto :get 200 (format "card/%d/query_metadata" (:id card)))))))))

(deftest ^:mb/driver-tests pivot-tables-with-model-sources-show-row-totals
  (testing "Pivot Tables with a model source will return row totals (#46575)"
    (mt/test-drivers #{:h2 :postgres}
      (let [name-col       (mt/format-name "name")
            created-at-col (mt/format-name "created_at")
            category-col   (mt/format-name "category")
            total-col      (mt/format-name "total")]
        (mt/with-temp [:model/Card {model-id :id} {:type :model
                                                   :dataset_query
                                                   (mt/mbql-query orders
                                                     {:joins
                                                      [{:fields       :all
                                                        :strategy     :left-join
                                                        :alias        "People - User"
                                                        :condition
                                                        [:=
                                                         [:field (mt/id :orders :user_id) {:base-type :type/Integer}]
                                                         [:field (mt/id :people :id) {:base-type :type/BigInteger :join-alias "People - User"}]]
                                                        :source-table (mt/id :people)}]})}
                       :model/Card {pivot-id :id} {:display :pivot
                                                   :dataset_query
                                                   (mt/mbql-query nil
                                                     {:aggregation  [[:sum [:field total-col {:base-type :type/Float}]]]
                                                      :breakout
                                                      [[:field created-at-col {:base-type :type/DateTime, :temporal-unit :month}]
                                                       [:field name-col {:base-type :type/Text}]
                                                       [:field (mt/id :products :category) {:base-type    :type/Text
                                                                                            :source-field (mt/id :orders :product_id)}]]
                                                      :source-table (format "card__%s" model-id)})
                                                   :visualization_settings
                                                   {:pivot_table.column_split
                                                    {:rows    [name-col created-at-col]
                                                     :columns [category-col]
                                                     :values  ["sum"]}}}]
          ;; pivot row totals have a pivot-grouping of 1 (the second-last column in these results)
          ;; before fixing issue #46575, these rows would not be returned given the model + card setup.
          ;;
          ;; This particular query's primary sub-query aggregates to >10k rows on the joined model. The
          ;; multi-query path bumps `:max-results` to `pivot-limit` per sub-query and clears the cap; the
          ;; native `GROUPING SETS` path doesn't bump, so it hits the default aggregated cap and drops rows.
          ;; Raise the setting so both paths have room, keeping the parity check meaningful.
          (mt/with-temporary-setting-values [aggregated-query-row-limit 200000]
            (let [result (mt/user-http-request :rasta :post 202 (format "card/pivot/%d/query" pivot-id))
                  totals (filter (fn [row]
                                   (< 0 (second (reverse row))))
                                 (get-in result [:data :rows]))
                  ;; Postgres SUM(float) returns a slightly noisy double; round the aggregated value so the
                  ;; assertion is driver-agnostic.
                  row    (update (vec (first totals)) 4
                                 #(when % (double (/ (Math/round (* 100.0 (double %))) 100.0))))]
              (is (= [nil "Abbey Satterfield" "Doohickey" 1 347.91]
                     row)))))))))

(deftest dashboard-internal-card-creation
  (mt/with-temp [:model/Collection {coll-id :id} {}
                 :model/Collection {other-coll-id :id} {}
                 :model/Dashboard {dash-id :id} {:collection_id coll-id}
                 :model/DashboardTab {dt1-id :id} {:dashboard_id dash-id}
                 :model/DashboardTab {dt2-id :id} {:dashboard_id dash-id}]
    (testing "We can create a dashboard internal card"
      (let [card-id (:id (mt/user-http-request :crowberto :post 200 "card" (assoc (card-with-name-and-query)
                                                                                  :dashboard_id dash-id)))]
        (testing "We autoplace a dashboard card for the new question"
          (is (t2/exists? :model/DashboardCard :dashboard_id dash-id :card_id card-id)))))
    (testing "We can create a dashboard internal card on a particular tab"
      (let [card-on-1st-tab-id (:id (mt/user-http-request :crowberto :post 200 "card" (assoc (card-with-name-and-query)
                                                                                             :dashboard_id dash-id
                                                                                             :dashboard_tab_id dt1-id)))
            card-on-2nd-tab-id (:id (mt/user-http-request :crowberto :post 200 "card" (assoc (card-with-name-and-query)
                                                                                             :dashboard_id dash-id
                                                                                             :dashboard_tab_id dt2-id)))]
        (is (t2/exists? :model/DashboardCard :dashboard_id dash-id :card_id card-on-1st-tab-id :dashboard_tab_id dt1-id))
        (is (t2/exists? :model/DashboardCard :dashboard_id dash-id :card_id card-on-2nd-tab-id :dashboard_tab_id dt2-id))))
    (testing "We can't specify a tab ID without specifying a dashboard"
      (mt/user-http-request :crowberto :post 400 "card" (assoc (card-with-name-and-query)
                                                               :dashboard_tab_id dt1-id)))
    (testing "We can't create a dashboard internal card with a collection_id different that its dashboard's"
      (mt/user-http-request :crowberto :post 400 "card" (assoc (card-with-name-and-query)
                                                               :dashboard_id dash-id
                                                               :collection_id other-coll-id)))
    (testing "... including `null` (the root collection id)"
      (mt/user-http-request :crowberto :post 400 "card" (assoc (card-with-name-and-query)
                                                               :dashboard_id dash-id
                                                               :collection_id nil)))
    (testing "We can't create a dashboard internal card with a non-question `type`"
      (mt/user-http-request :crowberto :post 400 "card" (assoc (card-with-name-and-query)
                                                               :dashboard_id dash-id
                                                               :type "model")))
    (testing "We can't create a dashboard internal card with a non-null :collection_position"
      (mt/user-http-request :crowberto :post 400 "card" (assoc (card-with-name-and-query)
                                                               :dashboard_id dash-id
                                                               :collection_position 5)))
    (testing "An explicit :size overrides the display-type default when autoplacing"
      (let [card-id (:id (mt/user-http-request :crowberto :post 200 "card"
                                               (assoc (card-with-name-and-query)
                                                      :dashboard_id dash-id
                                                      :size {:size_x 8 :size_y 5})))
            dashcard (t2/select-one :model/DashboardCard :dashboard_id dash-id :card_id card-id)]
        (is (= 8 (:size_x dashcard)))
        (is (= 5 (:size_y dashcard)))))
    (testing ":size is not persisted on the Card itself"
      (let [card (mt/user-http-request :crowberto :post 200 "card"
                                       (assoc (card-with-name-and-query)
                                              :dashboard_id dash-id
                                              :size {:size_x 3 :size_y 3}))]
        (is (not (contains? card :size)))))))

(deftest dashboard-internal-card-updates
  (mt/with-temp [:model/Collection {coll-id :id} {}
                 :model/Collection {other-coll-id :id} {}
                 :model/Dashboard {dash-id :id} {:collection_id coll-id}
                 :model/Dashboard {other-dash-id :id} {}
                 :model/Card {card-id :id} {:dashboard_id dash-id}
                 :model/Card {other-card-id :id} {}]
    (testing "We can update with `archived=true` or `archived=false`"
      (is (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:archived true}))
      (is (t2/select-one-fn :archived :model/Card :id card-id))
      (is (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:archived false}))
      (is (not (t2/select-one-fn :archived :model/Card :id card-id))))
    (testing "we can update the name"
      (is (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:name "foo"}))
      (is (= "foo" (t2/select-one-fn :name :model/Card :id card-id))))
    (testing "We can update with `dashboard_id` for a normal card."
      (is (mt/user-http-request :crowberto :put 200 (str "card/" other-card-id) {:dashboard_id dash-id}))
      (is (= dash-id (t2/select-one-fn :dashboard_id :model/Card :id other-card-id))))
    (testing "We can update a DQ with a `dashboard_id`"
      (is (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:dashboard_id other-dash-id}))
      (is (nil? (t2/select-one-fn :collection_id :model/Card :id card-id))))
    (testing "We can't update the `collection_id`"
      (is (mt/user-http-request :crowberto :put 400 (str "card/" card-id) {:collection_id other-coll-id})))
    (testing "We can't set the `type`"
      (is (mt/user-http-request :crowberto :put 400 (str "card/" card-id) {:type "model"})))))

(deftest full-card-put-on-dashboard-internal-card-used-on-other-dashboards-test
  ;; #82237
  (mt/with-temp [:model/Collection    {coll-id :id}       {}
                 :model/Dashboard     {home-dash-id :id}  {:collection_id coll-id}
                 :model/Dashboard     {other-dash-id :id} {}
                 :model/Card          {card-id :id}       {:dashboard_id  home-dash-id
                                                           :collection_id coll-id
                                                           :dataset_query (mt/mbql-query venues)}
                 :model/DashboardCard _                   {:card_id card-id :dashboard_id other-dash-id}]
    (let [card (t2/select-one :model/Card :id card-id)]
      (testing "the whole writable card, current dashboard_id included, is accepted the way the FE sends it"
        (is (=? {:name "edited" :dashboard_id home-dash-id}
                (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                                      {:name                   "edited"
                                       :cache_ttl              nil
                                       :type                   "question"
                                       :dataset_query          (:dataset_query card)
                                       :display                "table"
                                       :description            nil
                                       :visualization_settings {}
                                       :parameters             []
                                       :parameter_mappings     []
                                       :archived               false
                                       :enable_embedding       false
                                       :embedding_params       nil
                                       :collection_id          coll-id
                                       :dashboard_id           home-dash-id
                                       :collection_position    nil
                                       :result_metadata        (:result_metadata card)}))))
      (testing "the other dashboard still has its dashcard"
        (is (t2/exists? :model/DashboardCard :card_id card-id :dashboard_id other-dash-id))))))

(deftest dashboard-questions-get-autoplaced-on-unarchive-or-placement
  (mt/with-temp [:model/Collection {coll-id :id} {}
                 :model/Dashboard {dash-id :id} {:collection_id coll-id}
                 :model/Card {card-id :id} {}]
    (let [dashcard-exists? #(t2/exists? :model/DashboardCard :dashboard_id dash-id :card_id card-id)]
      ;; move it to the dashboard - now it has a dashcard (autoplacement)
      (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:dashboard_id dash-id})
      (is (dashcard-exists?))
      ;; archive it and remove it from the dashboard
      (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:archived true})
      (t2/delete! :model/DashboardCard :card_id card-id :dashboard_id dash-id)
      ;; unarchive it, it gets autoplaced
      (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:archived false})
      (is (dashcard-exists?))))
  (testing "it works when the dashboard has an empty tab"
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Dashboard {dash-id :id} {:collection_id coll-id}
                   :model/DashboardTab {dt-id :id} {:dashboard_id dash-id}
                   :model/Card {card-id :id} {}]
      (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:dashboard_id dash-id})
      (is (t2/exists? :model/DashboardCard :dashboard_id dash-id :dashboard_tab_id dt-id :card_id card-id))
      (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:archived true})
      (t2/delete! :model/DashboardCard :card_id card-id :dashboard_id dash-id)
      (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:archived false})
      (is (t2/exists? :model/DashboardCard :dashboard_id dash-id :dashboard_tab_id dt-id :card_id card-id))))
  (testing "even when the card was on a tab before, it gets autoplaced to the first tab"
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Dashboard {dash-id :id} {:collection_id coll-id}
                   :model/DashboardTab {first-tab-id :id} {:dashboard_id dash-id}
                   :model/DashboardTab {dt-id :id} {:dashboard_id dash-id}
                   :model/Card {card-id :id} {}
                   :model/DashboardCard _ {:dashboard_id dash-id :dashboard_tab_id dt-id :card_id card-id}]
      (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:dashboard_id dash-id})
      (is (t2/exists? :model/DashboardCard :dashboard_id dash-id :dashboard_tab_id dt-id :card_id card-id))
      (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:archived true})
      (t2/delete! :model/DashboardCard :card_id card-id :dashboard_id dash-id)
      (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:archived false})
      (is (t2/exists? :model/DashboardCard :dashboard_id dash-id :dashboard_tab_id first-tab-id :card_id card-id)))))

(deftest move-question-to-collection-test
  (testing "We can move a dashboard question to a collection"
    (mt/with-model-cleanup [:model/Collection]
      (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id coll-id}
                       :model/Card {card-id :id} {:dashboard_id dash-id}
                       :model/DashboardCard _ {:dashboard_id dash-id
                                               :card_id      card-id}]
          (is (=? {:collection_id coll-id
                   :dashboard_id  nil}
                  (mt/user-http-request :rasta :put 200 (str "card/" card-id) {:collection_id coll-id
                                                                               :dashboard_id  nil})))
          (is (= coll-id (t2/select-one-fn :collection_id :model/Card :id card-id)))
          (is (t2/exists? :model/DashboardCard :dashboard_id dash-id :card_id card-id)))))))

(deftest move-question-to-dashboard-can-choose-tab-test
  (testing "We can move a question to a dashboard, choosing a particular tab"
    (mt/with-model-cleanup [:model/Collection]
      (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id coll-id}
                       :model/DashboardTab {dt1-id :id} {:dashboard_id dash-id}
                       :model/DashboardTab {dt2-id :id} {:dashboard_id dash-id}
                       :model/Card {card-1-id :id} {:collection_id coll-id}
                       :model/Card {card-2-id :id} {:collection_id coll-id}]
          (mt/user-http-request :rasta :put 200 (str "card/" card-1-id) {:dashboard_id dash-id
                                                                         :dashboard_tab_id dt1-id})
          (mt/user-http-request :rasta :put 200 (str "card/" card-2-id) {:dashboard_id dash-id
                                                                         :dashboard_tab_id dt2-id})
          (is (t2/exists? :model/DashboardCard :dashboard_id dash-id :card_id card-1-id :dashboard_tab_id dt1-id))
          (is (t2/exists? :model/DashboardCard :dashboard_id dash-id :card_id card-2-id :dashboard_tab_id dt2-id)))))))

(deftest moving-archived-question-to-dashboard-can-specify-tab-test
  (testing "We can unarchive a question and move it to a specific dashboard tab"
    (mt/with-model-cleanup [:model/Collection]
      (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id coll-id}
                       :model/DashboardTab {dt1-id :id} {:dashboard_id dash-id}
                       :model/DashboardTab {dt2-id :id} {:dashboard_id dash-id}
                       :model/Card {card-1-id :id} {:collection_id coll-id :archived true}
                       :model/Card {card-2-id :id} {:collection_id coll-id :archived true}]
          (mt/user-http-request :rasta :put 200 (str "card/" card-1-id)
                                {:dashboard_id dash-id
                                 :dashboard_tab_id dt1-id})
          (mt/user-http-request :rasta :put 200 (str "card/" card-2-id)
                                {:dashboard_id dash-id
                                 :dashboard_tab_id dt2-id})
          (is (false? (:archived (t2/select-one :model/Card :id card-1-id))))
          (is (false? (:archived (t2/select-one :model/Card :id card-2-id))))
          (is (t2/exists? :model/DashboardCard :dashboard_id dash-id :card_id card-1-id :dashboard_tab_id dt1-id))
          (is (t2/exists? :model/DashboardCard :dashboard_id dash-id :card_id card-2-id :dashboard_tab_id dt2-id)))))))

(deftest moving-archived-dqs-can-specify-tab-test
  (testing "We can specify a dashboard_tab_id when unarchiving a question that's already a DQ"
    (mt/with-model-cleanup [:model/Collection]
      (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id coll-id}
                       :model/DashboardTab {dt1-id :id} {:dashboard_id dash-id}
                       :model/DashboardTab {dt2-id :id} {:dashboard_id dash-id}
                       :model/Card {card-1-id :id} {:collection_id coll-id
                                                    :archived true
                                                    :dashboard_id dash-id}
                       :model/Card {card-2-id :id} {:collection_id coll-id
                                                    :archived true
                                                    :dashboard_id dash-id}]
          ;; Unarchive DQs and specify their tabs
          (mt/user-http-request :rasta :put 200 (str "card/" card-1-id)
                                {:dashboard_tab_id dt1-id
                                 :archived false})
          (mt/user-http-request :rasta :put 200 (str "card/" card-2-id)
                                {:dashboard_tab_id dt2-id
                                 :archived false})
          ;; Verify cards are unarchived and associated with correct tabs
          (is (false? (:archived (t2/select-one :model/Card :id card-1-id))))
          (is (false? (:archived (t2/select-one :model/Card :id card-2-id))))
          (is (t2/exists? :model/DashboardCard :dashboard_id dash-id :card_id card-1-id :dashboard_tab_id dt1-id))
          (is (t2/exists? :model/DashboardCard :dashboard_id dash-id :card_id card-2-id :dashboard_tab_id dt2-id)))))))

(deftest move-question-to-collection-remove-reference-test
  (testing "We can move a dashboard question to a collection and remove the old reference to it"
    (mt/with-model-cleanup [:model/Collection]
      (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id coll-id}
                       :model/Card {card-id :id} {:dashboard_id dash-id}
                       :model/DashboardCard _ {:dashboard_id dash-id
                                               :card_id      card-id}]
          (is (=? {:collection_id coll-id
                   :dashboard_id  nil}
                  (mt/user-http-request :rasta :put 200 (str "card/" card-id "?delete_old_dashcards=true")
                                        {:collection_id coll-id
                                         :dashboard_id  nil})))
          (is (= coll-id (t2/select-one-fn :collection_id :model/Card :id card-id)))
          (is (not (t2/exists? :model/DashboardCard :dashboard_id dash-id :card_id card-id))))))))

(deftest move-question-to-existing-dashboard-test
  (testing "We can move a question from a collection to a dashboard it is already in"
    (mt/with-model-cleanup [:model/Collection]
      (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id coll-id}
                       :model/Card {card-id :id} {}
                       :model/DashboardCard _ {:dashboard_id dash-id
                                               :card_id      card-id}]
          (is (=? {:collection_id coll-id
                   :dashboard_id  dash-id}
                  (mt/user-http-request :rasta :put 200 (str "card/" card-id) {:dashboard_id dash-id}))))))))

(deftest move-question-to-new-dashboard-test
  (testing "We can move a question from a collection to a dashboard it is NOT already in"
    (mt/with-model-cleanup [:model/Collection]
      (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id coll-id}
                       :model/DashboardCard _ {:dashboard_id dash-id}
                       :model/Card {card-id :id} {}]
          (is (=? {:collection_id coll-id
                   :dashboard_id  dash-id}
                  (mt/user-http-request :rasta :put 200 (str "card/" card-id) {:dashboard_id dash-id})))
          (is (=? {:dashboard_id dash-id :card_id card-id}
                  (t2/select-one :model/DashboardCard :dashboard_id dash-id :card_id card-id))))))))

(deftest move-question-to-dashboard-with-tabs
  (testing "We can move a question from a collection to a dashboard with tabs"
    (mt/with-model-cleanup [:model/Collection]
      (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id coll-id}
                       :model/DashboardTab {dash-tab-id :id} {:dashboard_id dash-id}
                       :model/DashboardCard _ {:dashboard_id dash-id :dashboard_tab_id dash-tab-id}
                       :model/Card {card-id :id} {}]
          (is (=? {:collection_id coll-id
                   :dashboard_id  dash-id}
                  (mt/user-http-request :rasta :put 200 (str "card/" card-id) {:dashboard_id dash-id})))
          (is (=? {:dashboard_id dash-id :card_id card-id :dashboard_tab_id dash-tab-id}
                  (t2/select-one :model/DashboardCard :dashboard_id dash-id :card_id card-id))))))))

(deftest move-question-between-dashboards-test
  (testing "We can move a question from one dashboard to another"
    (mt/with-model-cleanup [:model/Collection]
      (let [{source-coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))
            {dest-coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Dashboard {source-dash-id :id} {:collection_id source-coll-id}
                       :model/Dashboard {dest-dash-id :id} {:collection_id dest-coll-id}
                       :model/Card {card-id :id} {:dashboard_id source-dash-id}
                       :model/DashboardCard _ {:dashboard_id source-dash-id :card_id card-id}]
          (is (=? {:collection_id dest-coll-id
                   :dashboard_id  dest-dash-id}
                  (mt/user-http-request :rasta :put 200 (str "card/" card-id) {:dashboard_id dest-dash-id})))
          (testing "old dashcards are deleted, a new one is created"
            (is (=? #{dest-dash-id}
                    (set (map :dashboard_id (t2/select :model/DashboardCard :card_id card-id)))))))))))

(deftest cant-move-question-to-dashboard-if-in-another-test
  (testing "We can't move a question from a collection to a dashboard if it's in another dashboard"
    (mt/with-model-cleanup [:model/Collection]
      (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id coll-id}
                       :model/Dashboard {other-dash-id :id} {}
                       :model/Card {card-id :id} {}
                       :model/DashboardCard _ {:dashboard_id other-dash-id
                                               :card_id      card-id}]
          (mt/user-http-request :rasta :put 400 (str "card/" card-id) {:dashboard_id dash-id}))))))

(deftest can-move-with-delete-old-dashcards-test
  (testing "... unless we pass `delete_old_dashcards=true`"
    (mt/with-model-cleanup [:model/Collection]
      (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id coll-id}
                       :model/Dashboard {other-dash-id :id} {}
                       :model/Card {card-id :id} {}
                       :model/DashboardCard _ {:dashboard_id other-dash-id
                                               :card_id      card-id}]
          (mt/user-http-request :rasta :put 200 (str "card/" card-id "?delete_old_dashcards=true") {:dashboard_id dash-id})
          (is (= #{dash-id} (t2/select-fn-set :dashboard_id :model/DashboardCard :card_id card-id))))))))

(deftest cant-move-question-if-in-dashboard-as-series-test
  (testing "We can't move a question from a collection to a dashboard if it's in another dashboard AS A SERIES"
    (mt/with-model-cleanup [:model/Collection]
      (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id coll-id}
                       :model/Dashboard {other-dash-id :id} {}
                       :model/Card {card-id :id} {}
                       :model/DashboardCard {dc-id :id} {:dashboard_id other-dash-id}
                       :model/DashboardCardSeries _ {:dashboardcard_id dc-id :card_id card-id}]
          (mt/user-http-request :rasta :put 400 (str "card/" card-id) {:dashboard_id dash-id})
          (testing "... again, unless we pass `delete_old_dashcards=true`"
            (mt/user-http-request :rasta :put 200 (str "card/" card-id "?delete_old_dashcards=true") {:dashboard_id dash-id})))))))

(deftest move-fails-without-permissions-test
  (testing "And, if we don't have permissions on the other dashboard, it fails even when we pass `delete_old_dashcards`"
    (mt/test-helpers-set-global-values!
      (mt/with-temp [:model/Collection {forbidden-coll-id :id} {}
                     :model/Collection {_coll-id :id} {}
                     :model/Dashboard {other-dash-id :id} {:collection_id forbidden-coll-id}
                     :model/Dashboard {dash-id :id} {}
                     :model/Card {card-id :id} {}
                     :model/DashboardCard _ {:dashboard_id other-dash-id :card_id card-id}]
        (perms/revoke-collection-permissions! (perms-group/all-users) forbidden-coll-id)
        (testing "We get a 403 back, because we don't have permissions"
          (is (= "You don't have permissions to do that."
                 ;; regardless of the `delete_old_dashcards` value, same response
                 (mt/user-http-request :rasta :put 403 (str "card/" card-id "?delete_old_dashcards=true") {:dashboard_id dash-id})
                 (mt/user-http-request :rasta :put 403 (str "card/" card-id) {:dashboard_id dash-id}))))
        (testing "The card is still in the old dashboard and not the new one"
          (is (= #{other-dash-id} (t2/select-fn-set :dashboard_id :model/DashboardCard :card_id card-id))))))))

(deftest move-fails-without-permissions-series-test
  (testing "The above includes when a card is 'in' a dashboard in a series"
    (mt/test-helpers-set-global-values!
      (mt/with-temp [:model/Collection {forbidden-coll-id :id} {}
                     :model/Collection {_coll-id :id} {}
                     :model/Dashboard {other-dash-id :id other-dash-name :name} {:collection_id forbidden-coll-id}
                     :model/Dashboard {dash-id :id} {}
                     :model/Card {card-id :id} {}
                     :model/DashboardCard {dc-id :id} {:dashboard_id other-dash-id}
                     :model/DashboardCardSeries _ {:dashboardcard_id dc-id :card_id card-id}]
        (perms/revoke-collection-permissions! (perms-group/all-users) forbidden-coll-id)
        (testing "We get a 403 back, because we don't have permissions"
          (is (= "You don't have permissions to do that."
                 ;; regardless of the `delete_old_dashcards` value, same response
                 (mt/user-http-request :rasta :put 403 (str "card/" card-id "?delete_old_dashcards=true") {:dashboard_id dash-id})
                 (mt/user-http-request :rasta :put 403 (str "card/" card-id) {:dashboard_id dash-id}))))
        (testing "The card is still in the old dashboard and not the new one"
          (is (= [{:name other-dash-name
                   :collection_id forbidden-coll-id
                   :id other-dash-id
                   :description nil
                   :archived false
                   :enable_embedding false}]
                 (:in_dashboards (t2/hydrate (t2/select-one :model/Card :id card-id) :in_dashboards))))
          (is (nil? (t2/select-fn-set :dashboard_id :model/DashboardCard :card_id card-id))))))))

(deftest moving-archived-card-test
  (testing "Moving an archived card to a Dashboard unarchives and autoplaces it"
    (mt/with-temp [:model/Dashboard {dash-id :id} {}
                   :model/Card {card-id :id} {:archived true}]
      ;; move it to a dashboard
      (mt/user-http-request :rasta :put 200 (str "card/" card-id) {:dashboard_id dash-id})
      (testing "we actually did the change (i.e. it's a DQ now)"
        (is (= dash-id (:dashboard_id (t2/select-one :model/Card :id card-id)))))
      (testing "it got unarchived"
        (is (not (:archived (t2/select-one :model/Card :id card-id)))))
      (testing "it got autoplaced"
        (is (= dash-id (t2/select-one-fn :dashboard_id [:model/DashboardCard :dashboard_id] :card_id card-id)))))))

(deftest cant-archive-and-move-test
  (testing "You can't mark a card as archived *and* move it to a dashboard"
    (mt/with-temp [:model/Dashboard {dash-id :id} {}
                   :model/Card {card-id :id} {}]
      (mt/user-http-request :rasta :put 400 (str "card/" card-id) {:dashboard_id dash-id :archived true}))))

(deftest ^:parallel we-can-get-a-list-of-dashboards-a-card-appears-in
  (testing "a card in one dashboard"
    (mt/with-temp [:model/Dashboard {dash-id :id} {:name "My Dashboard"}
                   :model/Card {card-id :id} {}
                   :model/DashboardCard _ {:dashboard_id dash-id :card_id card-id}]
      (is (= [{:id dash-id
               :name "My Dashboard"
               :enable_embedding false}]
             (mt/user-http-request :rasta :get 200 (str "card/" card-id "/dashboards")))))))

(deftest ^:parallel we-can-get-a-list-of-dashboards-a-card-appears-in-2
  (testing "card in no dashboards"
    (mt/with-temp [:model/Card {card-id :id} {}]
      (is (= []
             (mt/user-http-request :rasta :get 200 (str "card/" card-id "/dashboards")))))))

(deftest ^:parallel we-can-get-a-list-of-dashboards-a-card-appears-in-3
  (testing "card in multiple dashboards"
    (mt/with-temp [:model/Dashboard {dash-id1 :id} {:name "Dashboard One"}
                   :model/Dashboard {dash-id2 :id} {:name "Dashboard Two"}
                   :model/Card {card-id :id} {}
                   :model/DashboardCard _ {:dashboard_id dash-id1 :card_id card-id}
                   :model/DashboardCard _ {:dashboard_id dash-id2 :card_id card-id}]
      (is (= [{:id dash-id1 :name "Dashboard One" :enable_embedding false}
              {:id dash-id2 :name "Dashboard Two" :enable_embedding false}]
             (mt/user-http-request :rasta :get 200 (str "card/" card-id "/dashboards")))))))

(deftest ^:parallel we-can-get-a-list-of-dashboards-a-card-appears-in-4
  (testing "card in the same dashboard twice"
    (mt/with-temp [:model/Dashboard {dash-id :id} {:name "My Dashboard"}
                   :model/Card {card-id :id} {}
                   :model/DashboardCard _ {:dashboard_id dash-id :card_id card-id}
                   :model/DashboardCard _ {:dashboard_id dash-id :card_id card-id}]
      (is (= [{:id dash-id :name "My Dashboard" :enable_embedding false}]
             (mt/user-http-request :rasta :get 200 (str "card/" card-id "/dashboards")))))))

(deftest ^:parallel we-can-get-a-list-of-dashboards-a-card-appears-in-5
  (testing "If it's in the dashboard in a series, it's counted as 'in' the dashboard"
    (mt/with-temp [:model/Dashboard {dash-id :id} {:name "My Dashboard"}
                   :model/Card {card-id :id} {}
                   :model/DashboardCard {dc-id :id} {:dashboard_id dash-id}
                   :model/DashboardCardSeries _ {:dashboardcard_id dc-id :card_id card-id}]
      (is (= [{:id dash-id :name "My Dashboard" :enable_embedding false}]
             (mt/user-http-request :rasta :get 200 (str "card/" card-id "/dashboards")))))))

(deftest ^:parallel we-can-get-a-list-of-dashboards-a-card-appears-in-6
  (testing "nonexistent card"
    (mt/user-http-request :rasta :get 404 "card/invalid-id/dashboards")))

(deftest ^:parallel we-can-get-a-list-of-dashboards-a-card-appears-in-includes-enable_embedding
  (testing "Response exposes enable_embedding so the frontend can warn before converting embedded questions to SQL"
    (mt/with-temp [:model/Dashboard {embedded-dash-id :id} {:name "Embedded Dashboard"
                                                            :enable_embedding true}
                   :model/Dashboard {plain-dash-id :id} {:name "Plain Dashboard"}
                   :model/Card {card-id :id} {}
                   :model/DashboardCard _ {:dashboard_id embedded-dash-id :card_id card-id}
                   :model/DashboardCard _ {:dashboard_id plain-dash-id :card_id card-id}]
      (is (= [{:id embedded-dash-id :name "Embedded Dashboard" :enable_embedding true}
              {:id plain-dash-id :name "Plain Dashboard" :enable_embedding false}]
             (mt/user-http-request :rasta :get 200 (str "card/" card-id "/dashboards")))))))

(deftest we-can-get-a-list-of-dashboards-a-card-appears-in-7
  (testing "Don't have permissions on all the dashboards involved"
    (mt/with-temp [:model/Collection {allowed-coll-id :id} {:name "The allowed collection"}
                   :model/Collection {forbidden-coll-id :id} {:name "The forbidden collection"}
                   :model/Dashboard {allowed-dash-id :id} {:name "The allowed dashboard" :collection_id allowed-coll-id}
                   :model/Dashboard {forbidden-dash-id :id} {:name "The forbidden dashboard" :collection_id forbidden-coll-id}
                   :model/Card {card-id :id} {}
                   :model/DashboardCard _ {:card_id card-id :dashboard_id allowed-dash-id}
                   :model/DashboardCard _ {:card_id card-id :dashboard_id forbidden-dash-id}]
      (perms/revoke-collection-permissions! (perms-group/all-users) forbidden-coll-id)
      (is (= "You don't have permissions to do that." (mt/user-http-request :rasta :get 403 (str "card/" card-id "/dashboards")))))))

(deftest dashboard-questions-have-hydrated-dashboard-details
  (mt/with-temp [:model/Dashboard {dash-id :id} {:name "My Dashboard"}
                 :model/Card {card-id :id} {:dashboard_id dash-id}
                 :model/ModerationReview {mr-id :id} {:moderated_item_id   dash-id
                                                      :moderated_item_type "dashboard"
                                                      :moderator_id        (mt/user->id :rasta)
                                                      :most_recent         true
                                                      :status              "verified"
                                                      :text                "lookin' good"}]
    (is (= {:name "My Dashboard"
            :id dash-id
            :moderation_status "verified"}
           (-> (mt/user-http-request :rasta :get 200 (str "card/" card-id))
               :dashboard)))
    (t2/delete! :model/ModerationReview :id mr-id)
    (is (= {:name "My Dashboard"
            :id dash-id
            :moderation_status nil}
           (-> (mt/user-http-request :rasta :get 200 (str "card/" card-id))
               :dashboard)))))

(deftest dashboard-questions-can-be-created-without-specifying-a-collection-id
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Dashboard {dash-id :id} {:name "My Dashboard"
                                                   :collection_id coll-id}]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
      (testing "Specifying only `collection_id` works"
        (mt/user-http-request :rasta :post 200 "card/"
                              (assoc (card-with-name-and-query)
                                     :collection_id coll-id)))
      (testing "Specifying only `dashboard_id` works"
        (mt/user-http-request :rasta :post 200 "card/"
                              (assoc (card-with-name-and-query)
                                     :dashboard_id dash-id)))
      (testing "Specifying both works"
        (mt/user-http-request :rasta :post 200 "card/"
                              (assoc (card-with-name-and-query)
                                     :collection_id coll-id
                                     :dashboard_id dash-id)))
      (testing "Specifying both fails if they're different"
        (is (= (tru "Mismatch detected between Dashboard''s `collection_id` ({0}) and `collection_id` ({1})"
                    coll-id
                    nil)
               (mt/user-http-request :rasta :post 400 "card/"
                                     (assoc (card-with-name-and-query)
                                            :collection_id nil
                                            :dashboard_id dash-id))))))))

(deftest cannot-move-question-to-dashboard-without-permissions
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection {coll-id-1 :id} {}
                   :model/Collection {coll-id-2 :id} {}
                   :model/Dashboard {dash-id :id} {:collection_id coll-id-2}
                   :model/Card {card-id :id} {:collection_id coll-id-1}]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id-1)
      (testing "with read-only permissions on the destination collection"
        (perms/revoke-collection-permissions! (perms-group/all-users) coll-id-2)
        (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id-2)
        (testing "just to be sure, we can't directly move it to the read-only collection"
          (mt/user-http-request :rasta :put 403 (str "card/" card-id) {:collection_id coll-id-2}))
        (testing "we can't move it to the dashboard in the read-only collection"
          (mt/user-http-request :rasta :put 403 (str "card/" card-id) {:dashboard_id dash-id})
          (is (not= dash-id (t2/select-one-fn :dashboard_id :model/Card :id card-id)))))
      (testing "with no permissions on the destination collection"
        (perms/revoke-collection-permissions! (perms-group/all-users) coll-id-2)
        (testing "just to be sure, we can't directly move it to the no-perms collection"
          (mt/user-http-request :rasta :put 403 (str "card/" card-id) {:collection_id coll-id-2}))
        (testing "we can't move it to the dashboard in the no-perms collection"
          (mt/user-http-request :rasta :put 403 (str "card/" card-id) {:dashboard_id dash-id})
          (is (not= dash-id (t2/select-one-fn :dashboard_id :model/Card :id card-id))))))
    (testing "the root collection works the same way"
      (mt/with-temp [:model/Collection {coll-id :id} {}
                     :model/Dashboard {dash-id :id} {:collection_id nil}
                     :model/Card {card-id :id} {:collection_id coll-id}]
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
        (testing "can't move to the root collection"
          (mt/user-http-request :rasta :put 403 (str "card/" card-id) {:dashboard_id dash-id}))))))

(deftest ^:parallel cannot-join-question-with-itself
  (testing "Cannot join card with itself."
    (let [mp (mt/metadata-provider)
          query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                    (lib/aggregate (lib/count))
                    (as-> $q (lib/breakout $q (m/find-first (comp #{"Created At"} :display-name)
                                                            (lib/breakoutable-columns $q)))))]
      (doseq [card-type-a [:question :metric :model]]
        (mt/with-temp [:model/Card {:keys [id]} {:dataset_query query :type card-type-a}]
          (let [card (lib.metadata/card mp id)
                query-with-self-join (lib/join query
                                               (lib/join-clause card
                                                                [(lib/=
                                                                  (lib.metadata/field mp (mt/id :orders :id))
                                                                  1)]))]
            (doseq [card-type-b [:question :metric :model]]
              (is (= "Cannot save card with cycles."
                     (mt/user-http-request :crowberto :put 400 (str "card/" id)
                                           {:dataset_query query-with-self-join
                                            :type          card-type-b}))))))))))

(deftest ^:parallel cannot-use-self-as-source
  (testing "Cannot use self as source for card."
    (let [mp (mt/metadata-provider)
          query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
      (doseq [card-type-a [:question :model]]
        (mt/with-temp [:model/Card {:keys [id]} {:dataset_query query :type card-type-a}]
          (let [query-with-self-source (lib/with-different-table query (str "card__" id))]
            (doseq [card-type-b [:question :model]]
              (is (= "Cannot save card with cycles."
                     (mt/user-http-request :crowberto :put 400 (str "card/" id)
                                           {:dataset_query query-with-self-source
                                            :type          card-type-b}))))))))))

(deftest ^:parallel cannot-save-metric-with-formula-cycle
  (testing "Cannot aggregate a metric with itself."
    (let [mp (mt/metadata-provider)
          query-a (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                      (lib/aggregate (lib/count))
                      (as-> $q (lib/breakout $q (m/find-first (comp #{"Created At"} :display-name)
                                                              (lib/breakoutable-columns $q)))))]
      (mt/with-temp [:model/Card {id-a :id} {:dataset_query query-a :type :metric}]
        (let [query-b (lib/aggregate query-a (lib.metadata/metric mp id-a))]
          (mt/with-temp [:model/Card {id-b :id} {:dataset_query query-b :type :metric}]
            (let [query-with-cycle (lib/aggregate query-a (lib.metadata/metric mp id-b))]
              (is (= "Card of type metric is invalid, cannot be saved."
                     (mt/user-http-request :crowberto :put 400 (str "card/" id-a)
                                           {:dataset_query query-with-cycle
                                            :type          :metric}))))))))))

(deftest ^:parallel cannot-join-question-with-other-question-joining-original
  (testing "Cannot join in a chain of cards to make cycle."
    (let [mp      (mt/metadata-provider)
          query-a (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                      (lib/aggregate (lib/count))
                      (as-> $q (lib/breakout $q (m/find-first (comp #{"Created At"} :display-name)
                                                              (lib/breakoutable-columns $q)))))]
      (doseq [card-type-a [:question :metric :model]]
        (mt/with-temp [:model/Card {id-a :id} {:dataset_query query-a :type card-type-a}]
          (let [card-a  (lib.metadata/card mp id-a)
                query-b (lib/join query-a
                                  (lib/join-clause card-a
                                                   [(lib/=
                                                     (lib.metadata/field mp (mt/id :orders :id))
                                                     1)]))]
            (doseq [card-type-b [:question :metric :model]]
              (mt/with-temp [:model/Card {id-b :id} {:dataset_query query-b :type card-type-b}]
                (let [card-b      (lib.metadata/card mp id-b)
                      query-cycle (lib/join query-a
                                            (lib/join-clause card-b [(lib/= "A" "B")]))]
                  (doseq [card-type-c [:question :metric :model]]
                    (is (= "Cannot save card with cycles."
                           (mt/user-http-request :crowberto :put 400 (str "card/" id-a)
                                                 {:dataset_query query-cycle
                                                  :type          card-type-c})))))))))))))

(deftest ^:parallel cannot-make-query-cycles-with-native-queries-test
  (testing "Cannot make query cycles that include native queries"
    (let [mp (mt/metadata-provider)
          query-a (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
      (mt/with-temp [:model/Card {id-a :id} {:dataset_query query-a :type :question}]
        (let [query-b (mt/native-query {:query "select * from {{#100-base-query}}"
                                        :template-tags
                                        {"#100-base-query"
                                         {:type :card
                                          :name "#100-base-query"
                                          :id (random-uuid)
                                          :card-id id-a
                                          :display-name "#100 Base Query"}}})]
          (mt/with-temp [:model/Card {id-b :id} {:dataset_query query-b :type :question}]
            (let [query-cycle (lib/query mp (lib.metadata/card mp id-b))]
              (is (= "Cannot save card with cycles."
                     (mt/user-http-request :crowberto :put 400 (str "card/" id-a)
                                           {:dataset_query query-cycle
                                            :type          :question}))))))))))

(deftest cannot-create-card-snippet-cycle-test
  (testing "Cannot create card → snippet → card cycle"
    (mt/with-temp [:model/NativeQuerySnippet snippet {:name "test-snippet"
                                                      :content "WHERE true"
                                                      :template_tags {}}
                   :model/Card card {:dataset_query
                                     {:database (mt/id)
                                      :type :native
                                      :native {:query "SELECT * FROM products"}}}]
      ;; Update snippet to reference card (creates snippet → card)
      (t2/update! :model/NativeQuerySnippet :id (:id snippet)
                  {:content (str "WHERE id IN ({{#" (:id card) "}})")
                   :template_tags {(str "card-" (:id card)) {:type :card
                                                             :card-id (:id card)
                                                             :name (str "card-" (:id card))
                                                             :display-name "Card Reference"}}})
      ;; Try to update card to reference snippet (would create card → snippet → card cycle)
      (is (= "Cannot save card with cycles."
             (mt/user-http-request :crowberto :put 400 (str "card/" (:id card))
                                   {:dataset_query
                                    {:database (mt/id)
                                     :type :native
                                     :native {:query (str "SELECT * FROM products {{snippet:" (:name snippet) "}}")
                                              :template-tags {(str "snippet: " (:name snippet))
                                                              {:type :snippet
                                                               :snippet-id (:id snippet)
                                                               :snippet-name (:name snippet)
                                                               :name (str "snippet:" (:name snippet))
                                                               :display-name "Test Snippet"}}}}}))))))

(deftest cannot-create-multi-hop-card-snippet-cycle-test
  (testing "Cannot create cycles through multiple cards and snippets"
    (mt/with-temp [:model/NativeQuerySnippet snippet-1 {:name "snippet-1"
                                                        :content "WHERE category = 'Electronics'"
                                                        :template_tags {}}
                   :model/NativeQuerySnippet snippet-2 {:name "snippet-2"
                                                        :content "AND price > 100"
                                                        :template_tags {}}
                   :model/Card card-1 {:dataset_query
                                       {:database (mt/id)
                                        :type :native
                                        :native {:query (str "SELECT * FROM products {{snippet:" "snippet-1" "}}")
                                                 :template-tags {"snippet:snippet-1"
                                                                 {:type :snippet
                                                                  :snippet-id (:id snippet-1)
                                                                  :snippet-name "snippet-1"
                                                                  :name (str "snippet:" "snippet-1")
                                                                  :display-name "Snippet 1"}}}}}
                   :model/Card card-2 {:dataset_query
                                       {:database (mt/id)
                                        :type :native
                                        :native {:query (format "SELECT * FROM {{#%d}}" (:id card-1))
                                                 :template-tags {(str "#" (:id card-1))
                                                                 {:type :card
                                                                  :card-id (:id card-1)
                                                                  :name (str "#" (:id card-1))
                                                                  :display-name "Card 1"}}}}}]
      ;; Update snippet-2 to reference card-2 (creates snippet-2 → card-2 → card-1 → snippet-1)
      (t2/update! :model/NativeQuerySnippet :id (:id snippet-2)
                  {:content (str "AND id IN ({{#" (:id card-2) "}})")
                   :template_tags {(str "card-" (:id card-2)) {:type :card
                                                               :card-id (:id card-2)
                                                               :name (str "card-" (:id card-2))
                                                               :display-name "Card 2"}}})
      ;; Try to update card-1 to also reference snippet-2
      ;; (would create card-1 → snippet-2 → card-2 → card-1 cycle)
      (is (= "Cannot save card with cycles."
             (mt/user-http-request :crowberto :put 400 (str "card/" (:id card-1))
                                   {:dataset_query
                                    {:database (mt/id)
                                     :type :native
                                     :native {:query (str "SELECT * FROM products {{snippet:" "snippet-1" "}} {{snippet:" "snippet-2" "}}")
                                              :template-tags {(str "snippet:" "snippet-1")
                                                              {:type :snippet
                                                               :snippet-id (:id snippet-1)
                                                               :snippet-name "snippet-1"
                                                               :name "snippet:snippet-1"
                                                               :display-name "Snippet 1"}
                                                              (str "snippet:" "snippet-2")
                                                              {:type :snippet
                                                               :snippet-id (:id snippet-2)
                                                               :snippet-name "snippet-2"
                                                               :name (str "snippet:" "snippet-2")
                                                               :display-name "Snippet 2"}}}}}))))))

(deftest cannot-create-new-card-with-cyclic-snippets-test
  (testing "Cannot create a new card that references snippets with existing cycles"
    ;; Create two snippets that reference each other in a cycle
    (mt/with-temp [:model/NativeQuerySnippet snippet-1   {:name    "snippet-1"
                                                          :content "WHERE category = 'Electronics'"}]
      (mt/with-model-cleanup [:model/NativeQuerySnippet]
        (snippet/create-snippets! [{:name       "snippet-2"
                                    :content    "AND price > 100 {{snippet: snippet-1}}"
                                    :creator_id (mt/user->id :crowberto)}])
        (snippet/update-snippets! [{:id (:id snippet-1) :content "WHERE category = 'Electronics' {{snippet: snippet-2}}"}] nil)
        ;; Now try to create a NEW card that references snippet-1 (which has a cycle with snippet-2)
        ;; This should fail even though the card doesn't exist yet
        (is (= "Cannot save card with cycles."
               (mt/user-http-request :crowberto :post 400 "card"
                                     {:name                   "New Card with Cyclic Snippets"
                                      :dataset_query
                                      {:database (mt/id)
                                       :type     :native
                                       :native   {:query         "SELECT * FROM products {{snippet:snippet-1}}"
                                                  :template-tags {"snippet:snippet-1"
                                                                  {:type         :snippet
                                                                   :snippet-id   (:id snippet-1)
                                                                   :snippet-name "snippet-1"
                                                                   :name         "snippet:snippet-1"
                                                                   :display-name "Snippet 1"}}}}
                                      :display                "table"
                                      :visualization_settings {}})))))))

(deftest e2e-card-update-invalidates-cache-test
  (testing "Card update invalidates card's cache (#55955)"
    (let [existing-config (t2/select-one :model/CacheConfig :model_id 0 :model "root")]
      (try
        ;; First delete the existing root config because if that exists (shouldn't, but you know..)
        ;; with-temp will fail. This is imho simpler then checking whether that exists and based on the result of
        ;; the query either doing update or insert.
        (when existing-config
          (t2/delete! :model/CacheConfig :model_id 0 :model "root"))
        (mt/with-temp
          [:model/CacheConfig
           _
           {:model_id 0
            :model "root"
            :strategy "ttl"
            :config {:multiplier 99999, :min_duration_ms 1}}
           :model/Card
           model
           {:type :model
            :dataset_query (let [mp (mt/metadata-provider)]
                             (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                 (lib/limit 10)))}]
          (letfn [;; Query results should get cached on following request.
                  (card-query-post-request
                    []
                    (mt/user-http-request :rasta :post 202 (str "card/" (:id model) "/query")
                                          {:ignore_cache false
                                           :parameters   []}))
                  ;; Query cache should get invalidated on following request.
                  (card-put-request [result_metadata]
                    (mt/user-http-request :rasta :put 200
                                          (str "card/" (:id model))
                                          {:result_metadata result_metadata}))]
            (let [post-response (do (card-query-post-request)
                                    (card-query-post-request))
                  raw-results-metadata (get-in post-response [:data :results_metadata :columns])]
              (testing "Base: Initial query is cached (2nd post request's response)"
                (is (some? (:cached post-response))))
              (let [put-resonse (card-put-request (cons (assoc (first raw-results-metadata) :display_name "This is ID")
                                                        (rest raw-results-metadata)))]
                (testing "Base: Put changes results_metadata successfully"
                  (is (= "This is ID"
                         (-> put-resonse :result_metadata first :display_name))))))
            (testing "Card request not cached. Preceding post successfully invalidated the cache."
              (let [post-response (card-query-post-request)
                    id-display-name (-> post-response :data :results_metadata :columns first :display_name)]
                (testing "Cache is NOT being used, cache was invalidated"
                  (is (nil? (:cached post-response))))
                (testing "Metadata edit persists"
                  (is (= "This is ID" id-display-name)))))
            (testing "Last post request cached the query successfully"
              (let [post-response (card-query-post-request)
                    id-display-name (-> post-response :data :results_metadata :columns first :display_name)]
                (testing "Cache is being used."
                  (is (some? (:cached post-response))))
                (testing "Metadata edit persists"
                  (is (= "This is ID" id-display-name)))))))
        (finally
          (when existing-config
            (t2/insert! :model/CacheConfig existing-config)))))))

;;; +--------------------------------------------------------------------------------------------------+
;;; |       result_metadata persistence with parameters (QUE2-502)                                     |
;;; |       See also: metabase.dashboards-rest.api-test (dashboard endpoint tests for MBQL cards)      |
;;; +--------------------------------------------------------------------------------------------------+

(deftest parameterized-native-card-does-not-persist-result-metadata-test ; QUE2-502
  (testing "POST /api/card/:id/query — native card with non-default parameter values should not update result_metadata"
    (let [query (mt/native-query
                 {:query         "SELECT COUNT(*) AS cnt FROM ORDERS WHERE PRODUCT_ID = {{product_id}}"
                  :template-tags {"product_id" {:id           "_PRODUCT_ID_"
                                                :name         "product_id"
                                                :display-name "Product ID"
                                                :type         :number
                                                :required     true
                                                :default      "1"}}})]
      (mt/with-temp [:model/Card {card-id :id}
                     {:dataset_query query}]
        ;; First run without parameters to establish baseline metadata (uses default value)
        (mt/user-http-request :rasta :post 202 (format "card/%d/query" card-id))
        (let [baseline-metadata (t2/select-one-fn :result_metadata :model/Card :id card-id)]
          (is (some? baseline-metadata)
              "Baseline metadata should be established by default-value run")
          ;; Run with a non-default parameter value — metadata should NOT be updated
          (mt/user-http-request :rasta :post 202 (format "card/%d/query" card-id)
                                {:parameters [{:id     "_PRODUCT_ID_"
                                               :type   :number
                                               :target [:variable [:template-tag "product_id"]]
                                               :value  "50"}]})
          (is (= baseline-metadata
                 (t2/select-one-fn :result_metadata :model/Card :id card-id))
              "result_metadata should not change when native card is run with non-default parameter values"))))))

(deftest native-card-with-default-parameters-persists-result-metadata-test ; QUE2-502
  (testing "POST /api/card/:id/query — native card with default parameter values SHOULD update result_metadata"
    (let [query (mt/native-query
                 {:query         "SELECT COUNT(*) AS cnt FROM ORDERS WHERE PRODUCT_ID = {{product_id}}"
                  :template-tags {"product_id" {:id           "_PRODUCT_ID_"
                                                :name         "product_id"
                                                :display-name "Product ID"
                                                :type         :number
                                                :required     true
                                                :default      "1"}}})]
      (mt/with-temp [:model/Card {card-id :id}
                     {:dataset_query query}]
        ;; Run with the default value passed explicitly (as the frontend does)
        (mt/user-http-request :rasta :post 202 (format "card/%d/query" card-id)
                              {:parameters [{:id     "_PRODUCT_ID_"
                                             :type   :number
                                             :target [:variable [:template-tag "product_id"]]
                                             :value  "1"}]})
        (is (some? (t2/select-one-fn :result_metadata :model/Card :id card-id))
            "result_metadata should be persisted when native card runs with default parameter values")))))

(deftest query-metadata-excludes-unreadable-source-card-test
  (testing "GET /api/card/:id/query_metadata silently omits a source card the user can't read (collection perms)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {source-coll :id} {}
                     :model/Collection {nested-coll :id} {}
                     :model/Card       {source-id :id} (mt/card-with-metadata
                                                        {:collection_id source-coll
                                                         :dataset_query (let [mp (mt/metadata-provider)]
                                                                          (lib/query mp (lib.metadata/table mp (mt/id :orders))))})
                     :model/Card       {nested-id :id} {:collection_id nested-coll
                                                        :dataset_query (let [mp (mt/metadata-provider)]
                                                                         (lib/query mp (lib.metadata/card mp source-id)))}]
        (perms/grant-collection-read-permissions! (perms-group/all-users) nested-coll)
        (is (empty? (:tables (mt/user-http-request :rasta :get 200 (str "card/" nested-id "/query_metadata")))))
        (is (seq (:tables (mt/user-http-request :crowberto :get 200 (str "card/" nested-id "/query_metadata")))))))))

(deftest query-metadata-excludes-database-without-create-queries-perm-test
  (testing "GET /api/card/:id/query_metadata omits a database the user lacks create-queries perms for"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (let [mp (mt/metadata-provider)]
                                                               (lib/query mp (lib.metadata/table mp (mt/id :venues))))}]
      (mt/with-no-data-perms-for-all-users!
        (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :no)
        (is (empty? (:databases (mt/user-http-request :rasta :get 200 (str "card/" card-id "/query_metadata")))))))))

(deftest offset-card-save-and-query-test
  (testing "POST /api/card + POST /api/card/:id/query with a saved :offset aggregation (#42323)"
    (mt/test-drivers (mt/normal-drivers-with-feature :window-functions/offset)
      (let [mp      (mt/metadata-provider)
            orders  (lib.metadata/table mp (mt/id :orders))
            created (lib.metadata/field mp (mt/id :orders :created_at))
            total   (lib.metadata/field mp (mt/id :orders :total))
            query   (-> (lib/query mp orders)
                        (lib/breakout (lib/with-temporal-bucket created :month))
                        (lib/aggregate (lib/offset (lib/sum total) -1))
                        (lib/limit 3))]
        (mt/with-model-cleanup [:model/Card]
          (let [card (mt/user-http-request :rasta :post 200 "card"
                                           (assoc (card-with-name-and-query "Offset card" query)
                                                  :display "line" :visualization_settings {}))
                resp (mt/user-http-request :rasta :post 202 (format "card/%d/query" (:id card)))]
            (is (= 3 (count (get-in resp [:data :rows]))))))))))

;; Not `^:parallel`: running alongside other tests, something commits the transaction holding this test's
;; rollback-only savepoint, which discards both `with-temp` Cards. The downstream query then reports its source Card
;; as missing. Only MySQL shows it, and only under load -- the test passes on its own.
(deftest ^:synchronized reduced-fields-propagate-to-downstream-card-test
  (testing "A card with reduced :fields only exposes those columns to a card sourced from it (#30610)"
    (let [mp         (mt/metadata-provider)
          venues-id  (lib.metadata/field mp (mt/id :venues :id))
          full-query (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
      (mt/with-temp [:model/Card {source-id :id} (mt/card-with-metadata {:dataset_query full-query})]
        (mt/user-http-request :crowberto :put 200 (str "card/" source-id)
                              {:dataset_query (lib/with-fields full-query [venues-id])})
        (let [downstream-query (lib/query mp (lib.metadata/card mp source-id))]
          (mt/with-temp [:model/Card {downstream-id :id} {:dataset_query downstream-query}]
            (let [cols (->> (mt/user-http-request :crowberto :post 202 (format "card/%d/query" downstream-id))
                            :data :cols (map (comp u/lower-case-en :name)))]
              (is (= ["id"] cols)))))))))

(deftest ^:parallel downstream-card-sees-updated-native-source-columns-test
  (testing "A card built on a native source picks up new columns after the source is edited (#43216)"
    (mt/with-temp [:model/Card {src :id} {:dataset_query (lib/native-query (mt/metadata-provider)
                                                                           "select 1 as A, 2 as B, 3 as C")}]
      (mt/user-http-request :crowberto :post 202 (format "card/%d/query" src))
      (let [mp (mt/metadata-provider)]
        (mt/with-temp [:model/Card {tgt :id} {:dataset_query (lib/query mp (lib.metadata/card mp src))}]
          (mt/user-http-request :crowberto :put 200 (str "card/" src)
                                {:dataset_query (lib/native-query (mt/metadata-provider)
                                                                  "select 1 as A, 2 as B, 3 as C, 4 as D")})
          (let [cols (->> (mt/user-http-request :crowberto :get 200 (format "card/%d/query_metadata" tgt))
                          :cards
                          (m/find-first #(= (:id %) src))
                          :result_metadata
                          (map :name))]
            (is (some #{"D"} cols))))))))

(deftest copy-card-preserves-non-default-display-test
  (testing "POST /api/card/:id/copy preserves a non-default display and viz settings"
    (mt/with-model-cleanup [:model/Card]
      (let [mp    (mt/metadata-provider)
            query (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues))) (lib/count))]
        (mt/with-temp [:model/Card card {:display                :list
                                         :visualization_settings {:list.columns ["ID"]}
                                         :dataset_query           query}]
          (let [newcard (mt/user-http-request :rasta :post 200 (format "card/%d/copy" (u/the-id card)))]
            (is (=? {:display                "list"
                     :visualization_settings {:list.columns ["ID"]}}
                    newcard))))))))

(deftest ^:parallel model-metadata-settings-override-preserved-test
  (testing "Column-level :settings overrides (e.g. show_mini_bar) persist through result_metadata PUT"
    (mt/with-temp [:model/Card card (assoc (mt/card-with-metadata
                                            {:dataset_query (let [mp (mt/metadata-provider)]
                                                              (lib/query mp (lib.metadata/table mp (mt/id :orders))))})
                                           :type :model)]
      (let [metadata (t2/select-one-fn :result_metadata :model/Card :id (u/the-id card))
            edited   (mapv #(if (= (:name %) "SUBTOTAL") (assoc % :settings {:show_mini_bar true}) %) metadata)
            updated  (mt/user-http-request :crowberto :put 200 (str "card/" (u/the-id card))
                                           {:result_metadata edited})]
        (is (=? {:show_mini_bar true}
                (->> updated :result_metadata (m/find-first #(= (:name %) "SUBTOTAL")) :settings)))))))

(deftest ^:parallel put-card-persists-fk-relation-override-on-computed-column-test
  (testing "PUT /api/card/:id persists a user-set FK relation on a column with no numeric :id (#29318)"
    (mt/with-temp [:model/Card card (assoc (mt/card-with-metadata
                                            {:dataset_query (lib/native-query (mt/metadata-provider)
                                                                              "SELECT USER_ID FROM ORDERS LIMIT 5")})
                                           :type :model)]
      (let [target-id    (mt/id :people :id)
            new-metadata (mapv #(assoc % :semantic_type :type/FK :fk_target_field_id target-id)
                               (:result_metadata card))
            updated      (mt/user-http-request :crowberto :put 200 (str "card/" (:id card))
                                               {:result_metadata new-metadata})]
        (is (every? #(= "type/FK" (:semantic_type %)) (:result_metadata updated)))))))

(deftest ^:parallel expression-column-display-name-override-survives-query-change-test
  (testing "display_name override on an expression column survives a dataset_query change (#36161)"
    (let [mp         (mt/metadata-provider)
          venues-id  (lib.metadata/field mp (mt/id :venues :id))
          base-query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                         (lib/expression "ID2" venues-id))
          expr-col   (m/find-first (comp #{"ID2"} :name) (lib/returned-columns base-query))
          query      (lib/with-fields base-query [expr-col])]
      (mt/with-temp [:model/Card card (assoc (mt/card-with-metadata {:dataset_query query}) :type :model)]
        (let [edited   (mapv #(assoc % :display_name "ID2 custom")
                             (t2/select-one-fn :result_metadata :model/Card :id (:id card)))
              updated  (mt/user-http-request :crowberto :put 200 (str "card/" (:id card)) {:result_metadata edited})
              updated2 (mt/user-http-request :crowberto :put 200 (str "card/" (:id card))
                                             {:dataset_query (lib/limit query 5)})]
          (is (= ["ID2 custom"] (map :display_name (:result_metadata updated))))
          (is (= ["ID2 custom"] (map :display_name (:result_metadata updated2)))))))))

(deftest renaming-joined-column-metadata-does-not-break-model-query-test
  (testing "Renaming a joined column's display_name override should not break re-running the model (#57359)"
    (mt/with-model-cleanup [:model/Card]
      (let [mp                 (mt/metadata-provider)
            orders-table       (lib.metadata/table mp (mt/id :orders))
            products-table     (lib.metadata/table mp (mt/id :products))
            products-id        (lib.metadata/field mp (mt/id :products :id))
            products-created   (lib.metadata/field mp (mt/id :products :created_at))
            orders-id          (lib.metadata/field mp (mt/id :orders :id))
            orders-product-id  (lib.metadata/field mp (mt/id :orders :product_id))
            query              (-> (lib/query mp orders-table)
                                   (lib/with-fields [orders-id orders-product-id])
                                   (lib/join (-> (lib/join-clause products-table
                                                                  [(lib/= orders-product-id products-id)])
                                                 (lib/with-join-alias "Products")
                                                 (lib/with-join-fields [products-id products-created]))))
            card               (mt/user-http-request :rasta :post 200 "card"
                                                     (assoc (card-with-name-and-query "model 57359" query)
                                                            :type :model :display :table))
            renamed            (mapv #(cond-> % (= (:name %) "ID_2") (assoc :display_name "Product ID2"))
                                     (:result_metadata card))
            updated            (mt/user-http-request :rasta :put 200 (str "card/" (:id card)) {:result_metadata renamed})]
        (is (some #(= "Product ID2" (:display_name %)) (:result_metadata updated)))
        (is (=? {:data {:rows some?}}
                (mt/user-http-request :rasta :post 202 (format "card/%d/query" (:id card)))))))))

(deftest model-source-table-change-uses-fresh-ids-for-permissions-test
  (testing "Changing an MBQL model's source table re-derives result_metadata ids for permissions (#67680)"
    (mt/with-premium-features #{}
      (mt/with-temp-copy-of-db
        (mt/with-no-data-perms-for-all-users!
          (data-perms/set-table-permission! (perms-group/all-users) (mt/id :orders) :perms/view-data :blocked)
          (data-perms/set-table-permission! (perms-group/all-users) (mt/id :products) :perms/view-data :unrestricted)
          (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :query-builder)
          (let [mp             (mt/metadata-provider)
                orders-query   (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                products-query (lib/query mp (lib.metadata/table mp (mt/id :products)))]
            (mt/with-temp [:model/Card {card-id :id} (assoc (mt/card-with-metadata {:dataset_query orders-query})
                                                            :type :model)]
              (mt/user-http-request :rasta :put 200 (str "card/" card-id) {:dataset_query products-query})
              (is (=? {:status "completed"}
                      (mt/user-http-request :rasta :post (format "card/%d/query" card-id)))))))))))

(deftest create-model-with-snippet-template-tag-test
  (testing "POST /api/card: a native query using only a snippet tag can be saved as a model (#20963)"
    (mt/with-temp [:model/NativeQuerySnippet snippet {:name "cat" :content "category = 'Gizmo'"}]
      (mt/with-model-cleanup [:model/Card]
        (let [mp    (mt/metadata-provider)
              query (lib/native-query mp (format "select * from products where {{snippet: %s}}" (:name snippet)))]
          (is (=? {:id pos-int?}
                  (mt/user-http-request :rasta :post 200 "card"
                                        (assoc (card-with-name-and-query "model with snippet" query)
                                               :type :model :display :table)))))))))

(deftest create-model-without-result-metadata-test
  (testing "POST /api/card currently allows saving a native-query model without an explicit result_metadata (#37009 gap)"
    (mt/with-model-cleanup [:model/Card]
      (is (=? {:id pos-int?}
              (mt/user-http-request :rasta :post 200 "card"
                                    (assoc (card-with-name-and-query
                                            "model no metadata"
                                            (lib/native-query (mt/metadata-provider) "select * from products"))
                                           :type :model :display :table)))))))

(deftest copy-card-preserves-nested-query-test
  (testing "POST /api/card/:id/copy preserves a multi-stage query verbatim, doesn't reference the original (#31309)"
    (mt/with-model-cleanup [:model/Card]
      (let [mp             (mt/metadata-provider)
            orders-table   (lib.metadata/table mp (mt/id :orders))
            people-table   (lib.metadata/table mp (mt/id :people))
            orders-total   (lib.metadata/field mp (mt/id :orders :total))
            orders-user-id (lib.metadata/field mp (mt/id :orders :user_id))
            people-id      (lib.metadata/field mp (mt/id :people :id))
            people-name    (lib.metadata/field mp (mt/id :people :name))
            base-query     (-> (lib/query mp orders-table)
                               (lib/join (lib/join-clause people-table [(lib/= orders-user-id people-id)]))
                               (lib/aggregate (lib/sum orders-total))
                               (lib/breakout people-name))
            query2         (lib/append-stage base-query)
            sum-col        (m/find-first (comp #{"sum"} :name) (lib/returned-columns query2))
            query          (-> query2
                               (lib/filter (lib/< sum-col 5000))
                               (lib/limit 10))
            card           (mt/user-http-request :rasta :post 200 "card"
                                                 (assoc (card-with-name-and-query "orig" query)
                                                        :display :table :type :model))
            newcard        (mt/user-http-request :rasta :post 200 (format "card/%d/copy" (u/the-id card)))]
        (is (= (:dataset_query card) (:dataset_query newcard)))
        (is (not (some #{(str "card__" (u/the-id card))}
                       (tree-seq coll? seq (:dataset_query newcard)))))))))

(deftest cannot-query-metric-sourced-from-inaccessible-model-test
  (testing "GET does not require collection-read on nested source cards, but running the query does"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection model-coll {}
                     :model/Collection metric-coll {}
                     :model/Card       model  {:type          "model"
                                               :collection_id (u/the-id model-coll)
                                               :dataset_query (let [mp (mt/metadata-provider)]
                                                                (lib/query mp (lib.metadata/table mp (mt/id :orders))))}
                     :model/Card       metric {:type          "metric"
                                               :collection_id (u/the-id metric-coll)
                                               :dataset_query (let [mp (mt/metadata-provider)]
                                                                (lib/aggregate
                                                                 (lib/query mp (lib.metadata/card mp (u/the-id model)))
                                                                 (lib/count)))}]
        (perms/grant-collection-read-permissions! (perms-group/all-users) metric-coll)
        (is (=? {:id (u/the-id metric)}
                (mt/user-http-request :rasta :get 200 (str "card/" (u/the-id metric)))))
        (is (re-find #"You do not have permissions to view Card"
                     (str (mt/user-http-request :rasta :post 403 (str "card/" (u/the-id metric) "/query")))))))))

(deftest native-card-ref-runs-with-no-data-perms-test
  (testing "A native card referencing another native card via {{#id}} runs for a user with no query-building data perms (#216)"
    (mt/with-temp [:model/Collection collection {}
                   :model/Card       inner      {:collection_id (u/the-id collection)
                                                 :dataset_query (lib/native-query (mt/metadata-provider)
                                                                                  "select * from people where id < 10")}]
      (mt/with-non-admin-groups-no-collection-perms collection
        (perms/grant-collection-read-permissions! (perms-group/all-users) collection)
        (let [mp          (mt/metadata-provider)
              outer-sql   (format "select count(*) from {{#%d}}" (u/the-id inner))
              outer-query (lib/native-query mp outer-sql)]
          (mt/with-temp [:model/Card outer {:collection_id (u/the-id collection) :dataset_query outer-query}]
            (mt/with-no-data-perms-for-all-users!
              (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
              (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :no)
              (is (= [[9]] (mt/rows (mt/user-http-request :rasta :post 202 (format "card/%d/query" (u/the-id outer)))))))))))))

(deftest sql-change-preserves-metadata-when-required-param-has-no-default-test
  (testing "editing a native card with a required-no-default parameter preserves existing result_metadata on save (#83734)"
    (let [mp                    (mt/metadata-provider)
          state-tag             {:id           "_STATE_"
                                 :name         "state"
                                 :display-name "State"
                                 :type         :text
                                 :required     true}
          query-with-default    (-> (lib/native-query mp "SELECT ID, NAME, EMAIL FROM PEOPLE WHERE STATE = {{state}}")
                                    (lib/with-template-tags {"state" (assoc state-tag :default "CA")}))
          query-without-default (-> (lib/native-query
                                     mp
                                     "SELECT ID, NAME, EMAIL FROM PEOPLE WHERE STATE = {{state}}\n-- edited")
                                    (lib/with-template-tags {"state" state-tag}))]
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query query-with-default}]
        ;; First, run the card with the default value so result_metadata gets populated server-side.
        (mt/user-http-request :rasta :post 202 (format "card/%d/query" card-id))
        (let [metadata-before (t2/select-one-fn :result_metadata :model/Card :id card-id)]
          (is (seq metadata-before)
              "baseline: a run with the default value should populate result_metadata")
          ;; Now edit the SQL and remove the default — the recompute at save time can't run the query
          (mt/user-http-request :crowberto :put 200 (format "card/%d" card-id)
                                {:dataset_query query-without-default})
          (let [metadata-after (t2/select-one-fn :result_metadata :model/Card :id card-id)]
            (is (= (map :name metadata-before)
                   (map :name metadata-after))
                "result_metadata should be preserved across SQL edits when the recompute cannot run")))))))

(defn- venues-card-query []
  (let [mp (mt/metadata-provider)]
    (lib/limit (lib/query mp (lib.metadata/table mp (mt/id :venues))) 2)))

(defn- card-records
  "The number of Revisions and of audit rows that `card-id` has."
  [card-id]
  [(t2/count :model/Revision :model "Card" :model_id card-id)
   (t2/count :model/AuditLog :model "Card" :model_id card-id)])

(deftest query-run-writes-model-metadata-without-recording-test
  (testing "the metadata that a run stores for a model is not an edit by the user who ran it"
    (mt/with-premium-features #{:audit-app}
      (mt/with-temporary-setting-values [persisted-models-enabled true]
        (mt/with-temp [:model/Database {db-id :id} {:settings {:persist-models-enabled true}}
                       :model/Card {card-id :id} {:type            :model
                                                  :database_id     db-id
                                                  :dataset_query   (venues-card-query)
                                                  :result_metadata nil}]
          (let [before (card-records card-id)]
            (mt/user-http-request :rasta :post 202 (format "card/%d/query" card-id))
            (is (seq (t2/select-one-fn :result_metadata :model/Card :id card-id)))
            (is (= before (card-records card-id)))
            (is (nil? (:last-edit-info (mt/user-http-request :rasta :get 200 (str "card/" card-id)))))
            (is (zero? (t2/count :model/PersistedInfo :card_id card-id)))))))))

(deftest query-run-refreshes-model-types-and-keeps-overrides-test
  (testing "a run refreshes the types of a model's columns, keeps what a user overrode, and records nothing"
    (mt/with-premium-features #{:audit-app}
      (mt/with-temp [:model/Card {card-id :id} {:type          :model
                                                :dataset_query (venues-card-query)}]
        (mt/user-http-request :rasta :post 202 (format "card/%d/query" card-id))
        (let [metadata (t2/select-one-fn :result_metadata :model/Card :id card-id)
              stale    (update (vec metadata) 0 assoc :display_name "My own name" :base_type :type/Text)]
          (t2/update! :model/Card :id card-id {:result_metadata stale})
          (let [before (card-records card-id)]
            (mt/user-http-request :rasta :post 202 (format "card/%d/query" card-id))
            (let [refreshed (first (t2/select-one-fn :result_metadata :model/Card :id card-id))]
              (is (= "My own name" (:display_name refreshed)))
              (is (not= :type/Text (:base_type refreshed))))
            (is (= before (card-records card-id)))))))))

(deftest question-metadata-refresh-records-nothing-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (venues-card-query) :result_metadata nil}]
      (let [before (card-records card-id)]
        (mt/user-http-request :rasta :post 202 (format "card/%d/query" card-id))
        (is (seq (t2/select-one-fn :result_metadata :model/Card :id card-id)))
        (is (= before (card-records card-id)))))))

(deftest editing-model-column-overrides-records-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-temp [:model/Card {card-id :id} {:type :model :dataset_query (venues-card-query)}]
      (mt/user-http-request :rasta :post 202 (format "card/%d/query" card-id))
      (doseq [[what changes] {"display name"  {:display_name "Renamed column"}
                              "semantic type" {:semantic_type :type/Category}}]
        (testing (str "an editor changing a column's " what)
          (let [[revisions audits] (card-records card-id)
                metadata           (t2/select-one-fn :result_metadata :model/Card :id card-id)]
            (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                                  {:result_metadata (update (vec metadata) 0 merge changes)})
            (is (= [(inc revisions) (inc audits)] (card-records card-id)))
            (is (= (mt/user->id :crowberto)
                   (t2/select-one-fn :user_id :model/Revision :model "Card" :model_id card-id {:order-by [[:id :desc]]})))
            (is (= (mt/user->id :crowberto)
                   (t2/select-one-fn :user_id :model/AuditLog :model "Card" :model_id card-id {:order-by [[:id :desc]]})))))))))

(deftest move-cards-to-collection-statement-count-test
  (testing "POST /api/card/collections takes as many statements for many Cards as for few, permission checks included"
    (mt/with-temp [:model/Collection {from-id :id} {}
                   :model/Collection {to-id :id}   {}]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) from-id)
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) to-id)
      (mt/with-model-cleanup [:model/Card]
        (let [move! (fn [n]
                      (let [ids (mapv (fn [i]
                                        (t2/insert-returning-pk! :model/Card
                                                                 (merge (mt/with-temp-defaults :model/Card)
                                                                        {:name (str "moving " i) :collection_id from-id})))
                                      (range n))]
                        (t2/with-call-count [call-count]
                          (mt/user-http-request :rasta :post 200 "card/collections" {:card_ids ids :collection_id to-id})
                          (call-count))))]
          (move! 1)
          (is (= (min (move! 2) (move! 2)) (min (move! 6) (move! 6)))))))))

(defn- per-card-refusal
  "What the walk over `card-changes` that asks [[mi/can-update?]] of each card in turn, stopping at the first refusal,
  answers: the id of the first card it refuses, or the status and message of the exception it throws."
  [card-changes]
  (try
    (some (fn [[card changes]] (when-not (mi/can-update? card changes) (:id card))) card-changes)
    (catch clojure.lang.ExceptionInfo e
      [(:status-code (ex-data e)) (ex-message e)])))

(defn- bulk-refusal
  "What [[card/first-update-refused]] answers for `card-changes`, in the shape of [[per-card-refusal]]."
  [card-changes]
  (try
    (some-> (card/first-update-refused card-changes) first :id)
    (catch clojure.lang.ExceptionInfo e
      [(:status-code (ex-data e)) (ex-message e)])))

(deftest first-update-refused-matches-walk-over-cards-test
  (testing "the first Card that a bulk read refuses is the one that asking each Card refuses, whatever kind of refusal"
    (mt/with-temp [:model/Collection {open-id :id}    {}
                   :model/Collection {target-id :id}  {}
                   :model/Collection {closed-id :id}  {}
                   :model/Card       good-1           {:collection_id open-id}
                   :model/Card       good-2           {:collection_id open-id}
                   :model/Card       good-3           {:collection_id open-id}
                   :model/Card       locked           {:collection_id closed-id}]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) open-id)
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) target-id)
      (perms/grant-collection-read-permissions! (perms-group/all-users) closed-id)
      (mt/with-current-user (mt/user->id :rasta)
        (let [pair      (fn [card changes] [(t2/hydrate card :can_write) changes])
              move      {:collection_id target-id}
              to-closed {:collection_id closed-id}
              missing   {:collection_id Integer/MAX_VALUE}
              cases     {"forbidden first"            [(pair locked move) (pair good-1 move) (pair good-2 move)]
                         "forbidden in the middle"    [(pair good-1 move) (pair locked move) (pair good-2 move)]
                         "forbidden last"             [(pair good-1 move) (pair good-2 move) (pair locked move)]
                         "forbidden target after ok"  [(pair good-1 move) (pair good-2 to-closed) (pair locked move)]
                         "refused write, no move"     [(pair good-1 {:name "a"}) (pair locked {:name "b"}) (pair good-2 move)]
                         "missing target first"       [(pair good-1 missing) (pair locked move)]
                         "refused before missing"     [(pair locked move) (pair good-1 missing)]
                         "missing after refused write" [(pair good-1 move) (pair locked {:name "b"}) (pair good-2 missing)]
                         "none refused"               [(pair good-1 move) (pair good-2 move) (pair good-3 move)]}]
          (doseq [[label card-changes] cases]
            (testing label
              (is (= (per-card-refusal card-changes) (bulk-refusal card-changes))))))))))

(deftest move-cards-to-collection-refusal-statement-count-test
  (testing "POST /api/card/collections refuses a Card that the user may not write with as many statements for many Cards as for few"
    (mt/with-temp [:model/Collection {from-id :id}   {}
                   :model/Collection {to-id :id}     {}
                   :model/Collection {closed-id :id} {}
                   :model/Card       {locked-id :id} {:collection_id closed-id}]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) from-id)
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) to-id)
      (perms/grant-collection-read-permissions! (perms-group/all-users) closed-id)
      (mt/with-model-cleanup [:model/Card]
        (let [refuse! (fn [n]
                        (let [ids (mapv (fn [i]
                                          (t2/insert-returning-pk! :model/Card
                                                                   (merge (mt/with-temp-defaults :model/Card)
                                                                          {:name (str "refused " i) :collection_id from-id})))
                                        (range n))]
                          (t2/with-call-count [call-count]
                            (mt/user-http-request :rasta :post 403 "card/collections"
                                                  {:card_ids (conj ids locked-id) :collection_id to-id})
                            (call-count))))]
          (refuse! 1)
          (is (= (refuse! 2) (refuse! 6))))))))

(defn- returned-column
  "The column of `query` named `column-name`, in any case, since databases differ in how they case names."
  [query column-name]
  (m/find-first (comp #{(u/upper-case-en column-name)} u/upper-case-en :name) (lib/returned-columns query)))

(defn- column-key [query column-name]
  (lib.metadata.column/column-unique-key (returned-column query column-name)))

(defn- analysis-drivers
  "The drivers that say they can run analyses of `kind`."
  [kind]
  (apply mt/normal-drivers-with-feature (lib.analysis/required-features kind)))

(defn- fast-analysis-drivers
  "The [[analysis-drivers]] of `kind`, for a test that runs many analyses: without the ones that would take minutes."
  [kind]
  (cond-> (analysis-drivers kind)
    ;; MariaDB takes seconds for each: its `max(...) OVER ()` takes time quadratic in the number of rows.
    (= kind :lifecycle) (disj :mysql)))

(defn- orders-habit-analysis
  "A Habit analysis of the orders table, as a request sends it."
  []
  (let [mp         (mt/metadata-provider)
        base-query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
    {:kind              "habit"
     :counting "person"
     :base_query        base-query
     :date_range        (lib/time-interval (returned-column base-query "CREATED_AT") -100 :year)
     :columns.person    (column-key base-query "USER_ID")
     :columns.timestamp (column-key base-query "CREATED_AT")
     :habit.values      "count"
     :granularity       "day"}))

(deftest product-analysis-test
  (mt/with-full-data-perms-for-all-users!
    (mt/with-model-cleanup [:model/Card]
      (testing "creating a new product analysis card"
        (let [mp (mt/metadata-provider)
              base-query (lib/query mp (lib.metadata/table mp (u/the-id (mt/id :orders))))
              user-id-column (m/find-first (comp #{"USER_ID"} :name)
                                           (lib/returned-columns base-query))
              user-id-field (lib.metadata.column/column-unique-key user-id-column)
              created-at-column (m/find-first (comp #{"CREATED_AT"} :name)
                                              (lib/returned-columns base-query))
              created-at-field (lib.metadata.column/column-unique-key created-at-column)
              analysis {:kind "habit"
                        :counting "person"
                        :base_query base-query
                        :date_range (lib/time-interval created-at-column -100 :year)
                        :columns.person user-id-field
                        :columns.timestamp created-at-field
                        :habit.values "count"
                        :granularity "day"}
              card (-> (card-with-name-and-query (mt/random-name) {})
                       (dissoc :dataset_query)
                       (assoc :type "product-analysis"
                              :product_analysis analysis))
              {:keys [id] :as response} (mt/user-http-request :rasta :post 200 "card" card)
              db-card (t2/select-one :model/Card :id id)]
          (is (=? {:type "product-analysis"
                   :dataset_query {:lib/type "mbql/query"}
                   :product_analysis {:kind "habit"
                                      :columns.person user-id-field
                                      :columns.timestamp created-at-field
                                      :habit.values "count"
                                      :granularity "day"}}
                  response))
          (is (=? {:type :product-analysis
                   :product_analysis {:kind :habit
                                      :columns.person user-id-field
                                      :columns.timestamp created-at-field
                                      :habit.values :count
                                      :granularity :day}}
                  db-card))
          (testing "updating that card"
            (mt/user-http-request :crowberto :put 200 (str "card/" (:id response))
                                  {:product_analysis (assoc analysis :granularity :week)})
            (let [db-card2 (t2/select-one :model/Card :id id)]
              (is (= :week (:granularity (:product_analysis db-card2))))
              (is (not= (:dataset_query db-card) (:dataset_query db-card2)))
              (mt/user-http-request :crowberto :put 200 (str "card/" (:id response))
                                    {:name "haha"})
              (testing "with habit.active"
                (let [active {:name "something" :conditions [(lib/!= user-id-column 999215)]}
                      card2 (assoc-in db-card2 [:product_analysis :habit.active] active)
                      response (mt/user-http-request :crowberto :put 200
                                                     (str "card/" (:id response)) card2)
                      db-card3 (t2/select-one :model/Card :id id)]
                  (is (=? ["expression" {:effective-type "type/Boolean"} "__mb_habit.active"]
                          (-> (:dataset_query response) :stages first :filters second)))
                  (is (=? [:expression {:effective-type :type/Boolean} "__mb_habit.active"]
                          (-> (:dataset_query db-card3) :stages first :filters second)))
                  (testing "without a name"
                    (mt/user-http-request :crowberto :put 200 (str "card/" (:id response))
                                          (assoc-in card2 [:product_analysis :habit.active :name] nil))
                    (let [habit-active (:habit.active (t2/select-one-fn :product_analysis :model/Card :id id))]
                      (is (contains? habit-active :name))
                      (is (nil? (:name habit-active)))))))))
          (testing "creating a bogus card"
            (mt/user-http-request :rasta :post 400 "card"
                                  (assoc-in card [:product_analysis :kind] "determination"))
            (mt/user-http-request :rasta :post 400 "card"
                                  (assoc-in card [:product_analysis :date_range]
                                            "since the dawn of time"))
            (testing "with a date condition that isn't a date range"
              (mt/user-http-request :rasta :post 400 "card"
                                    (assoc-in card [:product_analysis :date_range]
                                              (lib/is-null created-at-column))))
            (testing "with a date range whose field ref has no types"
              (mt/user-http-request :rasta :post 200 "card"
                                    (assoc-in card [:product_analysis :date_range]
                                              ["time-interval" {} ["field" {} (mt/id :orders :created_at)] -30 "day"])))
            (testing "with an Event time column the table doesn't have"
              (mt/user-http-request :rasta :post 400 "card"
                                    (assoc-in card [:product_analysis :columns.timestamp]
                                              "column-unique-key-v1$NOT_A_COLUMN"))))
          (testing "running a card's query"
            (is (=? {:row_count 35
                     :status "completed"}
                    (mt/user-http-request :crowberto :post 202
                                          (format "card/%d/query" id)))))
          (testing "running a card's query in a specific format"
            (is (= 35
                   (count (mt/user-http-request :crowberto :post 200
                                                (format "card/%d/query/json" id)
                                                {:format_rows true})))))
          (testing "updating date range affects results"
            (mt/user-http-request :crowberto :put 200 (str "card/" (:id response))
                                  {:product_analysis (assoc analysis :date_range (lib/time-interval created-at-column -1 :day))})
            (is (=? {:row_count 0
                     :status "completed"}
                    (mt/user-http-request :crowberto :post 202
                                          (format "card/%d/query" id))))))))))

(deftest product-analysis-display-settings-test
  (mt/with-full-data-perms-for-all-users!
    (mt/with-model-cleanup [:model/Card]
      (let [;; A column setting's key is JSON, which may hold a `/`.
            column-setting (keyword "[\"ref\",[\"field\",1,{\"base-type\":\"type/Integer\"}]]")
            display        {:display.settings {:graph.show_values true
                                               :graph.goal_value  5
                                               :column_settings   {column-setting {:number_style "percent"}}}
                            :display.colors   {:series "accent3"
                                               :step.0 "accent1"}}
            analysis       (merge (orders-habit-analysis) display)
            display-of     (fn [card]
                             (select-keys (:product_analysis card) (keys display)))
            created        (mt/user-http-request :crowberto :post 200 "card"
                                                 (-> (card-with-name-and-query (mt/random-name) {})
                                                     (dissoc :dataset_query)
                                                     (assoc :type "product-analysis"
                                                            :product_analysis analysis)))
            card-url       (str "card/" (:id created))
            fetch-display  #(display-of (mt/user-http-request :crowberto :get 200 card-url))]
        (testing "a new card keeps the display settings, with the keys inside them as they were sent"
          (is (= display (display-of created)))
          (is (= display (fetch-display))))
        (testing "an update replaces them"
          (let [new-display {:display.settings {:graph.show_values false}
                             :display.colors   {}}]
            (is (= new-display
                   (display-of (mt/user-http-request :crowberto :put 200 card-url
                                                     {:product_analysis (merge analysis new-display)}))))
            (is (= new-display (fetch-display)))))
        (testing "they aren't required"
          (mt/user-http-request :crowberto :put 200 card-url
                                {:product_analysis (apply dissoc analysis (keys display))})
          (is (= {} (fetch-display))))
        (testing "a color that isn't in the palette is dropped"
          (mt/user-http-request :crowberto :put 200 card-url
                                {:product_analysis (assoc analysis :display.colors {:series "#EF8C8C", :step.0 "accent1"})})
          (is (= {:step.0 "accent1"} (:display.colors (fetch-display)))))
        (testing "they don't change the card's query"
          (is (=? {:status "completed"}
                  (mt/user-http-request :crowberto :post 202 (str card-url "/query")))))))))

(defn- create-analysis-card!
  [analysis]
  (:id (mt/user-http-request :crowberto :post 200 "card"
                             (-> (card-with-name-and-query (mt/random-name) {})
                                 (dissoc :dataset_query)
                                 (assoc :type "product-analysis"
                                        :product_analysis analysis)))))

(deftest product-analysis-model-read-matches-schema-test
  (mt/with-full-data-perms-for-all-users!
    (mt/with-model-cleanup [:model/Card]
      (let [card-id  (create-analysis-card! (assoc (orders-habit-analysis)
                                                   :display.settings {:graph.show_values true}
                                                   :display.colors   {:series "accent3"}))
            analysis (t2/select-one-fn :product_analysis :model/Card :id card-id)]
        (is (= {"series" "accent3"} (:display.colors analysis)))
        (is (nil? (mr/explain :metabase.lib.analysis/analysis analysis)))))))

(deftest run-product-analysis-without-its-person-column-test
  (mt/with-full-data-perms-for-all-users!
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Card]
        (let [card-id   (create-analysis-card! (orders-habit-analysis))
              analysis  (t2/select-one-fn :product_analysis :model/Card :id card-id)
              query-url (format "card/%d/query" card-id)]
          (t2/update! :model/Card :id card-id
                      {:product_analysis (assoc analysis :columns.person "column-unique-key-v1$GONE")})
          (doseq [url [query-url (str query-url "/json")]]
            (testing url
              (testing "says what's missing"
                (is (= "Couldn't find the Person column"
                       (mt/user-http-request :crowberto :post 400 url))))
              (testing "but not to someone who can't read the card"
                (is (= "You don't have permissions to do that."
                       (mt/user-http-request :rasta :post 403 url)))))))))))

(deftest product-analysis-query-metadata-test
  (mt/with-full-data-perms-for-all-users!
    (mt/with-model-cleanup [:model/Card]
      (let [card-id (create-analysis-card! (orders-habit-analysis))]
        (is (contains? (into #{} (map :id)
                             (:tables (mt/user-http-request :crowberto :get 200 (format "card/%d/query_metadata" card-id))))
                       (mt/id :orders)))))))

(deftest product-analysis-revert-test
  (mt/with-full-data-perms-for-all-users!
    (mt/with-model-cleanup [:model/Card]
      (let [first-analysis (assoc (orders-habit-analysis)
                                  :display.settings {:graph.show_values true}
                                  :display.colors   {:series "accent3"})
            card-id        (create-analysis-card! first-analysis)
            first-name     (t2/select-one-fn :name :model/Card :id card-id)
            first-revision (t2/select-one :model/Revision :model "Card" :model_id card-id {:order-by [[:id :asc]]})]
        (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                              {:name             "Weekly"
                               :product_analysis (assoc (orders-habit-analysis)
                                                        :granularity      "week"
                                                        :display.settings {:graph.show_values false}
                                                        :display.colors   {:series "accent5"})})
        (mt/user-http-request :crowberto :post 200 "revision/revert"
                              {:entity "card" :id card-id :revision_id (:id first-revision)})
        (testing "a revert restores the card's name"
          (is (= first-name (t2/select-one-fn :name :model/Card :id card-id))))
        (testing "a revert restores the card's analysis"
          (is (=? {:kind              :habit
                   :granularity       :day
                   :habit.values      :count
                   :date-range        [:time-interval {} [:field {} (mt/id :orders :created_at)] -100 :year]
                   :columns.person    (:columns.person first-analysis)
                   :columns.timestamp (:columns.timestamp first-analysis)
                   :display.settings  {:graph.show_values true}
                   :display.colors    {"series" "accent3"}}
                  (t2/select-one-fn :product_analysis :model/Card :id card-id))))
        (testing "the restored analysis runs"
          (is (=? {:status "completed"}
                  (mt/user-http-request :crowberto :post 202 (format "card/%d/query" card-id)))))))))

(defn- orders-cohorts-analysis
  "A Cohorts analysis of the orders table by month, as a request sends it."
  []
  (let [{:keys [base_query] :as analysis} (orders-habit-analysis)]
    (-> analysis
        (dissoc :habit.values)
        (assoc :kind                "cohorts"
               :granularity         "month"
               ;; It ends after the last order, in April 2020.
               :date_range          (lib/between (returned-column base_query "CREATED_AT") "2016-01-01" "2021-06-30")
               :cohorts.return_rule "exactly"
               :cohorts.view        "table"
               :cohorts.lines       "each"
               :cohorts.x_axis      "since-start"
               :cohorts.values      "percent"))))

(defn- month-number [timestamp]
  (+ (* 12 (parse-long (subs timestamp 0 4)))
     (parse-long (subs timestamp 5 7))))

(defn- expected-cohort-cells
  "The cells a Cohorts analysis by month has for `orders`, rows of user, timestamp and quantity, when it observes the
  cohorts up to the month `last-period`, or up to the last order's month without one, the newest cohort first: rows
  of cohort, offset, people, those who came back, their events per person and those who came back as a share of the
  people. This works them out in memory, without the planner."
  [orders {:keys [start? return? return-rule last-period]}]
  (let [events      (for [[person timestamp quantity] orders]
                      {:person person, :period (month-number timestamp), :quantity quantity})
        periods     (range (apply min (map :period events))
                           (inc (or last-period (apply max (map :period events)))))
        cohort-of   (-> (group-by :person (filter start? events))
                        (update-vals #(apply min (map :period %))))
        returns     (frequencies (map (juxt :person :period) (filter return? events)))
        last-return (reduce (fn [acc [person period]] (update acc person (fnil max period) period))
                            {}
                            (keys returns))
        people-of   (group-by cohort-of (keys cohort-of))]
    (for [cohort (sort > (keys people-of))
          period periods
          :when  (>= period cohort)
          :let   [people   (people-of cohort)
                  counts   (keep #(returns [% period]) people)
                  retained (case return-rule
                             :exactly  (count counts)
                             :or-later (count (filter #(some-> (last-return %) (>= period)) people)))]]
      [cohort
       (- period cohort)
       (count people)
       retained
       (when (seq counts)
         (/ (reduce + counts) (count counts)))
       (/ retained (count people))])))

(defn- rounded
  "`x` to six decimal places, as a whole number, so that a ratio and a database's decimal compare."
  [x]
  (some-> x double (* 1e6) Math/round))

(defn- comparable-cohort-cells
  "Cells with the cohort as a month number, the counts as `long`s, because some databases, like ClickHouse, return a sum
  as a decimal, and the events average and the retention rounded, so the query's and the expected ones compare."
  [cells]
  (for [[cohort offset size retained avg-events retention] cells]
    [(cond-> cohort (string? cohort) month-number)
     offset
     (long size)
     (long retained)
     (rounded avg-events)
     (rounded retention)]))

(defn- pooled-cohort-cells
  "`cells`, from [[expected-cohort-cells]] by the `:exactly` rule, as the average of the curves has them: a row per
  offset, over every cohort, of the people, those who came back and the events per person who came back."
  [cells]
  (for [[offset cells] (sort-by key (group-by second cells))
        :let [retained (reduce + (map #(nth % 3) cells))]]
    [offset
     (reduce + (map #(nth % 2) cells))
     retained
     (when (pos? retained)
       ;; A cell's average times its people who came back is its events.
       (/ (reduce + (map (fn [[_cohort _offset _size retained avg-events]] (* retained (or avg-events 0))) cells))
          retained))]))

(deftest product-analysis-cohorts-test
  (mt/test-drivers (analysis-drivers :cohorts)
    (mt/with-full-data-perms-for-all-users!
      (mt/with-model-cleanup [:model/Card]
        (let [base-query (:base_query (orders-cohorts-analysis))
              quantity   (returned-column base-query "QUANTITY")
              created-at (returned-column base-query "CREATED_AT")
              orders-of  (fn [query]
                           (mt/rows (qp/process-query
                                     (lib/with-fields query [(returned-column query "USER_ID") created-at quantity]))))
              orders     (orders-of base-query)
              rows-of    (fn [analysis]
                           (let [card-id (create-analysis-card! analysis)]
                             (-> (mt/user-http-request :crowberto :post 202 (format "card/%d/query" card-id))
                                 :data :rows)))
              cells-of   (comp comparable-cohort-cells rows-of)
              range-end  (month-number "2021-06")
              ;; Nobody ordered anything from January to March 2018.
              gappy      (lib/filter base-query (lib/or (lib/< created-at "2018-01-01")
                                                        (lib/>= created-at "2018-04-01")))]
          (testing "any event starts a cohort and counts as a return, up to the last order before the range's end"
            (is (= (comparable-cohort-cells
                    (expected-cohort-cells orders {:start? any?, :return? any?, :return-rule :exactly}))
                   (cells-of (orders-cohorts-analysis))))
            (testing "or up to the range's end, with the empty periods shown"
              (is (= (comparable-cohort-cells
                      (expected-cohort-cells orders {:start?      any?
                                                     :return?     any?
                                                     :return-rule :exactly
                                                     :last-period range-end}))
                     (cells-of (assoc (orders-cohorts-analysis) :cohorts.show_empty_periods true))))))
          (testing "\"or later\" counts a person in every period up to their last return"
            (is (= (comparable-cohort-cells
                    (expected-cohort-cells orders {:start? any?, :return? any?, :return-rule :or-later}))
                   (cells-of (assoc (orders-cohorts-analysis) :cohorts.return_rule "or-later")))))
          (testing "a start event and a return event"
            (doseq [return-rule [:exactly :or-later]]
              (is (= (comparable-cohort-cells
                      (expected-cohort-cells orders {:start?      #(> (:quantity %) 4)
                                                     :return?     #(< (:quantity %) 3)
                                                     :return-rule return-rule}))
                     (cells-of (assoc (orders-cohorts-analysis)
                                      :cohorts.start       {:name "Big order", :conditions [(lib/> quantity 4)]}
                                      :cohorts.return      {:name nil, :conditions [(lib/< quantity 3)]}
                                      :cohorts.return_rule (name return-rule)))))))
          (testing "a range that ends in the future observes the cohorts up to the last order"
            (is (= (comparable-cohort-cells
                    (expected-cohort-cells orders {:start? any?, :return? any?, :return-rule :exactly}))
                   (cells-of (assoc (orders-cohorts-analysis)
                                    :date_range (lib/between created-at "2016-01-01" "2100-12-31")))))
            (testing "or up to the range's end, with the empty periods shown"
              (let [end (.plusYears (java.time.LocalDate/now java.time.ZoneOffset/UTC) 1)]
                (is (= (comparable-cohort-cells
                        (expected-cohort-cells orders {:start?      any?
                                                       :return?     any?
                                                       :return-rule :exactly
                                                       :last-period (month-number (str end))}))
                       (cells-of (assoc (orders-cohorts-analysis)
                                        :date_range                 (lib/between created-at "2016-01-01" (str end))
                                        :cohorts.show_empty_periods true)))))))
          (testing "a range open at its end observes them up to the last event"
            (is (= (comparable-cohort-cells
                    (expected-cohort-cells orders {:start? any?, :return? any?, :return-rule :exactly}))
                   (cells-of (assoc (orders-cohorts-analysis) :date_range (lib/> created-at "2016-01-01"))))))
          (testing "a period nobody did anything in has its cells too"
            (is (= (comparable-cohort-cells
                    (expected-cohort-cells (orders-of gappy) {:start? any?, :return? any?, :return-rule :exactly}))
                   (cells-of (assoc (orders-cohorts-analysis) :base_query gappy)))))
          (testing "the average of the curves pools the people of the cohorts that can be observed at each offset"
            (let [expected (pooled-cohort-cells
                            (expected-cohort-cells orders {:start? any?, :return? any?, :return-rule :exactly}))
                  average  (assoc (orders-cohorts-analysis) :cohorts.view "curves", :cohorts.lines "average")
                  rows     (rows-of average)]
              (is (= (for [[offset size retained avg-events] expected]
                       [offset size retained (rounded avg-events) (rounded (/ retained size))])
                     (for [[offset size retained avg-events retention] rows]
                       [offset (long size) (long retained) (rounded avg-events) (rounded retention)])))
              (testing "\"or later\" pools the people counted up to their last return"
                (is (= (for [[offset size retained] (pooled-cohort-cells
                                                     (expected-cohort-cells orders {:start?      any?
                                                                                    :return?     any?
                                                                                    :return-rule :or-later}))]
                         [offset size retained])
                       (for [[offset size retained] (rows-of (assoc average :cohorts.return_rule "or-later"))]
                         [offset (long size) (long retained)]))))
              (testing "the table ignores the lines, which only the curves have"
                (is (= (cells-of (orders-cohorts-analysis))
                       (cells-of (assoc (orders-cohorts-analysis) :cohorts.lines "average")))))))
          (testing "the curves by date give each cell its date, also in the periods nobody did anything in"
            (let [orders  (orders-of gappy)
                  periods (into #{} (map (comp month-number second)) orders)]
              (is (contains? periods (month-number "2017-12")))
              (is (not (contains? periods (month-number "2018-02"))))
              (doseq [return-rule [:exactly :or-later]]
                (testing (str "by the " return-rule " rule")
                  (is (= (for [[cohort offset size retained avg-events retention]
                               ;; The curves have the oldest cohort first.
                               (sort-by (juxt first second)
                                        (expected-cohort-cells orders {:start?      any?
                                                                       :return?     any?
                                                                       :return-rule return-rule}))]
                           [cohort (+ cohort offset) offset size retained (rounded avg-events) (rounded retention)])
                         (for [[cohort date offset size retained avg-events retention]
                               (rows-of (assoc (orders-cohorts-analysis)
                                               :base_query          gappy
                                               :cohorts.return_rule (name return-rule)
                                               :cohorts.view        "curves"
                                               :cohorts.x_axis      "date"))]
                           [(month-number cohort) (month-number date) offset (long size) (long retained)
                            (rounded avg-events) (rounded retention)])))))))
          (testing "the saved analysis keeps its Cohorts settings"
            (let [card-id (create-analysis-card! (assoc (orders-cohorts-analysis)
                                                        :cohorts.start  {:name       "Big order"
                                                                         :conditions [(lib/> quantity 4)]}
                                                        :cohorts.view   "curves"
                                                        :cohorts.lines  "average"
                                                        :cohorts.x_axis "date"
                                                        :cohorts.values "count"))]
              (is (=? {:kind :cohorts, :granularity :month, :cohorts.return-rule :exactly
                       :cohorts.start {:name "Big order", :conditions [[:> {} some? 4]]}
                       :cohorts.view :curves, :cohorts.lines :average, :cohorts.x-axis :date, :cohorts.values :count}
                      (t2/select-one-fn :product_analysis :model/Card :id card-id)))
              (is (=? {:product_analysis {:kind "cohorts", :cohorts.return_rule "exactly", :cohorts.view "curves"
                                          :cohorts.lines "average", :cohorts.x_axis "date", :cohorts.values "count"}}
                      (mt/user-http-request :crowberto :get 200 (str "card/" card-id))))))
          (testing "the saved analysis keeps whether it shows the periods after the last event"
            (doseq [show? [true false]
                    :let  [card-id (create-analysis-card! (assoc (orders-cohorts-analysis)
                                                                 :cohorts.show_empty_periods show?))]]
              (is (=? {:cohorts.show-empty-periods show?}
                      (t2/select-one-fn :product_analysis :model/Card :id card-id)))
              (is (=? {:product_analysis {:cohorts.show_empty_periods show?}}
                      (mt/user-http-request :crowberto :get 200 (str "card/" card-id))))))
          (testing "a setting Cohorts doesn't have isn't saved"
            (let [card-id (create-analysis-card! (assoc (orders-cohorts-analysis) :habit.values "count"))]
              (is (= #{:kind :base-query :date-range :columns.person :columns.timestamp :counting :granularity
                       :cohorts.return-rule :cohorts.view :cohorts.lines :cohorts.x-axis :cohorts.values}
                     (set (keys (t2/select-one-fn :product_analysis :model/Card :id card-id)))))))
          (testing "the analysis is checked by its kind"
            (mt/user-http-request :crowberto :post 400 "card"
                                  (-> (card-with-name-and-query (mt/random-name) {})
                                      (dissoc :dataset_query)
                                      (assoc :type             "product-analysis"
                                             :product_analysis (assoc (orders-cohorts-analysis) :granularity "year"))))))))))

(deftest product-analysis-cohorts-row-limit-test
  (mt/test-drivers (analysis-drivers :cohorts)
    (mt/with-full-data-perms-for-all-users!
      (mt/with-model-cleanup [:model/Card]
        (let [card-id     (create-analysis-card! (orders-cohorts-analysis))
              card-uuid   (str (random-uuid))
              cells-query (t2/select-one-fn :dataset_query :model/Card :id card-id)]
          (t2/update! :model/Card :id card-id {:public_uuid card-uuid, :enable_embedding true})
          (mt/with-temp [:model/Dashboard     {dashboard-id :id, dashboard-uuid :public_uuid}
                         {:public_uuid (str (random-uuid)), :enable_embedding true}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id, :card_id card-id}]
            (let [secret-key (u.random/secure-hex 32)
                  token      #(jwt/sign {:resource %, :params {}} secret-key)]
              (mt/with-temporary-setting-values [enable-public-sharing    true
                                                 enable-embedding-modular true
                                                 embedding-secret-key     secret-key]
                (let [runs      [["saved"
                                  #(mt/user-http-request :crowberto :post 202 (format "card/%d/query" card-id))]
                                 ["ad-hoc"
                                  #(mt/user-http-request :crowberto :post 202 "dataset" cells-query)]
                                 ["on a dashboard"
                                  #(mt/user-http-request :crowberto :post 202
                                                         (format "dashboard/%d/dashcard/%d/card/%d/query"
                                                                 dashboard-id dashcard-id card-id))]
                                 ["public"
                                  #(client/client :get 202 (str "public/card/" card-uuid "/query"))]
                                 ["public, on a dashboard"
                                  #(client/client :get 202 (format "public/dashboard/%s/dashcard/%d/card/%d"
                                                                   dashboard-uuid dashcard-id card-id))]
                                 ["embedded"
                                  #(client/client :get 202 (str "embed/card/" (token {:question card-id}) "/query"))]
                                 ["embedded, on a dashboard"
                                  #(client/client :get 202 (format "embed/dashboard/%s/dashcard/%d/card/%d"
                                                                   (token {:dashboard dashboard-id})
                                                                   dashcard-id card-id))]]
                      all-cells (-> ((second (first runs))) :data :rows)]
                  (doseq [[run response] runs
                          :let [cells #(:data (response))]]
                    (testing (str run ": an analysis isn't held to the row limit of other aggregated queries")
                      (mt/with-temporary-setting-values [aggregated-query-row-limit   5
                                                         unaggregated-query-row-limit 5]
                        (is (=? {:rows           all-cells
                                 :rows_truncated (symbol "nil #_\"key is not present.\"")}
                                (cells)))))
                    (testing (str run ": an analysis has a row limit of its own, which keeps the newest cohorts")
                      (mt/with-temporary-setting-values [product-analysis-max-result-rows 5]
                        (is (=? {:rows           (take 5 all-cells)
                                 :rows_truncated 5}
                                (cells)))))
                    (testing (str run ": an analysis has its database's row limit")
                      (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings {:product-analysis-max-result-rows 5}}
                        (is (=? {:rows           (take 5 all-cells)
                                 :rows_truncated 5}
                                (cells))))))
                  (testing "the newest cohort comes first"
                    (is (apply >= (map (comp month-number first) all-cells)))))))))))))

(deftest product-analysis-cohorts-table-id-test
  (mt/test-drivers (analysis-drivers :cohorts)
    (mt/with-model-cleanup [:model/Card]
      (let [card-id (create-analysis-card! (orders-cohorts-analysis))]
        (testing "a saved Cohorts analysis is on its events table, though its query starts at a row generator"
          (is (= (mt/id :orders)
                 (:table_id (mt/user-http-request :crowberto :get 200 (str "card/" card-id))))))
        (testing "and stays on it when the analysis changes"
          (is (= (mt/id :orders)
                 (:table_id (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                                                  {:product_analysis (assoc (orders-cohorts-analysis)
                                                                            :granularity "week")})))))
        (mt/with-temp [:model/Card {model-id :id} {:type :model, :dataset_query (mt/mbql-query orders)}]
          (let [mp         (mt/metadata-provider)
                base-query (lib/query mp (lib.metadata/card mp model-id))
                on-model   (fn [analysis]
                             (assoc analysis
                                    :base_query        base-query
                                    :date_range        (lib/time-interval (returned-column base-query "CREATED_AT") -100 :year)
                                    :columns.person    (column-key base-query "USER_ID")
                                    :columns.timestamp (column-key base-query "CREATED_AT")))]
            (doseq [analysis [(orders-habit-analysis) (orders-cohorts-analysis)]]
              (testing (str "a saved " (:kind analysis) " analysis of a model is on the model and its table")
                (is (=? {:source_card_id model-id, :table_id (mt/id :orders)}
                        (t2/select-one :model/Card :id (create-analysis-card! (on-model analysis)))))))))))))

(deftest product-analysis-cohorts-unsupported-database-test
  (mt/test-drivers (mt/normal-driver-select {:-features [:row-generators]})
    (mt/with-model-cleanup [:model/Card]
      (testing "a database without what cohorts need refuses them when the analysis is saved"
        (is (= "This database doesn't support this kind of analysis."
               (mt/user-http-request :crowberto :post 400 "card"
                                     (-> (card-with-name-and-query (mt/random-name) {})
                                         (dissoc :dataset_query)
                                         (assoc :type             "product-analysis"
                                                :product_analysis (orders-cohorts-analysis))))))))))

(defn- orders-cohorts-state
  "A Cohorts analysis of the orders table by month, as the planner takes it: the \"exactly\" rule and no date range,
  with `settings` over them."
  [settings]
  (let [analysis (orders-cohorts-analysis)]
    (merge {:kind                :cohorts
            :base-query          (:base_query analysis)
            :columns.person      (:columns.person analysis)
            :columns.timestamp   (:columns.timestamp analysis)
            :granularity         :month
            :cohorts.return-rule :exactly}
           settings)))

(deftest product-analysis-cohorts-future-events-test
  (testing "events in the future, like a simulation's, are analyzed like those in the past"
    (mt/test-drivers (analysis-drivers :cohorts)
      (let [orders-query (:base_query (orders-cohorts-analysis))
            column       (fn [column-name] (returned-column orders-query column-name))
            orders       (mt/rows (qp/process-query
                                   (lib/with-fields orders-query (map column ["USER_ID" "CREATED_AT" "QUANTITY"]))))
            base-query   (-> orders-query
                             ;; Not 100 years: ClickHouse's `DateTime` ends in 2106.
                             (lib/expression "future" (lib/datetime-add (column "CREATED_AT") 50 :year))
                             lib/append-stage)
            future-at    (returned-column base-query "future")
            bounded      (lib/between future-at "2066-01-01" "2071-06-30")
            expected     (fn [last-period]
                           (for [[cohort & cell] (comparable-cohort-cells
                                                  (expected-cohort-cells orders {:start?      any?
                                                                                 :return?     any?
                                                                                 :return-rule :exactly
                                                                                 :last-period last-period}))]
                             (into [(+ cohort (* 12 50))] cell)))
            cells        (fn [settings]
                           (comparable-cohort-cells
                            (mt/rows (qp/process-query
                                      (lib.analysis/->mbql
                                       (orders-cohorts-state (merge {:base-query        base-query
                                                                     :columns.person    (column-key base-query "USER_ID")
                                                                     :columns.timestamp (column-key base-query "future")}
                                                                    settings)))))))]
        (doseq [[description date-range] {"with bounds"     bounded
                                          "open at its end" (lib/> future-at "2066-01-01")}]
          (testing (str "in a range " description ", up to the last event")
            (is (= (expected nil)
                   (cells {:date-range date-range})))))
        (testing "up to the range's end, with the empty periods shown"
          (is (= (expected (month-number "2021-06"))
                 (cells {:date-range bounded, :cohorts.show-empty-periods true}))))))))

(deftest product-analysis-cohorts-drill-test
  (mt/test-drivers (analysis-drivers :cohorts)
    (let [base-query (:base_query (orders-cohorts-analysis))
          state      (fn [return-rule date-range drill]
                       (orders-cohorts-state {:cohorts.return-rule return-rule
                                              :date-range          date-range
                                              :drill               drill}))]
      (doseq [return-rule [:exactly :or-later]
              date-range  [nil (lib/between (returned-column base-query "CREATED_AT") "2016-01-01" "2021-06-30")]]
        (testing (str "the " return-rule " rule, " (if date-range "in" "without") " a date range: "
                      "a cell's drill lists as many people as the cell counts")
          (let [cells-query (lib.analysis/->mbql (state return-rule date-range nil))
                cells       (mt/rows (qp/process-query cells-query))
                ;; A cell further along its row, where the two rules differ and not everyone came back.
                [cohort offset _size retained] (m/find-first (fn [[_cohort offset _size retained]]
                                                               (and (= 3 offset) (pos? retained)))
                                                             cells)
                drill-query (lib.analysis/->mbql
                             (state return-rule
                                    date-range
                                    {:type       :actors
                                     :dimensions [{:column (column-key cells-query "__mb_cohort"), :value cohort}
                                                  {:column (column-key cells-query "__mb_offset"), :value offset}]}))
                result      (qp/process-query drill-query)
                people      (mt/rows result)
                person-idx  (u/index-of #(= "USER_ID" (u/upper-case-en (:name %))) (mt/cols result))]
            (is (pos? retained))
            ;; `==`, because some databases, like ClickHouse, return the sum as a decimal.
            (is (== retained (count people)))
            (testing "each of them once"
              (is (== retained (count (distinct (map #(nth % person-idx) people))))))))
        (testing (str "the " return-rule " rule, " (if date-range "in" "without") " a date range: "
                      "a drill from the average lists the people of every cohort who came back at the offset")
          (let [average     (fn [drill]
                              (assoc (state return-rule date-range drill)
                                     :cohorts.view :curves, :cohorts.lines :average))
                cells-query (lib.analysis/->mbql (average nil))
                [offset _size retained] (m/find-first (fn [[offset]] (= offset 3))
                                                      (mt/rows (qp/process-query cells-query)))
                people      (mt/rows (qp/process-query
                                      (lib.analysis/->mbql
                                       (average {:type       :actors
                                                 :dimensions [{:column (column-key cells-query "__mb_offset")
                                                               :value  offset}]}))))]
            (is (pos? retained))
            (is (== retained (count people)))))
        (testing (str "the " return-rule " rule, " (if date-range "in" "without") " a date range: "
                      "a drill from the curves by date lists the people who came back in the cell's period")
          (let [by-date     (fn [drill]
                              (assoc (state return-rule date-range drill)
                                     :cohorts.view :curves, :cohorts.lines :each, :cohorts.x-axis :date))
                cells-query (lib.analysis/->mbql (by-date nil))
                [cohort date _offset _size retained] (m/find-first (fn [[_cohort _date offset _size retained]]
                                                                     (and (= offset 3) (pos? retained)))
                                                                   (mt/rows (qp/process-query cells-query)))
                people      (mt/rows (qp/process-query
                                      (lib.analysis/->mbql
                                       (by-date {:type       :actors
                                                 :dimensions [{:column (column-key cells-query "__mb_cohort")
                                                               :value  cohort}
                                                              {:column (column-key cells-query "__mb_date")
                                                               :value  date}]}))))]
            (is (pos? retained))
            (is (== retained (count people)))))))))

(deftest product-analysis-cohorts-by-date-timezone-test
  (mt/test-drivers (analysis-drivers :cohorts)
    (doseq [timezone    ["UTC" "America/Los_Angeles" "Asia/Tokyo"]
            ;; ClickHouse can't run a Cohorts analysis by week or month in a report timezone: it truncates to a `Date`,
            ;; which the driver then tries to convert to that timezone.
            granularity (if (= driver/*driver* :clickhouse) [:day] [:day :week :month])]
      (testing (str "by " (name granularity) " in " timezone)
        (mt/with-report-timezone-id! timezone
          (let [created-at  (returned-column (:base_query (orders-cohorts-analysis)) "CREATED_AT")
                by-date     (fn [drill]
                              (orders-cohorts-state {:granularity    granularity
                                                     ;; The clocks in Los Angeles change on March 10.
                                                     :date-range     (lib/between created-at "2019-02-01" "2019-04-30")
                                                     :cohorts.view   :curves
                                                     :cohorts.lines  :each
                                                     :cohorts.x-axis :date
                                                     :drill          drill}))
                cells-query (lib.analysis/->mbql (by-date nil))
                cells       (mt/rows (qp/process-query cells-query))
                local-date  #(t/local-date (subs % 0 10))]
            (testing "a cell's date is its cohort plus its offset"
              (is (seq cells))
              (is (= (for [[cohort _date offset] cells]
                       (u.date/add (local-date cohort) granularity offset))
                     (map (comp local-date second) cells))))
            (testing "a drill over the change of the clocks lists as many people as its cell counts"
              (let [change (t/local-date "2019-03-10")
                    [cohort date _offset _size retained]
                    (m/find-first (fn [[cohort date _offset _size retained]]
                                    (and (t/before? (local-date cohort) change (local-date date))
                                         (pos? retained)))
                                  cells)
                    people (mt/rows (qp/process-query
                                     (lib.analysis/->mbql
                                      (by-date {:type       :actors
                                                :dimensions [{:column (column-key cells-query "__mb_cohort"), :value cohort}
                                                             {:column (column-key cells-query "__mb_date")
                                                              :value  date}]}))))]
                (is (pos? retained))
                (is (== retained (count people)))))))))))

(defn- expected-group-cells
  "The cells a Cohorts analysis by month, broken out, has for `orders`, rows of user, timestamp and the breakout's
  value, when it observes the cohorts up to the month `last-period`: rows of group, offset, people, those who came
  back, their events per person and those who came back as a share of the people. Any order starts a cohort and
  counts as a return. This works them out in memory, without the planner."
  [orders {:keys [return-rule last-period]}]
  (let [people (for [[_person events] (group-by first orders)
                     :let [periods (map (comp month-number second) events)
                           cohort  (apply min periods)]]
                 {:group       (->> events (sort-by second) (keep #(nth % 2)) first)
                  :max-offset  (- last-period cohort)
                  :events      (frequencies (map #(- % cohort) periods))
                  :last-offset (- (apply max periods) cohort)})]
    (for [[group people] (group-by :group people)
          offset         (range (inc (apply max (map :max-offset people))))
          :let           [observed (filter #(<= offset (:max-offset %)) people)
                          counts   (keep #(get (:events %) offset) observed)
                          retained (case return-rule
                                     :exactly  (count counts)
                                     :or-later (count (filter #(<= offset (:last-offset %)) observed)))]]
      [group
       offset
       (count observed)
       retained
       (when (seq counts)
         (/ (reduce + counts) (count counts)))
       (/ retained (count observed))])))

(deftest product-analysis-cohorts-breakout-test
  (mt/test-drivers (analysis-drivers :cohorts)
    (let [base-query  (:base_query (orders-cohorts-analysis))
          column      (fn [column-name] (returned-column base-query column-name))
          state       (fn [return-rule breakout drill]
                        (orders-cohorts-state {:cohorts.return-rule return-rule
                                               :date-range          (lib/between (column "CREATED_AT")
                                                                                 "2016-01-01" "2021-06-30")
                                               :breakout            breakout
                                               :drill               drill}))
          orders-of   (fn [column-name]
                        (mt/rows (qp/process-query
                                  (lib/with-fields base-query [(column "USER_ID")
                                                               (column "CREATED_AT")
                                                               (column column-name)]))))
          ;; The last order's month, which is before the range's end.
          last-period (apply max (map (comp month-number second) (orders-of "QUANTITY")))
          rows-of     (fn [breakout]
                        (mt/rows (qp/process-query (lib.analysis/->mbql (state :exactly breakout nil)))))
          ;; `long`, because some databases, like ClickHouse, return a sum as a decimal.
          comparable  (fn [cells]
                        (set (for [[group offset size retained avg-events retention] cells]
                               [group offset (long size) (long retained) (rounded avg-events) (rounded retention)])))
          people      (count (distinct (map first (orders-of "QUANTITY"))))
          ;; Everyone is in their group at offset 0.
          group-sizes (fn [rows]
                        (into {} (for [[group offset size] rows :when (zero? offset)] [group (long size)])))]
      (doseq [return-rule [:exactly :or-later]]
        (testing (str "the " return-rule " rule: a group's cells count the people whose first order has its value")
          (let [cells-query (lib.analysis/->mbql (state return-rule (lib/ref (column "QUANTITY")) nil))
                cells       (mt/rows (qp/process-query cells-query))]
            (is (= (comparable (expected-group-cells (orders-of "QUANTITY") {:return-rule return-rule
                                                                             :last-period last-period}))
                   (comparable cells)))
            (testing "a cell's drill lists as many people as the cell counts"
              (let [[group offset _size retained] (m/find-first (fn [[_group offset _size retained]]
                                                                  (and (= offset 3) (pos? retained)))
                                                                cells)
                    drilled (mt/rows (qp/process-query
                                      (lib.analysis/->mbql
                                       (state return-rule (lib/ref (column "QUANTITY"))
                                              {:type       :actors
                                               :dimensions [{:column (column-key cells-query "__mb_cohort"), :value group}
                                                            {:column (column-key cells-query "__mb_offset")
                                                             :value  offset}]}))))]
                (is (some? group))
                (is (== retained (count drilled))))))))
      (testing "the people whose orders all lack the value form one group without a value"
        (let [expected (expected-group-cells (orders-of "DISCOUNT") {:return-rule :exactly, :last-period last-period})
              no-value (fn [cells] (filter (comp nil? first) cells))]
          (is (seq (no-value expected)))
          (is (= (comparable (no-value expected))
                 (comparable (no-value (rows-of (lib/ref (column "DISCOUNT")))))))))
      (testing "by the month of the first order, the groups are the cohorts"
        (is (= (set (for [[cohort offset size retained] (expected-cohort-cells (orders-of "QUANTITY")
                                                                               {:start?      any?
                                                                                :return?     any?
                                                                                :return-rule :exactly})]
                      [cohort offset size retained]))
               (set (for [[group offset size retained]
                          (rows-of (lib/with-temporal-bucket (lib/ref (column "CREATED_AT")) :month))]
                      [(month-number group) offset (long size) (long retained)])))))
      (testing "by the day of the week of the first order, the groups are the days, as integers"
        (let [sizes (group-sizes (rows-of (lib/with-temporal-bucket (lib/ref (column "CREATED_AT")) :day-of-week)))]
          (is (every? integer? (keys sizes)))
          (is (<= 2 (count sizes) 7))
          (is (= people (reduce + (vals sizes))))))
      (testing "by a binned column, the groups are the bins"
        (let [quantities (count (distinct (map #(nth % 2) (orders-of "QUANTITY"))))
              sizes      (group-sizes (rows-of (lib/with-binning (lib/ref (column "QUANTITY"))
                                                                 {:strategy :num-bins, :num-bins 10})))]
          (is (< 1 (count sizes) quantities))
          (is (= people (reduce + (vals sizes)))))))))

(deftest product-analysis-habit-extraction-breakout-test
  (mt/test-drivers (analysis-drivers :habit)
    (testing "a Habit analysis broken out by the day of the week runs, with the days as integers"
      (let [{:keys [base_query] :as analysis} (orders-habit-analysis)
            rows (mt/rows (qp/process-query
                           (lib.analysis/->mbql
                            {:kind              :habit
                             :base-query        base_query
                             :columns.person    (:columns.person analysis)
                             :columns.timestamp (:columns.timestamp analysis)
                             :granularity       :day
                             :habit.values      :count
                             :breakout          (lib/with-temporal-bucket
                                                  (lib/ref (returned-column base_query "CREATED_AT"))
                                                  :day-of-week)})))]
        (is (seq rows))
        ;; `==`, because Oracle returns the day as a decimal.
        (is (every? #(and (number? %) (== % (long %))) (map first rows)))
        (is (<= 2 (count (distinct (map first rows))) 7))))))

(deftest product-analysis-habit-breakout-value-test
  (mt/test-drivers (analysis-drivers :habit)
    (testing "a Habit analysis puts a person in the group of their first order that has a value"
      (let [{:keys [base_query] :as analysis} (orders-habit-analysis)
            column   (fn [column-name] (returned-column base_query column-name))
            orders   (mt/rows (qp/process-query
                               (lib/with-fields base_query
                                 (map column ["USER_ID" "CREATED_AT" "DISCOUNT" "QUANTITY"]))))
            expected (fn [orders]
                       (frequencies (for [[_person events] (group-by first orders)]
                                      (->> events (sort-by second) (keep #(nth % 2)) first rounded))))
            sizes    (fn [settings]
                       (reduce (fn [sizes [group _periods people]]
                                 (update sizes (rounded group) (fnil + 0) (long people)))
                               {}
                               (mt/rows (qp/process-query
                                         (lib.analysis/->mbql
                                          (merge {:kind              :habit
                                                  :base-query        base_query
                                                  :columns.person    (:columns.person analysis)
                                                  :columns.timestamp (:columns.timestamp analysis)
                                                  :granularity       :day
                                                  :habit.values      :count
                                                  :breakout          (lib/ref (column "DISCOUNT"))}
                                                 settings))))))]
        (is (pos? (get (expected orders) nil 0)))
        (is (= (expected orders)
               (sizes {})))
        (testing "among those that match the active event"
          (is (= (expected (filter #(> (nth % 3) 4) orders))
                 (sizes {:habit.active {:name "Big order", :conditions [(lib/> (column "QUANTITY") 4)]}}))))
        (testing "with a custom column that is a condition, which Oracle can't select"
          (is (= (expected orders)
                 (sizes {:base-query (lib/expression base_query "Big order" (lib/> (column "QUANTITY") 4))}))))))))

(defn- orders-lifecycle-analysis
  "A Lifecycle analysis of the orders table by month, as a request sends it."
  []
  (-> (orders-habit-analysis)
      (dissoc :habit.values)
      (assoc :kind            "lifecycle"
             :granularity     "month"
             :lifecycle.shown ["new" "returning" "resurrected" "dormant"])))

(defn- period-start
  "The first day of the period of `granularity` that `date` is in. Weeks start on Sunday."
  [date granularity]
  (case granularity
    :day   date
    :week  (t/adjust date :previous-or-same-day-of-week :sunday)
    :month (t/adjust date :first-day-of-month)))

(defn- shown-group
  "The group of a person with `events`: the value of the first one that has one in the periods shown, or else of the
  last one before them."
  [events]
  (let [{:keys [shown before]} (group-by :side (sort-by :timestamp (filter (comp some? :value) events)))]
    (:value (or (first shown) (last before)))))

(defn- expected-lifecycle
  "The result a Lifecycle analysis has for `orders`, rows of person, timestamp and a value, as a map of
  `[group period state]` to the amount. This works it out in memory, without the planner.

  `start` and `end` are the first and the last day of the range, if it has them. `amount` is what the values of a
  person's orders in one period add to the bar, and `group?` whether the value is a breakout's."
  [orders granularity {:keys [start end amount group?] :or {amount (constantly 1)}}]
  (let [next-period  #(u.date/add % granularity 1)
        before?      #(boolean (and start (not (t/after? (next-period %) start))))
        after?       #(boolean (and end (t/after? % end)))
        shown?       #(not (or (before? %) (after? %)))
        events       (for [[person timestamp value] orders
                           :let [period (period-start (t/local-date (subs timestamp 0 10)) granularity)]]
                       {:person person, :timestamp timestamp, :value value, :period period
                        :side   (cond (before? period) :before, (after? period) :after, :else :shown)})
        last-period  (apply t/max (map :period events))]
    (->> (for [[_person events]     (group-by :person events)
               :let                 [by-period (into (sorted-map) (group-by :period events))
                                     amount-in #(amount (map :value (by-period %)))
                                     group     (when group? (shown-group events))]
               [previous period nxt] (partition 3 1 (concat [nil] (keys by-period) [nil]))
               [period state amount] [[period
                                       (cond
                                         (nil? previous)                   "new"
                                         (= (next-period previous) period) "returning"
                                         :else                             "resurrected")
                                       (amount-in period)]
                                      (when (and (not= nxt (next-period period))
                                                 (t/before? period last-period))
                                        [(next-period period) "dormant" (- (amount-in period))])]
               :when                (and period (shown? period))]
           {[group period state] amount})
         (apply merge-with +))))

(defn- comparable-lifecycle
  "`rows` of a Lifecycle analysis as [[expected-lifecycle]] has them. A group that is a number is [[rounded]], and one
  that is a time is a date."
  [rows]
  (into {}
        (for [row rows
              :let [[value state period group] (reverse row)]]
          [[(if (string? group) (t/local-date (subs group 0 10)) (rounded group))
            (t/local-date (subs period 0 10))
            state]
           (long value)])))

(deftest product-analysis-lifecycle-test
  (mt/test-drivers (fast-analysis-drivers :lifecycle)
    (mt/with-full-data-perms-for-all-users!
      (mt/with-model-cleanup [:model/Card]
        (let [base-query (:base_query (orders-lifecycle-analysis))
              column     (fn [column-name] (returned-column base-query column-name))
              created-at (column "CREATED_AT")
              orders-of  (fn [query column-name]
                           (mt/rows (qp/process-query
                                     (lib/with-fields query (map column ["USER_ID" "CREATED_AT" column-name])))))
              orders     (orders-of base-query "PRODUCT_ID")
              run        (fn [settings]
                           (let [card-id (create-analysis-card! (merge (orders-lifecycle-analysis) settings))]
                             (:data (mt/user-http-request :crowberto :post 202 (format "card/%d/query" card-id)))))
              result     (comp comparable-lifecycle :rows run)
              mid-period {:start (t/local-date "2018-02-14"), :end (t/local-date "2018-07-18")}]
          (doseq [granularity [:day :week :month]]
            (testing (str "by " (name granularity))
              (is (= (expected-lifecycle orders granularity {})
                     (result {:granularity (name granularity)})))
              (testing "a period only partly in the range counts everyone active in it"
                (is (= (expected-lifecycle orders granularity mid-period)
                       (result {:granularity (name granularity)
                                :date_range  (lib/between created-at "2018-02-14" "2018-07-18")}))))
              (testing "the period tells its unit, which the chart steps by"
                (is (=? [{:name #"(?i)__mb_period", :unit (name granularity)}
                         {:name #"(?i)__mb_state"}
                         {:name #"(?i)__mb_value"}]
                        (:cols (run {:granularity (name granularity)})))))))
          (testing "the rows are in the order of their period"
            (let [periods (map first (:rows (run {})))]
              (is (= (sort periods) periods))))
          (testing "a range that is open on a side"
            (is (= (expected-lifecycle orders :month {:start (t/local-date "2018-02-15")})
                   (result {:date_range (lib/> created-at "2018-02-14")})))
            (is (= (expected-lifecycle orders :month {:end (t/local-date "2018-02-14")})
                   (result {:date_range (lib/< created-at "2018-02-15")})))
            (testing "at a time of day"
              (is (= (expected-lifecycle orders :month {:start (t/local-date "2018-02-28")})
                     (result {:date_range (lib/> (lib/with-temporal-bucket created-at :minute) "2018-02-28T10:30:00")})))))
          (testing "the states the chart hides are in the result too"
            (is (= (expected-lifecycle orders :month {})
                   (result {:lifecycle.shown ["new"]}))))
          (testing "nobody is dormant after the last period anyone was active in"
            (let [cells (keys (result {}))]
              (is (= (apply t/max (for [[_group period state] cells, :when (not= state "dormant")] period))
                     (apply t/max (map second cells))))))
          (testing "a period nobody did anything in has the people who went quiet, and the one after it has no rows"
            (let [gappy (lib/filter base-query (lib/or (lib/< created-at "2018-01-01")
                                                       (lib/>= created-at "2018-04-01")))
                  cells (result {:base_query gappy})]
              (is (= (expected-lifecycle (orders-of gappy "PRODUCT_ID") :month {})
                     cells))
              (is (= {"2018-01-01" #{"dormant"}, "2018-04-01" #{"new" "resurrected"}}
                     (-> (group-by (comp str second) (keys cells))
                         (select-keys ["2018-01-01" "2018-02-01" "2018-03-01" "2018-04-01"])
                         (update-vals #(into #{} (map peek) %)))))))
          (testing "only the active event counts"
            (is (= (expected-lifecycle (filter #(> (nth % 2) 4) (orders-of base-query "QUANTITY")) :month {})
                   (result {:lifecycle.active {:name "Big order", :conditions [(lib/> (column "QUANTITY") 4)]}}))))
          (testing "counting events"
            (is (= (expected-lifecycle orders :month (assoc mid-period :amount count))
                   (result {:counting "event", :date_range (lib/between created-at "2018-02-14" "2018-07-18")}))))
          (testing "counting sessions, with an order's product in place of one"
            (is (= (expected-lifecycle orders :month {:amount (comp count distinct)})
                   (result {:counting "session", :columns.session (column-key base-query "PRODUCT_ID")}))))
          (testing "rows without a person are left out"
            (let [nameless (-> base-query
                               (lib/expression "person" (lib/case [[(lib/> (column "QUANTITY") 2) (column "USER_ID")]]))
                               lib/append-stage)]
              (is (= (expected-lifecycle (filter #(> (nth % 2) 2) (orders-of base-query "QUANTITY")) :month {})
                     (result {:base_query        nameless
                              :date_range        (lib/time-interval (returned-column nameless "CREATED_AT") -100 :year)
                              :columns.person    (column-key nameless "person")
                              :columns.timestamp (column-key nameless "CREATED_AT")}))))))))))

(deftest product-analysis-lifecycle-breakout-test
  (mt/test-drivers (fast-analysis-drivers :lifecycle)
    (let [{:keys [base_query] :as analysis} (orders-lifecycle-analysis)
          column     (fn [column-name] (returned-column base_query column-name))
          created-at (column "CREATED_AT")
          result     (fn [settings]
                       (mt/rows (qp/process-query
                                 (lib.analysis/->mbql
                                  (merge {:kind              :lifecycle
                                          :counting          :person
                                          :base-query        base_query
                                          :columns.person    (:columns.person analysis)
                                          :columns.timestamp (:columns.timestamp analysis)
                                          :granularity       :month
                                          :breakout          (lib/ref (column "DISCOUNT"))}
                                         settings)))))
          all-orders (mt/rows (qp/process-query
                               (lib/with-fields base_query
                                 (map column ["USER_ID" "CREATED_AT" "DISCOUNT" "QUANTITY"]))))
          ;; Orders as [[expected-lifecycle]] takes them, with the group that `group-of` gives for each.
          in-groups  (fn [group-of orders]
                       (for [[person timestamp :as order] orders]
                         [person timestamp (group-of order)]))
          discount   (fn [[_person _timestamp discount]] (rounded discount))
          date       (fn [[_person timestamp]] (t/local-date (subs timestamp 0 10)))
          orders     (in-groups discount all-orders)]
      (doseq [granularity [:day :week :month]
              :let        [expected (expected-lifecycle orders granularity
                                                        {:start  (t/local-date "2018-02-14")
                                                         :end    (t/local-date "2018-07-18")
                                                         :group? true})
                           rows     (result {:granularity granularity
                                             :date-range  (lib/between created-at "2018-02-14" "2018-07-18")})]]
        (testing (str "by " (name granularity)
                      ", a person is in the group of their first value in the range, or else the last one before it")
          (is (= expected (comparable-lifecycle rows)))
          (testing "one group is the people without a value"
            (is (contains? (into #{} (map first) (keys expected)) nil)))
          (testing "the groups add up to the result without a breakout"
            (is (= (expected-lifecycle orders granularity {:start (t/local-date "2018-02-14")
                                                           :end   (t/local-date "2018-07-18")})
                   (reduce (fn [acc [[_group & cell] value]]
                             (update acc (into [nil] cell) (fnil + 0) value))
                           {}
                           (comparable-lifecycle rows)))))))
      (testing "without a date range, a person is in the group of their first value"
        (doseq [[description breakout group-of]
                [["a column" (lib/ref (column "DISCOUNT")) discount]
                 ["a month"
                  (lib/with-temporal-bucket (lib/ref created-at) :month)
                  #(period-start (date %) :month)]
                 ["a day of the week, from Sunday"
                  (lib/with-temporal-bucket (lib/ref created-at) :day-of-week)
                  #(rounded (inc (mod (t/as (date %) :day-of-week) 7)))]
                 ["a bin"
                  (lib/with-binning (lib/ref (column "QUANTITY")) {:strategy :num-bins, :num-bins 10})
                  (fn [[_person _timestamp _discount quantity]] (rounded (* 10 (quot (long quantity) 10))))]]]
          (testing (str "broken out by " description)
            (is (= (expected-lifecycle (in-groups group-of all-orders) :month {:group? true})
                   (comparable-lifecycle (result {:breakout breakout})))))))
      (testing "only the active event gives a person their group"
        (is (= (expected-lifecycle (in-groups discount (filter #(> (nth % 3) 4) all-orders)) :month {:group? true})
               (comparable-lifecycle
                (result {:lifecycle.active {:name "Big order", :conditions [(lib/> (column "QUANTITY") 4)]}})))))
      (testing "with a custom column that is a condition, which Oracle can't select"
        (is (= (expected-lifecycle orders :month {:group? true})
               (comparable-lifecycle
                (result {:base-query (lib/expression base_query "Big order" (lib/> (column "QUANTITY") 4))}))))))))

(deftest product-analysis-custom-columns-test
  (doseq [[kind clashing-names] {:habit     [["periods" "breakout" "people"]]
                                 :cohorts   [["return_offset" "last_return" "breakout"]
                                             ["last_returned" "last" "breakout"]
                                             ["group" "events" "breakout"]
                                             ["offset" "cohort" "breakout"]]
                                 :lifecycle [["period" "breakout" "sessions"]
                                             ["breakout" "sessions" "state"]]}]
    (mt/test-drivers (fast-analysis-drivers kind)
      (let [{:keys [base_query]} (orders-habit-analysis)
            column       (fn [column-name] (returned-column base_query column-name))
            person       (column "USER_ID")
            timestamp    (column "CREATED_AT")
            session      (column "PRODUCT_ID")
            result       (fn [base-query columns breakout]
                           (let [[person-key timestamp-key session-key] (map lib.metadata.column/column-unique-key columns)
                                 result (qp/process-query
                                         (lib.analysis/->mbql
                                          (cond-> {:kind                kind
                                                   :base-query          base-query
                                                   :columns.person      person-key
                                                   :columns.timestamp   timestamp-key
                                                   :columns.session     session-key
                                                   :granularity         :month
                                                   :counting            :session
                                                   :habit.values        :count
                                                   :cohorts.return-rule :or-later}
                                            breakout (assoc :breakout breakout))))]
                             {:columns (map :name (mt/cols result))
                              :rows    (frequencies (mt/rows result))}))
            custom-names (concat [["Custom person" "Custom event time" "Custom session"]
                                  ;; Each has the name of another one's column in the table.
                                  [(:name session) (:name person) (:name timestamp)]]
                                 clashing-names)]
        (doseq [breakout [nil (lib/ref (column "QUANTITY"))]
                :let     [expected (result base_query [person timestamp session] breakout)]
                [person-name timestamp-name session-name :as names] custom-names
                :let     [custom (-> base_query
                                     (lib/expression person-name (lib/+ person 1))
                                     (lib/expression timestamp-name (lib/datetime-add timestamp 0 :day))
                                     (lib/expression session-name (lib/+ session 1)))]]
          (testing (str "a " (name kind) " analysis " (when breakout "with a breakout ")
                        "is the same with custom columns named " (pr-str names))
            (is (= expected
                   (result custom (take-last 3 (lib/returned-columns custom)) breakout)))))
        (testing (str "a " (name kind) " analysis tells the person from a custom session of the same name")
          (let [breakout  (lib/ref (column "QUANTITY"))
                same-name (lib/expression base_query (:name person) (lib/+ session 1))]
            (is (= (result base_query [person timestamp session] breakout)
                   (result same-name [person timestamp (last (lib/returned-columns same-name))] breakout)))))
        (doseq [breakout-name     ["Custom breakout" "breakout"]
                [source add bucket] [;; Not `+`, which makes a decimal of an integer in ClickHouse.
                                     ["QUANTITY" #(lib/coalesce % 0) nil]
                                     ["CREATED_AT" #(lib/datetime-add % 0 :day) :year]]
                :let [custom (lib/expression base_query breakout-name (add (column source)))]]
          (testing (str "a " (name kind) " analysis can break out by " source " as a custom column named " breakout-name)
            (is (= (result base_query [person timestamp session]
                           (cond-> (lib/ref (column source)) bucket (lib/with-temporal-bucket bucket)))
                   (result custom [person timestamp session]
                           (cond-> (lib/expression-ref custom breakout-name)
                             bucket (lib/with-temporal-bucket bucket)))))))))))

(deftest product-analysis-lifecycle-drill-test
  (mt/test-drivers (fast-analysis-drivers :lifecycle)
    (let [{:keys [base_query] :as analysis} (orders-lifecycle-analysis)
          state (fn [settings]
                  (merge {:kind              :lifecycle
                          :counting          :person
                          :base-query        base_query
                          :columns.person    (:columns.person analysis)
                          :columns.timestamp (:columns.timestamp analysis)
                          :granularity       :month}
                         settings))]
      (doseq [[description settings] {"people"              {:date-range (lib/between (returned-column base_query "CREATED_AT")
                                                                                      "2018-02-14" "2018-07-18")}
                                      "people, by week"     {:granularity :week}
                                      "events"              {:counting :event}
                                      "people, broken out"  {:breakout (lib/ref (returned-column base_query "QUANTITY"))}}
              :let                   [cells-query (lib.analysis/->mbql (state settings))
                                      columns     (map :name (lib/returned-columns cells-query))
                                      cells       (mt/rows (qp/process-query cells-query))]
              lifecycle-state        ["new" "returning" "resurrected" "dormant"]
              :let                   [cell       (last (filter #(= lifecycle-state (peek (pop (vec %)))) cells))
                                      dimensions (for [[column-name value] (butlast (map vector columns cell))]
                                                   {:column (column-key cells-query column-name), :value value})
                                      result     (qp/process-query
                                                  (lib.analysis/->mbql
                                                   (state (assoc settings
                                                                 :drill {:type :actors, :dimensions dimensions}))))
                                      column-of  (fn [column-name]
                                                   (let [i (u/index-of #(= column-name (u/upper-case-en (:name %)))
                                                                       (mt/cols result))]
                                                     (map #(nth % i) (mt/rows result))))]]
        (testing (str "counting " description ", a drill into " lifecycle-state " lists the people in the bar")
          (is (some? cell))
          (is (apply distinct? (column-of "USER_ID")))
          (if (= (:counting settings) :event)
            (is (== (last cell) (reduce + (column-of "__MB_EVENTS"))))
            (is (== (abs (last cell)) (count (mt/rows result))))))))))

(defn- report-timezone-bug?
  "Whether bucketing by `granularity` in the report timezone `timezone` is known to be broken in the current driver."
  [timezone granularity]
  (case driver/*driver*
    ;; It truncates to a `Date`, which the driver then tries to convert to the timezone (QUE-1441).
    :clickhouse (contains? #{:week :month} granularity)
    ;; It truncates in UTC (QUE-1530).
    :oracle     true
    ;; The week in which the clocks change starts a day early (QUE-1533).
    :redshift   (and (= granularity :week) (= timezone "America/Los_Angeles"))
    ;; It truncates to a `DATE`, which the driver then tries to convert to the timezone (QUE-1532).
    :starburst  (= granularity :day)
    false))

(deftest product-analysis-lifecycle-timezone-test
  (mt/test-drivers (fast-analysis-drivers :lifecycle)
    (let [{:keys [base_query] :as analysis} (orders-lifecycle-analysis)]
      (doseq [timezone    ["America/Los_Angeles" "Asia/Tokyo"]
              granularity [:day :week :month]
              :when       (not (report-timezone-bug? timezone granularity))]
        (testing (str "by " (name granularity) " in " timezone)
          (mt/with-report-timezone-id! timezone
            (let [orders (mt/rows (qp/process-query
                                   (lib/with-fields base_query (map #(returned-column base_query %)
                                                                    ["USER_ID" "CREATED_AT" "PRODUCT_ID"]))))
                  rows   (mt/rows (qp/process-query
                                   (lib.analysis/->mbql
                                    {:kind              :lifecycle
                                     :counting          :person
                                     :base-query        base_query
                                     ;; The clocks in Los Angeles change on March 10.
                                     :date-range        (lib/between (returned-column base_query "CREATED_AT")
                                                                     "2019-02-01" "2019-04-30")
                                     :columns.person    (:columns.person analysis)
                                     :columns.timestamp (:columns.timestamp analysis)
                                     :granularity       granularity})))]
              (is (= (expected-lifecycle orders granularity {:start (t/local-date "2019-02-01")
                                                             :end   (t/local-date "2019-04-30")})
                     (comparable-lifecycle rows))))))))))

(deftest product-analysis-lifecycle-relative-date-range-test
  (mt/test-drivers (fast-analysis-drivers :lifecycle)
    (testing "a range relative to now, with events before, in and after it"
      (let [{:keys [base_query] :as analysis} (orders-lifecycle-analysis)
            today      (t/local-date (t/zone-id "UTC"))
            ;; The orders are from 2016 to 2020.
            base-query (-> base_query
                           (lib/expression "recent" (lib/datetime-add (returned-column base_query "CREATED_AT")
                                                                      (- (t/as today :year) 2018)
                                                                      :year))
                           lib/append-stage)
            column     (fn [column-name] (returned-column base-query column-name))
            orders     (mt/rows (qp/process-query
                                 (lib/with-fields base-query (map column ["USER_ID" "recent" "PRODUCT_ID"]))))]
        (doseq [granularity [:day :week :month]
                :let        [this-period (period-start today granularity)]
                [description date-range range-of-days]
                [["the past 3 periods"
                  (lib/time-interval (column "recent") -3 granularity)
                  {:start (u.date/add this-period granularity -3), :end (t/minus this-period (t/days 1))}]
                 ["the past 30 days"
                  (lib/time-interval (column "recent") -30 :day)
                  {:start (t/minus today (t/days 30)), :end (t/minus today (t/days 1))}]
                 ["this period"
                  (lib/time-interval (column "recent") :current granularity)
                  {:start this-period, :end this-period}]]]
          (testing (str "by " (name granularity) ", " description)
            (is (= (expected-lifecycle orders granularity range-of-days)
                   (comparable-lifecycle
                    (mt/rows (qp/process-query
                              (lib.analysis/->mbql
                               {:kind              :lifecycle
                                :counting          :person
                                :base-query        base-query
                                :date-range        date-range
                                :columns.person    (:columns.person analysis)
                                :columns.timestamp (column-key base-query "recent")
                                :granularity       granularity}))))))))))))

(deftest product-analysis-lifecycle-date-column-test
  (mt/test-drivers (analysis-drivers :lifecycle)
    (testing "the Event time column can be a date, and the Person column a string"
      (let [mp         (mt/metadata-provider)
            base-query (lib/query mp (lib.metadata/table mp (mt/id :people)))
            column     (fn [column-name] (returned-column base-query column-name))
            people     (mt/rows (qp/process-query
                                 (lib/with-fields base-query (map column ["STATE" "BIRTH_DATE" "ID"]))))]
        (doseq [granularity [:day :week :month]]
          (testing (str "by " (name granularity))
            (is (= (expected-lifecycle people granularity {:start (t/local-date "1980-02-14")
                                                           :end   (t/local-date "1981-07-18")})
                   (comparable-lifecycle
                    (mt/rows (qp/process-query
                              (lib.analysis/->mbql
                               {:kind              :lifecycle
                                :counting          :person
                                :base-query        base-query
                                :date-range        (lib/between (column "BIRTH_DATE") "1980-02-14" "1981-07-18")
                                :columns.person    (column-key base-query "STATE")
                                :columns.timestamp (column-key base-query "BIRTH_DATE")
                                :granularity       granularity}))))))))))))

(deftest product-analysis-lifecycle-unsupported-database-test
  (mt/test-drivers (mt/normal-driver-select {:-features [:stage-ctes]})
    (mt/with-model-cleanup [:model/Card]
      (testing "a database without what Lifecycle needs refuses it when the analysis is saved"
        (is (= "This database doesn't support this kind of analysis."
               (mt/user-http-request :crowberto :post 400 "card"
                                     (-> (card-with-name-and-query (mt/random-name) {})
                                         (dissoc :dataset_query)
                                         (assoc :type             "product-analysis"
                                                :product_analysis (orders-lifecycle-analysis))))))))))

(deftest ^:parallel product-analysis-date-range-bounds-test
  (testing "the planner finds the bounds of the date ranges the API turns into conditions"
    (let [mp         (mt/metadata-provider)
          query      (lib/query mp (lib.metadata/table mp (mt/id :orders)))
          created-at (lib/ref (lib.metadata/field mp (mt/id :orders :created_at)))
          bounds     (fn [date-range]
                       (lib.analysis/date-range-bounds
                        query (params.dates/date-string->filter date-range created-at)))]
      (doseq [date-range ["past30days" "past30days~" "next2weeks" "thismonth" "past3months-from-1years"
                          "lastweek" "lastmonth" "lastyear" "yesterday" "today"
                          "2024-01-01~2024-03-31" "2024-01-01"]]
        (testing date-range
          (is (=? {:start some?, :end some?}
                  (bounds date-range)))))
      (testing "but for a range that is open on a side, or isn't one span"
        (doseq [date-range ["~2024-01-01" "2024-01-01~" "exclude-days-Mon"]]
          (testing date-range
            (is (nil? (bounds date-range)))))))))

(deftest card-write-entity-id-test
  (testing "PUT and DELETE /api/card/:id accept an entity id"
    (mt/with-temp [:model/Card {card-id :id entity-id :entity_id} {:name "Entity id card"}]
      (testing "PUT"
        (is (=? {:id card-id :name "Renamed by entity id"}
                (mt/user-http-request :crowberto :put 200 (str "card/" entity-id) {:name "Renamed by entity id"}))))
      (testing "an unknown entity id is a 404"
        (is (= "Not found."
               (mt/user-http-request :crowberto :put 404 "card/aaaaaaaaaaaaaaaaaaaaa" {:name "x"}))))
      (testing "DELETE"
        (mt/user-http-request :crowberto :delete 204 (str "card/" entity-id))
        (is (not (t2/exists? :model/Card :id card-id)))))))
