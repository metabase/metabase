(ns metabase.public-sharing-rest.api-test
  "Tests for `api/public/` (public links) endpoints."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.public-sharing-rest.api-test]}}}}}}
  (:require
   [buddy.sign.jwt :as jwt]
   [clojure.data.csv :as csv]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [dk.ative.docjure.spreadsheet :as spreadsheet]
   [malli.core :as mc]
   [malli.transform :as mtx]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.analytics.stats :as stats]
   [metabase.api.common :as api]
   [metabase.app-db.encryption-test-util :as encryption-tu]
   [metabase.dashboards-rest.api-test :as api.dashboard-test]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.parameters.chain-filter-test :as chain-filter-test]
   [metabase.parameters.custom-values :as custom-values]
   [metabase.permissions.models.permissions :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.public-sharing-rest.api :as api.public]
   [metabase.public-sharing.core :as public-sharing]
   [metabase.queries-rest.api.card-test :as api.card-test]
   [metabase.query-processor.card :as qp.card]
   [metabase.query-processor.card-test :as qp.card-test]
   [metabase.query-processor.core :as qp]
   [metabase.query-processor.middleware.process-userland-query-test :as process-userland-query-test]
   [metabase.query-processor.pivot.test-util :as api.pivots]
   [metabase.server.instance :as server.instance]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [metabase.test.util :as tu]
   [metabase.tiles.api-test :as tiles.api-test]
   [metabase.util :as u]
   [metabase.util.encryption :as encryption]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr]
   [metabase.util.random :as u.random]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [throttle.core :as throttle]
   [toucan2.core :as t2])
  (:import
   (java.io ByteArrayInputStream)))

(set! *warn-on-reflection* true)

;;; --------------------------------------------------- Helper Fns ---------------------------------------------------

(defn- field-effective-type
  "A Field's `:effective_type` as the API returns it. It varies with the driver,
  so a `:param_fields` expectation reads it rather than naming a value."
  [field-id]
  (u/qualified-name (t2/select-one-fn :effective_type :model/Field :id field-id)))

(defn- categories-id-target
  "The `:target` a `:param_fields` entry for `venues.category_id` carries: the
  Categories primary key in public columns, with the `:name_field` that labels its
  values. A public parameter widget cannot remap an FK's values without it."
  []
  {:id                 (mt/id :categories :id)
   :table_id           (mt/id :categories)
   :display_name       "ID"
   :base_type          "type/BigInteger"
   :effective_type     (field-effective-type (mt/id :categories :id))
   :settings           nil
   :name               "ID"
   :semantic_type      "type/PK"
   :has_field_values   "none"
   :fk_target_field_id nil
   :name_field         {:id                 (mt/id :categories :name)
                        :table_id           (mt/id :categories)
                        :display_name       "Name"
                        :base_type          "type/Text"
                        :effective_type     (field-effective-type (mt/id :categories :name))
                        :settings           nil
                        :name               "NAME"
                        :semantic_type      "type/Name"
                        :has_field_values   "list"
                        :fk_target_field_id nil}})

(defn- shared-obj []
  {:public_uuid       (str (random-uuid))
   :made_public_by_id (mt/user->id :crowberto)})

(defn do-with-temp-public-card [m f]
  (let [m (merge (when-not (:dataset_query m)
                   {:dataset_query (mt/mbql-query venues {:aggregation [[:count]]})})
                 (when-not (:parameters m)
                   {:parameters [{:name                 "Static Category",
                                  :slug                 "static_category"
                                  :id                   "_STATIC_CATEGORY_",
                                  :type                 "category",
                                  :values_source_type   "static-list"
                                  :values_source_config {:values ["African" "American" "Asian"]}}]})
                 (shared-obj)
                 m)]
    (mt/with-temp [:model/Card card m]
      ;; add :public_uuid back in to the value that gets bound because it might not come back from post-select if
      ;; public sharing is disabled; but we still want to test it
      (f (assoc card :public_uuid (:public_uuid m))))))

(defmacro with-temp-public-card {:style/indent 1} [[binding & [card]] & body]
  `(do-with-temp-public-card
    ~card
    (fn [~binding]
      ~@body)))

(defn do-with-temp-public-dashboard
  [m f]
  (let [m (merge
           (when-not (:parameters m)
             {:parameters [{:id      "_VENUE_ID_"
                            :name    "Venue ID"
                            :slug    "venue_id"
                            :type    "id"
                            :target  [:dimension (mt/id :venues :id)] ; this is wrong, we have never allowed [:dimension <id>] ...
                            :default nil}]})
           (shared-obj)
           m)]
    (mt/with-temp [:model/Dashboard dashboard m]
      (f (assoc dashboard :public_uuid (:public_uuid m))))))

(defmacro with-temp-public-dashboard {:style/indent 1} [[binding & [dashboard]] & body]
  `(do-with-temp-public-dashboard
    ~dashboard
    (fn [~binding]
      ~@body)))

;;; ------------------------------------- public_uuid encryption + prefix -------------------------------------

(def ^:private encryption-test-secret-key "public-uuid-encryption-test-key")

(use-fixtures :once
  (encryption-tu/with-encrypted-app-db-fixture (encryption/secret-key->hash encryption-test-secret-key)))

(defn- raw-public-uuid
  "Read the `public_uuid` column straight from the DB (raw ciphertext), bypassing the model's decrypting transform."
  [model id]
  (:public_uuid (t2/query-one {:select [:public_uuid] :from [(t2/table-name model)] :where [:= :id id]})))

(defn- raw-public-uuid-prefix
  [model id]
  (:public_uuid_prefix (t2/query-one {:select [:public_uuid_prefix] :from [(t2/table-name model)] :where [:= :id id]})))

(defn- set-raw-public-uuid!
  "Forge a public link via raw SQL: write a plaintext `public_uuid` (and a matching prefix so the lookup would find it),
  bypassing the model's encrypting transform."
  [model id value]
  (t2/query {:update (t2/table-name model)
             :set    {:public_uuid        value
                      :public_uuid_prefix (public-sharing/public-uuid-prefix value)}
             :where  [:= :id id]}))

(defn- assert-public-uuid-lifecycle!
  "For an already-created UNSHARED `model` row `id` (no public_uuid), exercise share / unrelated-update-while-disabled /
  unshare and assert `public_uuid` stays encrypted at rest while `public_uuid_prefix` always tracks it. Runs inside a
  secret-key + public-sharing-enabled context."
  [model id]
  (testing "a row with no public_uuid has no prefix"
    (is (nil? (raw-public-uuid model id)))
    (is (nil? (raw-public-uuid-prefix model id))))
  (let [uuid (str (random-uuid))]
    (testing "sharing encrypts the uuid at rest and derives the prefix"
      (t2/update! model :id id {:public_uuid uuid})
      (let [raw (raw-public-uuid model id)]
        (is (encryption/decryptable-string? raw) "public_uuid is stored as ciphertext")
        (is (not= uuid raw) "public_uuid is not stored in plaintext")
        (is (= uuid (encryption/maybe-decrypt raw)) "and decrypts back to the uuid"))
      (is (= (subs uuid 0 public-sharing/public-uuid-prefix-length) (raw-public-uuid-prefix model id))
          "prefix is the plaintext leading characters of the uuid")
      (is (= id (public-sharing/public-uuid->id model uuid)) "resolves by uuid via the prefix lookup"))
    (testing "an unrelated update while public sharing is disabled leaves uuid + prefix intact"
      (mt/with-temporary-setting-values [enable-public-sharing false]
        (t2/update! model :id id {:name "renamed while unshared"}))
      (is (= uuid (encryption/maybe-decrypt (raw-public-uuid model id))) "public_uuid untouched")
      (is (= (subs uuid 0 public-sharing/public-uuid-prefix-length) (raw-public-uuid-prefix model id))
          "prefix untouched")
      (is (= id (public-sharing/public-uuid->id model uuid)) "still resolves"))
    (testing "unsharing clears uuid + prefix"
      (t2/update! model :id id {:public_uuid nil})
      (is (nil? (raw-public-uuid model id)))
      (is (nil? (raw-public-uuid-prefix model id)))
      (is (nil? (public-sharing/public-uuid->id model uuid)) "no longer resolves"))))

(deftest ^:synchronized card-public-uuid-encryption-lifecycle-test
  (encryption-tu/with-encrypted-app-db
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card {id :id} {}]
        (assert-public-uuid-lifecycle! :model/Card id)))))

(deftest ^:synchronized dashboard-public-uuid-encryption-lifecycle-test
  (encryption-tu/with-encrypted-app-db
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Dashboard {id :id} {}]
        (assert-public-uuid-lifecycle! :model/Dashboard id)))))

(deftest ^:synchronized document-public-uuid-encryption-lifecycle-test
  (encryption-tu/with-encrypted-app-db
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Document {id :id} {:name "Signature Doc"}]
        (assert-public-uuid-lifecycle! :model/Document id)))))

(deftest ^:synchronized action-public-uuid-encryption-lifecycle-test
  (encryption-tu/with-encrypted-app-db
    (mt/with-actions-enabled
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/with-actions [{action-id :action-id} {}]
          ;; with-actions creates the action already shared; unshare it so the lifecycle starts from a clean slate
          (t2/update! :model/Action :id action-id {:public_uuid nil})
          (assert-public-uuid-lifecycle! :model/Action action-id))))))

(deftest ^:synchronized public-uuid-resolves-via-endpoint-test
  (testing "GET /api/public/... resolves a shared entity by its uuid through the prefix lookup"
    (encryption-tu/with-encrypted-app-db
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (with-temp-public-card [{uuid :public_uuid, card-id :id}]
          (is (= card-id (:id (mt/client :get 200 (str "public/card/" uuid))))))
        (with-temp-public-dashboard [{uuid :public_uuid, dashboard-id :id}]
          (is (= dashboard-id (:id (mt/client :get 200 (str "public/dashboard/" uuid))))))))))

(deftest ^:synchronized public-uuid-prefix-lookup-is-bound-test
  (testing "GHY-4587: every shared model resolves by its uuid through the bound prefix lookup"
    (encryption-tu/with-encrypted-app-db
      (mt/with-actions-enabled
        (mt/with-temporary-setting-values [enable-public-sharing true]
          (with-temp-public-card [{uuid :public_uuid, card-id :id}]
            (is (= card-id (:id (mt/client :get 200 (str "public/card/" uuid)))))
            (is (= card-id (:id (public-sharing/public-uuid->model :model/Card uuid)))))
          (with-temp-public-dashboard [{uuid :public_uuid, dashboard-id :id}]
            (is (= dashboard-id (:id (mt/client :get 200 (str "public/dashboard/" uuid)))))
            (is (= dashboard-id (:id (public-sharing/public-uuid->model :model/Dashboard uuid)))))
          (let [{uuid :public_uuid, :as action-opts} (shared-obj)]
            (mt/with-actions [{action-id :action-id} action-opts]
              (is (= action-id (:id (mt/client :get 200 (str "public/action/" uuid)))))
              (is (= action-id (:id (public-sharing/public-uuid->model :model/Action uuid))))))
          (mt/with-temp [:model/Document {uuid :public_uuid, document-id :id} (merge {:name "Shared Doc"} (shared-obj))]
            (is (= document-id (:id (mt/client :get 200 (str "public/document/" uuid)))))
            (is (= document-id (:id (public-sharing/public-uuid->model :model/Document uuid))))))))))

(defn- assert-forged-plaintext-does-not-resolve!
  [model id]
  (let [uuid (str (random-uuid))]
    (t2/update! model :id id {:public_uuid uuid})
    (is (= id (public-sharing/public-uuid->id model uuid)) "a genuine encrypted public_uuid resolves")
    (let [forged (str (random-uuid))]
      (set-raw-public-uuid! model id forged)
      (is (thrown? Exception (public-sharing/public-uuid->id model forged))
          "a plaintext public_uuid forged via raw SQL fails the strict read instead of resolving")
      (set-raw-public-uuid! model id nil))))

(deftest ^:synchronized forged-plaintext-public-uuid-does-not-resolve-test
  (encryption-tu/with-encrypted-app-db
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (assert-forged-plaintext-does-not-resolve! :model/Card card-id))
      (mt/with-temp [:model/Dashboard {dash-id :id} {}]
        (assert-forged-plaintext-does-not-resolve! :model/Dashboard dash-id)))))

(defn- venues-query
  []
  {:database (mt/id)
   :type     :query
   :query    {:source-table (mt/id :people)
              :fields [[:field (mt/id :people :id) nil]
                       [:field (mt/id :people :state) nil]
                       [:field (mt/id :people :latitude) nil]
                       [:field (mt/id :people :longitude) nil]]}})

(defn add-card-to-dashboard! [card dashboard & {parameter-mappings :parameter_mappings, :as kvs}]
  (first (t2/insert-returning-instances! :model/DashboardCard (merge {:dashboard_id       (u/the-id dashboard)
                                                                      :card_id            (u/the-id card)
                                                                      :row                0
                                                                      :col                0
                                                                      :size_x             4
                                                                      :size_y             4
                                                                      :parameter_mappings (or parameter-mappings
                                                                                              [{:parameter_id "_VENUE_ID_"
                                                                                                :card_id      (u/the-id card)
                                                                                                :target       [:dimension [:field (mt/id :venues :id) nil]]}])}
                                                                     kvs))))

