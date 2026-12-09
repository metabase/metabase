(ns metabase.measures.api-test
  "Tests for /api/measure endpoints."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.measures.api-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.api.response :as api.response]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(defn- legacy-mbql-measure-definition
  "Create an MBQL4 (legacy MBQL) full query measure definition.
  This format is used by Cypress e2e tests - the API accepts it and converts to MBQL5."
  [database-id table-id aggregation]
  {:database database-id
   :type     :query
   :query    {:source-table table-id
              :aggregation  aggregation}})

;; ## Helper Fns

(defn- mbql5-measure-definition
  "Create an MBQL5 measure definition with a sum aggregation."
  [table-id field-id]
  (let [metadata-provider (lib-be/application-database-metadata-provider (t2/select-one-fn :db_id :model/Table :id table-id))
        table (lib.metadata/table metadata-provider table-id)
        query (lib/query metadata-provider table)
        field (lib.metadata/field metadata-provider field-id)]
    (lib/aggregate query (lib/sum field))))

;; ## /api/measure/* AUTHENTICATION Tests
;; We assume that all endpoints for a given context are enforced by the same middleware, so we don't run the same
;; authentication test on every single individual endpoint

(deftest authentication-test
  (is (= (get api.response/response-unauthentic :body)
         (client/client :get 401 "measure")))
  (is (= (get api.response/response-unauthentic :body)
         (client/client :put 401 "measure/13"))))

;; ## POST /api/measure

(deftest create-measure-permissions-test
  (testing "POST /api/measure"
    (testing "Test security. Requires superuser perms."
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :post 403 "measure"
                                   {:name       "abc"
                                    :definition (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))}))))))

(deftest create-measure-input-validation-test
  (testing "POST /api/measure"
    (is (=? {:errors {:name "value must be a non-blank string."}}
            (mt/user-http-request :crowberto :post 400 "measure" {})))
    (is (=? {:errors {:definition "value must be a valid MBQL query with a source table."}}
            (mt/user-http-request :crowberto :post 400 "measure" {:name "abc"})))
    (testing "a non-map definition is rejected while decoding, so the body is the message rather than :errors"
      (is (=? "value must be a valid MBQL query."
              (mt/user-http-request :crowberto :post 400 "measure" {:name       "abc"
                                                                    :definition "foobar"}))))
    (testing "a definition that isn't a full MBQL query (e.g. a bare MBQL4 fragment) is rejected"
      (is (=? "Query must include :lib/type or :type"
              (mt/user-http-request :crowberto :post 400 "measure" {:name       "abc"
                                                                    :definition {:aggregation [[:count]]}}))))))

(deftest blank-measure-name-test
  (testing "a whitespace-only name is refused on create and update"
    (is (=? {:errors {:name "value must be a non-blank string."}}
            (mt/user-http-request :crowberto :post 400 "measure"
                                  {:name       "   "
                                   :definition (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))})))
    (mt/with-temp [:model/Measure {:keys [id]} {}]
      (is (contains? (:errors (mt/user-http-request :crowberto :put 400 (str "measure/" id)
                                                    {:name "   " :revision_message "blank"})) :name))
      (is (=? {:name "Renamed"}
              (mt/user-http-request :crowberto :put 200 (str "measure/" id)
                                    {:name "Renamed" :revision_message "rename"}))))))

(deftest create-measure-test
  (testing "POST /api/measure"
    (is (=? {:name        "A Measure"
             :description "I did it!"
             :table_id    (mt/id :venues)
             :creator_id  (mt/user->id :crowberto)
             :creator     {:id (mt/user->id :crowberto)}
             :entity_id   string?
             :created_at  some?
             :updated_at  some?
             :archived    false
             :definition  map?}
            (mt/user-http-request :crowberto :post 200 "measure"
                                  {:name        "A Measure"
                                   :description "I did it!"
                                   :definition  (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))})))))

;; ## PUT /api/measure

(deftest update-permissions-test
  (testing "PUT /api/measure/:id"
    (testing "test security. requires superuser perms"
      (mt/with-temp [:model/Measure measure {}]
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :put 403 (str "measure/" (:id measure))
                                     {:name             "abc"
                                      :definition       (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))
                                      :revision_message "something different"})))))))

