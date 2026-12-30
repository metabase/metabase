(ns metabase-enterprise.sandbox.api.dataset-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query   {:namespaces [metabase-enterprise.sandbox.api.dataset-test]}
                                                            metabase.test.data/native-query {:namespaces [metabase-enterprise.sandbox.api.dataset-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase-enterprise.test :as met]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest dataset-parameter-test
  (testing "POST /api/dataset/parameter/values should respect sandboxing"
    (met/with-gtaps! {:gtaps {:categories {:query (mt/mbql-query categories {:filter [:<= $id 3]})}}}
      (testing "with values_source_type=card"
        (mt/with-temp
          [:model/Card {source-card-id :id} {:database_id   (mt/id)
                                             :table_id      (mt/id :categories)
                                             :dataset_query (mt/mbql-query categories)}]
          (testing "when getting values"
            (let [get-values (fn [user]
                               (mt/user-http-request user :post 200 "/dataset/parameter/values"
                                                     {:parameter {:id                   "abc"
                                                                  :type                 "category"
                                                                  :name                 "CATEGORY"
                                                                  :values_source_type   "card"
                                                                  :values_source_config {:card_id     source-card-id
                                                                                         :value_field (mt/$ids $categories.name)}}}))]
              ;; returns much more if not sandboxed
              (is (> (-> (get-values :crowberto) :values count) 3))
              (is (=? {:values          [["African"] ["American"] ["Artisan"]]
                       :has_more_values false}
                      (get-values :rasta)))))
          (testing "when searching values"
            (let [search (fn [user]
                           (mt/user-http-request user :post 200 "/dataset/parameter/search/BBQ"
                                                 {:parameter {:id                   "abc"
                                                              :type                 "category"
                                                              :name                 "CATEGORY"
                                                              :values_source_type   "card"
                                                              :values_source_config {:card_id     source-card-id
                                                                                     :value_field (mt/$ids $categories.name)}}}))]
              ;; returns `BBQ` if not sandboxed
              (is (=? {:values          [["BBQ"]]
                       :has_more_values false}
                      (search :crowberto)))
              (is (=? {:values          []
                       :has_more_values false}
                      (search :rasta)))))))
      (testing "values_source_type=nil (values from fields)"
        (testing "when getting values"
          (let [get-values (fn [user]
                             (mt/user-http-request user :post 200 "/dataset/parameter/values"
                                                   {:parameter {:id                 "abc"
                                                                :type               "category"
                                                                :name               "CATEGORY"
                                                                :values_source_type nil}
                                                    :field_ids [(mt/id :categories :name)]}))]
            ;; returns much more if not sandboxed
            (is (> (-> (get-values :crowberto) :values count) 3))
            (is (=? {:values          [["Artisan"] ["African"] ["American"]]
                     :has_more_values false}
                    (get-values :rasta)))))
        (testing "when searching values"
          (let [search (fn [user]
                         (mt/user-http-request user :post 200 "/dataset/parameter/search/BBQ"
                                               {:parameter {:id                 "abc"
                                                            :type               "category"
                                                            :name               "CATEGORY"
                                                            :values_source_type nil}
                                                :field_ids [(mt/id :categories :name)]}))]
            ;; returns `BBQ` if not sandboxed
            (is (=? {:values [["BBQ"]]}
                    (search :crowberto)))
            (is (=? {:values          []}
                    (search :rasta)))))))))

(deftest sandboxed-query-native-form-test
  (testing "POST /api/dataset doesn't return the sandboxed compiled query or its params to a sandboxed user"
    ;; sandbox defs are thunks so `mt/id` resolves against the DB copy `with-gtaps-for-user!` creates
    (doseq [[sandbox-type sandbox-thunk attributes secrets]
            [[:remapping
              (fn []
                {:remappings {"price" ["variable" [:field (mt/id :venues :price) nil]]}})
              {"price" "1"}
              []]
             [:card
              (fn []
                {:query      (mt/native-query
                              {:query         (str "SELECT * FROM VENUES WHERE NAME <> {{secret_attr}} "
                                                   "AND 'SANDBOX-SQL-MARKER' <> ''")
                               :template-tags {"secret_attr" {:name         "secret_attr"
                                                              :display-name "secret_attr"
                                                              :type         "text"
                                                              :required     true
                                                              :id           "11111111-1111-1111-1111-111111111111"}}})
                 :remappings {"secret_attr" ["variable" ["template-tag" "secret_attr"]]}})
              {"secret_attr" "SECRET-ATTRIBUTE-VALUE"}
              ["SANDBOX-SQL-MARKER" "SECRET-ATTRIBUTE-VALUE"]]]]
      (testing sandbox-type
        (met/with-gtaps-for-user! :rasta
          {:gtaps      {:venues (sandbox-thunk)}
           :attributes attributes}
          (let [response (mt/user-http-request :rasta :post 202 "dataset" (mt/mbql-query venues {:limit 1}))]
            (is (= "completed" (:status response)))
            (is (nil? (get-in response [:data :native_form])))
            (doseq [secret secrets]
              (is (not (str/includes? (pr-str response) secret))))))))))

(deftest sandboxed-user-native-query-test
  (testing "A user with an enforced sandbox on a database can't use native queries there, even when their group grants
           native query access, because native queries bypass the sandbox"
    (met/with-gtaps! {:gtaps {:venues {:query (mt/mbql-query venues {:filter [:= $category_id 50]})}}}
      (perms/set-database-permission! &group (mt/id) :perms/create-queries :query-builder-and-native)
      (testing "POST /api/dataset refuses ad-hoc native SQL"
        (is (=? {:status     "failed"
                 :error_type "missing-required-permissions"}
                (mt/user-http-request :rasta :post "dataset"
                                      (mt/native-query {:query "SELECT COUNT(*) FROM VENUES"})))))
      (testing "POST /api/dataset/native refuses to compile a query to SQL"
        (is (=? {:required-permissions {(mt/id) {:perms/create-queries "query-builder-and-native"}}
                 :message              "You do not have permissions to run this query."}
                (mt/user-http-request :rasta :post "dataset/native" (mt/mbql-query venues)))))
      (testing "MBQL queries are still sandboxed"
        (is (= [[10]]
               (mt/rows (mt/user-http-request :rasta :post 202 "dataset"
                                              (mt/mbql-query venues {:aggregation [[:count]]}))))))
      (testing "native queries are allowed when another group grants unrestricted access to the sandboxed table"
        (mt/with-temp [:model/PermissionsGroup           {other-group-id :id} {}
                       :model/PermissionsGroupMembership _ {:group_id other-group-id
                                                            :user_id  (mt/user->id :rasta)}]
          (perms/set-database-permission! other-group-id (mt/id) :perms/view-data :unrestricted)
          (is (= [[100]]
                 (mt/rows (mt/user-http-request :rasta :post 202 "dataset"
                                                (mt/native-query {:query "SELECT COUNT(*) FROM VENUES"}))))))))))

(deftest stats-query-sandbox-test
  (testing "POST /api/dataset/stats returns the same sandboxed rows as POST /api/dataset"
    (met/with-gtaps! {:gtaps      {:venues {:remappings {"price" [:dimension [:field (mt/id :venues :price) nil]]}}}
                      :attributes {"price" "1"}}
      (let [mp    (mt/metadata-provider)
            query (lib/query mp (lib.metadata/table mp (mt/id :venues)))
            price (m/find-first #(= "PRICE" (:name %)) (lib/breakoutable-columns query))
            query (-> query
                      (lib/aggregate (lib/count))
                      (lib/breakout price)
                      (dissoc :lib/metadata))
            rows  (fn [route]
                    (mt/rows (mt/user-http-request :rasta :post 202 route query)))]
        (is (= [[1 22]]
               (rows "dataset/stats")))
        (is (= (rows "dataset")
               (rows "dataset/stats")))))))

(def ^:private policy-secret "SANDBOX_POLICY_SECRET_7F93")

(defn- failing-policy-sandbox []
  {:query (mt/native-query {:query (str "SELECT * FROM VENUES WHERE " policy-secret " = 1")})})

(defn- scrubbed-error? [response]
  (and (= "failed" (:status response))
       (not (str/includes? (pr-str response) policy-secret))
       (not-any? #(contains? response %) [:stacktrace :via :preprocessed :native :class :state])
       (every? #{:status-code} (keys (:ex-data response)))))

(deftest sandboxed-query-error-scrubbed-test
  (testing "POST /api/dataset doesn't show a sandboxed user the policy SQL or diagnostics of a failing query"
    (met/with-gtaps! {:gtaps {:venues (failing-policy-sandbox)}}
      (let [response (mt/user-http-request :rasta :post "dataset" (mt/mbql-query venues {:limit 1}))]
        (is (scrubbed-error? response))
        (is (=? {:error string?} response)))
      (testing "an admin running the same failing policy SQL still gets full diagnostics"
        (let [response (mt/user-http-request :crowberto :post "dataset"
                                             (mt/mbql-query nil
                                               {:source-table (format "card__%d" (t2/select-one-fn :card_id :model/Sandbox
                                                                                                   :table_id (mt/id :venues)))
                                                :limit        1}))]
          (is (=? {:status     "failed"
                   :error      (re-pattern (str "(?s).*" policy-secret ".*"))
                   :stacktrace sequential?}
                  response)))))))

(deftest sandboxed-preprocessing-error-scrubbed-test
  (testing "a sandbox failure while preprocessing is scrubbed too, and logged in full on the server"
    (met/with-gtaps! {:gtaps {:venues {:query (mt/mbql-query venues {:filter [:!= $name policy-secret]})}}}
      ;; an MBQL sandbox card isn't run for metadata, so only the sandbox's own preprocessing sees the secret
      (let [preprocess (mt/original-fn #'qp.preprocess/preprocess)]
        (mt/with-dynamic-fn-redefs [qp.preprocess/preprocess
                                    (fn [query]
                                      (if (str/includes? (pr-str query) policy-secret)
                                        (throw (ex-info (str "Cannot preprocess " policy-secret) {}))
                                        (preprocess query)))]
          (mt/with-log-messages-for-level [messages [metabase.query-processor.middleware.catch-exceptions :error]]
            (let [response (mt/user-http-request :rasta :post "dataset" (mt/mbql-query venues {:limit 1}))]
              (is (scrubbed-error? response))
              (is (=? [{:message (re-pattern (str ".*" policy-secret))}]
                      (messages))))))))))

(deftest sandboxed-curated-error-test
  (testing "a curated error message still reaches a sandboxed user"
    (met/with-gtaps! {:gtaps {:checkins {:query (mt/mbql-query checkins {:filter [:= $user_id 1]})}}}
      (is (=? {:status           "failed"
               :error            "This chart can not be broken out by the selected unit of time: minute."
               :error_is_curated true}
              (mt/user-http-request :rasta :post "dataset"
                                    (mt/mbql-query checkins
                                      {:aggregation [[:count]]
                                       :breakout    [!day.date]
                                       :parameters  [{:type   :temporal-unit
                                                      :target [:dimension !day.date]
                                                      :value  "minute"}]})))))))

(deftest sandboxed-query-remap-dictionary-test
  (testing "POST /api/dataset doesn't send a sandboxed user the labels of remapped values outside their rows"
    (met/with-gtaps-for-user! :rasta
      {:gtaps      {:venues {:remappings {"price" ["variable" [:field (mt/id :venues :price) nil]]}}}
       :attributes {"price" "1"}}
      (let [label (fn [category-id] (format "CATEGORY-LABEL-%03d" category-id))]
        (mt/with-column-remappings [venues.category_id (into {} (map (juxt identity label)) (range 1 101))]
          (let [visible  (->> (mt/mbql-query venues {:fields [$category_id], :filter [:= $price 1]})
                              (mt/user-http-request :crowberto :post 202 "dataset")
                              mt/rows
                              (into #{} (map first)))
                hidden   (remove visible (range 1 101))
                response (mt/user-http-request :rasta :post 202 "dataset"
                                               (mt/mbql-query venues {:fields [$category_id $price]}))]
            (is (seq visible))
            (testing "only the sandboxed rows come back, with their remapped labels"
              (is (= #{1} (into #{} (map second) (mt/rows response))))
              (is (= (into #{} (map label) visible)
                     (into #{} (map #(nth % 2)) (mt/rows response)))))
            (testing "no other category's label appears anywhere in the response"
              (let [body (pr-str response)]
                (is (= [] (filterv #(str/includes? body (label %)) hidden)))))))))))
