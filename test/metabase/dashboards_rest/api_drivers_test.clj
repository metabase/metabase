(ns ^:mb/driver-tests metabase.dashboards-rest.api-drivers-test
  "The tests from [[metabase.dashboards-rest.api-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.dashboards-rest.api-drivers-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.dashboards-rest.api-drivers-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.dashboards-rest.api-test]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.pivot.test-util :as api.pivots]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users :db :web-server))

(deftest dashcard-action-create-update-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-and-actions-enabled
      (doseq [action-type [:implicit :query]]
        (mt/with-actions [{:keys [action-id]} {:type action-type :visualization_settings {:hello true}}]
          (testing (str "Creating dashcard with action: " action-type)
            (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
              (is (partial= [{:visualization_settings {:label "Update"}
                              :action_id              action-id
                              :card_id                nil}]
                            (:dashcards (mt/user-http-request :crowberto :put 200 (format "dashboard/%s" dashboard-id)
                                                              {:dashcards [{:id                     -1
                                                                            :size_x                 1
                                                                            :size_y                 1
                                                                            :row                    1
                                                                            :col                    1
                                                                            :card_id                nil
                                                                            :action_id              action-id
                                                                            :visualization_settings {:label "Update"}}]
                                                               :tabs      []}))))
              (is (partial= {:dashcards [{:action {:visualization_settings   {:hello true}
                                                   :type                     (name action-type)
                                                   :parameters               [{:id "id"}]
                                                   :database_enabled_actions true
                                                   :database_id              (mt/id)}}]}
                            (mt/user-http-request :crowberto :get 200 (format "dashboard/%s" dashboard-id)))))))))))

(deftest dashcard-action-database-enabled-actions-test
  (testing "database_enabled_actions should hydrate according to database-enable-actions setting"
    (mt/test-drivers (mt/normal-drivers-with-feature :actions)
      (mt/with-actions-test-data
        (doseq [enable-actions? [true false]
                encrypt-db?     [true false]]
          (mt/with-temp-env-var-value! [mb-encryption-secret-key encrypt-db?]
            (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings {:database-enable-actions enable-actions?}}
              (mt/with-actions [{:keys [action-id]} {:type :query :visualization_settings {:hello true}}]
                (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                               :model/DashboardCard _ {:action_id action-id, :dashboard_id dashboard-id}]
                  (is (partial= {:dashcards [{:action {:database_enabled_actions enable-actions?}}]}
                                (mt/user-http-request :crowberto :get 200 (format "dashboard/%s" dashboard-id)))))))))))))

(deftest dashcard-action-can-write-test
  (testing "Dashcard actions hydrate can_write, which only admins have"
    (mt/test-driver :h2
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-actions [{:keys [action-id model-id]} {}]
          (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                         :model/DashboardCard _ {:action_id action-id :card_id model-id :dashboard_id dashboard-id}]
            (doseq [[user can-write?] [[:crowberto true] [:rasta false]]]
              (testing user
                (is (partial= {:dashcards [{:action {:id action-id :can_write can-write?}}]}
                              (mt/user-http-request user :get 200 (format "dashboard/%s" dashboard-id))))))))))))

(deftest dashcard-action-omits-cache-invalidated-at-test
  (testing "A dashcard's action has no cache_invalidated_at, which only the action endpoints return"
    (mt/test-driver :h2
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-actions [{:keys [action-id model-id]} {}]
          (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                         :model/DashboardCard _ {:action_id action-id :card_id model-id :dashboard_id dashboard-id}]
            (let [[action] (map :action (:dashcards (mt/user-http-request :crowberto :get 200
                                                                          (format "dashboard/%s" dashboard-id))))]
              (is (= action-id (:id action)))
              (is (not (contains? action :cache_invalidated_at))))))))))