(deftest update-input-validation-test
  (testing "PUT /api/measure/:id"
    (is (=? {:errors {:name "nullable value must be a non-blank string."}}
            (mt/user-http-request :crowberto :put 400 "measure/1" {:name "" :revision_message "abc"})))
    (is (=? {:errors {:revision_message "value must be a non-blank string."}}
            (mt/user-http-request :crowberto :put 400 "measure/1" {:name "abc"})))
    (is (=? {:errors {:revision_message "value must be a non-blank string."}}
            (mt/user-http-request :crowberto :put 400 "measure/1" {:name             "abc"
                                                                   :revision_message ""})))
    (is (=? "value must be a valid MBQL query."
            (mt/user-http-request :crowberto :put 400 "measure/1" {:name             "abc"
                                                                   :revision_message "123"
                                                                   :definition       "foobar"})))))

(deftest update-definition-table-test
  (testing "PUT /api/measure/:id"
    (testing "an updated definition must still be a valid MBQL query with a source table"
      (mt/with-temp [:model/Measure {:keys [id]} {}]
        (let [response (mt/user-http-request :crowberto :put 400 (str "measure/" id)
                                             {:revision_message "no more source table"
                                              :definition       {}})]
          (is (=? {:errors {:definition some?}} response))
          ;; The schema's own rule has to render, wherever malli files it. It used to be a
          ;; `deferred-tru` under `:error/message`, which malli could not stringify, so the reason
          ;; never reached the caller at all.
          (is (str/includes? (pr-str response) "measure definition must have a source table")))))
    (testing "a definition that moves the Measure to another table keeps table_id in sync"
      (mt/with-temp [:model/Measure {:keys [id]} {:definition (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))}]
        (mt/user-http-request :crowberto :put 200 (str "measure/" id)
                              {:revision_message "move to checkins"
                               :definition       (mbql5-measure-definition (mt/id :checkins) (mt/id :checkins :user_id))})
        (is (= (mt/id :checkins)
               (t2/select-one-fn :table_id :model/Measure :id id)))))))

(deftest update-test
  (testing "PUT /api/measure/:id"
    (mt/with-temp [:model/Measure {:keys [id]} {}]
      (is (=? {:name        "Updated Measure"
               :description nil
               :creator_id  (mt/user->id :rasta)
               :creator     {:id (mt/user->id :rasta)}
               :entity_id   string?
               :created_at  some?
               :updated_at  some?
               :archived    false
               :definition  map?}
              (mt/user-http-request
               :crowberto :put 200 (format "measure/%d" id)
               {:id               id
                :name             "Updated Measure"
                :description      nil
                :revision_message "I got me some revisions"
                :definition       (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))}))))))

(deftest partial-update-test
  (testing "PUT /api/measure/:id"
    (testing "Can I update a measure's name without specifying all fields?"
      (mt/with-temp [:model/Measure measure {}]
        ;; just make sure API call doesn't barf
        (is (some? (mt/user-http-request :crowberto :put 200 (str "measure/" (u/the-id measure))
                                         {:name             "Cool name"
                                          :revision_message "WOW HOW COOL"})))))))

(deftest archive-test
  (testing "PUT /api/measure/:id"
    (testing "Can we archive a Measure with the PUT endpoint?"
      (mt/with-temp [:model/Measure {:keys [id]} {}]
        (is (map? (mt/user-http-request :crowberto :put 200 (str "measure/" id)
                                        {:archived true, :revision_message "Archive the Measure"})))
        (is (true?
             (t2/select-one-fn :archived :model/Measure :id id)))))))

(deftest unarchive-test
  (testing "PUT /api/measure/:id"
    (testing "Can we unarchive a Measure with the PUT endpoint?"
      (mt/with-temp [:model/Measure {:keys [id]} {:archived true}]
        (is (map? (mt/user-http-request :crowberto :put 200 (str "measure/" id)
                                        {:archived false, :revision_message "Unarchive the Measure"})))
        (is (= false
               (t2/select-one-fn :archived :model/Measure :id id)))))))

;; ## GET /api/measure/:id