;; TODO -- we can probably use [[metabase.dashboards-rest.api-test/with-chain-filter-fixtures]] for mocking this stuff
;; instead since it does mostly the same stuff anyway
(defmacro with-temp-public-dashboard-and-card
  {:style/indent 1}
  [[dashboard-binding card-binding & [dashcard-binding]] & body]
  (let [dashcard-binding (or dashcard-binding (gensym "dashcard"))]
    `(with-temp-public-dashboard [dash#]
       (with-temp-public-card [card#]
         (let [~dashboard-binding dash#
               ~card-binding      card#
               ~dashcard-binding  (add-card-to-dashboard! card# dash#)]
           ~@body)))))

;;; ------------------------------------------- GET /api/public/card/:uuid -------------------------------------------

(deftest fetch-card-test
  (testing "GET /api/public/card/:uuid"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      ;; TODO -- shouldn't this return a 404? I guess it's because we're 'genericizing' all the errors in public
      ;; endpoints in [[metabase.server.middleware.exceptions/genericize-exceptions]]
      (testing "should return 400 if Card doesn't exist"
        (is (= "Not found."
               (client/client :get 404 (str "public/card/" (random-uuid))))))
      (with-temp-public-card [{uuid :public_uuid, card-id :id}]
        (testing "Happy path -- should be able to fetch the Card"
          (client/client :get 200 (str "public/card/" uuid)))
        (testing "Check that we cannot fetch a public Card if public sharing is disabled"
          (mt/with-temporary-setting-values [enable-public-sharing false]
            (is (= "An error occurred."
                   (client/client :get 400 (str "public/card/" uuid))))))
        (testing "Check that we cannot fetch a public Card that has been archived"
          (mt/with-temp-vals-in-db :model/Card card-id {:archived true}
            (is (= "Not found."
                   (client/client :get 404 (str "public/card/" uuid))))))))))

(deftest fetch-card-strips-dataset-query-test
  (testing "GET /api/public/card/:uuid replaces the Card's query with a blank query so its contents are not exposed"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-temp-public-card [{uuid :public_uuid}]
        (let [{:keys [dataset_query]} (client/client :get 200 (str "public/card/" uuid))]
          (is (=? {:lib/type "mbql/query"
                   :database (mt/id)
                   :stages   [{:lib/type     "mbql.stage/mbql"
                               :source-table (mt/id :venues)
                               :aggregation  [["count" {:lib/uuid string?}]]}]}
                  dataset_query)))))))

(deftest fetch-card-strips-native-query-test
  (testing "GET /api/public/card/:uuid strips the native query text and its template tags"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/NativeQuerySnippet snippet {:name "greeting" :content "'hello'"}]
        (with-temp-public-card
         [{uuid :public_uuid}
          (let [mp (mt/metadata-provider)]
            {:dataset_query
             (-> (lib/native-query mp "SELECT {{snippet: greeting}} FROM venues WHERE {{price}}")
                 (lib/with-template-tags
                   {"price"             {:id           "_PRICE_"
                                         :name         "price"
                                         :display-name "Price"
                                         :type         :dimension
                                         :field-id     (mt/id :venues :price)
                                         :widget-type  :category}
                    "snippet: greeting" {:type         :snippet
                                         :name         "snippet: greeting"
                                         :id           (str (random-uuid))
                                         :snippet-name "greeting"
                                         :display-name "Snippet: Greeting"
                                         :snippet-id   (:id snippet)}}))})]
          (let [{:keys [dataset_query]} (client/client :get 200 (str "public/card/" uuid))]
            (is (= {:lib/type "mbql/query"
                    :database (mt/id)
                    :stages   [{:lib/type "mbql.stage/native"
                                :native   "-"}]}
                   dataset_query))))))))

(deftest fetch-dashboard-strips-dataset-query-test
  (testing "GET /api/public/dashboard/:uuid replaces each Card's query with a blank query so its contents are not exposed"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-temp-public-dashboard-and-card [dash _card]
        (let [response (client/client :get 200 (str "public/dashboard/" (:public_uuid dash)))]
          (is (=? {:lib/type "mbql/query"
                   :database (mt/id)
                   :stages   [{:lib/type     "mbql.stage/mbql"
                               :source-table (mt/id :venues)
                               :aggregation  [["count" {:lib/uuid string?}]]}]}
                  (-> response :dashcards first :card :dataset_query))))))))

(defn- count-query-on
  "A query that counts the rows of `table-kw`."
  [table-kw]
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id table-kw)))
        (lib/aggregate (lib/count)))))

(defn- fetch-public-dashboard-on-tables!
  "The response of `GET /api/public/dashboard/:uuid` and its statement count, for a dashboard with one Card on each of
  `table-kws`, fetched with no user."
  [table-kws]
  (mt/with-model-cleanup [:model/Card]
    (with-temp-public-dashboard [dash]
      (doseq [table-kw table-kws]
        (add-card-to-dashboard! (t2/insert-returning-instance! :model/Card
                                                               {:name                   "Count"
                                                                :type                   :question
                                                                :creator_id             (mt/user->id :crowberto)
                                                                :database_id            (mt/id)
                                                                :dataset_query          (count-query-on table-kw)
                                                                :display                "table"
                                                                :visualization_settings {}})
                                dash))
      (let [url      (str "public/dashboard/" (:public_uuid dash))
            response (atom nil)
            n        (events.tu/real-statement-count! #(reset! response (client/client :get 200 url)))]
        {:response @response :statements n}))))

(deftest fetch-dashboard-statement-count-test
  (testing "GET /api/public/dashboard/:uuid costs the same number of statements for cards on more tables"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (fetch-public-dashboard-on-tables! [:venues :users])
      (is (= 4 (count (:dashcards (:response (fetch-public-dashboard-on-tables! [:venues :users :checkins :categories]))))))
      (is (= (:statements (fetch-public-dashboard-on-tables! [:venues]))
             (:statements (fetch-public-dashboard-on-tables! [:venues :users :checkins :categories])))))))

(deftest fetch-dashboard-blank-queries-on-several-tables-test
  (testing "GET /api/public/dashboard/:uuid blanks each Card's query to its own source table and keeps the same keys"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (let [table-kws [:venues :users :checkins]
            {:keys [response]} (fetch-public-dashboard-on-tables! table-kws)
            stage-of  #(:source-table (first (get-in % [:card :dataset_query :stages])))
            dashcards (sort-by stage-of (:dashcards response))]
        (is (= (sort (map #(mt/id %) table-kws))
               (map stage-of dashcards)))
        (doseq [dashcard dashcards]
          (is (= #{:id :name :description :display :visualization_settings :parameters :entity_id :dataset_query}
                 (set (keys (:card dashcard)))))
          (is (=? [["count" {:lib/uuid string?}]]
                  (:aggregation (first (get-in dashcard [:card :dataset_query :stages]))))))))))

(deftest public-queries-are-counted-test
  (testing "GET /api/public/card/:uuid/query counts as a public query"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-temp-public-card [{uuid :public_uuid}]
        (testing "should increment the public link query count when fetching a public Card"
          (let [get-qe-count (fn get-qe-count [] (get-in (#'stats/->snowplow-grouped-metric-info)
                                                         [:query-executions :public_link]))
                qe-count-before (get-qe-count)]
            (client/client :get 202 (str "public/card/" uuid "/query"))
            ;; The qe-count gets incremented asynchronously, so we need to poll until it's updated.
            ;; We poll for 300ms, which should be enough time for the count to be updated.
            ;; Once the qe-count is updated the test will pass, and stop polling.
            ;; If it's not updated within 300ms, the test will fail.
            (testing "the count should be incremented within 300 ms:"
              (is (tu/poll-until 300 (> (get-qe-count) qe-count-before))))))))))

(defn card-with-snippet-and-card-template-tags []
  {:enable_embedding true
   :dataset_query
   {:database (mt/id)
    :type     :native
    :native   {:query         "select {{snippet: all}} from {{#1-card}}"
               :template-tags {:a           {:type         "date"
                                             :name         "a"
                                             :display-name "a"
                                             :id           "a"
                                             :default      "A TAG"}
                               "snippet: all" {:type         :snippet,
                                               :name         "snippet: all",
                                               :id           (str (random-uuid)),
                                               :snippet-name "all",
                                               :display-name "Snippet: All",
                                               :snippet-id   1}
                               "1-card"       {:type         :card,
                                               :name         "1-card",
                                               :id           (str (random-uuid)),
                                               :display-name "1 Card",
                                               :card-id      1}}}}
   :embedding_params {:a "enabled"}})

(defn card-with-embedded-params []
  {:enable_embedding true
   :dataset_query    {:database (mt/id)
                      :type     :native
                      :native   {:query         "SELECT 1"
                                 :template-tags {:a {:type "date", :name "a", :display_name "a" :id "a" :default "A TAG"}
                                                 :b {:type "date", :name "b", :display_name "b" :id "b" :default "B TAG"}
                                                 :c {:type "date", :name "c", :display_name "c" :id "c" :default "C TAG"}
                                                 :d {:type "date", :name "d", :display_name "d" :id "d" :default "D TAG"}}}}
   :parameters       [{:type "date", :name "a", :id "a" :default "A param"}
                      {:type "date", :name "b", :id "b" :default "B param"}
                      {:type "date", :name "c", :id "c" :default "C param"
                       :values_source_type "static-list" :values_source_config {:values ["BBQ" "Bakery" "Bar"]}}]
   :embedding_params {:a "locked", :b "disabled", :c "enabled", :d "enabled"}})

(deftest get-card-parameters-should-work-with-legacy-template-tags
  ;; in 44 we added card.parameters but we didn't migrate template-tags to parameters
  ;; because doing such migration is costly.
  ;; so there are cards where some parameters in template-tags does not exist in card.parameters
  ;; that why we need to keep concat both of them then dedupe by id
  (testing "parameters should get from both template-tags and card.parameters"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card card (assoc (card-with-embedded-params) :public_uuid (str (random-uuid)))]
        (is (= [{:type         "date/single",
                 :name         "a",
                 :id           "a",
                 :default      "A TAG",
                 :target       ["variable" ["template-tag" "a"]],
                 :slug         "a"
                 :required     false}
                {:type         "date/single",
                 :name         "b",
                 :id           "b",
                 :default      "B TAG",
                 :target       ["variable" ["template-tag" "b"]],
                 :slug         "b"
                 :required     false}
                ;; the parameter with id = "c" exists in both card.parameters and tempalte-tags should have info
                ;; merge of both places
                {:type                 "date/single",
                 :name                 "c",
                 :slug                 "c",
                 ;; order importance: the default from template-tag is in the final result
                 :default              "C TAG",
                 :required             false
                 :values_source_type   "static-list",
                 :id                   "c",
                 :target               ["variable" ["template-tag" "c"]],
                 :values_source_config {:values ["BBQ" "Bakery" "Bar"]}}
                ;; the parameter id = "d" is in template-tags, but not card.parameters,
                ;; when fetching card we should get it returned
                {:id       "d",
                 :type     "date/single",
                 :target   ["variable" ["template-tag" "d"]],
                 :name     "d",
                 :slug     "d",
                 :default  "D TAG"
                 :required false}]
               (:parameters (client/client :get 200 (str "public/card/" (:public_uuid card))))))))))

(deftest get-card-parameters-should-exclude-non-parameter-template-tags
  ;; in 44 we added card.parameters but we didn't migrate template-tags to parameters
  ;; because doing such migration is costly.
  ;; so there are cards where some parameters in template-tags does not exist in card.parameters
  ;; that why we need to keep concat both of them, but exclude non-parameter template-tags
  (testing "parameters should exclude non-parameter template-tags"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card card (assoc (card-with-snippet-and-card-template-tags) :public_uuid (str (random-uuid)))]
        (is (= [; this corresponds to the only template tag that is a parameter
                {:type         "date/single",
                 :name         "a",
                 :id           "a",
                 :default      "A TAG",
                 :target       ["variable" ["template-tag" "a"]],
                 :slug         "a"
                 :required     false}]
               (:parameters (client/client :get 200 (str "public/card/" (:public_uuid card))))))))))

;;; ------------------------- GET /api/public/card/:uuid/query (and JSON/CSV/XSLX versions) --------------------------

(defn card-query-url
  "Generate a query URL for an public Card"
  [card response-format-route-suffix]
  {:pre [(#{"" "/json" "/csv" "/xlsx"} response-format-route-suffix)]}
  (str "public/card/" (:public_uuid card) "/query" response-format-route-suffix))

(deftest check-that-we--cannot--execute-a-publiccard-if-the-setting-is-disabled
  (mt/with-temporary-setting-values [enable-public-sharing false]
    (with-temp-public-card [{uuid :public_uuid}]
      (is (= "An error occurred."
             (client/client :get 400 (str "public/card/" uuid "/query")))))))

(deftest check-that-we-get-a-404-if-the-publiccard-doesn-t-exist-query
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (is (= "Not found."
           (client/client :get 404 (str "public/card/" (random-uuid) "/query"))))))

(deftest check-that-we--cannot--execute-a-publiccard-if-the-card-has-been-archived
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (with-temp-public-card [{uuid :public_uuid} {:archived true}]
      (is (= "Not found."
             (client/client :get 404 (str "public/card/" uuid "/query")))))))

(defn- parse-xlsx-response [response]
  (->> (ByteArrayInputStream. response)
       spreadsheet/load-workbook
       (spreadsheet/select-sheet "Query result")
       (spreadsheet/select-columns {:A :col})))

(deftest execute-public-card-test
  (testing "GET /api/public/card/:uuid/query"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-temp-public-card [{uuid :public_uuid}]
        (testing "Default :api response format"
          (is (= [[100]]
                 (mt/rows (client/client :get 202 (str "public/card/" uuid "/query"))))))
        (testing ":json download response format"
          (is (= [{:Count "100"}]
                 (client/client :get 200 (str "public/card/" uuid "/query/json?format_rows=true")))))
        (testing ":csv download response format"
          (is (= "Count\n100\n"
                 (u/strip-bom (client/client :get 200 (str "public/card/" uuid "/query/csv?format_rows=true"), :format :csv)))))
        (testing ":xlsx download response format"
          (is (= [{:col "Count"} {:col 100.0}]
                 (parse-xlsx-response
                  (client/client :get 200 (str "public/card/" uuid "/query/xlsx?format_rows=true"))))))))))

(deftest execute-public-card-with-snippet-test
  (testing "GET /api/public/card/:uuid/query resolves {{snippet: name}} snippets at execution time"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/NativeQuerySnippet snippet {:name "greeting" :content "'hello'"}]
        (with-temp-public-card
         [{uuid :public_uuid}
          {:dataset_query
           (lib/with-template-tags
             (lib/native-query (mt/metadata-provider) "select {{snippet: greeting}}")
             {"snippet: greeting" {:type         :snippet
                                   :name         "snippet: greeting"
                                   :id           (str (random-uuid))
                                   :snippet-name "greeting"
                                   :display-name "Snippet: Greeting"
                                   :snippet-id   (:id snippet)}})}]
          (is (= [["hello"]] (mt/rows (client/client :get 202 (str "public/card/" uuid "/query"))))))))))

(deftest execute-public-card-with-referenced-card-template-tag-test
  (testing "GET /api/public/card/:uuid/query resolves {{#<id>}} referenced-card template tags at execution time"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card ref-card {:dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1 AS n")}]
        (let [tag-name (str (:id ref-card) "-ref")]
          (with-temp-public-card
           [{uuid :public_uuid}
            {:dataset_query
             (lib/with-template-tags
               (lib/native-query (mt/metadata-provider) (format "select * from {{#%s}}" tag-name))
               {tag-name {:type         :card
                          :name         tag-name
                          :id           (str (random-uuid))
                          :display-name "Referenced card"
                          :card-id      (:id ref-card)}})}]
            (is (= [[1]] (mt/rows (client/client :get 202 (str "public/card/" uuid "/query")))))))))))

(deftest execute-public-card-with-multi-value-parameter-test
  (testing "GET /api/public/card/:uuid/query resolves a multi-value (IN (...)) field-filter parameter"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-temp-public-card
       [{uuid :public_uuid}
        (let [mp (mt/metadata-provider)]
          {:dataset_query
           (lib/with-template-tags
             (lib/native-query mp "SELECT count(*) FROM venues WHERE {{price}}")
             {"price" {:id           "_PRICE_"
                       :name         "price"
                       :display-name "Price"
                       :type         :dimension
                       :field-id     (mt/id :venues :price)
                       :widget-type  :category}})
           :parameters [{:id "_PRICE_" :type :category :target [:dimension [:template-tag "price"]]}]})]
        (is (=? {:status     "completed"
                 :json_query {:parameters [{:id "_PRICE_" :value [1 2]}]}}
                (client/client :get 202 (str "public/card/" uuid "/query")
                               :parameters (json/encode [{:id     "_PRICE_"
                                                          :type   "category"
                                                          :target ["dimension" ["template-tag" "price"]]
                                                          :value  [1 2]}]))))))))

(deftest download-public-card-filename-test
  (testing "GET /api/public/card/:uuid/query - filename generation"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (testing "with various card names"
        (doseq [[card-name expected-slug] qp.card-test/card-download-filename-cases]
          (testing (str "card name: " card-name)
            (mt/with-temp [:model/Card card {:name card-name
                                             :public_uuid (str (random-uuid))
                                             :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
              (let [response (client/client-full-response
                              :get 200
                              (str "public/card/" (:public_uuid card) "/query/csv"))]
                (is (str/includes?
                     (get-in response [:headers "Content-Disposition"])
                     (str expected-slug "_")))))))))))

(deftest execute-public-card-as-user-without-perms-test
  (testing "A user that doesn't have permissions to run the query normally should still be able to run a public Card as if they weren't logged in"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Collection {collection-id :id}]
        (perms/revoke-collection-permissions! (perms-group/all-users) collection-id)
        (with-temp-public-card [{card-id :id, uuid :public_uuid} {:collection_id collection-id}]
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403 (format "card/%d/query" card-id)))
              "Sanity check: shouldn't be allowed to run the query normally")
          (is (= [[100]]
                 (mt/rows
                  (mt/user-http-request :rasta :get 202 (str "public/card/" uuid "/query"))))))))))

(deftest execute-public-card-with-parameters-test
  (testing "JSON-encoded MBQL parameters passed as a query parameter should work (#17019)"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-temp-public-card [{uuid :public_uuid} {:dataset_query
                                                   {:database (mt/id)
                                                    :type     :native
                                                    :native   {:query         "SELECT count(*) AS Count FROM venues [[WHERE id = {{venue_id}}]]"
                                                               :template-tags {"venue_id" {:id           "_VENUE_ID_"
                                                                                           :name         "venue_id"
                                                                                           :display-name "Venue ID"
                                                                                           :type         :number
                                                                                           :required     false}}}}
                                                   :parameters
                                                   [{:id "_VENUE_ID_",
                                                     :type :number/=,
                                                     :target [:variable [:template-tag "venue_id"]],
                                                     :name "Venue ID",
                                                     :slug "venue_id"}]}]
        (testing "typical invocation"
          (is (=? {:status     "completed"
                   :json_query {:parameters [{:id    "_VENUE_ID_"
                                              :type  "number/="
                                              :target ["variable" ["template-tag" "venue_id"]]
                                              :value 2}]}}
                  (client/client :get 202 (str "public/card/" uuid "/query")
                                 :parameters (json/encode [{:id    "_VENUE_ID_"
                                                            :type  "number/="
                                                            :target ["variable" ["template-tag" "venue_id"]]
                                                            :value 2}])))))
        (testing "invocation with extra parameter properties"
          (is (=? {:status     "completed"
                   :json_query {:parameters [{:id    "_VENUE_ID_"
                                              :name  "venue_id"
                                              :slug  "venue_id"
                                              :type  "number"
                                              :target ["variable" ["template-tag" "venue_id"]]
                                              :value 2}]}}
                  (client/client :get 202 (str "public/card/" uuid "/query")
                                 :parameters (json/encode [{:id    "_VENUE_ID_"
                                                            :name  "venue_id"
                                                            :slug  "venue_id"
                                                            :type  "number"
                                                            :target ["variable" ["template-tag" "venue_id"]]
                                                            :value 2}])))))
        (testing "invocation with minimum parameter properties"
          (is (=? {:status     "completed"
                   :json_query {:parameters [{:id    "_VENUE_ID_"
                                              :type  "number/="
                                              :target ["variable" ["template-tag" "venue_id"]]
                                              :value 2}]}}
                  (client/client :get 202 (str "public/card/" uuid "/query")
                                 :parameters (json/encode [{:id    "_VENUE_ID_"
                                                            :type  :number/=
                                                            :value 2}])))))))))

(deftest execute-public-card-with-parameters-test-2
  (testing "JSON-encoded MBQL parameters passed as a query parameter should work (#17019)"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      ;; see longer explanation in [[metabase.legacy-mbql.schema/parameter-types]]
      (testing "If the FE client is incorrectly passing in the parameter as a `:category` type, allow it for now"
        (with-temp-public-card [{uuid :public_uuid} {:dataset_query {:database (mt/id)
                                                                     :type     :native
                                                                     :native   {:query "SELECT {{foo}}"
                                                                                :template-tags
                                                                                {"foo"
                                                                                 {:id           "abc123"
                                                                                  :name         "foo"
                                                                                  :display-name "Filter"
                                                                                  :type         :text}}}}}]
          (is (=? {:status "completed"
                   :data   {:rows [["456"]]}}
                  (client/client :get 202 (format "public/card/%s/query" uuid)
                                 :parameters (json/encode [{:type   "category"
                                                            :value  "456"
                                                            :target ["variable" ["template-tag" "foo"]]
                                                            :id     "abc123"}])))))))))

(deftest execute-public-card-with-default-parameters-test
  (testing "GET /api/public/card/:uuid/query with parameters with default values"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp
        [:model/Card card (merge {:enable_embedding true
                                  :dataset_query
                                  {:database (mt/id)
                                   :type     :native
                                   :native   {:query         "SELECT count(*) AS Count FROM venues where {{venue_id}}"
                                              :template-tags {"venue_id" {:field-id (mt/id :venues :id),
                                                                          :display-name "Venue ID",
                                                                          :id           "_VENUE_ID_",
                                                                          :name         "venue_id",
                                                                          :required     false,
                                                                          :default      1
                                                                          :type         :dimension,
                                                                          :widget-type  :id}}}}}
                                 (shared-obj))]
        (is (=? {:status     "completed"
                 :json_query {:parameters [{:id    "_VENUE_ID_"
                                            :name  "venue_id"
                                            :slug  "venue_id"
                                            :type  "number"
                                            :value 2}]}}
                (client/client :get 202 (card-query-url card "")
                               :parameters (json/encode [{:id    "_VENUE_ID_"
                                                          :name  "venue_id"
                                                          :slug  "venue_id"
                                                          :type  "number"
                                                          :value 2}]))))
        (testing "the default should apply if no param value is provided"
          (is (= [[1]]
                 (mt/rows (client/client :get 202 (card-query-url card "")
                                         :parameters (json/encode [])))))
          (testing "check this is the same result as when the default value is provided"
            (is (= [[1]]
                   (mt/rows (client/client :get 202 (card-query-url card "")
                                           :parameters (json/encode [{:id "_VENUE_ID_",
                                                                      :target ["dimension" ["template-tag" "venue_id"]],
                                                                      :type "id",
                                                                      :value 1}])))))))
        (testing "the field filter should not apply if the parameter has a nil value"
          (is (= [[100]]
                 (mt/rows (client/client :get 202 (card-query-url card "")
                                         :parameters (json/encode [{:id "_VENUE_ID_",
                                                                    :target ["dimension" ["template-tag" "venue_id"]],
                                                                    :type "id",
                                                                    :value nil}]))))))))))

(deftest execute-public-card-with-invalid-parameters-test
  (testing "GET /api/public/card/:uuid/query -- malformed `parameters` is rejected with a 400"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-temp-public-card [{uuid :public_uuid} {}]
        (let [url (str "public/card/" uuid "/query")]
          (testing "valid JSON that is not a sequence of parameter maps"
            (client/client :get 400 url
                           :parameters (json/encode {:_PRICE_ 3})))
          (testing "a sequence of maps missing the required :id"
            (client/client :get 400 url
                           :parameters (json/encode [{:value 3}])))
          (testing "a parameter with a non-scalar garbage :id"
            (client/client :get 400 url
                           :parameters (json/encode [{:id {:not "a string"} :value 3}]))))))))

;; Cards with required params
(defn- do-with-required-param-card! [f]
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (with-temp-public-card [{uuid :public_uuid}
                            {:dataset_query
                             {:database (mt/id)
                              :type     :native
                              :native   {:query         "SELECT count(*) FROM venues v WHERE price = {{price}}"
                                         :template-tags {"price" {:id           "_PRICE_"
                                                                  :name         "price"
                                                                  :display-name "Price"
                                                                  :type         :number
                                                                  :required     true}}}}}]
      (f uuid))))

(defmacro ^:private with-required-param-card! [[uuid-binding] & body]
  `(do-with-required-param-card! (fn [~uuid-binding] ~@body)))

(deftest should-be-able-to-run-a-card-with-a-required-param
  (with-required-param-card! [uuid]
    (is (= [[22]]
           (mt/rows
            (client/client :get 202 (str "public/card/" uuid "/query")
                           :parameters (json/encode [{:id     "_PRICE_"
                                                      :type   :number
                                                      :target [:variable [:template-tag "price"]]
                                                      :value  1}])))))))

(deftest missing-required-param-error-message-test
  (testing (str "If you're missing a required param, the error message should get passed thru, rather than the normal "
                "generic 'Query Failed' message that we show for most embedding errors")
    (with-required-param-card! [uuid]
      (is (= {:status     "failed"
              :error      "You'll need to pick a value for 'Price' before this query can run."
              :error_type "missing-required-parameter"}
             (client/client :get 400 (str "public/card/" uuid "/query")))))))

(defn- card-with-date-field-filter []
  (assoc (shared-obj)
         :dataset_query {:database (mt/id)
                         :type     :native
                         :native   {:query         "SELECT COUNT(*) AS \"count\" FROM CHECKINS WHERE {{date}}"
                                    :template-tags {:date {:name         "date"
                                                           :display-name "Date"
                                                           :id           "_DATE_"
                                                           :type         "dimension"
                                                           :field-id     (mt/id :checkins :date)
                                                           :widget-type  "date/quarter-year"}}}}))

(deftest make-sure-csv--etc---downloads-take-editable-params-into-account---6407----
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (mt/with-temp [:model/Card {uuid :public_uuid} (card-with-date-field-filter)]
      (is (= "count\n107\n"
             (u/strip-bom
              (client/client :get 200 (str "public/card/" uuid "/query/csv")
                             :parameters (json/encode [{:id     "_DATE_"
                                                        :type   :date/quarter-year
                                                        :target [:dimension [:template-tag :date]]
                                                        :value  "Q1-2014"}]))))))))