(deftest ^:parallel uuid-id-column-is-not-implicitly-remapped-test
  (mt/test-drivers
    (mt/normal-drivers-with-feature :native-parameters :uuid-type
                                    :test/uuids-in-create-table-statements
                                    :test/dynamic-dataset-loading)
    (testing "Values for uuid fields are searched using test pattern (#59020)"
      (mt/dataset
        uuid-dogs
        (mt/with-temp
          [:model/Card          card      {:dataset_query (let [mp (mt/metadata-provider)]
                                                            (lib/query mp (lib.metadata/table mp (mt/id :dogs))))}
           :model/Dashboard     dashboard {:parameters [{:name      "Text"
                                                         :slug      "text"
                                                         :id        "_text_"
                                                         :type      "string/="
                                                         :sectionId "string"
                                                         :default   ["Doohickey"]}]}
           :model/DashboardCard _dashcard {:parameter_mappings     [{:parameter_id "_text_"
                                                                     :card_id      (:id card)
                                                                     :target
                                                                     [:dimension [:field (mt/id :dogs :id) nil]]}]
                                           :card_id                (:id card)
                                           :visualization_settings {}
                                           :dashboard_id           (:id dashboard)}]
          (is (=? {:values [["27e164bc-54f8-47a0-a85a-9f0e90dd7667"]
                            ["3a0c0508-6b00-40ff-97f6-549666b2d16b"]]}
                  (mt/user-http-request :rasta :get 200 (format "/dashboard/%d/params/%s/search/%s"
                                                                (:id dashboard)
                                                                "_text_"
                                                                ;; a0 is part of first 2 rows of queried table
                                                                "a0")))))))))