(deftest fetch-measure-permissions-test
  (testing "GET /api/measure/:id"
    (testing "test security. Requires manage-table-metadata perms for the Table it references"
      (mt/with-temp [:model/Measure measure {}]
        (mt/with-no-data-perms-for-all-users!
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 (str "measure/" (u/the-id measure))))))))))

(deftest data-analyst-readonly-measure-access-test
  (testing "a data-analyst role (manage-table-metadata, not superuser) can read but not write measures
           without unrestricted view-data on the underlying table"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Measure {measure-id :id} {}]
        (mt/with-data-analyst-role! (mt/user->id :lucky)
          (testing "GET /api/measure/:id succeeds"
            (is (=? {:id measure-id}
                    (mt/user-http-request :lucky :get 200 (str "measure/" measure-id)))))
          (testing "GET /api/measure (list) succeeds and includes the measure"
            (is (some #(= measure-id (:id %))
                      (mt/user-http-request :lucky :get 200 "measure/"))))
          (testing "POST /api/measure is still blocked"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :lucky :post 403 "measure"
                                         {:name       "New Measure"
                                          :definition (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))}))))
          (testing "PUT /api/measure/:id is still blocked"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :lucky :put 403 (str "measure/" measure-id)
                                         {:name "Updated Name" :revision_message "attempted edit"})))))))))

(deftest fetch-measure-test
  (testing "GET /api/measure/:id"
    (mt/with-temp [:model/Measure {:keys [id]} {:creator_id (mt/user->id :crowberto)}]
      (mt/with-full-data-perms-for-all-users!
        (is (=? {:name        "Mock Measure"
                 :description nil
                 :creator_id  (mt/user->id :crowberto)
                 :creator     {:id (mt/user->id :crowberto)}
                 :created_at  some?
                 :updated_at  some?
                 :entity_id   string?
                 :archived    false
                 :definition  map?}
                (mt/user-http-request :rasta :get 200 (format "measure/%d" id))))))))