(deftest make-sure-it-also-works-with-the-forwarded-url
  (mt/test-helpers-set-global-values!
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card {uuid :public_uuid} (card-with-date-field-filter)]
        ;; make sure the URL doesn't include /api/ at the beginning like it normally would
        (binding [client/*url-prefix* ""]
          (mt/with-temporary-setting-values [site-url (str "http://localhost:" (server.instance/server-port) client/*url-prefix*)]
            (is (= "count\n107\n"
                   (u/strip-bom
                    (client/real-client :get 200 (str "public/question/" uuid ".csv")
                                        :parameters (json/encode [{:id     "_DATE_"
                                                                   :type   :date/quarter-year
                                                                   :target [:dimension [:template-tag :date]]
                                                                   :value  "Q1-2014"}])))))))))))

(defn- card-with-trendline []
  (assoc (shared-obj)
         :dataset_query (mt/mbql-query checkins
                          {:breakout    [!month.date]
                           :aggregation [[:count]]})))

(deftest make-sure-we-include-all-the-relevant-fields-like-insights
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (mt/with-temp [:model/Card {uuid :public_uuid} (card-with-trendline)]
      (is (= #{:cols :rows :insights :results_timezone}
             (-> (client/client :get 202 (str "public/card/" uuid "/query"))
                 :data
                 keys
                 set))))))

(deftest query-execution-context-test
  (testing "Make sure we record the correct context for each export format (#45147)"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (let [query (merge (mt/mbql-query venues)
                         ;; Add these constraints for the API query so that the query hash matches in
                         ;; `with-query-execution!`
                         {:constraints {:max-results 10000, :max-results-bare-rows 2000}})]
        (with-temp-public-card [{uuid :public_uuid} {:dataset_query query}]
          (testing "Default :api response format"
            (process-userland-query-test/with-query-execution! [qe query]
              (client/client :get 202 (str "public/card/" uuid "/query"))
              (is (= :public-question (:context (qe))))))))
      (let [query (mt/mbql-query venues)]
        (with-temp-public-card [{uuid :public_uuid} {:dataset_query query}]
          (testing ":json download response format"
            (process-userland-query-test/with-query-execution! [qe query]
              (client/client :get 200 (str "public/card/" uuid "/query/json"))
              (is (= :public-json-download (:context (qe))))))
          (testing ":xlsx download response format"
            (process-userland-query-test/with-query-execution! [qe query]
              (client/client :get 200 (str "public/card/" uuid "/query/xlsx"))
              (is (= :public-xlsx-download (:context (qe))))))
          (testing ":csv download response format"
            (process-userland-query-test/with-query-execution! [qe query]
              (client/client :get 200 (str "public/card/" uuid "/query/csv"), :format :csv)
              (is (= :public-csv-download (:context (qe)))))))))))

(deftest card-endpoints-require-public-sharing-enabled-test
  (testing "Card endpoints return 400 when public sharing is disabled"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-temp-public-card [{uuid :public_uuid}]
        (let [endpoints [[:get (format "public/card/%s" uuid)]
                         [:get (format "public/card/%s/query" uuid)]
                         [:get (format "public/card/%s/query/json" uuid)]
                         [:get (format "public/card/%s/params/_STATIC_CATEGORY_/values" uuid)]
                         [:get (format "public/card/%s/params/_STATIC_CATEGORY_/search/A" uuid)]
                         [:get (format "public/card/%s/params/_STATIC_CATEGORY_/remapping" uuid)
                          :value "foo"]]]
          (mt/with-temporary-setting-values [enable-public-sharing false]
            (doseq [[method url & kvs] endpoints]
              (testing (str (name method) " " url)
                (is (= "An error occurred."
                       (apply client/client method 400 url kvs)))))))))))

;;; ---------------------------------------- GET /api/public/dashboard/:uuid -----------------------------------------

(deftest dashboard-endpoints-require-public-sharing-enabled-test
  (testing "Dashboard endpoints return 400 when public sharing is disabled"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-temp-public-dashboard-and-card [dash card dashcard]
        (let [dash-uuid   (:public_uuid dash)
              dashcard-id (u/the-id dashcard)
              card-id     (u/the-id card)
              endpoints   [[:get  (format "public/dashboard/%s" dash-uuid)]
                           [:get  (format "public/dashboard/%s/dashcard/%d/card/%d" dash-uuid dashcard-id card-id)]
                           [:post (format "public/dashboard/%s/dashcard/%d/card/%d/json" dash-uuid dashcard-id card-id)]
                           [:get  (format "public/dashboard/%s/params/_VENUE_ID_/values" dash-uuid)]
                           [:get  (format "public/dashboard/%s/params/_VENUE_ID_/search/foo" dash-uuid)]
                           [:get  (format "public/dashboard/%s/params/_VENUE_ID_/remapping" dash-uuid)
                            :value "1"]]]
          (mt/with-temporary-setting-values [enable-public-sharing false]
            (doseq [[method url & kvs] endpoints]
              (testing (str (name method) " " url)
                (is (= "An error occurred."
                       (apply client/client method 400 url kvs)))))))))))

(deftest get-public-dashboard-errors-test
  (testing "GET /api/public/dashboard/:uuid"
    (testing "Shouldn't be able to fetch a public Dashboard if public sharing is disabled"
      (mt/with-temporary-setting-values [enable-public-sharing false]
        (with-temp-public-dashboard [{uuid :public_uuid}]
          (is (= "An error occurred."
                 (client/client :get 400 (str "public/dashboard/" uuid)))))))
    (testing "Should get a 400 if the Dashboard doesn't exist"
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (is (= "Not found."
               (client/client :get 404 (str "public/dashboard/" (random-uuid)))))))))

(defn fetch-public-dashboard
  "Fetch a public dashboard by it's public UUID."
  [{uuid :public_uuid}]
  (-> (client/client :get 200 (str "public/dashboard/" uuid))
      (select-keys [:name :dashcards :tabs])
      (update :name boolean)
      (update :dashcards count)
      (update :tabs count)))

(deftest get-public-dashboard-test
  (testing "GET /api/public/dashboard/:uuid"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-temp-public-dashboard-and-card [dash card]
        (is (= {:name true, :dashcards 1, :tabs 0}
               (fetch-public-dashboard dash)))
        (testing "We shouldn't see Cards that have been archived"
          (t2/update! :model/Card :id (u/the-id card) {:archived true})
          (is (= {:name true, :dashcards 0, :tabs 0}
                 (fetch-public-dashboard dash)))))
      (testing "dashboard with tabs should return tabs"
        (api.dashboard-test/with-simple-dashboard-with-tabs [{:keys [dashboard-id]}]
          (t2/update! :model/Dashboard :id dashboard-id (shared-obj))
          (is (= {:name true, :dashcards 2, :tabs 2}
                 (fetch-public-dashboard (t2/select-one :model/Dashboard :id dashboard-id)))))))))

(deftest get-public-dashboard-exposes-auto-apply-filters-test
  (testing "GET /api/public/dashboard/:uuid round-trips the dashboard's auto_apply_filters value"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-temp-public-dashboard [dash]
        (t2/update! :model/Dashboard :id (:id dash) {:auto_apply_filters false})
        (is (false? (:auto_apply_filters (client/client :get 200 (str "public/dashboard/" (:public_uuid dash))))))))))

(deftest public-dashboard-with-nested-card-and-parameter-test
  (testing "GET /api/public/dashboard/:uuid resolves a nested (source-card) query with a mapped parameter (#20393)"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (let [mp (mt/metadata-provider)]
        (mt/with-temp [:model/Card source-card {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}]
          (let [nested-query (lib/query mp (lib.metadata/card mp (:id source-card)))]
            (mt/with-temp [:model/Card nested-card {:dataset_query nested-query}
                           :model/Dashboard dash {:public_uuid (str (random-uuid))
                                                  :parameters   [{:name "Date" :slug "date" :id "d1" :type "date/all-options"}]}
                           :model/DashboardCard _ {:dashboard_id       (:id dash)
                                                   :card_id            (:id nested-card)
                                                   :parameter_mappings [{:parameter_id "d1"
                                                                         :card_id      (:id nested-card)
                                                                         :target       [:dimension [:field "CREATED_AT" {:base-type :type/DateTime}]]}]}]
              (is (=? {:parameters [{:id "d1" :slug "date" :type "date/all-options"}]
                       :dashcards  [{:card_id            (:id nested-card)
                                     :parameter_mappings [{:parameter_id "d1"
                                                           :card_id      (:id nested-card)}]}]}
                      (client/client :get 200 (str "public/dashboard/" (:public_uuid dash))))))))))))

(deftest ^:mb/driver-tests public-dashboard-with-implicit-action-only-expose-unhidden-fields
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (mt/test-drivers (mt/normal-drivers-with-feature :actions)
      (mt/with-actions-test-data-tables #{"venues" "categories"}
        (mt/with-actions-test-data-and-actions-enabled
          (mt/with-actions [{card-id :id} {:type :model, :dataset_query (mt/mbql-query venues {:fields [$id $name $price]})}
                            {:keys [action-id]} {:type :implicit
                                                 :kind "row/update"
                                                 :visualization_settings {:fields {"id"    {:id     "id"
                                                                                            :hidden false}
                                                                                   "name"  {:id     "name"
                                                                                            :hidden false}
                                                                                   "price" {:id     "price"
                                                                                            :hidden true}}}}]
            (let [dashboard-uuid (str (random-uuid))]
              (mt/with-temp [:model/Dashboard {dashboard-id :id} {:public_uuid dashboard-uuid}
                             :model/DashboardCard dashcard {:dashboard_id dashboard-id
                                                            :action_id    action-id
                                                            :card_id      card-id}]
                (testing "Dashcard should only have id and name params"
                  (is (partial= {:dashcards [{:action {:parameters [{:id "id"} {:id "name"}]}}]}
                                (mt/user-http-request :crowberto :get 200 (format "public/dashboard/%s" dashboard-uuid)))))
                (let [execute-path (format "public/dashboard/%s/dashcard/%s/execute" dashboard-uuid (:id dashcard))
                      values-path  (format "public/dashboard/%s/dashcard/%s/execute/values" dashboard-uuid (:id dashcard))]
                  (testing "Prefetch should only return non-hidden fields"
                    (is (= {:id 1 :name "Red Medicine"} ; price is hidden
                           (mt/user-http-request :crowberto :post 200 values-path {:parameters {"id" 1}}))))
                  (testing "Update should not allow hidden fields to be updated"
                    (is (= {:rows-updated 1}
                           (mt/user-http-request :crowberto :post 200 execute-path {:parameters {"id" 1 "name" "Blueberries"}})))
                    (is (= "An error occurred."
                           (mt/user-http-request :crowberto :post 400 execute-path {:parameters {"id" 1 "name" "Blueberries" "price" 1234}})))))))))))))

(deftest public-dashboard-action-prefill-ignores-signed-in-user-test
  (testing "prefill on a public dashboard works for a signed-in user who can't read the action, as for anyone"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-temp [:model/Collection {collection-id :id} {}]
          (perms/revoke-collection-permissions! (perms-group/all-users) collection-id)
          (let [mp (mt/metadata-provider)]
            (mt/with-actions [{card-id :id}       {:type          :model
                                                   :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :categories)))
                                                   :collection_id collection-id}
                              {:keys [action-id]} {:type :implicit :kind "row/update"}]
              (let [public-uuid (str (random-uuid))]
                (mt/with-temp [:model/Dashboard     {dashboard-id :id} {:public_uuid public-uuid}
                               :model/DashboardCard {dashcard-id :id}  {:dashboard_id dashboard-id
                                                                        :action_id    action-id
                                                                        :card_id      card-id}]
                  (is (= {:id 1 :name "African"}
                         (mt/user-http-request :rasta :post 200
                                               (format "public/dashboard/%s/dashcard/%s/execute/values" public-uuid dashcard-id)
                                               {:parameters {"id" 1}}))))))))))))

(deftest ^:mb/driver-tests public-dashboard-action-prefill-validates-dashcard-belongs-to-dashboard-test
  (testing "prefill should validate that the dashcard belongs to the dashboard"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/test-drivers (mt/normal-drivers-with-feature :actions)
        (mt/with-actions-test-data-tables #{"venues" "categories"}
          (mt/with-actions-test-data-and-actions-enabled
            (mt/with-actions [{card-id :id} {:type :model, :dataset_query (mt/mbql-query venues {:fields [$id $name $price]})}
                              {:keys [action-id]} {:type :implicit
                                                   :kind "row/update"}]
              (let [public-uuid (str (random-uuid))]
                (mt/with-temp [:model/Dashboard {public-dashboard-id :id} {:public_uuid public-uuid}
                               :model/DashboardCard _public-dashcard {:dashboard_id public-dashboard-id}
                               :model/Dashboard {other-dashboard-id :id} {}
                               :model/DashboardCard other-dashcard {:dashboard_id other-dashboard-id
                                                                    :action_id    action-id
                                                                    :card_id      card-id}]
                  (testing "dashcard from a different dashboard should 404"
                    (is (= "Not found."
                           (client/client :post 404
                                          (format "public/dashboard/%s/dashcard/%s/execute/values"
                                                  public-uuid (:id other-dashcard))
                                          {:parameters {"id" 1}})))))))))))))

(deftest get-public-dashboard-actions-test
  (testing "GET /api/public/dashboard/:uuid"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (with-temp-public-dashboard [dash {:parameters []}]
          (mt/with-actions [{:keys [action-id model-id]} {:visualization_settings {:fields {"id"   {:id     "id"
                                                                                                    :hidden true}
                                                                                            "name" {:id     "name"
                                                                                                    :hidden false}}}}]
            (mt/with-temp [:model/DashboardCard _ {:dashboard_id (:id dash)
                                                   :action_id action-id
                                                   :card_id model-id}]
              (let [public-action (-> (client/client :get 200 (format "public/dashboard/%s" (:public_uuid dash)))
                                      :dashcards first :action)]
                (testing "hidden action fields should not be included in the response"
                  (is (partial= [:name] ; id is hidden
                                (-> public-action :visualization_settings :fields keys))))
                (testing "the action should only include the columns shown for public actions"
                  (is (= #{:name
                           :id
                           :database_id
                           :visualization_settings
                           :parameters}
                         (set (keys public-action)))))))))))))

;;; --------------------------------- GET /api/public/dashboard/:uuid/card/:card-id ----------------------------------

(defn dashcard-url
  "URL for fetching results of a public DashCard."
  [dash card dashcard]
  (format "public/dashboard/%s/dashcard/%d/card/%d" (:public_uuid dash) (u/the-id dashcard) (u/the-id card)))

(deftest execute-public-dashcard-errors-test
  (testing "GET /api/public/dashboard/:uuid/card/:card-id"
    (testing "Shouldn't be able to execute a public DashCard if public sharing is disabled"
      (mt/with-temporary-setting-values [enable-public-sharing false]
        (with-temp-public-dashboard-and-card [dash card dashcard]
          (is (= "An error occurred."
                 (client/client :get 400 (dashcard-url dash card dashcard)))))))))

(deftest execute-public-dashcard-errors-test-2
  (testing "GET /api/public/dashboard/:uuid/card/:card-id"
    (testing "Should get a 404"
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (with-temp-public-dashboard-and-card [dash card dashcard]
          (testing "if the Dashboard doesn't exist"
            (is (= "Not found."
                   (client/client :get 404 (dashcard-url {:public_uuid (random-uuid)} card dashcard)))))
          (testing "if the Card doesn't exist"
            (is (= "Not found."
                   (client/client :get 404 (dashcard-url dash Integer/MAX_VALUE dashcard)))))
          (testing "if the Card exists, but it's not part of this Dashboard"
            (mt/with-temp [:model/Card card]
              (is (= "Not found."
                     (client/client :get 404 (dashcard-url dash card dashcard))))))
          (testing "if the Card has been archived."
            (t2/update! :model/Card :id (u/the-id card) {:archived true})
            (is (= "Not found."
                   (client/client :get 404 (dashcard-url dash card dashcard))))))))))

(deftest execute-public-dashcard-test
  (testing "GET /api/public/dashboard/:uuid/card/:card-id"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-temp-public-dashboard-and-card [dash card dashcard]
        (is (= [[100]]
               (mt/rows (client/client :get 202 (dashcard-url dash card dashcard)))))
        (testing "with parameters"
          (is (=? {:json_query {:parameters [{:id     "_VENUE_ID_"
                                              :name   "Venue ID"
                                              :slug   "venue_id"
                                              :target ["dimension" ["field" (mt/id :venues :id) nil]]
                                              :value  [10]
                                              :type   "id"}]}
                   :data       {:rows [[1]]}}
                  (client/client :get 202 (dashcard-url dash card dashcard)
                                 :parameters (json/encode [{:name   "Venue ID"
                                                            :slug   :venue_id
                                                            :target [:dimension (mt/id :venues :id)]
                                                            :value  [10]
                                                            :id     "_VENUE_ID_"}])))))))))

(deftest execute-public-dashcard-omits-goal-values-test
  (testing "GET /api/public/dashboard/:uuid/dashcard/:id/card/:id leaves dynamic goals to the /goal-values route"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card {goal-id :id} {:dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}]
        (with-temp-public-dashboard-and-card [dash card dashcard]
          (t2/update! :model/Card :id (u/the-id card)
                      {:display                :scalar
                       :visualization_settings {:scalar.segments [{:min   {:id goal-id :type "card" :column "count"}
                                                                   :max   nil
                                                                   :color "red"}]}})
          (let [response (client/client :get 202 (dashcard-url dash card dashcard))]
            (is (= [[100]] (mt/rows response)))
            (is (not (contains? (:data response) :referenced_entities)))))))))

;;; ------------------------------------------ GET /api/public/.../goal-values -------------------------------------------

(defn- goal-ref
  "A dynamic goal reading column `count` of the `type` entity with `id`."
  [type id]
  {:id id :type type :column "count"})

(defn- scalar-goal-settings
  "Scalar viz settings with one segment per goal in `goals`."
  [& goals]
  {:scalar.segments (vec (for [goal goals] {:min goal :max nil :color "red"}))})

(defn- venues-count-measure
  "A measure definition counting venues."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/aggregate (lib/count)))))

(defn- card-goal-values-url [card]
  (str "public/card/" (:public_uuid card) "/goal-values"))

(defn- dashcard-goal-values-url [dash card dashcard]
  (str (dashcard-url dash card dashcard) "/goal-values"))

(deftest public-card-goal-values-test
  (testing "GET /api/public/card/:uuid/goal-values runs the card and measure goals in the card's saved settings"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card    {goal-id :id}    {:dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}
                     :model/Measure {measure-id :id} {:name       "Venue count"
                                                      :table_id   (mt/id :venues)
                                                      :definition (venues-count-measure)}]
        (with-temp-public-card [card {:display                :scalar
                                      :visualization_settings (scalar-goal-settings (goal-ref "card" goal-id)
                                                                                    (goal-ref "measure" measure-id))}]
          (is (=? {:card    {goal-id    {:status "completed" :data {:rows [[1000]]}}}
                   :measure {measure-id {:status "completed" :data {:rows [[100]]}}}}
                  (client/client :get 202 (card-goal-values-url card)))))))))

(def ^:private source-col-keys
  "The keys each column of a goal source result carries."
  #{:name})

(defn- source-col-key-sets
  "The key set of each column of the `source-type` source with `id` in goal values `response`."
  [response source-type id]
  (map #(set (keys %)) (get-in response [source-type id :data :cols])))

(defn- price-goal-settings
  "Scalar viz settings with a goal on the `PRICE` column of card `card-id` and on measure `measure-id`."
  [card-id measure-id]
  (scalar-goal-settings {:id card-id :type "card" :column "PRICE"} (goal-ref "measure" measure-id)))

(deftest public-goal-values-source-columns-test
  (testing "GET /api/public/.../goal-values gives each source column its name only"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card    {goal-id :id}    {:dataset_query (mt/mbql-query venues {:fields   [$price]
                                                                                            :order-by [[:asc $id]]
                                                                                            :limit    1})}
                     :model/Measure {measure-id :id} {:name       "Venue count"
                                                      :table_id   (mt/id :venues)
                                                      :definition (venues-count-measure)}]
        (with-temp-public-dashboard-and-card [dash card dashcard]
          (t2/update! :model/Card :id (u/the-id card)
                      {:display                :scalar
                       :visualization_settings (price-goal-settings goal-id measure-id)})
          (doseq [[label url] {"card"     (card-goal-values-url card)
                               "dashcard" (dashcard-goal-values-url dash card dashcard)}]
            (testing label
              (let [response (client/client :get 202 url)]
                (is (=? {:card    {goal-id    {:status "completed" :data {:rows [[3]]}}}
                         :measure {measure-id {:status "completed" :data {:rows [[100]]}}}}
                        response))
                (is (= [source-col-keys] (source-col-key-sets response :card goal-id)))
                (is (= [source-col-keys] (source-col-key-sets response :measure measure-id)))))))))))

(deftest public-card-goal-values-runs-saved-sources-only-test
  (testing "GET /api/public/card/:uuid/goal-values ignores a request that names other goal sources"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card {goal-id :id}  {:dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}
                     :model/Card {other-id :id} {:dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
        (with-temp-public-card [card {:display                :scalar
                                      :visualization_settings (scalar-goal-settings (goal-ref "card" goal-id))}]
          (let [response (client/client :get 202 (card-goal-values-url card)
                                        :sources (json/encode [{:type "card" :id other-id}])
                                        :card_id other-id)]
            (is (= #{goal-id} (set (keys (:card response)))))
            (is (not (contains? response :measure)))))))))

(deftest public-card-goal-values-failed-source-test
  (testing "GET /api/public/card/:uuid/goal-values gives a failed source the generic error, not the driver's message"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card {goal-id :id} {:dataset_query (mt/native-query {:query "SELECT * FROM no_such_table"})}]
        (with-temp-public-card [card {:display                :scalar
                                      :visualization_settings (scalar-goal-settings (goal-ref "card" goal-id))}]
          (let [response (client/client :get 202 (card-goal-values-url card))]
            (is (=? {:card {goal-id {:status "failed" :error "An error occurred while running the query."}}}
                    response))
            (is (not (re-find #"(?i)no_such_table" (pr-str response))))))))))

(deftest public-dashcard-goal-values-test
  (testing "GET /api/public/dashboard/:uuid/dashcard/:id/card/:id/goal-values"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card    {goal-id :id}    {:dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}
                     :model/Measure {measure-id :id} {:name       "Venue count"
                                                      :table_id   (mt/id :venues)
                                                      :definition (venues-count-measure)}]
        (with-temp-public-dashboard-and-card [dash card dashcard]
          (testing "runs the card and measure goals in the card's saved settings"
            (t2/update! :model/Card :id (u/the-id card)
                        {:display                :scalar
                         :visualization_settings (scalar-goal-settings (goal-ref "card" goal-id)
                                                                       (goal-ref "measure" measure-id))})
            (is (=? {:card    {goal-id    {:status "completed" :data {:rows [[1000]]}}}
                     :measure {measure-id {:status "completed" :data {:rows [[100]]}}}}
                    (client/client :get 202 (dashcard-goal-values-url dash card dashcard)))))
          (testing "runs the goals in the dashcard's own settings"
            (t2/update! :model/Card :id (u/the-id card) {:visualization_settings {}})
            (t2/update! :model/DashboardCard :id (u/the-id dashcard)
                        {:visualization_settings (scalar-goal-settings (goal-ref "card" goal-id))})
            (let [response (client/client :get 202 (dashcard-goal-values-url dash card dashcard))]
              (is (=? {:card {goal-id {:status "completed" :data {:rows [[1000]]}}}} response))
              (is (not (contains? response :measure)))))
          (testing "skips the card's goals that the dashcard overrides"
            (t2/update! :model/Card :id (u/the-id card)
                        {:visualization_settings (scalar-goal-settings (goal-ref "measure" measure-id))})
            (let [response (client/client :get 202 (dashcard-goal-values-url dash card dashcard))]
              (is (=? {:card {goal-id {:status "completed"}}} response))
              (is (not (contains? response :measure))))))))))

(deftest public-dashcard-series-card-goal-values-test
  (testing "GET /api/public/dashboard/:uuid/dashcard/:id/card/:id/goal-values runs no goals for a series card"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card {goal-id :id}   {:dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}
                     :model/Card series-card     {:dataset_query          (mt/mbql-query venues {:aggregation [[:count]]})
                                                  :display                :scalar
                                                  :visualization_settings (scalar-goal-settings (goal-ref "card" goal-id))}]
        (with-temp-public-dashboard-and-card [dash card dashcard]
          (t2/update! :model/Card :id (u/the-id card)
                      {:display                :scalar
                       :visualization_settings (scalar-goal-settings (goal-ref "card" goal-id))})
          (mt/with-temp [:model/DashboardCardSeries _ {:dashboardcard_id (u/the-id dashcard)
                                                       :card_id          (u/the-id series-card)
                                                       :position         0}]
            (testing "the series card passes the membership check, as on the chart route"
              (is (= [[100]] (mt/rows (client/client :get 202 (dashcard-url dash series-card dashcard))))))
            (is (empty? (client/client :get 202 (dashcard-goal-values-url dash series-card dashcard))))))))))

(deftest execute-public-dashcard-with-default-parameters-test
  (testing "GET /api/public/dashboard/:uuid/card/:card-id with parameters with default values"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-temp-public-dashboard [dash]
        (mt/with-temp
          [:model/Card card (merge {:enable_embedding true
                                    :dataset_query
                                    {:database (mt/id)
                                     :type     :native
                                     :native   {:query         "SELECT count(*) AS Count FROM venues where {{venue_id}}"
                                                :template-tags {"venue_id" {:field-id (mt/id :venues :id)
                                                                            :display-name "Venue ID"
                                                                            :id           "_VENUE_ID_"
                                                                            :name         "venue_id"
                                                                            :required     false
                                                                            :default      1
                                                                            :type         :dimension
                                                                            :widget-type  :id}}}}}
                                   (shared-obj))]
          (let [dashcard (add-card-to-dashboard! card dash {:parameter_mappings [{:parameter_id "_VENUE_ID_"
                                                                                  :card_id      (u/the-id card)
                                                                                  :target       ["dimension" ["template-tag" "venue_id"]]}]})]
            (testing "the default should apply if no param value is provided"
              (is (= [[1]]
                     (mt/rows (client/client :get 202 (dashcard-url dash card dashcard))))))
            (testing "the field filter should not apply if the provided param value is nil"
              (is (= [[100]]
                     (mt/rows (client/client :get 202 (dashcard-url dash card dashcard)
                                             :parameters (json/encode [{:name   "Venue ID"
                                                                        :target ["dimension" ["template-tag" "venue_id"]]
                                                                        :value  nil
                                                                        :id     "_VENUE_ID_"}]))))))))))))

(deftest public-dashboard-visualizer-series-card-test
  (testing "GET /api/public/dashboard/:uuid exposes visualizer viz-settings and authorizes series-card queries"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-temp-public-dashboard [dash]
        (let [mp (mt/metadata-provider)
              q  (fn [] (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                            (lib/aggregate (lib/count))))]
          (mt/with-temp [:model/Card card-1 {:dataset_query (q)}
                         :model/Card card-2 {:dataset_query (q)}]
            (let [dashcard (add-card-to-dashboard!
                            card-1 dash
                            {:visualization_settings
                             {:visualization {:columnValuesMapping {:COLUMN_1 [{:sourceId (str "card:" (u/the-id card-2))}]}}}})]
              (mt/with-temp [:model/DashboardCardSeries _ {:dashboardcard_id (u/the-id dashcard) :card_id (u/the-id card-2)}]
                (testing "public dashboard response exposes the visualizer viz-settings unchanged"
                  (is (=? {:columnValuesMapping {:COLUMN_1 [{:sourceId (str "card:" (u/the-id card-2))}]}}
                          (-> (client/client :get 200 (str "public/dashboard/" (:public_uuid dash)))
                              :dashcards first :visualization_settings :visualization))))
                (testing "dashcard-query endpoint authorizes the series card via a real DashboardCardSeries row"
                  (is (= 202 (:status (client/client-full-response :get (dashcard-url dash card-2 dashcard))))))))))))))

(deftest execute-public-dashcard-as-user-without-perms-test
  (testing "GET /api/public/dashboard/:uuid/card/:card-id"
    (testing "A user that doesn't have permissions to run the query normally should still be able to run a public DashCard"
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/with-temp [:model/Collection {collection-id :id}]
          (perms/revoke-collection-permissions! (perms-group/all-users) collection-id)
          (with-temp-public-dashboard-and-card [dash {card-id :id, :as card} dashcard]
            (t2/update! :model/Card :id card-id {:collection_id collection-id})
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :post 403 (format "card/%d/query" card-id)))
                "Sanity check: shouldn't be allowed to run the query normally")
            (is (= [[100]]
                   (mt/rows
                    (mt/user-http-request :rasta :get 202 (dashcard-url dash card dashcard)))))))))))

(deftest execute-public-dashcard-updates-last-viewed-at
  (testing "GET /api/public/dashboard/:uuid/card/:card-id"
    (testing "Dashboard's last_viewed_at should be updated when a public DashCard is viewed"
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/test-helpers-set-global-values!
          (mt/with-temp [:model/Collection {collection-id :id}]
            (perms/revoke-collection-permissions! (perms-group/all-users) collection-id)
            (with-temp-public-dashboard-and-card [dash {card-id :id, :as card} dashcard]
              (let [original-last-viewed-at (t2/select-one-fn :last_viewed_at :model/Dashboard :id (:id dash))]
                (t2/update! :model/Card :id card-id {:collection_id collection-id})
                (mt/with-temporary-setting-values [synchronous-batch-updates true]
                  (mt/user-http-request :rasta :get 202 (dashcard-url dash card dashcard)))
                (is (not= original-last-viewed-at (t2/select-one-fn :last_viewed_at :model/Dashboard :id (:id dash))))))))))))

(deftest execute-public-dashcard-params-validation-test
  (testing "GET /api/public/dashboard/:uuid/card/:card-id"
    (testing "Make sure params are validated"
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (with-temp-public-dashboard-and-card [dash card dashcard]
          (testing "Should work correctly with a valid parameter"
            (is (= [[1]]
                   (mt/rows (client/client :get 202 (dashcard-url dash card dashcard)
                                           :parameters (json/encode [{:name   "Venue ID"
                                                                      :target [:dimension (mt/id :venues :id)]
                                                                      :value  [10]
                                                                      :id     "_VENUE_ID_"}]))))
                "This should pass because venue_id *is* one of the Dashboard's :parameters"))
          (testing "should fail if"
            (testing "a parameter is passed that is not one of the Dashboard's parameters"
              (is (= "An error occurred."
                     (client/client :get 400 (dashcard-url dash card dashcard)
                                    :parameters (json/encode [{:name   "Venue Name"
                                                               :target [:dimension (mt/id :venues :name)]
                                                               :value  ["PizzaHacker"]
                                                               :id     "_VENUE_NAME_"}])))))))))))

(deftest execute-public-dashcard-additional-series-test
  (testing "GET /api/public/dashboard/:uuid/card/:card-id"
    (testing "should work with an additional Card series"
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (with-temp-public-dashboard-and-card [dash card dashcard]
          (with-temp-public-card [card-2]
            (mt/with-temp [:model/DashboardCardSeries _ {:dashboardcard_id (t2/select-one-pk :model/DashboardCard
                                                                                             :card_id      (u/the-id card)
                                                                                             :dashboard_id (u/the-id dash))
                                                         :card_id          (u/the-id card-2)}]
              (is (= [[100]]
                     (mt/rows (client/client :get 202 (dashcard-url dash card-2 dashcard))))))))))))

(deftest execute-public-dashcard-parameters-test
  (testing "GET /api/public/dashboard/:uuid/card/:card-id"
    (testing "Make sure parameters work correctly (#7212)"
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (testing "with native queries and template tag params"
          (mt/with-temp [:model/Card card {:dataset_query {:database (mt/id)
                                                           :type     :native
                                                           :native   {:query         "SELECT {{num}} AS num"
                                                                      :template-tags {:num {:id           "01234"
                                                                                            :name         "num"
                                                                                            :display-name "Num"
                                                                                            :type         "number"
                                                                                            :required     true
                                                                                            :default      "1"}}}}}]
            (with-temp-public-dashboard [dash {:parameters [{:name "Num"
                                                             :slug "num"
                                                             :id   "_NUM_"
                                                             :type "category"}]}]
              (let [dashcard (add-card-to-dashboard!
                              card
                              dash
                              :parameter_mappings [{:card_id      (u/the-id card)
                                                    :target       [:variable [:template-tag :num]]
                                                    :parameter_id "_NUM_"}])]
                (is (= [[50]]
                       (-> (mt/user-http-request :crowberto
                                                 :get (dashcard-url dash card dashcard)
                                                 :parameters (json/encode
                                                              [{:type   :category
                                                                :target [:variable [:template-tag :num]]
                                                                :value  "50"
                                                                :id     "_NUM_"}]))
                           mt/rows)))))))
        (testing "with MBQL queries"
          (testing "`:id` parameters"
            (mt/with-temp [:model/Card card {:dataset_query (mt/mbql-query venues
                                                              {:aggregation [:count]})}]
              (with-temp-public-dashboard [dash {:parameters [{:name "venue_id"
                                                               :slug "venue_id"
                                                               :id   "_VENUE_ID_"
                                                               :type "id"}]}]
                (let [dashcard (add-card-to-dashboard!
                                card
                                dash
                                :parameter_mappings [{:parameter_id "_VENUE_ID_"
                                                      :card_id      (u/the-id card)
                                                      :target       [:dimension [:field (mt/id :venues :id) nil]]}])]
                  (is (= [[1]]
                         (-> (mt/user-http-request :crowberto
                                                   :get (dashcard-url dash card dashcard)
                                                   :parameters (json/encode
                                                                [{:type   :id
                                                                  :target [:dimension [:field (mt/id :venues :id) nil]]
                                                                  :value  "50"
                                                                  :id     "_VENUE_ID_"}]))
                             mt/rows)))))))
          (testing "temporal parameters"
            (mt/with-temporary-setting-values [enable-public-sharing true]
              (mt/with-temp [:model/Card card {:dataset_query (mt/mbql-query checkins
                                                                {:aggregation [:count]})}]
                (with-temp-public-dashboard [dash {:parameters [{:name "Date Filter"
                                                                 :slug "date_filter"
                                                                 :id   "_DATE_"
                                                                 :type "date/all-options"}]}]
                  (let [dashcard (add-card-to-dashboard!
                                  card
                                  dash
                                  :parameter_mappings [{:parameter_id "_DATE_"
                                                        :card_id      (u/the-id card)
                                                        :target       [:dimension
                                                                       [:field
                                                                        (mt/id :checkins :date) nil]]}])]
                    (is (= [[733]]
                           (-> (mt/user-http-request :crowberto
                                                     :get (dashcard-url dash card dashcard)
                                                     :parameters (json/encode
                                                                  [{:type   "date/all-options"
                                                                    :target [:dimension [:field (mt/id :checkins :date) nil]]
                                                                    :value  "~2015-01-01"
                                                                    :id     "_DATE_"}]))
                               mt/rows)))))))))))))

(deftest execute-public-dashcard-dimension-value-params-test
  (testing "GET /api/public/dashboard/:uuid/card/:card-id"
    (testing (str "make sure DimensionValue params also work if they have a default value, even if some is passed in "
                  "for some reason as part of the query (#7253)")
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/with-temp [:model/Card card {:dataset_query {:database (mt/id)
                                                         :type     :native
                                                         :native   {:query         "SELECT {{msg}} AS message"
                                                                    :template-tags {:msg {:id           "_MSG_"
                                                                                          :name         "msg"
                                                                                          :display-name "Message"
                                                                                          :type         "text"
                                                                                          :required     true
                                                                                          :default      "Wow"}}}}}]
          (with-temp-public-dashboard [dash {:parameters [{:name "Message"
                                                           :slug "msg"
                                                           :id   "_MSG_"
                                                           :type "category"}]}]
            (let [dashcard (add-card-to-dashboard! card dash
                                                   :parameter_mappings [{:card_id      (u/the-id card)
                                                                         :target       [:variable [:template-tag :msg]]
                                                                         :parameter_id "_MSG_"}])]
              (is (= [["World"]]
                     (-> (mt/user-http-request :crowberto
                                               :get (dashcard-url dash card dashcard)
                                               :parameters (json/encode
                                                            [{:type    :category
                                                              :target  [:variable [:template-tag :msg]]
                                                              :value   "World"
                                                              :default "Hello"
                                                              :id      "_MSG_"}]))
                         mt/rows))))))))))

;;; --------------------------- Check that parameter information comes back with Dashboard ---------------------------

(deftest double-check-that-the-field-has-fieldvalues
  ;; Manually activate Field values since they are not created during sync (#53387)
  (field-values/get-or-create-full-field-values! (t2/select-one :model/Field :id (mt/id :venues :price)))
  (is (= [1 2 3 4]
         (t2/select-one-fn :values :model/FieldValues :field_id (mt/id :venues :price)))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                        New FieldValues search endpoints                                        |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn mbql-card-referencing [table-kw field-kw]
  {:dataset_query
   {:database (mt/id)
    :type     :query
    :query    {:source-table (mt/id table-kw)
               :filter       [:= [:field (mt/id table-kw field-kw) nil] "Krua Siri"]}}})

(def parameter-id "12345678")

(defn do-with-sharing-enabled-and-temp-dashcard-referencing! [table-kw field-kw f]
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (mt/with-temp [:model/Dashboard     dashboard (assoc (shared-obj)
                                                         :parameters [{:id   parameter-id
                                                                       :type :number}])
                   :model/Card          card      (mbql-card-referencing table-kw field-kw)
                   :model/DashboardCard dashcard  {:dashboard_id       (u/the-id dashboard)
                                                   :card_id            (u/the-id card)
                                                   :parameter_mappings [{:card_id (u/the-id card)
                                                                         :parameter_id parameter-id
                                                                         :target  [:dimension
                                                                                   [:field
                                                                                    (mt/id table-kw field-kw) nil]]}]}]
      (f dashboard card dashcard))))

(defmacro with-sharing-enabled-and-temp-dashcard-referencing!
  {:style/indent 3}
  [table-kw field-kw [dashboard-binding card-binding dashcard-binding] & body]
  `(do-with-sharing-enabled-and-temp-dashcard-referencing!
    ~table-kw ~field-kw
    (fn [~(or dashboard-binding '_) ~(or card-binding '_) ~(or dashcard-binding '_)]
      ~@body)))

;;; ------------------------------------------- GET /api/public/action/:uuid -------------------------------------------

(deftest fetch-action-test
  (testing "GET /api/public/action/:uuid"
    (mt/with-actions-enabled
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (testing "should return 404 if Action doesn't exist"
          (is (= "Not found."
                 (client/client :get 404 (str "public/action/" (random-uuid))))))
        (let [action-opts (assoc-in (shared-obj) [:visualization_settings :fields] {"id" {:id "id"
                                                                                          :hidden true}
                                                                                    "name" {:id "name"
                                                                                            :hidden false}})
              uuid        (:public_uuid action-opts)]
          (testing "should return 404 if Action is archived"
            (mt/with-actions [{} (assoc action-opts :archived true)]
              (is (= "Not found."
                     (client/client :get 404 (str "public/action/" uuid))))))
          (mt/with-actions [{} action-opts]
            (let [public-action (client/client :get 200 (str "public/action/" uuid))]
              (testing "Happy path -- should be able to fetch the Action"
                (is (= #{:name
                         :id
                         :database_id
                         :visualization_settings
                         :parameters}
                       (set (keys public-action)))))
              (testing "parameters should not contain hidden fields"
                (is (= ["name"] ; "id" is hidden
                       (map :id (get public-action :parameters)))))
              (testing "visualization_settings.fields should not contain hidden fields"
                (is (= [:name] ; these keys are keywordized by client/client
                       (keys (get-in public-action [:visualization_settings :fields]))))))
            (testing "Check that we cannot fetch a public Action if public sharing is disabled"
              (mt/with-temporary-setting-values [enable-public-sharing false]
                (is (= "An error occurred."
                       (client/client :get 400 (str "public/action/" (:public_uuid action-opts)))))))
            (testing "Check that we cannot fetch a public Action if actions are disabled on the database"
              (mt/with-actions-disabled
                (is (= "An error occurred."
                       (client/client :get 400 (str "public/action/" (:public_uuid action-opts)))))))))))))

;;; --------------------------------------------- Param values endpoints ---------------------------------------------

(defn- param-values-url
  ([card-or-dashboard uuid param-key]
   (param-values-url card-or-dashboard uuid param-key nil))
  ([card-or-dashboard uuid param-key query]
   (str "public/"
        (name card-or-dashboard)
        "/" uuid
        "/params/" param-key
        (if query
          (str "/search/" query)
          "/values"))))

(deftest param-values-test
  (binding [custom-values/*max-rows* 5]
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (testing "with dashboard"
        (api.dashboard-test/with-chain-filter-fixtures [{:keys [dashboard param-keys]}]
          (let [uuid (str (random-uuid))]
            (is (= 1
                   (t2/update! :model/Dashboard :id (u/the-id dashboard) {:public_uuid uuid})))
            (testing "GET /api/public/dashboard/:uuid/params/:param-key/values"
              (testing "parameter with source is a static list"
                (is (= {:values          [["African"] ["American"] ["Asian"]]
                        :has_more_values false}
                       (client/client :get 200 (param-values-url :dashboard uuid (:static-category param-keys))))))
              (testing "parameter with source is card"
                (is (= {:values          [["African"] ["American"] ["Artisan"] ["Asian"] ["BBQ"]]
                        :has_more_values true}
                       (client/client :get 200 (param-values-url :dashboard uuid (:card param-keys))))))
              (testing "parameter with source is chain filter"
                (is (= {:values          [[2 "American"] [3 "Artisan"] [4 "Asian"] [5 "BBQ"] [6 "Bakery"]]
                        :has_more_values false}
                       (->> (client/client :get 200 (param-values-url :dashboard uuid (:category-id param-keys)))
                            (chain-filter-test/take-n-values 5))))
                (testing "with constraints"
                  (is (= {:values          [[44 "Korean"]]
                          :has_more_values false}
                         (client/client :get 200 (param-values-url :dashboard uuid (:category-id param-keys))
                                        (keyword (:id param-keys)) "7"))))))
            (testing "GET /api/public/dashboard/:uuid/params/:param-key/search/:query"
              (testing "parameter with source is a static list"
                (is (= {:values          [["African"]]
                        :has_more_values false}
                       (client/client :get 200 (param-values-url :dashboard uuid (:static-category param-keys) "af")))))
              (testing "parameter with source is card"
                (is (= {:values          [["African"]]
                        :has_more_values false}
                       (client/client :get 200 (param-values-url :dashboard uuid (:card param-keys) "afr")))))
              (testing "parameter with source is a chain filter"
                (is (= {:values          [["Fast Food"] ["Food Truck"] ["Seafood"]]
                        :has_more_values false}
                       (->> (client/client :get 200 (param-values-url :dashboard uuid (:category-name param-keys) "food"))
                            (chain-filter-test/take-n-values 3)))))))))
      (testing "with card"
        (api.card-test/with-card-param-values-fixtures [{:keys [card field-filter-card param-keys]}]
          (let [card-uuid (str (random-uuid))
                field-filter-uuid (str (random-uuid))]
            (is (= 1
                   (t2/update! :model/Card :id (u/the-id card) {:public_uuid card-uuid}))
                "Enabled public setting on card")
            (is (= 1
                   (t2/update! :model/Card :id (u/the-id field-filter-card) {:public_uuid field-filter-uuid}))
                "Enabled public setting on field-filter-card")
            (testing "GET /api/public/card/:uuid/params/:param-key/values"
              (testing "parameter with source is a static list"
                (is (= {:values          [["African"] ["American"] ["Asian"]]
                        :has_more_values false}
                       (client/client :get 200 (param-values-url :card card-uuid (:static-list param-keys))))))
              (testing "parameter with source is a card"
                (is (= {:values          [["20th Century Cafe"] ["25°"] ["33 Taps"]
                                          ["800 Degrees Neapolitan Pizzeria"] ["BCD Tofu House"]]
                        :has_more_values true}
                       (client/client :get 200 (param-values-url :card card-uuid (:card param-keys))))))
              (testing "parameter with source is a field filter"
                (testing "parameter with source is a card"
                  (let [resp (client/client
                              :get 200
                              (param-values-url :card field-filter-uuid
                                                (:field-values param-keys)))]
                    (is (false? (:has_more_values resp)))
                    (is (set/subset? #{["20th Century Cafe"] ["33 Taps"]}
                                     (-> resp :values set)))))))
            (testing "GET /api/public/card/:uuid/params/:param-key/search/:query"
              (testing "parameter with source is a static list"
                (is (= {:values          [["African"]]
                        :has_more_values false}
                       (client/client :get 200 (param-values-url :card card-uuid (:static-list param-keys) "af")))))
              (testing "parameter with source is a card"
                (is (= {:values          [["Fred 62"] ["Red Medicine"]]
                        :has_more_values false}
                       (client/client :get 200 (param-values-url :card card-uuid (:card param-keys) "red")))))
              (testing "parameter with source is a field-filter"
                (is (partial= {:values
                               [["Barney's Beanery"]
                                ["My Brother's Bar-B-Q"]
                                ["Tanoshi Sushi & Sake Bar"]
                                ["The Misfit Restaurant + Bar"]
                                ["Two Sisters Bar & Books"]
                                ["bigmista's barbecue"]]
                               :has_more_values true}
                              (client/client
                               :get 200
                               (param-values-url :card field-filter-uuid
                                                 (:field-values param-keys) "bar"))))))))))))

(deftest param-values-input-box-test
  (testing "A filter set to Input box (values_query_type = none) offers no values, even anonymously (SEC-1211)"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (let [name-param-id     "_NAME_"
            contains-param-id "_NAME_CONTAINS_"
            category-param-id "_CATEGORY_"
            parameters        [{:id                name-param-id
                                :name              "Name"
                                :slug              "name"
                                :type              :string/=
                                :values_query_type "none"
                                :target            [:dimension [:field (mt/id :venues :name) nil]]}
                               ;; the frontend defaults a `contains` filter to an Input box without saving
                               ;; `values_query_type`
                               {:id     contains-param-id
                                :name   "Name contains"
                                :slug   "name_contains"
                                :type   :string/contains
                                :target [:dimension [:field (mt/id :venues :name) nil]]}
                               {:id                category-param-id
                                :name              "Category"
                                :slug              "category"
                                :type              :id
                                :values_query_type "none"
                                :target            [:dimension [:field (mt/id :venues :category_id) nil]]}]]
        (mt/with-temp [:model/Card {card-id :id, card-uuid :public_uuid} {:public_uuid   (str (random-uuid))
                                                                          :dataset_query (mt/mbql-query venues {:filter [:= $price 1]})
                                                                          :parameters    parameters}
                       :model/Dashboard {dash-uuid :public_uuid, dashboard-id :id} {:public_uuid (str (random-uuid))
                                                                                    :parameters  (mapv #(dissoc % :target) parameters)}
                       :model/DashboardCard _ {:dashboard_id       dashboard-id
                                               :card_id            card-id
                                               :parameter_mappings (for [{:keys [id target]} parameters]
                                                                     {:parameter_id id, :card_id card-id, :target target})}]
          (doseq [[model uuid] [[:card card-uuid] [:dashboard dash-uuid]]
                  param-id     [name-param-id contains-param-id]]
            (testing (format "GET /api/public/%s/:uuid/params/%s/values" (name model) param-id)
              (is (= {:values [], :has_more_values false}
                     (client/client :get 200 (param-values-url model uuid param-id)))))
            (testing (format "GET /api/public/%s/:uuid/params/%s/search/:query" (name model) param-id)
              (is (= {:values [], :has_more_values false}
                     (client/client :get 200 (param-values-url model uuid param-id "red"))))))
          (doseq [[model uuid] [[:card card-uuid] [:dashboard dash-uuid]]]
            (testing (format "GET /api/public/%s/:uuid/params/:param-key/remapping still labels a chosen value" (name model))
              (is (= [2 "American"]
                     (client/client :get 200 (format "public/%s/%s/params/%s/remapping?value=2"
                                                     (name model) uuid category-param-id)))))))))))

(deftest card-param-fields-public-columns-test
  (testing "GET /api/public/card/:uuid :param_fields only carry the public Field columns"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (let [mp (mt/metadata-provider)]
        (mt/with-temp [:model/Card card (assoc (shared-obj)
                                               :dataset_query
                                               (-> (lib/native-query mp "SELECT COUNT(*) FROM VENUES WHERE {{category}}")
                                                   (lib/with-template-tags
                                                     {"category" {:id           "_CATEGORY_"
                                                                  :name         "category"
                                                                  :display-name "Category"
                                                                  :type         :dimension
                                                                  :field-id     (mt/id :venues :category_id)
                                                                  :widget-type  :id}})))]
          (is (= {:_CATEGORY_ [{:id                 (mt/id :venues :category_id)
                                :table_id           (mt/id :venues)
                                :display_name       "Category ID"
                                :base_type          "type/Integer"
                                :effective_type     (field-effective-type (mt/id :venues :category_id))
                                :settings           nil
                                :name               "CATEGORY_ID"
                                :semantic_type      "type/FK"
                                :has_field_values   "none"
                                :fk_target_field_id (mt/id :categories :id)
                                :target             (categories-id-target)
                                :dimensions         []}]}
                 (:param_fields (client/client :get 200 (str "public/card/" (:public_uuid card)))))))))))

(deftest dashboard-param-fields-anonymous-fk-target-test
  (testing "GET /api/public/dashboard/:uuid :param_fields carry an FK's target without a session"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-sharing-enabled-and-temp-dashcard-referencing! :orders :user_id [dashboard]
        (testing "the target labels the FK's values, so a public widget cannot remap them without it"
          (is (=? {:id       (mt/id :people :id)
                   :name_field {:id (mt/id :people :name)}}
                  (-> (client/client :get 200 (str "public/dashboard/" (:public_uuid dashboard)))
                      :param_fields
                      vals
                      ffirst
                      :target))))))))

(deftest dashboard-param-fields-public-columns-test
  (testing "GET /api/public/dashboard/:uuid :param_fields only carry the public Field columns"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (let [mp (mt/metadata-provider)]
        (mt/with-temp [:model/Dashboard     dashboard (assoc (shared-obj)
                                                             :parameters [{:id   "_CATEGORY_ID_"
                                                                           :name "Category ID"
                                                                           :slug "category_id"
                                                                           :type :id}])
                       :model/Card          card      {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                       :model/DashboardCard _         {:dashboard_id       (u/the-id dashboard)
                                                       :card_id            (u/the-id card)
                                                       :parameter_mappings [{:parameter_id "_CATEGORY_ID_"
                                                                             :card_id      (u/the-id card)
                                                                             :target       [:dimension [:field (mt/id :venues :category_id) nil]]}]}]
          (is (= {:_CATEGORY_ID_ [{:id                 (mt/id :venues :category_id)
                                   :table_id           (mt/id :venues)
                                   :display_name       "Category ID"
                                   :base_type          "type/Integer"
                                   :effective_type     (field-effective-type (mt/id :venues :category_id))
                                   :settings           nil
                                   :name               "CATEGORY_ID"
                                   :semantic_type      "type/FK"
                                   :has_field_values   "none"
                                   :fk_target_field_id (mt/id :categories :id)
                                   :target             (categories-id-target)
                                   :dimensions         []}]}
                 (:param_fields (client/client :get 200 (str "public/dashboard/" (:public_uuid dashboard)))))))))))

(deftest card-param-fields-nested-fields-public-columns-test
  (testing "GET /api/public/card/:uuid nested :param_fields Fields only carry the public Field columns too"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (let [mp              (mt/metadata-provider)
            venues-id       {:id                 (mt/id :venues :id)
                             :table_id           (mt/id :venues)
                             :display_name       "ID"
                             :base_type          "type/BigInteger"
                             :effective_type     (field-effective-type (mt/id :venues :id))
                             :settings           nil
                             :name               "ID"
                             :semantic_type      "type/PK"
                             :has_field_values   "none"
                             :fk_target_field_id nil}
            venues-name     {:id                 (mt/id :venues :name)
                             :table_id           (mt/id :venues)
                             :display_name       "Name"
                             :base_type          "type/Text"
                             :effective_type     (field-effective-type (mt/id :venues :name))
                             :settings           nil
                             :name               "NAME"
                             :semantic_type      "type/Name"
                             :has_field_values   "list"
                             :fk_target_field_id nil}
            venues-category {:id                 (mt/id :venues :category_id)
                             :table_id           (mt/id :venues)
                             :display_name       "Category ID"
                             :base_type          "type/Integer"
                             :effective_type     (field-effective-type (mt/id :venues :category_id))
                             :settings           nil
                             :name               "CATEGORY_ID"
                             :semantic_type      "type/FK"
                             :has_field_values   "none"
                             :fk_target_field_id (mt/id :categories :id)
                             :target             (categories-id-target)}
            categories-name {:id                 (mt/id :categories :name)
                             :table_id           (mt/id :categories)
                             :display_name       "Name"
                             :base_type          "type/Text"
                             :effective_type     (field-effective-type (mt/id :categories :name))
                             :settings           nil
                             :name               "NAME"
                             :semantic_type      "type/Name"
                             :has_field_values   "list"
                             :fk_target_field_id nil}]
        (mt/with-temp [:model/Dimension dimension {:field_id                (mt/id :venues :category_id)
                                                   :name                    "Category"
                                                   :type                    :external
                                                   :human_readable_field_id (mt/id :categories :name)}
                       :model/Card      card      (assoc (shared-obj)
                                                         :dataset_query
                                                         (-> (lib/native-query mp "SELECT COUNT(*) FROM VENUES WHERE {{id}} AND {{category}}")
                                                             (lib/with-template-tags
                                                               {"id"       {:id           "_ID_"
                                                                            :name         "id"
                                                                            :display-name "ID"
                                                                            :type         :dimension
                                                                            :field-id     (mt/id :venues :id)
                                                                            :widget-type  :id}
                                                                "category" {:id           "_CATEGORY_"
                                                                            :name         "category"
                                                                            :display-name "Category"
                                                                            :type         :dimension
                                                                            :field-id     (mt/id :venues :category_id)
                                                                            :widget-type  :id}})))]
          (testing ":name_field of a PK, the :dimensions :human_readable_field, and no FK :target without a session"
            (is (= {:_ID_       [(assoc venues-id :name_field venues-name, :dimensions [])]
                    :_CATEGORY_ [(assoc venues-category
                                        :dimensions [{:id                      (:id dimension)
                                                      :entity_id               (:entity_id dimension)
                                                      :field_id                (mt/id :venues :category_id)
                                                      :name                    "Category"
                                                      :type                    "external"
                                                      :human_readable_field_id (mt/id :categories :name)
                                                      :human_readable_field    categories-name}])]}
                   (:param_fields (client/client :get 200 (str "public/card/" (:public_uuid card))))))))))))

(deftest dashboard-param-fields-unmapped-template-tag-test
  (testing "GET /api/public/dashboard/:uuid :param_fields never carry entries for a native card's template tags that
            have no matching dashboard parameter"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (let [mp (mt/metadata-provider)]
        (mt/with-temp [:model/Dashboard     dash (assoc (shared-obj) :parameters [])
                       :model/Card          card {:dataset_query (-> (lib/native-query mp "SELECT COUNT(*) FROM VENUES WHERE {{category}}")
                                                                     (lib/with-template-tags
                                                                       {"category" {:id           "_TAG_CATEGORY_"
                                                                                    :name         "category"
                                                                                    :display-name "Category"
                                                                                    :type         :dimension
                                                                                    :field-id     (mt/id :venues :category_id)
                                                                                    :widget-type  :id}}))}
                       :model/DashboardCard _    {:dashboard_id       (:id dash)
                                                  :card_id            (:id card)
                                                  :parameter_mappings []}]
          (let [response (client/client :get 200 (str "public/dashboard/" (:public_uuid dash)))]
            (is (= [] (:parameters response)))
            (is (= {} (:param_fields response)))))))))

(deftest dashboard-field-params-field-names-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (mt/with-temp
      [:model/Dashboard     dash      {:parameters [{:name "Category Name"
                                                     :slug "category_name"
                                                     :id   "_CATEGORY_NAME_"
                                                     :type "category"}]
                                       :public_uuid (str (random-uuid))}
       :model/Card          card      {:name "Card attached to dashcard"
                                       :dataset_query {:database (mt/id)
                                                       :type     :query
                                                       :query    {:source-table (mt/id :categories)}}
                                       :type :model}
       :model/DashboardCard _         {:dashboard_id       (:id dash)
                                       :card_id            (:id card)
                                       :parameter_mappings [{:parameter_id "_CATEGORY_NAME_"
                                                             :target       [:dimension [:field "NAME" {:base-type :type/Text}]]}]}]
      (is (=? {:param_fields {(keyword "_CATEGORY_NAME_")
                              [{:semantic_type "type/Name",
                                :table_id (mt/id :categories)
                                :name "NAME",
                                :has_field_values "list",
                                :fk_target_field_id nil,
                                :dimensions (),
                                :id (mt/id :categories :name)
                                :display_name "Name",
                                :base_type "type/Text"}]}}
              (client/client :get 200 (format "public/dashboard/%s" (:public_uuid dash)))))
      (is (=? {:values #(set/subset? #{["African"] ["BBQ"]} (set %1))}
              (client/client :get 200 (format "public/dashboard/%s/params/%s/values" (:public_uuid dash) "_CATEGORY_NAME_")))))))

(deftest param-values-ignore-current-user-permissions-test
  (testing "Should not fail if request is authenticated but current user does not have data permissions"
    (mt/with-temp-copy-of-db
      (mt/with-no-data-perms-for-all-users!
        (binding [custom-values/*max-rows* 5]
          (mt/with-temporary-setting-values [enable-public-sharing true]
            (testing "with dashboard"
              (api.dashboard-test/with-chain-filter-fixtures [{:keys [dashboard param-keys]}]
                (let [uuid (str (random-uuid))]
                  (is (= 1
                         (t2/update! :model/Dashboard :id (u/the-id dashboard) {:public_uuid uuid})))
                  (testing "GET /api/public/dashboard/:uuid/params/:param-key/values"
                    (is (= {:values          [[2 "American"] [3 "Artisan"] [4 "Asian"] [5 "BBQ"] [6 "Bakery"]]
                            :has_more_values false}
                           (->> (mt/user-http-request :rasta :get 200 (param-values-url :dashboard uuid (:category-id param-keys)))
                                (chain-filter-test/take-n-values 5)))))
                  (testing "GET /api/public/dashboard/:uuid/params/:param-key/search/:prefix"
                    (is (= {:values          [["Fast Food"] ["Food Truck"] ["Seafood"]]
                            :has_more_values false}
                           (->> (mt/user-http-request :rasta :get 200 (param-values-url :dashboard uuid (:category-name param-keys) "food"))
                                (chain-filter-test/take-n-values 3))))))))
            (testing "with card"
              (api.card-test/with-card-param-values-fixtures [{:keys [card param-keys]}]
                (let [uuid (str (random-uuid))]
                  (is (= 1
                         (t2/update! :model/Card :id (u/the-id card) {:public_uuid uuid})))
                  (testing "GET /api/public/card/:uuid/params/:param-key/values"
                    (is (= {:values          [["African"] ["American"] ["Asian"]]
                            :has_more_values false}
                           (client/client :get 200 (param-values-url :card uuid (:static-list param-keys)))))
                    (is (= {:values          [["20th Century Cafe"] ["25°"] ["33 Taps"]
                                              ["800 Degrees Neapolitan Pizzeria"] ["BCD Tofu House"]]
                            :has_more_values true}
                           (client/client :get 200 (param-values-url :card uuid (:card param-keys))))))
                  (testing "GET /api/public/card/:uuid/params/:param-key/search/:query"
                    (is (= {:values          [["African"]]
                            :has_more_values false}
                           (client/client :get 200 (param-values-url :card uuid (:static-list param-keys) "afr"))))
                    (is (= {:values          [["Fred 62"] ["Red Medicine"]]
                            :has_more_values false}
                           (client/client :get 200 (param-values-url :card uuid (:card param-keys) "red"))))))))))))))

;;; -------------------------------------- Param remapping endpoints ---------------------------------------

(deftest dashboard-param-value-remapping-test
  (let [id-param-id   "id-param-id"
        list-param-id "static-labeled-list"
        uuid (str (random-uuid))]
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:public_uuid uuid
                                                        :parameters [{:name      "ID"
                                                                      :id        id-param-id
                                                                      :type      :id}
                                                                     {:name                 "Static Category label"
                                                                      :id                   list-param-id
                                                                      :type                 "category"
                                                                      :values_source_type   "static-list"
                                                                      :values_source_config {:values [["A frican" "Af"]
                                                                                                      ["American" "Am"]
                                                                                                      ["A   sian" "As"]]}}]}
                   :model/Card {orders-card-id :id} {:dataset_query (mt/mbql-query orders)}
                   :model/Card {people-card-id :id} {:dataset_query (mt/mbql-query people)}
                   :model/DashboardCard _ {:dashboard_id       dashboard-id
                                           :card_id            orders-card-id
                                           :parameter_mappings [{:parameter_id id-param-id
                                                                 :card_id      orders-card-id
                                                                 :target       [:dimension [:field
                                                                                            (mt/id :orders :user_id)
                                                                                            {:base-type :type/Integer}]
                                                                                {:stage-number 0}]}]}
                   :model/DashboardCard _ {:dashboard_id       dashboard-id
                                           :card_id            people-card-id
                                           :parameter_mappings [{:parameter_id id-param-id
                                                                 :card_id      people-card-id
                                                                 :target       [:dimension [:field
                                                                                            (mt/id :people :id)
                                                                                            {:base-type :type/Integer}]
                                                                                {:stage-number 0}]}]}]
      (let [url #(str "public/dashboard/" uuid "/params/" %1 "/remapping?value=" %2)]
        (is (= [1 "Hudson Borer"]
               (client/client :get 200 (url id-param-id 1))))
        (is (= [(str Integer/MAX_VALUE)]
               (client/client :get 200 (url id-param-id Integer/MAX_VALUE))))
        (is (= ["A   sian" "As"]
               (client/client :get 200 (url list-param-id "A   sian"))))))))

(deftest card-param-value-remapping-test
  (let [param-static-list          "_STATIC_CATEGORY_"
        param-static-list-label    "_STATIC_CATEGORY_LABEL_"
        param-card                 "_CARD_"
        param-field-values         "name_param_id"
        param-labeled-field-values "id"]
    (mt/with-temp
      [:model/Card source-card {:database_id   (mt/id)
                                :table_id      (mt/id :venues)
                                :dataset_query (mt/mbql-query venues {:limit 5})}
       :model/Card field-filter-card {:public_uuid (str (random-uuid))
                                      :dataset_query
                                      {:database (mt/id)
                                       :type     :native
                                       :native   {:query         "SELECT COUNT(*) FROM VENUES WHERE {{NAME}}"
                                                  :template-tags {"NAME" {:id           param-field-values
                                                                          :name         "NAME"
                                                                          :display_name "Name"
                                                                          :type         :dimension
                                                                          :field-id     (mt/id :venues :name)
                                                                          :required     true}}}}
                                      :name       "native card with field filter"
                                      :parameters [{:id     param-field-values
                                                    :type   :string/=
                                                    :target [:dimension [:template-tag "NAME"]]
                                                    :name   "Name"
                                                    :slug   "NAME"}]}
       :model/Card name-mapped-card  {:public_uuid (str (random-uuid))
                                      :dataset_query
                                      {:database (mt/id)
                                       :type     :native
                                       :native   {:query         "SELECT COUNT(*) FROM PEOPLE WHERE {{ID}}"
                                                  :template-tags {"id" {:id           param-labeled-field-values
                                                                        :name         "ID"
                                                                        :display_name "Id"
                                                                        :type         :dimension
                                                                        :field-id     (mt/id :people :id)
                                                                        :required     true}}}}
                                      :name       "native card with named field filter"
                                      :parameters [{:id     param-labeled-field-values
                                                    :type   :number/>=
                                                    :target [:dimension [:template-tag "id"]]
                                                    :name   "Id"
                                                    :slug   "id"}]}
       :model/Card card        {:public_uuid (str (random-uuid))
                                :database_id   (mt/id)
                                :dataset_query (mt/mbql-query venues)
                                :parameters    [{:name                 "Static Category"
                                                 :slug                 "static_category"
                                                 :id                   param-static-list
                                                 :type                 "category"
                                                 :values_source_type   "static-list"
                                                 :values_source_config {:values ["African" "American" "Asian"]}}
                                                {:name                 "Static Category label"
                                                 :slug                 "static_category_label"
                                                 :id                   param-static-list-label
                                                 :type                 "category"
                                                 :values_source_type   "static-list"
                                                 :values_source_config {:values [["Af rican" "Af"] ["American" "Am"] ["Asian" "As"]]}}
                                                {:name                 "Card as source"
                                                 :slug                 "card"
                                                 :id                   param-card
                                                 :type                 "category"
                                                 :values_source_type   "card"
                                                 :values_source_config {:card_id     (:id source-card)
                                                                        :value_field (mt/$ids $venues.name)}}]
                                :table_id      (mt/id :venues)}]
      (let [request #(client/client :get 200
                                    (format "public/card/%s/params/%s/remapping?value=%s" (:public_uuid %1) %2 %3))]
        (are [card value-source value] (= [value] (request card value-source value))
          field-filter-card param-field-values      "20th Century Cafe"
          field-filter-card param-field-values      "Not a value in the DB"
          card              param-card              "33 Taps"
          card              param-card              "Not provided by the card"
          card              param-static-list       "African"
          card              param-static-list       "Whatever"
          card              param-static-list-label "European")
        (is (= ["Af rican" "Af"] (request card param-static-list-label "Af rican")))
        (is (= [42 "Reyes Strosin"] (request name-mapped-card param-labeled-field-values "42")))))))

;;; --------------------------------------------- Pivot tables ---------------------------------------------

(deftest ^:mb/driver-tests pivot-public-card-test
  (mt/test-drivers (api.pivots/applicable-drivers)
    (mt/dataset test-data
      (testing "GET /api/public/pivot/card/:uuid/query"
        (mt/with-temporary-setting-values [enable-public-sharing true]
          (with-temp-public-card [{uuid :public_uuid} (api.pivots/pivot-card)]
            (let [result (client/client :get 202 (format "public/pivot/card/%s/query" uuid))
                  rows   (mt/rows result)]
              (is (nil? (:row_count result))) ;; row_count isn't included in public endpoints
              (is (= "completed" (:status result)))
              (is (= 6 (count (get-in result [:data :cols]))))
              (is (= 1144 (count rows)))
              (is (= ["AK" "Affiliate" "Doohickey" 0 18 81] (first rows)))
              (is (= ["CO" "Affiliate" "Gadget" 0 62 211] (nth rows 100)))
              (is (= [nil nil nil 7 18760 69540] (last rows))))))))))

(defn- pivot-dashcard-url
  "URL for fetching results of a public DashCard."
  [dash card dashcard]
  (format "public/pivot/dashboard/%s/dashcard/%d/card/%d" (:public_uuid dash) (u/the-id dashcard) (u/the-id card)))

(defn- do-with-temp-dashboard-and-public-pivot-card [f]
  (mt/dataset test-data
    (with-temp-public-dashboard [dash {:parameters [{:id      "_STATE_"
                                                     :name    "State"
                                                     :slug    "state"
                                                     :type    "text"
                                                     :target  [:dimension (mt/$ids $orders.user_id->people.state)]
                                                     :default nil}]}]
      (with-temp-public-card [card (api.pivots/pivot-card)]
        (let [dashcard (add-card-to-dashboard!
                        card
                        dash
                        :parameter_mappings [{:parameter_id "_STATE_"
                                              :card_id      (u/the-id card)
                                              :target       [:dimension (mt/$ids $orders.user_id->people.state)]}])]
          (f dash card dashcard))))))

(deftest ^:mb/driver-tests pivot-public-dashcard-test
  (testing "GET /api/public/pivot/dashboard/:uuid/dashcard/:dashcard-id/card/:card-id"
    (mt/test-drivers (api.pivots/applicable-drivers)
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (do-with-temp-dashboard-and-public-pivot-card
         (fn [dash card dashcard]
           (letfn [(results [& query-parameters]
                     (apply client/client :get 202 (pivot-dashcard-url dash card dashcard) query-parameters))]
             (testing "without parameters"
               (let [result (results)]
                 (is (=? {:status "completed"}
                         result))
                 ;; [[metabase.public-sharing-rest.api/transform-results]] should remove `row_count`
                 (testing "row_count isn't included in public endpoints"
                   (is (nil? (:row_count result))))
                 (is (= 6 (count (get-in result [:data :cols]))))
                 (let [rows (mt/rows result)]
                   (is (= 1144 (count rows)))
                   (is (= ["AK" "Affiliate" "Doohickey" 0 18 81] (first rows)))
                   (is (= ["CO" "Affiliate" "Gadget" 0 62 211] (nth rows 100)))
                   (is (= [nil nil nil 7 18760 69540] (last rows))))))
             (testing "with parameters"
               (let [result (results :parameters (json/encode [{:name   "State"
                                                                :id     "_STATE_"
                                                                :type   :text
                                                                :slug   :state
                                                                :target [:dimension (mt/$ids $orders.user_id->people.state)]
                                                                :value  ["CA" "WA"]}]))]
                 (is (=? {:status "completed"}
                         result))
                 (testing "row_count isn't included in public endpoints"
                   (is (nil? (:row_count result))))
                 (is (= 6 (count (get-in result [:data :cols]))))
                 (let [rows (mt/rows result)]
                   (is (= 80 (count rows)))
                   (is (= ["CA" "Affiliate" "Doohickey" 0 16 48] (first rows)))
                   (is (= [nil "Google" "Gizmo" 1 52 186] (nth rows 50)))
                   (is (= [nil nil nil 7 1015 3758] (last rows)))))))))))))

(deftest ^:mb/driver-tests public-pivot-dashcard-errors-test
  (testing "GET /api/public/pivot/dashboard/:uuid/dashcard/:dashcard-id/card/:card-id"
    (mt/test-drivers (api.pivots/applicable-drivers)
      (do-with-temp-dashboard-and-public-pivot-card
       (fn [dash card dashcard]
         (testing "Shouldn't be able to execute a public DashCard if public sharing is disabled"
           (mt/with-temporary-setting-values [enable-public-sharing false]
             (is (= "An error occurred."
                    (client/client :get 400 (pivot-dashcard-url dash card dashcard)))))
           (mt/with-temporary-setting-values [enable-public-sharing true]
             (testing "Should get a 404"
               (testing "if the Dashboard doesn't exist"
                 (is (= "Not found."
                        (client/client :get 404 (dashcard-url {:public_uuid (random-uuid)} card dashcard)))))
               (testing "if the Card doesn't exist"
                 (is (= "Not found."
                        (client/client :get 404 (dashcard-url dash Integer/MAX_VALUE dashcard)))))
               (testing "if the Card exists, but it's not part of this Dashboard"
                 (mt/with-temp [:model/Card card]
                   (is (= "Not found."
                          (client/client :get 404 (dashcard-url dash card dashcard))))))
               (testing "if the Card has been archived."
                 (t2/update! :model/Card :id (u/the-id card) {:archived true})
                 (is (= "Not found."
                        (client/client :get 404 (dashcard-url dash card dashcard)))))))))))))

(def ^:private error-leak-sql-canary "ERROR_LEAK_SQL_CANARY")
(def ^:private error-leak-card-name-canary "ERROR LEAK CARD NAME CANARY")

(defn- date-param-native-card
  "A healthy native Card with a date field filter, so a caller-supplied parameter value can drive it to an error without
  the Card itself being broken."
  [display]
  {:name          error-leak-card-name-canary
   :display       display
   :dataset_query {:database (mt/id)
                   :type     :native
                   :native   {:query         (str "SELECT COUNT(*) AS N FROM ORDERS WHERE {{d}} -- " error-leak-sql-canary)
                              :template-tags {"d" {:id           "d"
                                                   :name         "d"
                                                   :display-name "D"
                                                   :type         :dimension
                                                   :widget-type  :date/all-options
                                                   :field-id     (mt/id :orders :created_at)}}}}
   :parameters    [{:id     "d"
                    :type   :date/all-options
                    :name   "D"
                    :slug   "d"
                    :target [:dimension [:template-tag "d"]]}]})

(def ^:private unparseable-date-param
  "A parameter value that passes endpoint validation but blows up while the query is being built."
  (json/encode [{:id     "d"
                 :type   "date/all-options"
                 :target ["dimension" ["template-tag" "d"]]
                 :value  "NOT-A-DATE"}]))

(defn- assert-generic-query-error
  "Assert that `response` (from [[client/client-full-response]]) is the generic public-endpoint failure body and that
  nothing about the Card leaked into it."
  [{:keys [status body]}]
  (let [body-str (pr-str body)]
    (testing "the query genuinely failed"
      (is (contains? #{400 500} status)))
    (testing "the body is the generic failed-query shape"
      (is (=? {:status "failed"
               :error  string?}
              body))
      (is (set/subset? (set (keys body)) #{:status :error :error_type})))
    (testing "the Card's SQL, name, and a stacktrace must not reach an unauthenticated caller"
      (is (not (str/includes? body-str error-leak-sql-canary)))
      (is (not (str/includes? body-str error-leak-card-name-canary)))
      (is (not (str/includes? body-str ":trace")))
      (is (not (str/includes? body-str ":via"))))))

(deftest public-pivot-card-error-does-not-leak-query-test
  (testing "GET /api/public/pivot/card/:uuid/query"
    (testing "an error raised while building the pivot sub-queries must not leak the Card's query or a stacktrace"
      (mt/dataset test-data
        (mt/with-temporary-setting-values [enable-public-sharing true]
          (with-temp-public-card [{uuid :public_uuid} (date-param-native-card :pivot)]
            (let [url (format "public/pivot/card/%s/query" uuid)]
              (testing "sanity check: the Card is healthy without the bad parameter"
                (is (= 202 (:status (client/client-full-response :get url)))))
              (assert-generic-query-error
               (client/client-full-response :get url :parameters unparseable-date-param)))))))))

(deftest public-card-with-pivot-display-error-does-not-leak-query-test
  (testing "GET /api/public/card/:uuid/query"
    (testing "a Card with :display :pivot takes the pivot path on its ordinary public link too"
      (mt/dataset test-data
        (mt/with-temporary-setting-values [enable-public-sharing true]
          (with-temp-public-card [{uuid :public_uuid} (date-param-native-card :pivot)]
            (assert-generic-query-error
             (client/client-full-response :get (format "public/card/%s/query" uuid)
                                          :parameters unparseable-date-param))))))))

(defn- matches?
  "Whether `body`, a response as the test client parsed its JSON, matches `schema` once decoded the way a JSON client
  would read that schema."
  [schema body]
  ;; The test client reads a JSON array as a list, and `:tuple` only accepts a vector.
  (let [transformer (mtx/transformer
                     (mtx/json-transformer)
                     {:name :tuples, :decoders {:tuple #(cond-> % (sequential? %) vec)}})]
    (mr/validate schema (mc/decode schema body transformer))))

(deftest public-query-result-schema-test
  (testing "GET /api/public/card/:uuid/query returns the bodies its schemas document"
    (mt/dataset test-data
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (with-temp-public-card [{uuid :public_uuid} (date-param-native-card :table)]
          (let [url (format "public/card/%s/query" uuid)]
            (testing "a completed query"
              (let [body (client/client :get 202 url)]
                (is (= "completed" (:status body)))
                (is (matches? ::api.public/query-result body))))
            (testing "a failed query"
              (let [{:keys [status body]} (client/client-full-response :get url :parameters unparseable-date-param)]
                (is (contains? #{400 500} status))
                (is (= "failed" (:status body)))
                (is (matches? ::api.public/query-error body))))))
        (testing "a completed query with a trend line"
          (with-temp-public-card [{uuid :public_uuid} {:display       :line
                                                       :dataset_query (mt/mbql-query orders
                                                                        {:aggregation [[:count] [:sum $total]]
                                                                         :breakout    [!month.created_at]})}]
            (let [body (client/client :get 202 (format "public/card/%s/query" uuid))]
              (is (seq (get-in body [:data :insights])))
              (is (matches? ::api.public/query-result body)))))))))

(deftest public-pivot-dashcard-error-does-not-leak-query-test
  (testing "GET /api/public/pivot/dashboard/:uuid/dashcard/:dashcard-id/card/:card-id"
    (testing "an error raised before the QP runs must not leak the query of a Card that is not itself public"
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (with-temp-public-dashboard [dash]
          (mt/with-temp [:model/Card card {:name          error-leak-card-name-canary
                                           :display       :pivot
                                           :dataset_query {:database (mt/id)
                                                           :type     :native
                                                           :native   {:query (str "SELECT * FROM no_such_table -- "
                                                                                  error-leak-sql-canary)}}}]
            (let [dashcard (add-card-to-dashboard! card dash)]
              ;; Both pivot flows fail with the same H2 "table not found" root cause, but H2 embeds the
              ;; compiled SQL in its error message and the compiled SQL has different Metabase-added
              ;; comments per path. The parity signature compares message text, so it flags this as a
              ;; divergence even though the user-visible outcome is identical. Disable parity for this
              ;; test rather than loosen the signature across the board.
              (api.pivots/without-pivot-parity-check
               (is (nil? (:public_uuid card)))
               (assert-generic-query-error
                (client/client-full-response :get (pivot-dashcard-url dash card dashcard)))))))))))

(deftest public-card-query-exception-outside-qp-does-not-leak-test
  (testing "GET /api/public/card/:uuid/query"
    (testing "an exception that escapes the QP entirely (thrown outside its error-handling middleware) is still sanitized"
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (with-temp-public-card [{uuid :public_uuid} {:name error-leak-card-name-canary}]
          (mt/with-dynamic-fn-redefs [qp.card/process-query-for-card-default-qp
                                      (fn [query _rff]
                                        (throw (ex-info (str "Boom " error-leak-sql-canary) {:query query})))]
            (assert-generic-query-error
             (client/client-full-response :get (format "public/card/%s/query" uuid)))))))))

;;; ------------------------- POST /api/public/dashboard/:dashboard-uuid/dashcard/:uuid/execute ------------------------------

(deftest execute-public-dashcard-action-test
  (mt/with-actions-test-data-and-actions-enabled
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-temp-public-dashboard [dash {:parameters []}]
        (mt/with-actions [{:keys [action-id model-id]} {}]
          (mt/with-temp [:model/DashboardCard {dashcard-id :id} {:dashboard_id (:id dash)
                                                                 :action_id action-id
                                                                 :card_id model-id}]
            (with-redefs [api.public/dashcard-execution-throttle (throttle/make-throttler :dashcard-id :attempts-threshold 1)]
              (is (partial= {:rows-affected 1}
                            (client/client
                             :post 200
                             (format "public/dashboard/%s/dashcard/%s/execute"
                                     (:public_uuid dash)
                                     dashcard-id)
                             {:parameters {:id 1 :name "European"}})))
              (let [throttled-response (client/client-full-response
                                        :post 429
                                        (format "public/dashboard/%s/dashcard/%s/execute"
                                                (:public_uuid dash)
                                                dashcard-id)
                                        {:parameters {:id 1 :name "European"}})]
                (is (str/starts-with? (:body throttled-response) "Too many attempts!"))
                (is (contains? (:headers throttled-response) "Retry-After"))))))))))

(deftest execute-public-dashcard-custom-action-test
  (mt/with-temp-copy-of-db
    (mt/with-no-data-perms-for-all-users!
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-temporary-setting-values [enable-public-sharing true]
          (with-temp-public-dashboard [dash {:parameters []}]
            (mt/with-actions [{:keys [action-id model-id]} {}]
              (mt/with-temp [:model/DashboardCard {dashcard-id :id} {:dashboard_id (:id dash)
                                                                     :action_id action-id
                                                                     :card_id model-id}]
                (is (partial= {:rows-affected 1}
                              (client/client
                               :post 200
                               (format "public/dashboard/%s/dashcard/%s/execute"
                                       (:public_uuid dash)
                                       dashcard-id)
                               {:parameters {:id 1 :name "European"}})))))))))))

(deftest fetch-public-dashcard-action-test
  (mt/with-actions-test-data-and-actions-enabled
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (with-temp-public-dashboard [dash {:parameters []}]
        (mt/with-actions [{:keys [action-id model-id]} {:type :implicit}]
          (mt/with-temp [:model/DashboardCard {dashcard-id :id} {:dashboard_id (:id dash)
                                                                 :action_id action-id
                                                                 :card_id model-id}]
            (is (partial= {:id 1 :name "African"}
                          (client/client
                           :post 200
                           (format "public/dashboard/%s/dashcard/%s/execute/values" (:public_uuid dash) dashcard-id)
                           {:parameters {"id" 1}})))))))))

;;; --------------------------------- POST /api/public/action/:uuid/execute ----------------------------------

(deftest execute-public-action-test
  (mt/with-premium-features #{:advanced-permissions}
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-no-data-perms-for-all-users!
        (mt/with-temporary-setting-values [enable-public-sharing true]
          (let [{:keys [public_uuid] :as action-opts} (shared-obj)]
            (mt/with-actions [{} action-opts]
              ;; Decrease the throttle threshold to 1 so we can test the throttle,
              ;; and set the throttle delay high enough the throttle will definitely trigger
              (with-redefs [api.public/action-execution-throttle (throttle/make-throttler :action-uuid :attempts-threshold 1 :initial-delay-ms 20000)]
                (testing "Happy path - we can execute a public action"
                  (is (=? {:rows-affected 1}
                          (client/client
                           :post 200
                           (format "public/action/%s/execute" public_uuid)
                           {:parameters {:id 1 :name "European"}}))))
                (testing "Test throttle"
                  (let [throttled-response (client/client-full-response
                                            :post 429
                                            (format "public/action/%s/execute" public_uuid)
                                            {:parameters {:id 1 :name "European"}})]
                    (is (str/starts-with? (:body throttled-response) "Too many attempts!"))
                    (is (contains? (:headers throttled-response) "Retry-After"))))))
            ;; Lift the throttle attempts threshold so we don't have to wait between requests
            (with-redefs [api.public/action-execution-throttle (throttle/make-throttler :action-uuid :attempts-threshold 1000)]
              (mt/with-actions [{} (assoc action-opts :archived true)]
                (testing "Check that we get a 400 if the action is archived"
                  (is (= "Not found."
                         (client/client
                          :post 404
                          (format "public/action/%s/execute" (str (random-uuid)))
                          {:parameters {:id 1 :name "European"}})))))
              (mt/with-actions [{} action-opts]
                (testing "Check that we get a 400 if the action doesn't exist"
                  (is (= "Not found."
                         (client/client
                          :post 404
                          (format "public/action/%s/execute" (str (random-uuid)))
                          {:parameters {:id 1 :name "European"}}))))
                (testing "Check that we get a 400 if sharing is disabled."
                  (mt/with-temporary-setting-values [enable-public-sharing false]
                    (is (= "An error occurred."
                           (client/client
                            :post 400
                            (format "public/action/%s/execute" public_uuid)
                            {:parameters {:id 1 :name "European"}})))))
                (testing "Check that we get a 400 if actions are disabled for the database."
                  (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings {:database-enable-actions false}}
                    (is (= "An error occurred."
                           (client/client
                            :post 400
                            (format "public/action/%s/execute" public_uuid)
                            {:parameters {:id 1 :name "European"}})))))
                (testing "Check that we send a snowplow event when execute an action"
                  (snowplow-test/with-fake-snowplow-collector
                    (client/client
                     :post 200
                     (format "public/action/%s/execute" public_uuid)
                     {:parameters {:id 1 :name "European"}})
                    (is (= {:data   {"action_id" (t2/select-one-pk 'Action :public_uuid public_uuid)
                                     "event"     "action_executed"
                                     "source"    "public_form"
                                     "type"      "query"}
                            :user-id nil}
                           (last (snowplow-test/pop-event-data-and-user-id!))))))))))))))

(deftest execute-public-action-nested-value-refused-test
  (testing "a value that is an object, or a list holding a list, gets a 400, and the action doesn't run"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (let [{:keys [public_uuid] :as action-opts} (shared-obj)]
          (mt/with-actions [{} action-opts]
            (with-redefs [api.public/action-execution-throttle (throttle/make-throttler :action-uuid :attempts-threshold 1000)]
              (doseq [params [{"id" 1 "name" {"k" 1}} {"id" 1 "name" ["a" ["b"]]}]]
                (testing (pr-str params)
                  (is (= "An error occurred."
                         (client/client :post 400 (format "public/action/%s/execute" public_uuid) {:parameters params})))))
              (is (= [["African"]]
                     (mt/rows (qp/process-query (mt/mbql-query categories {:fields [$name] :filter [:= $id 1]}))))))))))))

(deftest execute-public-action-implicit-row-update-test
  (testing "POST /api/public/action/:uuid/execute works for an implicit row/update action"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-temporary-setting-values [enable-public-sharing true]
          (let [mp          (mt/metadata-provider)
                action-opts (assoc (shared-obj) :type :implicit :kind "row/update")]
            (mt/with-actions [_ {:type :model, :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :categories)))}
                              {} action-opts]
              (is (=? {:rows-updated 1}
                      (client/client :post 200
                                     (format "public/action/%s/execute" (:public_uuid action-opts))
                                     {:parameters {:id 1 :name "Bouncy Bears"}}))))))))))

(deftest format-export-middleware-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (testing "The `:format-export?` query processor middleware has the intended effect on file exports."
      (let [q             {:database (mt/id)
                           :type     :native
                           :native   {:query "SELECT 2000 AS number, '2024-03-26'::DATE AS date;"}}
            output-helper {:csv  (fn [output] (->> output csv/read-csv last))
                           :json (fn [output] (->> output (map (juxt :NUMBER :DATE)) last))}]
        (with-temp-public-card [{uuid :public_uuid} {:display :table :dataset_query q}]
          (doseq [[export-format apply-formatting? expected] [[:csv true ["2,000" "March 26, 2024"]]
                                                              [:csv false ["2000" "2024-03-26"]]
                                                              [:json true ["2,000" "March 26, 2024"]]
                                                              [:json false [2000 "2024-03-26"]]]]
            (testing (format "export_format %s yields expected output for %s exports." apply-formatting? export-format)
              (is (= expected
                     (->> (mt/user-http-request
                           :crowberto :get 200
                           (format "public/card/%s/query/%s?format_rows=%s" uuid (name export-format) apply-formatting?))
                          ((get output-helper export-format))))))))))))

;;; --------------------------------- POST /dashboard/:uuid/dashcard/:dashcard-id/card/:card-id/:export-format ----------------------------------

(deftest dashcard-card-export-test
  (testing "POST /dashboard/:uuid/dashcard/:dashcard-id/card/:card-id/:export-format"
    (let [uuid (str (random-uuid))]
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/with-temp [:model/Dashboard {dashboard-id :id} {:public_uuid uuid}
                       :model/Card {card-id :id} {:dataset_query (venues-query)}
                       :model/DashboardCard {dashcard-id :id} {:card_id      card-id
                                                               :dashboard_id dashboard-id}]
          (testing "CSV export"
            (is (str/starts-with? (u/strip-bom (client/client :post 200 (format "public/dashboard/%s/dashcard/%d/card/%d/csv"
                                                                                uuid
                                                                                dashcard-id
                                                                                card-id)))
                                  "ID,State,Latitude,Longitude\n")))
          (testing "urlencoded requests"
            (is (str/starts-with? (u/strip-bom (client/client :post 200 (format "public/dashboard/%s/dashcard/%d/card/%d/csv"
                                                                                uuid
                                                                                dashcard-id
                                                                                card-id)
                                                              {:request-options {:headers {"content-type" "application/x-www-form-urlencoded"}}}
                                                              {:format_rows true}))
                                  "ID,State,Latitude,Longitude\n")))
          (testing "Invalid id throws 404"
            (client/client :post 404 (format "public/dashboard/%s/dashcard/%d/card/%d/csv"
                                             uuid
                                             dashcard-id
                                             9998889978)))
          (testing "JSON export"
            (is (= 1 (-> (client/client :post 200 (format "public/dashboard/%s/dashcard/%d/card/%d/json"
                                                          uuid
                                                          dashcard-id
                                                          card-id))
                         first
                         :ID))))
          (testing "API export"
            (is (= 1 (-> (client/client :post 202 (format "public/dashboard/%s/dashcard/%d/card/%d/api"
                                                          uuid
                                                          dashcard-id
                                                          card-id))
                         :data
                         :rows
                         first
                         first))))
          (testing "XLSX export"
            (is (= "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                   (-> (client/client-full-response :post 200 (format "public/dashboard/%s/dashcard/%d/card/%d/xlsx"
                                                                      uuid
                                                                      dashcard-id
                                                                      card-id))
                       :headers
                       (get "Content-Type"))))))))))

(deftest dashcard-card-export-np-sharing-test
  (testing "POST /dashboard/:uuid/dashcard/:dashcard-id/card/:card-id/:export-format"
    (let [uuid (str (random-uuid))]
      (mt/with-temporary-setting-values [enable-public-sharing false]
        (mt/with-temp [:model/Dashboard {dashboard-id :id} {:public_uuid uuid}
                       :model/Card {card-id :id} {:dataset_query (venues-query)}
                       :model/DashboardCard {dashcard-id :id} {:card_id      card-id
                                                               :dashboard_id dashboard-id}]
          (testing "Cannot export when enable-public-sharing is false"
            (is (= "An error occurred." (client/client :post 400 (format "public/dashboard/%s/dashcard/%d/card/%d/csv"
                                                                         uuid
                                                                         dashcard-id
                                                                         card-id))))))))))

;;; ------------------------------------------ Tile endpoints ---------------------------------------------------------

(defn- png? [s]
  (= [\P \N \G] (drop 1 (take 4 s))))

(deftest card-tile-query-test
  (testing "GET api/public/tiles/card/:uuid/:zoom/:x/:y with latField and lonField query params"
    (let [uuid (str (random-uuid))]
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/with-temp [:model/Card _card {:dataset_query (venues-query)
                                          :public_uuid uuid}]
          (let [lat-field (tiles.api-test/encoded-lat-field-ref)
                lon-field (tiles.api-test/encoded-lon-field-ref)
                url (str "public/tiles/card/" uuid "/1/1/1")]
            (is (png? (client/client :get 200 url
                                     :latField lat-field
                                     :lonField lon-field)))))))))

(deftest dashcard-tile-query-test
  (testing "GET api/public/tiles/dashboard/:uuid/dashcard/:dashcard-id/card/:card-id/:zoom/:x/:y with latField and lonField query params"
    (let [uuid (str (random-uuid))]
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/with-temp [:model/Dashboard     {dashboard-id :id} {:public_uuid uuid}
                       :model/Card          {card-id :id}      {:dataset_query (venues-query)}
                       :model/DashboardCard {dashcard-id :id}  {:card_id card-id
                                                                :dashboard_id dashboard-id}]
          (let [lat-field (tiles.api-test/encoded-lat-field-ref)
                lon-field (tiles.api-test/encoded-lon-field-ref)
                url (str "public/tiles/dashboard/" uuid "/dashcard/" dashcard-id "/card/" card-id "/1/1/1")]
            (is (png? (client/client :get 200 url
                                     :latField lat-field
                                     :lonField lon-field)))))))))

(defn last-used-param-values
  "The `{parameter-id value}` map that `user-kw` would see as `dashboard-id`'s last used parameter values.

  `:last_used_param_values` hydrates off `api/*current-user-id*` rather than off an argument, so reading another
  user's values means binding it. Also used by [[metabase.embedding-rest.api.embed-test]]."
  [user-kw dashboard-id]
  (binding [api/*current-user-id* (mt/user->id user-kw)]
    (:last_used_param_values
     (t2/hydrate (t2/select-one :model/Dashboard :id dashboard-id) :last_used_param_values))))

(deftest dashcard-tile-query-does-not-save-last-used-parameters-test
  (testing "GET api/public/tiles/dashboard/:uuid/dashcard/:dashcard-id/card/:card-id/:zoom/:x/:y"
    (testing "must not persist the URL's parameters as a signed-in visitor's last used parameter values"
      (let [uuid (str (random-uuid))]
        (mt/with-temporary-setting-values [enable-public-sharing                true
                                           dashboards-save-last-used-parameters true]
          (mt/with-temp [:model/Dashboard     {dashboard-id :id} {:public_uuid uuid
                                                                  :parameters  [{:id   "_STATE_", :name "State"
                                                                                 :slug "state",   :type "string/="}]}
                         :model/Card          {card-id :id}      {:dataset_query (venues-query)}
                         :model/DashboardCard {dashcard-id :id}  {:card_id            card-id
                                                                  :dashboard_id       dashboard-id
                                                                  :parameter_mappings [{:parameter_id "_STATE_"
                                                                                        :card_id      card-id
                                                                                        :target       [:dimension [:field (mt/id :people :state) nil]]}]}]
            (let [url (str "public/tiles/dashboard/" uuid "/dashcard/" dashcard-id "/card/" card-id "/1/1/1")]
              (is (png? (mt/user-http-request :rasta :get 200 url
                                              :latField   (tiles.api-test/encoded-lat-field-ref)
                                              :lonField   (tiles.api-test/encoded-lon-field-ref)
                                              :parameters (json/encode [{:id "_STATE_", :value ["CA"]}]))))
              (is (= {}
                     (last-used-param-values :rasta dashboard-id))))))))))

(deftest dashcard-tile-query-archived-card-test
  (testing "GET api/public/tiles/dashboard/:uuid/dashcard/:dashcard-id/card/:card-id/:zoom/:x/:y"
    (testing "must not render an archived Card, matching its non-tiles siblings (SEC-1143)"
      (let [uuid (str (random-uuid))]
        (mt/with-temporary-setting-values [enable-public-sharing true]
          (mt/with-temp [:model/Dashboard     {dashboard-id :id} {:public_uuid uuid}
                         :model/Card          {card-id :id}      {:dataset_query (venues-query)}
                         :model/DashboardCard {dashcard-id :id}  {:card_id      card-id
                                                                  :dashboard_id dashboard-id}]
            ;; assert on the status alone: the success body is a PNG, and letting it reach the test report
            ;; renders the whole run's output binary.
            (let [url         (str "public/tiles/dashboard/" uuid "/dashcard/" dashcard-id "/card/" card-id "/1/1/1")
                  tile-status #(:status (client/client-full-response
                                         :get url
                                         :latField (tiles.api-test/encoded-lat-field-ref)
                                         :lonField (tiles.api-test/encoded-lon-field-ref)))]
              (testing "sanity: the tile renders while the Card is live"
                (is (= 200 (tile-status))))
              (t2/update! :model/Card :id card-id {:archived true})
              (testing "and 404s once it is archived"
                (is (= 404 (tile-status)))))))))))

(deftest card-tile-query-implicit-join-ref-test
  (testing "GET api/public/tiles/card/:uuid/:zoom/:x/:y returns a 400 when the lat/lon refs use an implicit join"
    (let [uuid (str (random-uuid))]
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/with-temp [:model/Card _card {:dataset_query (tiles.api-test/implicit-join-query)
                                          :public_uuid uuid}]
          (is (= "An error occurred."
                 (client/client :get 400 (str "public/tiles/card/" uuid "/1/1/1")
                                :latField (tiles.api-test/encoded-implicit-join-field-ref :latitude)
                                :lonField (tiles.api-test/encoded-implicit-join-field-ref :longitude)))))))))

(deftest dashcard-tile-query-implicit-join-ref-test
  (testing "GET api/public/tiles/dashboard/:uuid/dashcard/:dashcard-id/card/:card-id/:zoom/:x/:y returns a 400 when the lat/lon refs use an implicit join"
    (let [uuid (str (random-uuid))]
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/with-temp [:model/Dashboard     {dashboard-id :id} {:public_uuid uuid}
                       :model/Card          {card-id :id}      {:dataset_query (tiles.api-test/implicit-join-query)}
                       :model/DashboardCard {dashcard-id :id}  {:card_id card-id
                                                                :dashboard_id dashboard-id}]
          (is (= "An error occurred."
                 (client/client :get 400 (str "public/tiles/dashboard/" uuid "/dashcard/" dashcard-id "/card/" card-id "/1/1/1")
                                :latField (tiles.api-test/encoded-implicit-join-field-ref :latitude)
                                :lonField (tiles.api-test/encoded-implicit-join-field-ref :longitude)))))))))

;;; --------------------------------- POST /oembed ----------------------------------

(deftest oembed-test
  (testing "GET /oembed"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (let [response (client/client :get 200 "public/oembed?url=path/to/url&format=json")]
        (is (= "1.0" (:version response)))
        (is (= "rich" (:type response)))))))

(defn- public-dashboard-properties []
  {:public_uuid       (str (random-uuid))
   :made_public_by_id (mt/user->id :crowberto)
   :enable_embedding true
   :parameters       []})

(defn- dashboard-events [dashboard]
  (into {} (map (juxt :id :timeline_events)) (:dashcards dashboard)))

(defn- dashboard-event-ids [dashboard]
  (update-vals (dashboard-events dashboard) #(mapv :id %)))

(defn- public-dashboard [dashboard]
  (mt/client :get 200 (str "public/dashboard/" (:public_uuid dashboard))))

(deftest public-and-signed-dashboard-timeline-selections-test
  (let [secret (u.random/secure-hex 32)]
    (mt/with-temporary-setting-values [enable-public-sharing true
                                       enable-embedding-modular true
                                       embedding-secret-key secret]
      (mt/with-temp [:model/Collection collection {}
                     :model/Timeline first-timeline  {:collection_id (:id collection)}
                     :model/Timeline second-timeline {:collection_id (:id collection)}
                     :model/Timeline unrelated       {:collection_id (:id collection)}
                     :model/Timeline archived        {:collection_id (:id collection) :archived true}
                     :model/Timeline missing         {}
                     :model/TimelineEvent first-event  {:timeline_id (:id first-timeline)}
                     :model/TimelineEvent excluded     {:timeline_id (:id first-timeline)}
                     :model/TimelineEvent _archived    {:timeline_id (:id first-timeline) :archived true}
                     :model/TimelineEvent second-event {:timeline_id (:id second-timeline)}
                     :model/TimelineEvent _unrelated   {:timeline_id (:id unrelated)}
                     :model/TimelineEvent _on-archived {:timeline_id (:id archived) :archived true}
                     :model/Dashboard dashboard (public-dashboard-properties)
                     :model/Card first-card
                     {:display "line"
                      :collection_id (:id collection)
                      :visualization_settings {:timeline.selected_timeline_ids [(:id first-timeline)
                                                                                (:id archived) (:id missing)]
                                               :timeline.excluded_timeline_event_ids [(:id excluded)]}}
                     :model/Card second-card
                     {:display "line"
                      :visualization_settings {:timeline.selected_timeline_ids [(:id second-timeline)]}}
                     :model/Card unselected-card {:display "line" :collection_id (:id collection)}
                     :model/Card empty-card
                     {:display "line"
                      :visualization_settings {:timeline.selected_timeline_ids []}}
                     :model/DashboardCard first-dashcard {:dashboard_id (:id dashboard) :card_id (:id first-card)}
                     :model/DashboardCard second-dashcard {:dashboard_id (:id dashboard) :card_id (:id second-card)}
                     :model/DashboardCard unselected-dashcard {:dashboard_id (:id dashboard)
                                                               :card_id (:id unselected-card)}
                     :model/DashboardCard empty-dashcard {:dashboard_id (:id dashboard) :card_id (:id empty-card)}]
        (t2/delete! :model/Timeline :id (:id missing))
        (perms/revoke-collection-permissions! (perms-group/all-users) collection)
        (let [token (jwt/sign {:resource {:dashboard (:id dashboard)} :params {}} secret)
              expected {(:id first-dashcard) [(:id first-event)]
                        (:id second-dashcard) [(:id second-event)]
                        (:id unselected-dashcard) []
                        (:id empty-dashcard) []}]
          (doseq [path [(str "public/dashboard/" (:public_uuid dashboard)) (str "embed/dashboard/" token)]]
            (testing path
              (let [response (mt/client :get 200 path)]
                (is (= expected (dashboard-event-ids response)))
                (testing "only rendering fields are public"
                  (doseq [event (mapcat val (dashboard-events response))]
                    (is (= #{:id :timeline_id :name :description :icon :timestamp :timezone
                             :time_matters :archived :created_at}
                           (set (keys event)))))))))
          (testing "a signed-in viewer without collection access sees the same public selection"
            (is (= expected
                   (dashboard-event-ids
                    (mt/user-http-request :rasta :get 200 (str "public/dashboard/" (:public_uuid dashboard))))))))))))

(deftest public-and-signed-dashboard-timeline-display-changes-test
  (let [secret (u.random/secure-hex 32)]
    (mt/with-temporary-setting-values [enable-public-sharing true
                                       enable-embedding-modular true
                                       embedding-secret-key secret]
      (mt/with-temp [:model/Timeline timeline {}
                     :model/TimelineEvent event {:timeline_id (:id timeline)}
                     :model/Card card {:display "line"
                                       :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                     :model/Dashboard dashboard (public-dashboard-properties)
                     :model/DashboardCard dashcard {:dashboard_id (:id dashboard) :card_id (:id card)}]
        (let [token (jwt/sign {:resource {:dashboard (:id dashboard)} :params {}} secret)
              paths [(str "public/dashboard/" (:public_uuid dashboard)) (str "embed/dashboard/" token)]]
          (doseq [[display visible?] [["line" true] ["table" false] ["pie" false] ["row" false]
                                      ["bar" true] ["area" true] ["combo" true] ["scatter" true] ["waterfall" true]]]
            (testing (str "saving the question as " display)
              (let [updated-card (mt/user-http-request :crowberto :put 200 (str "card/" (:id card)) {:display display})]
                (is (= (:visualization_settings card) (:visualization_settings updated-card))
                    "Changing display preserves the saved timeline selection"))
              (doseq [path paths]
                (testing path
                  (is (= {(:id dashcard) (if visible? [(:id event)] [])}
                         (dashboard-event-ids (mt/client :get 200 path)))))))))))))

(deftest public-and-signed-dashboard-timeline-display-permissions-test
  (let [secret (u.random/secure-hex 32)]
    (mt/with-temporary-setting-values [enable-public-sharing true
                                       enable-embedding-modular true
                                       embedding-secret-key secret]
      (mt/with-temp [:model/Collection collection {}
                     :model/Timeline timeline {:collection_id (:id collection)}
                     :model/TimelineEvent event {:timeline_id (:id timeline)}
                     :model/Card card {:display "line"
                                       :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                     :model/Dashboard dashboard (public-dashboard-properties)
                     :model/DashboardCard dashcard {:dashboard_id (:id dashboard) :card_id (:id card)}]
        (perms/revoke-collection-permissions! (perms-group/all-users) collection)
        (let [card-path (str "card/" (:id card))
              token     (jwt/sign {:resource {:dashboard (:id dashboard)} :params {}} secret)
              paths     [(str "public/dashboard/" (:public_uuid dashboard)) (str "embed/dashboard/" token)]]
          (testing "display changes that don't reveal events don't need timeline access"
            (mt/user-http-request :rasta :put 200 card-path {:display "bar"})
            (mt/user-http-request :rasta :put 200 card-path {:display "table"}))
          (testing "changing display cannot reveal an inaccessible timeline"
            (mt/user-http-request :rasta :put 403 card-path {:display "line"})
            (is (= :table (t2/select-one-fn :display :model/Card :id (:id card))))
            (is (= (:visualization_settings card)
                   (t2/select-one-fn :visualization_settings :model/Card :id (:id card))))
            (doseq [path paths]
              (is (= {(:id dashcard) []} (dashboard-event-ids (mt/client :get 200 path))))))
          (testing "timeline readers can restore a supported display"
            (perms/grant-collection-read-permissions! (perms-group/all-users) collection)
            (mt/user-http-request :rasta :put 200 card-path {:display "line"})
            (doseq [path paths]
              (is (= {(:id dashcard) [(:id event)]} (dashboard-event-ids (mt/client :get 200 path)))))))))))

(deftest public-dashboard-ineligible-dashcards-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (mt/with-temp [:model/Timeline timeline {}
                   :model/TimelineEvent _event {:timeline_id (:id timeline)}
                   :model/Dashboard dashboard (public-dashboard-properties)]
      (doseq [[description card-properties dashcard-settings]
              [["disabled events" {:visualization_settings {:timeline_events.enabled false}} {}]
               ["archived dashboard question" {:dashboard_id (:id dashboard)
                                               :archived true :archived_directly false} {}]
               ["virtual card with a backing question" {} {:virtual_card {:display "text"}}]
               ["visualizer with a backing question" {} {:visualization {}}]]]
        (testing description
          (mt/with-temp [:model/Card card
                         (-> (merge {:display "line"} card-properties)
                             (update :visualization_settings assoc :timeline.selected_timeline_ids [(:id timeline)]))
                         :model/DashboardCard dashcard {:dashboard_id (:id dashboard)
                                                        :card_id (:id card)
                                                        :visualization_settings dashcard-settings}]
            (is (= {(:id dashcard) []} (dashboard-event-ids (public-dashboard dashboard))))))))))

(deftest public-dashboard-action-dashcard-events-test
  (mt/with-actions-test-data-and-actions-enabled
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-actions [{:keys [action-id model-id]} {}]
        (mt/with-temp [:model/Timeline timeline {}
                       :model/TimelineEvent _event {:timeline_id (:id timeline)}
                       :model/Dashboard dashboard (public-dashboard-properties)
                       :model/DashboardCard dashcard {:dashboard_id (:id dashboard)
                                                      :action_id    action-id
                                                      :card_id      model-id}]
          (t2/update! :model/Card :id model-id
                      {:visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}})
          (is (= {(:id dashcard) []} (dashboard-event-ids (public-dashboard dashboard)))))))))

(deftest public-dashboard-series-card-events-test
  (testing "a dashcard shows the events its own card selects, not the ones its series select"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Timeline card-timeline {}
                     :model/TimelineEvent card-event {:timeline_id (:id card-timeline)}
                     :model/Timeline series-timeline {}
                     :model/TimelineEvent _series-event {:timeline_id (:id series-timeline)}
                     :model/Dashboard dashboard (public-dashboard-properties)
                     :model/Card card {:display                "line"
                                       :visualization_settings {:timeline.selected_timeline_ids [(:id card-timeline)]}}
                     :model/Card series-card {:display                "line"
                                              :visualization_settings {:timeline.selected_timeline_ids [(:id series-timeline)]}}
                     :model/DashboardCard dashcard {:dashboard_id (:id dashboard) :card_id (:id card)}
                     :model/DashboardCardSeries _ {:dashboardcard_id (:id dashcard)
                                                   :card_id          (:id series-card)
                                                   :position         0}]
        (is (= {(:id dashcard) [(:id card-event)]}
               (dashboard-event-ids (public-dashboard dashboard))))))))

(deftest public-dashboard-cardless-dashcard-events-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (mt/with-temp [:model/Dashboard dashboard (public-dashboard-properties)
                   :model/DashboardCard dashcard {:dashboard_id (:id dashboard) :card_id nil}]
      (is (= {(:id dashcard) []} (dashboard-event-ids (public-dashboard dashboard)))))))

(deftest public-dashboard-does-not-authorize-timeline-apis-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (mt/with-temp [:model/Timeline timeline {}
                   :model/TimelineEvent event {:timeline_id (:id timeline)}
                   :model/Dashboard dashboard (public-dashboard-properties)
                   :model/Card card {:display "line"
                                     :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                   :model/DashboardCard dashcard {:dashboard_id (:id dashboard) :card_id (:id card)}]
      (is (= {(:id dashcard) [(:id event)]} (dashboard-event-ids (public-dashboard dashboard))))
      (doseq [[method path body]
              [[:get "timeline" nil]
               [:get (str "timeline/" (:id timeline)) nil]
               [:get (str "timeline-event/" (:id event)) nil]
               [:post "timeline-event" {:timeline_id (:id timeline) :name "Unauthorized event"
                                        :timestamp "2026-09-09" :timezone "UTC"}]
               [:put (str "timeline-event/" (:id event)) {:name "Unauthorized edit"}]
               [:delete (str "timeline-event/" (:id event)) nil]]]
        (testing (str method " " path)
          (is (= 401 (:status (if body
                                (mt/client-full-response method 401 path body)
                                (mt/client-full-response method 401 path)))))))
      (is (= (:name event) (t2/select-one-fn :name :model/TimelineEvent :id (:id event)))))))