(deftest ^:parallel field-filter-uuid-operator-dashboard-test
  (testing "Dashboard ID filter with operator parameter type on a UUID native field filter (#73758)"
    (mt/test-drivers (mt/normal-drivers-with-feature :native-parameters :uuid-type
                                                     :test/uuids-in-create-table-statements)
      (mt/dataset uuid-dogs
        (let [uuid-value "d6b02fa2-bf7b-4b32-80d5-060b649c9859"]
          (doseq [param-type ["string/=" "number/="]]
            (testing (str "param type " (pr-str param-type))
              (mt/with-temp
                [:model/Card {card-id :id}
                 {:dataset_query {:database (mt/id)
                                  :type     :native
                                  :native   (assoc (mt/count-with-field-filter-query
                                                    driver/*driver* :people :id uuid-value)
                                                   :template-tags
                                                   {"id" {:name         "id"
                                                          :display-name "id"
                                                          :type         :dimension
                                                          :widget-type  :id
                                                          :field-id     (mt/id :people :id)}})}}
                 :model/Dashboard {dashboard-id :id}
                 {:parameters [{:name "id" :slug "id" :id "_id_" :type param-type}]}
                 :model/DashboardCard {dashcard-id :id}
                 {:dashboard_id       dashboard-id
                  :card_id            card-id
                  :parameter_mappings [{:parameter_id "_id_"
                                        :card_id      card-id
                                        :target       [:dimension [:template-tag "id"]]}]}]
                ;; In production, malli checks are switched off (see metabase.util.malli.fn/instrument-ns?), and
                ;; this code path produces a non-final intermediate value that doesn't satisfy the legacy
                ;; ::mbql.s/Filter schema. We disable enforcement here to match production runtime.
                (mu/disable-enforcement
                  (is (=? {:row_count 1
                           :data      {:rows [[1]]}}
                          (mt/user-http-request :rasta :post 202
                                                (format "dashboard/%d/dashcard/%d/card/%d/query"
                                                        dashboard-id dashcard-id card-id)
                                                {:parameters [{:id    "_id_"
                                                               :type  param-type
                                                               :target [:dimension [:template-tag "id"]]
                                                               :value [uuid-value]}]}))))))))))))

(defn- dashcard-pivot-query-endpoint [dashboard-id card-id dashcard-id]
  (format "dashboard/pivot/%d/dashcard/%d/card/%d/query" dashboard-id dashcard-id card-id))

(deftest ^:parallel dashboard-card-query-pivot-test
  (testing "POST /api/dashboard/pivot/:dashboard-id/dashcard/:dashcard-id/card/:card-id/query"
    (mt/test-drivers (api.pivots/applicable-drivers)
      (mt/dataset test-data
        (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                       :model/Card          {card-id :id} (api.pivots/pivot-card)
                       :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id :card_id card-id}]
          (let [result (mt/user-http-request :rasta :post 202 (dashcard-pivot-query-endpoint dashboard-id card-id dashcard-id))
                rows   (mt/rows result)]
            (is (= 1144 (:row_count result)))
            (is (= "completed" (:status result)))
            (is (= 6 (count (get-in result [:data :cols]))))
            (is (= 1144 (count rows)))
            (is (= ["AK" "Affiliate" "Doohickey" 0 18 81] (first rows)))
            (is (= ["MS" "Organic" "Gizmo" 0 16 42] (nth rows 445)))
            (is (= [nil nil nil 7 18760 69540] (last rows)))))))))

(defn- has-valid-action-execution-error-message? [response]
  (string? (:message response)))

(deftest dashcard-archived-action-execution-test
  (testing "A dashcard can't run an archived action until an admin unarchives it"
    (mt/test-driver :h2
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-actions [{:keys [action-id model-id]} {}]
          (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id}  {:dashboard_id dashboard-id
                                                                  :action_id    action-id
                                                                  :card_id      model-id}]
            (let [execute-path (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)]
              (t2/update! :model/Action :id action-id {:archived true :archived_directly true})
              (is (= "Not found."
                     (mt/user-http-request :crowberto :post 404 execute-path {:parameters {"id" 1}})))
              (mt/user-http-request :crowberto :put 200 (str "action/" action-id) {:archived false})
              (is (partial= {:rows-affected 1}
                            (mt/user-http-request :crowberto :post 200 execute-path {:parameters {"id" 1}}))))))))))

(deftest dashcard-query-action-execution-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-actions [{:keys [action-id model-id]} {}]
        (testing "Executing dashcard with action"
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :action_id action-id
                                                                 :card_id model-id}]
            (let [execute-path (format "dashboard/%s/dashcard/%s/execute"
                                       dashboard-id
                                       dashcard-id)]
              (testing "Dashcard parameter"
                (is (partial= {:rows-affected 1}
                              (mt/user-http-request :crowberto :post 200 execute-path
                                                    {:parameters {"id" 1}})))
                (is (= [1 "Shop"]
                       (mt/first-row
                        (mt/run-mbql-query categories {:filter [:= $id 1]})))))
              (testing "Missing required parameter according to the template tag"
                (is (=? {:message #"Error executing Action: .* Error building query parameter map: Error determining value for parameter \"id\": You'll need to pick a value for 'ID' before this query can run."}
                        (mt/user-http-request :crowberto :post 500 execute-path
                                              {:parameters {"name" "Bird"}})))
                (is (= [1 "Shop"]
                       (mt/first-row
                        (mt/run-mbql-query categories {:filter [:= $id 1]})))))
              (testing "Extra target parameter"
                (is (partial= {:rows-affected 1}
                              (mt/user-http-request :crowberto :post 200 execute-path
                                                    {:parameters {"id" 1 "name" "Bird"}})))
                (is (= [1 "Bird Shop"]
                       (mt/first-row
                        (mt/run-mbql-query categories {:filter [:= $id 1]})))))
              (testing "Should affect 0 rows if id is out of range"
                (is (= {:rows-affected 0}
                       (mt/user-http-request :crowberto :post 200 execute-path
                                             {:parameters {"id" Integer/MAX_VALUE}}))))
              (testing "Should 404 if bad dashcard-id"
                (is (= "Not found."
                       (mt/user-http-request :crowberto :post 404 (format "dashboard/%d/dashcard/%s/execute"
                                                                          dashboard-id
                                                                          Integer/MAX_VALUE)
                                             {}))))
              (testing "Missing parameter should fail gracefully"
                (is (has-valid-action-execution-error-message?
                     (mt/user-http-request :crowberto :post 500 execute-path
                                           {:parameters {}}))))
              (testing "Sending an invalid number should fail gracefully"
                (is (has-valid-action-execution-error-message?
                     (mt/user-http-request :crowberto :post 500 execute-path
                                           {:parameters {"id" "BAD"}}))))
              (testing "should send a snowplow event"
                (snowplow-test/with-fake-snowplow-collector
                  (mt/user-http-request :crowberto :post 200 execute-path
                                        {:parameters {"id" 1}})
                  (is (= {:data {"action_id" action-id
                                 "event"     "action_executed"
                                 "source"    "dashboard"
                                 "type"      "query"}
                          :user-id (str (mt/user->id :crowberto))}
                         (last (snowplow-test/pop-event-data-and-user-id!)))))))))))))

(deftest dashcard-implicit-action-execution-insert-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-and-actions-enabled
      (testing "Executing dashcard insert"
        (mt/with-actions [{:keys [action-id model-id]} {:type :implicit :kind "row/create"}]
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :card_id model-id
                                                                 :action_id action-id}]
            (let [execute-path (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)
                  new-row (-> (mt/user-http-request :crowberto :post 200 execute-path
                                                    {:parameters {"name" "Birds"}})
                              :created-row
                              (update-keys (comp keyword u/lower-case-en name)))]
              (testing "Should be able to insert"
                (is (pos? (:id new-row)))
                (is (partial= {:name "Birds"}
                              new-row)))
              (testing "Extra parameter should fail gracefully"
                (is (partial= {:message "No destination parameter found for #{\"extra\"}. Found: #{\"name\"}"}
                              (mt/user-http-request :crowberto :post 400 execute-path
                                                    {:parameters {"extra" 1}}))))
              (testing "Missing other parameters should fail gracefully"
                (is (partial= "Implicit parameters must be provided."
                              (mt/user-http-request :crowberto :post 400 execute-path
                                                    {:parameters {}})))))))))))

(deftest dashcard-implicit-action-execution-update-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-and-actions-enabled
      (testing "Executing dashcard update"
        (mt/with-actions [{:keys [action-id model-id]} {:type :implicit :kind "row/update"}]
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :card_id model-id
                                                                 :action_id action-id}]
            (let [execute-path (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)]
              (testing "Should be able to update"
                (is (= {:rows-updated 1}
                       (mt/user-http-request :crowberto :post 200 execute-path
                                             {:parameters {"id" 1 "name" "Birds"}}))))
              (testing "Extra parameter should fail gracefully"
                (is (partial= {:message "No destination parameter found for #{\"extra\"}. Found: #{\"id\" \"name\"}"}
                              (mt/user-http-request :crowberto :post 400 execute-path
                                                    {:parameters {"extra" 1 "id" 1}}))))
              (testing "Missing pk parameter should fail gracefully"
                (is (partial= "Missing primary key parameter: \"id\""
                              (mt/user-http-request :crowberto :post 400 execute-path
                                                    {:parameters {"name" "Birds"}}))))
              (testing "Missing other parameters should fail gracefully"
                (is (partial= "Implicit parameters must be provided."
                              (mt/user-http-request :crowberto :post 400 execute-path
                                                    {:parameters {"id" 1}})))))))))))

(deftest dashcard-implicit-action-execution-delete-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-and-actions-enabled
      (testing "Executing dashcard delete"
        (mt/with-actions [{:keys [action-id model-id]} {:type :implicit :kind "row/delete"}]
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :card_id model-id
                                                                 :action_id action-id}]
            (let [execute-path (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)]
              (testing "Should be able to delete"
                (is (= {:rows-deleted 1}
                       (mt/user-http-request :crowberto :post 200 execute-path
                                             {:parameters {"id" 1}}))))
              (testing "Extra parameter should fail gracefully"
                (is (partial= {:message "No destination parameter found for #{\"extra\"}. Found: #{\"id\"}"}
                              (mt/user-http-request :crowberto :post 400 execute-path
                                                    {:parameters {"extra" 1 "id" 1}}))))
              (testing "Extra parameter should fail even if it's a model field"
                (is (partial= {:message "No destination parameter found for #{\"name\"}. Found: #{\"id\"}"}
                              (mt/user-http-request :crowberto :post 400 execute-path
                                                    {:parameters {"id"   1
                                                                  "name" "Birds"}}))))
              (testing "Missing pk parameter should fail gracefully"
                (is (partial= "Missing primary key parameter: \"id\""
                              (mt/user-http-request :crowberto :post 400 execute-path
                                                    {:parameters {}})))))))))))

(defn- custom-action-for-field [field-name]
  ;; It seems the :type of parameters or template-tag doesn't matter??
  ;; How to go from base-type (type/Integer) to param type (number)?
  {:type :query
   :parameters [{:id field-name :slug field-name :target ["variable" ["template-tag" field-name]] :type :text}]
   :dataset_query (mt/native-query
                   {:query (format "insert into types (%s) values ({{%s}})"
                                   (u/upper-case-en field-name)
                                   field-name)
                    :template-tags {field-name {:id field-name, :name field-name, :type :text, :display-name field-name}}})})

(deftest dashcard-action-execution-type-test
  (mt/test-drivers (disj (mt/normal-drivers-with-feature :actions) :mysql)
    (let [types [{:field-name "atext" :base-type :type/Text ::good "hello"}
                 {:field-name "aboolean" :base-type :type/Boolean ::good true ::bad "not boolean"}
                 {:field-name "ainteger" :base-type :type/Integer ::good 100}
                 {:field-name "afloat" :base-type :type/Float ::good 0.4}
                 ;; h2 and postgres handle this differently str vs #uuid, in and out
                 {:field-name "auuid" :base-type :type/UUID #_#_::good (random-uuid)}
                 ;; These comeback with timezone, date comes back with time
                 {:field-name "adate" :base-type :type/Date #_#_::good "2020-02-02"}
                 {:field-name "adatetime" :base-type :type/DateTime #_#_::good "2020-02-02 14:39:59"}
                 ;; Difference between h2 and postgres, in and out
                 {:field-name "adatetimetz" :base-type :type/DateTimeWithTZ #_#_::good "2020-02-02 14:39:59-0700" ::bad "not date"}]]
      (mt/with-temp-test-data
        [["types"
          (map #(dissoc % ::good ::bad) types)
          [["init"]]]]
        (mt/with-actions-enabled
          (mt/with-actions [{card-id :id} {:type :model :dataset_query (mt/mbql-query types)}
                            {:keys [action-id]} {:type :implicit :kind "row/create"}]
            (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                           :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                   :action_id action-id
                                                                   :card_id card-id}]
              (testing "Good data"
                (doseq [{:keys [field-name] value ::good} (filter ::good types)]
                  (testing (str "Attempting to implicitly insert " field-name)
                    (mt/user-http-request :crowberto :post 200  (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)
                                          {:parameters {field-name value}})
                    (let [{{:keys [rows cols]} :data} (qp/process-query
                                                       (assoc-in (mt/mbql-query types)
                                                                 [:query :order_by] [["asc", ["field", (mt/id :types :id) nil]]]))]
                      (is (partial= {field-name value}
                                    (zipmap (map (comp u/lower-case-en :name) cols)
                                            (last rows))))))
                  (mt/with-actions [{card-id :id} {:type :model :dataset_query (mt/mbql-query types)}
                                    {:keys [action-id]} (custom-action-for-field field-name)]
                    (mt/with-temp [:model/DashboardCard {custom-dashcard-id :id} {:dashboard_id dashboard-id
                                                                                  :action_id action-id
                                                                                  :card_id card-id}]
                      (testing (str "Attempting to custom insert " field-name)
                        (mt/user-http-request :crowberto :post 200
                                              (format "dashboard/%s/dashcard/%s/execute" dashboard-id custom-dashcard-id)
                                              {:parameters {field-name value}})
                        (let [{{:keys [rows cols]} :data} (qp/process-query
                                                           (assoc-in (mt/mbql-query types)
                                                                     [:query :order_by] [["asc", ["field", (mt/id :types :id) nil]]]))]
                          (is (partial= {field-name value}
                                        (zipmap (map (comp u/lower-case-en :name) cols)
                                                (last rows))))))))))
              (testing "Bad data"
                (doseq [{:keys [field-name] value ::bad} (filter ::bad types)]
                  (testing (str "Attempting to implicitly insert bad " field-name)
                    (is (has-valid-action-execution-error-message?
                         (mt/user-http-request :crowberto :post 400
                                               (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)
                                               {:parameters {field-name value}}))))
                  (mt/with-actions [{card-id :id} {:type :model :dataset_query (mt/mbql-query types)}
                                    {action-id :action-id} (custom-action-for-field field-name)]
                    (mt/with-temp [:model/DashboardCard {custom-dashcard-id :id} {:dashboard_id dashboard-id
                                                                                  :action_id action-id
                                                                                  :card_id card-id}]
                      (testing (str "Attempting to custom insert bad " field-name)
                        (is (has-valid-action-execution-error-message?
                             (mt/user-http-request :crowberto :post 500
                                                   (format "dashboard/%s/dashcard/%s/execute" dashboard-id custom-dashcard-id)
                                                   {:parameters {field-name value}})))))))))))))))

(deftest dashcard-execution-fetch-prefill-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-and-actions-enabled
      (testing "Prefetching dashcard update"
        (mt/with-actions [{:keys [action-id model-id]} {:type :implicit}]
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :card_id model-id
                                                                 :action_id action-id}]
            (let [path (format "dashboard/%s/dashcard/%s/execute/values" dashboard-id dashcard-id)]
              (testing "It succeeds with appropriate parameters"
                (is (partial= {:id 1 :name "African"}
                              (mt/user-http-request :crowberto :post 200
                                                    path {:parameters {"id" 1}}))))
              (testing "Missing pk parameter should fail gracefully"
                (is (partial= "Missing primary key parameter: \"id\""
                              (mt/user-http-request
                               :crowberto :post 400
                               path {:parameters {"name" 1}})))))))))))

(deftest dashcard-implicit-action-only-expose-and-allow-model-fields
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-tables #{"venues" "categories"}
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-actions [{card-id :id} {:type :model :dataset_query (mt/mbql-query venues {:fields [$id $name]})}
                          {:keys [action-id]} {:type :implicit :kind "row/update"}]
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :action_id action-id
                                                                 :card_id card-id}]
            (testing "Dashcard should only have id and name params"
              (is (partial= {:dashcards [{:action {:parameters [{:id "id"} {:id "name"}]}}]}
                            (mt/user-http-request :crowberto :get 200 (format "dashboard/%s" dashboard-id)))))
            (let [execute-path (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)
                  values-path  (format "dashboard/%s/dashcard/%s/execute/values" dashboard-id dashcard-id)]
              (testing "Prefetch should limit to id and name"
                (let [values (mt/user-http-request :crowberto :post 200 values-path {:parameters {"id" 1}})]
                  (is (= {:id 1 :name "Red Medicine"} values))))
              (testing "Update should only allow name"
                (is (= {:rows-updated 1}
                       (mt/user-http-request :crowberto :post 200 execute-path {:parameters {"id" 1 "name" "Blueberries"}})))
                (is (partial= {:message "No destination parameter found for #{\"price\"}. Found: #{\"id\" \"name\"}"}
                              (mt/user-http-request :crowberto :post 400 execute-path {:parameters {"id" 1 "name" "Blueberries" "price" 1234}})))))))))))

(deftest dashcard-implicit-action-only-expose-unhidden-fields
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
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :action_id action-id
                                                                 :card_id card-id}]
            (testing "Dashcard should only have id and name params"
              (is (partial= {:dashcards [{:action {:parameters [{:id "id"} {:id "name"}]}}]}
                            (mt/user-http-request :crowberto :get 200 (format "dashboard/%s" dashboard-id)))))
            (let [execute-path (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)
                  values-path  (format "dashboard/%s/dashcard/%s/execute/values" dashboard-id dashcard-id)]
              (testing "Prefetch should only return non-hidden fields"
                (is (= {:id 1 :name "Red Medicine"} ; price is hidden
                       (mt/user-http-request :crowberto :post 200 values-path {:parameters {"id" 1}}))))
              (testing "Update should only allow name"
                (is (= {:rows-updated 1}
                       (mt/user-http-request :crowberto :post 200 execute-path {:parameters {"id" 1 "name" "Blueberries"}})))
                (is (partial= {:message "No destination parameter found for #{\"price\"}. Found: #{\"id\" \"name\"}"}
                              (mt/user-http-request :crowberto :post 400 execute-path {:parameters {"id" 1 "name" "Blueberries" "price" 1234}})))))))))))

(deftest dashcard-action-execution-additional-types-test
  (testing "implicit actions correctly coerce/persist additional column types, including on MySQL"
    (mt/test-drivers (mt/normal-drivers-with-feature :actions)
      (let [types [{:field-name "adate" :base-type :type/Date ::good "2020-02-02"}
                   {:field-name "adecimal" :base-type :type/Decimal ::good 3.14}
                   {:field-name "abigint" :base-type :type/BigInteger ::good 9000000000}]]
        (mt/with-temp-test-data
          [["types"
            (map #(dissoc % ::good) types)
            [[nil nil nil]]]]
          (mt/with-actions-enabled
            (mt/with-actions [{card-id :id} {:type :model :dataset_query (mt/mbql-query types)}
                              {:keys [action-id]} {:type :implicit :kind "row/create"}]
              (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                             :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                     :action_id action-id
                                                                     :card_id card-id}]
                (doseq [{:keys [field-name base-type] value ::good} types]
                  (testing (str "Attempting to implicitly insert " field-name)
                    (let [created-row (-> (mt/user-http-request :crowberto :post 200
                                                                (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)
                                                                {:parameters {field-name value}})
                                          :created-row
                                          (update-keys (comp keyword u/lower-case-en name)))
                          actual (get created-row (keyword field-name))]
                      (is (condp = base-type
                            ;; some drivers return the date with a (midnight) time component attached, so only
                            ;; compare the date portion
                            :type/Date (str/starts-with? (str actual) value)
                            ;; this DECIMAL column has no explicit scale, so per the SQL standard it's
                            ;; driver-dependent whether it's cast/rounded to a whole number (scale 0, e.g.
                            ;; MySQL) or persisted at full precision (e.g. Postgres NUMERIC) -- accept either
                            ;; driver-faithful outcome
                            :type/Decimal (or (== (Math/round (double value)) actual)
                                              (< (Math/abs (- (double value) (double actual))) 1e-6))
                            (== value actual))
                          (format "%s was persisted with the correct coerced value (expected %s, got %s)"
                                  field-name (pr-str value) (pr-str actual))))))))))))))

(deftest dashcard-query-action-optional-hidden-param-test
  (testing "a query action's optional/hidden template-tag parameter can be omitted, and is not a valid explicit destination"
    (mt/test-drivers (mt/normal-drivers-with-feature :actions)
      (mt/with-actions-test-data-and-actions-enabled
        (let [mp (mt/metadata-provider)
              dataset-query (-> (lib/native-query mp "UPDATE categories SET name = {{name}} WHERE id = {{id}} [[AND name = {{old_name}}]]")
                                (lib/with-template-tags
                                  {"id"       {:name "id" :display-name "ID" :type :number :required true}
                                   "name"     {:name "name" :display-name "Name" :type :text :required true}
                                   "old_name" {:name "old_name" :display-name "Old Name" :type :text :required false}}))]
          (mt/with-actions [{:keys [action-id model-id]}
                            {:dataset_query dataset-query
                             :parameters [{:id "id" :slug "id" :type "number" :target [:variable [:template-tag "id"]]}
                                          {:id "name" :slug "name" :type "text" :target [:variable [:template-tag "name"]]}
                                          {:id "old_name" :slug "old_name" :type "text" :required false :target [:variable [:template-tag "old_name"]]}]
                             :visualization_settings {:fields {"old_name" {:id "old_name" :hidden true :required false}}}}]
            (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                           :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                   :action_id action-id
                                                                   :card_id model-id}]
              (let [execute-path (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)]
                (testing "runs successfully when the hidden/optional parameter is omitted"
                  (is (partial= {:rows-affected 1}
                                (mt/user-http-request :crowberto :post 200 execute-path
                                                      {:parameters {"id" 1 "name" "Store"}}))))
                (testing "explicitly supplying the hidden parameter is rejected as an unrecognized destination"
                  (is (=? {:message #"(?i).*No destination parameter found.*"}
                          (mt/user-http-request :crowberto :post 400 execute-path
                                                {:parameters {"id" 1 "name" "Store" "old_name" "Shop"}}))))))))))))