(deftest fetch-measure-saves-dimensions-on-read-test
  (testing "GET /api/measure/:id saves dimensions and dimension_mappings to the database"
    (mt/with-temp [:model/Measure {:keys [id]} {:creator_id (mt/user->id :crowberto)
                                                :definition (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))}]
      (testing "no dimensions saved initially"
        (let [initial-measure (t2/select-one :model/Measure :id id)]
          (is (nil? (:dimensions initial-measure)))
          (is (nil? (:dimension_mappings initial-measure)))))
      (testing "response contains dimensions with active status"
        (mt/with-full-data-perms-for-all-users!
          (let [response (mt/user-http-request :rasta :get 200 (format "measure/%d" id))]
            (is (seq (:dimensions response)))
            (is (seq (:dimension_mappings response)))
            (is (every? #(= "status/active" (:status %)) (:dimensions response))))))
      (testing "dimensions persisted to database"
        (let [updated-measure (t2/select-one :model/Measure :id id)]
          (is (seq (:dimensions updated-measure)))
          (is (seq (:dimension_mappings updated-measure))))))))

(deftest fetch-measure-dimensions-have-has-field-values-test
  (testing "GET /api/measure/:id returns dimensions with has-field-values populated"
    (mt/with-temp [:model/Measure {:keys [id]} {:creator_id (mt/user->id :crowberto)
                                                :definition (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))}]
      (mt/with-full-data-perms-for-all-users!
        (let [response   (mt/user-http-request :rasta :get 200 (format "measure/%d" id))
              dimensions (:dimensions response)]
          (is (seq dimensions) "should have dimensions")
          (testing "at least some dimensions have has_field_values"
            (let [dims-with-hfv (filter :has_field_values dimensions)]
              (is (seq dims-with-hfv)
                  "at least some dimensions should have has_field_values")
              (doseq [dim dims-with-hfv]
                (is (#{"list" "search" "none"} (:has_field_values dim))
                    (str "dimension " (:name dim) " has_field_values should be list, search, or none"))))))))))

(deftest fetch-measure-dimension-wire-format-test
  (testing "GET /api/measure/:id and GET /api/measure/ serve dimensions and mappings with snake_case keys"
    (mt/with-temp [:model/Measure {:keys [id]} {:creator_id (mt/user->id :crowberto)
                                                :definition (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))}]
      (mt/with-full-data-perms-for-all-users!
        (let [check-wire (fn [dimensions mappings]
                           (doseq [dim dimensions]
                             (is (string? (:display_name dim)))
                             (is (string? (:effective_type dim)))
                             (is (not (contains? dim :display-name))
                                 (str "kebab-case :display-name leaked onto the wire: " (pr-str (keys dim))))
                             (when (contains? dim :has_field_values)
                               (is (string? (:has_field_values dim))))
                             (when-let [group (:group dim)]
                               (is (string? (:display_name group))
                                   (str "group keys should be snake_case: " (pr-str (keys group)))))
                             (doseq [source (:sources dim)]
                               (is (contains? source :field-id)
                                   (str "sources entries keep the kebab-case :field-id key: " (pr-str (keys source))))))
                           (doseq [mapping mappings]
                             (is (string? (:dimension_id mapping)))
                             (is (int? (:table_id mapping)))
                             (is (sequential? (:target mapping)))
                             (is (not (contains? mapping :dimension-id))
                                 (str "kebab-case :dimension-id leaked onto the wire: " (pr-str (keys mapping))))))]
          (testing "GET /:id"
            (let [{:keys [dimensions dimension_mappings]}
                  (mt/user-http-request :rasta :get 200 (format "measure/%d" id))]
              (is (seq dimensions))
              (is (seq dimension_mappings))
              (check-wire dimensions dimension_mappings)))
          (testing "GET / list"
            (let [listed (mt/user-http-request :rasta :get 200 "measure/")
                  mine   (first (filter #(= id (:id %)) listed))]
              (is (some? mine))
              (check-wire (:dimensions mine) (:dimension_mappings mine)))))))))

(deftest list-test
  (testing "GET /api/measure/"
    (mt/with-temp [:model/Measure {id-1 :id} {:name "Measure 1"}
                   :model/Measure {id-2 :id} {:name "Measure 2"}
                   ;; archived measures shouldn't show up
                   :model/Measure {id-3 :id} {:archived true}]
      (mt/with-full-data-perms-for-all-users!
        (is (=? [{:id                     id-1
                  :name                   "Measure 1"
                  :creator                {}
                  :definition_description string?}
                 {:id                     id-2
                  :name                   "Measure 2"
                  :definition             {}
                  :creator                {}
                  :definition_description string?}]
                (filter (fn [{measure-id :id}]
                          (contains? #{id-1 id-2 id-3} measure-id))
                        (mt/user-http-request :rasta :get 200 "measure/"))))))))

;;; ------------------------------------------------ MBQL4 API Support Tests ------------------------------------------------
;;; The API layer accepts MBQL4 definitions (for Cypress e2e test support) and converts them to MBQL5.
;;; TODO (Tamas 2026-01-09): Remove these tests once FE tests switch to using MBQL5.

(defn- mbql4-fragment-definition
  "Create an MBQL4 fragment definition (no :database or :type keys)."
  [table-id aggregation]
  {:source-table table-id
   :aggregation  aggregation})

(defn- mbql5-definition?
  "Check if a definition is in MBQL5 format (has :lib/type key)."
  [definition]
  (contains? definition :lib/type))

(deftest api-accepts-mbql4-on-post-test
  (testing "POST /api/measure accepts MBQL4 definitions and returns MBQL5"
    (mt/with-model-cleanup [:model/Measure]
      (testing "an MBQL4 fragment is rejected with the specific normalization error"
        (is (= "Query must include :lib/type or :type"
               (mt/user-http-request
                :crowberto :post 400 "measure"
                {:name       "Fragment Measure"
                 :definition (mbql4-fragment-definition (mt/id :venues) [[:count]])}))))
      (testing "MBQL4 full query format"
        (let [response (mt/user-http-request
                        :crowberto :post 200 "measure"
                        {:name       "Full Query Measure"
                         :definition (legacy-mbql-measure-definition (mt/id) (mt/id :venues) [[:count]])})]
          (is (some? (:id response)))
          (is (mbql5-definition? (:definition response))
              "Returned definition should be MBQL5"))))))

(deftest api-accepts-mbql4-on-put-test
  (testing "PUT /api/measure/:id accepts MBQL4 definitions and returns MBQL5"
    (mt/with-temp [:model/Measure {measure-id :id} {:definition (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))}]
      (testing "an MBQL4 fragment is rejected -- see `api-accepts-mbql4-on-post-test`"
        (is (= "Query must include :lib/type or :type"
               (mt/user-http-request
                :crowberto :put 400 (str "measure/" measure-id)
                {:revision_message "Update with fragment"
                 :definition       (mbql4-fragment-definition (mt/id :venues) [[:count]])}))))
      (testing "MBQL4 full query format"
        (let [response (mt/user-http-request
                        :crowberto :put 200 (str "measure/" measure-id)
                        {:revision_message "Update with full query"
                         :definition       (legacy-mbql-measure-definition (mt/id) (mt/id :venues) [[:sum [:field (mt/id :venues :price) nil]]])})]
          (is (= measure-id (:id response)))
          (is (mbql5-definition? (:definition response))
              "Returned definition should be MBQL5"))))))

(deftest api-mbql4-measure-is-executable-test
  (testing "Measures created via API with MBQL4 can be used in queries"
    (mt/with-model-cleanup [:model/Measure]
      (let [{measure-id :id} (mt/user-http-request
                              :crowberto :post 200 "measure"
                              {:name       "Venue Count"
                               :definition (legacy-mbql-measure-definition (mt/id) (mt/id :venues) [[:count]])})
            measure-query (mt/mbql-query venues {:aggregation [[:measure measure-id]]})
            direct-query  (mt/mbql-query venues {:aggregation [[:count]]})]
        (is (= (mt/rows (qp/process-query direct-query))
               (mt/rows (qp/process-query measure-query))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                       Dimension Endpoint Tests                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- hydrate-measure
  "Fetch measure via API to hydrate dimensions."
  [measure-id]
  (mt/user-http-request :crowberto :get 200 (str "measure/" measure-id)))

(defn- find-dimension-by-name
  "Find a dimension by column name from hydrated measure."
  [measure column-name]
  (some #(when (= column-name (:name %)) %) (:dimensions measure)))

(deftest dimension-values-test
  (testing "GET /api/measure/:id/dimension/:dimension-key/values"
    (mt/with-temp [:model/Measure {:keys [id]} {:creator_id (mt/user->id :crowberto)
                                                :definition (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))}]
      (mt/with-full-data-perms-for-all-users!
        (let [hydrated  (hydrate-measure id)
              price-dim (find-dimension-by-name hydrated "PRICE")]
          (when price-dim
            (let [response (mt/user-http-request :rasta :get 200
                                                 (format "measure/%d/dimension/%s/values" id (:id price-dim)))]
              (is (contains? response :values))
              (is (contains? response :field_id))
              (is (contains? response :has_more_values))
              ;; Price values are 1, 2, 3, 4
              (is (seq (:values response))))))))))

(deftest dimension-search-test
  (testing "GET /api/measure/:id/dimension/:dimension-key/search"
    (mt/with-temp [:model/Measure {:keys [id]} {:creator_id (mt/user->id :crowberto)
                                                :definition (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))}]
      (mt/with-full-data-perms-for-all-users!
        (let [hydrated (hydrate-measure id)
              name-dim (find-dimension-by-name hydrated "NAME")]
          (when name-dim
            (let [response (mt/user-http-request :rasta :get 200
                                                 (format "measure/%d/dimension/%s/search" id (:id name-dim))
                                                 :query "Red")]
              ;; Should return matching venue names
              (is (sequential? response)))))))))

(deftest dimension-search-remapped-dimension-test
  (testing "GET /api/measure/:id/dimension/:dimension-key/search returns [id name] pairs for a dimension remapped to another table's column (#89575)"
    (mt/with-column-remappings [venues.category_id categories.name]
      (mt/with-temp [:model/Measure {:keys [id]} {:creator_id (mt/user->id :crowberto)
                                                  :definition (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))}]
        (mt/with-full-data-perms-for-all-users!
          (let [category-dim (find-dimension-by-name (hydrate-measure id) "CATEGORY_ID")]
            (is (some? category-dim) "CATEGORY_ID dimension should exist")
            (is (= [[2 "American"] [47 "Latin American"]]
                   (mt/user-http-request :rasta :get 200
                                         (format "measure/%d/dimension/%s/search" id (:id category-dim))
                                         :query "Americ")))))))))

(deftest dimension-remapping-test
  (testing "GET /api/measure/:id/dimension/:dimension-key/remapping"
    (mt/with-temp [:model/Measure {:keys [id]} {:creator_id (mt/user->id :crowberto)
                                                :definition (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))}]
      (mt/with-full-data-perms-for-all-users!
        (let [hydrated  (hydrate-measure id)
              price-dim (find-dimension-by-name hydrated "PRICE")]
          (when price-dim
            (let [response (mt/user-http-request :rasta :get 200
                                                 (format "measure/%d/dimension/%s/remapping" id (:id price-dim))
                                                 :value "2")]
              ;; Should return [value] or [value, display-name]
              (is (= [2] response)))))))))

(deftest reading-measure-records-no-audit-row-or-revision-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-model-cleanup [:model/Measure]
      (let [{id :id} (mt/user-http-request :crowberto :post 200 "measure"
                                           {:name       "Synced measure"
                                            :definition (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))})
            audit-id (fn [] (or (t2/select-one-fn :id :model/AuditLog {:order-by [[:id :desc]]}) 0))
            before   (audit-id)
            revs     (t2/count :model/Revision :model "Measure" :model_id id)]
        (t2/update! :model/Measure :id id {:dimensions nil :dimension_mappings nil})
        (mt/user-http-request :rasta :get 200 (str "measure/" id))
        (testing "the read syncs the dimensions"
          (is (seq (t2/select-one-fn :dimensions :model/Measure :id id))))
        (testing "the sync is not an update by the reader"
          (is (= [] (t2/select :model/AuditLog :id [:> before])))
          (is (= revs (t2/count :model/Revision :model "Measure" :model_id id))))))))

(deftest get-measure-keeps-updated-at-test
  (testing "GET /api/measure/:id syncs dimensions of measure without changing its updated_at"
    (mt/with-temp [:model/Measure {id :id} {:name       "Measure"
                                            :table_id   (mt/id :venues)
                                            :definition (mbql5-measure-definition (mt/id :venues) (mt/id :venues :price))}]
      (t2/update! :model/Measure :id id {:dimensions nil :dimension_mappings nil :updated_at #t "2000-01-01T00:00:00Z"})
      (let [before (t2/select-one :model/Measure :id id)]
        (mt/user-http-request :crowberto :get 200 (str "measure/" id))
        (let [after (t2/select-one :model/Measure :id id)]
          (is (seq (:dimensions after)))
          (is (= (:updated_at before) (:updated_at after))))))))

(deftest measure-entity-id-test
  (testing "GET and PUT /api/measure/:id accept an entity id"
    (mt/with-temp [:model/Measure {measure-id :id entity-id :entity_id} {:name "Entity id measure"}]
      (testing "GET"
        (is (=? {:id measure-id :name "Entity id measure"}
                (mt/user-http-request :crowberto :get 200 (str "measure/" entity-id)))))
      (testing "PUT"
        (is (=? {:id measure-id :name "Renamed by entity id"}
                (mt/user-http-request :crowberto :put 200 (str "measure/" entity-id)
                                      {:name "Renamed by entity id" :revision_message "rename"}))))
      (testing "an unknown entity id is a 404"
        (is (= "Not found."
               (mt/user-http-request :crowberto :get 404 "measure/aaaaaaaaaaaaaaaaaaaaa")))))))

(deftest fetch-measure-table-test
  (testing "GET /api/measure/:id includes the Table of the Measure, with what its address needs"
    (mt/with-temp [:model/Measure {measure-id :id table-id :table_id} {}]
      (let [{:keys [db_id schema name]} (t2/select-one :model/Table :id table-id)]
        (is (=? {:table {:id table-id :db_id db_id :schema schema :name name}}
                (mt/user-http-request :crowberto :get 200 (str "measure/" measure-id))))))))
