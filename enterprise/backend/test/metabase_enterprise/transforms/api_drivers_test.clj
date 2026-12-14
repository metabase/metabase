(ns ^:mb/driver-tests metabase-enterprise.transforms.api-drivers-test
  "The tests from [[metabase-enterprise.transforms.api-test]] that exercise database drivers."
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.premium-features.core :as premium-features]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.transforms.test-dataset :as transforms-dataset]
   [metabase.transforms.test-util :refer [get-test-schema
                                          with-transform-cleanup!]]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(defn- query-transform-payload
  [table-name]
  {:name   "Test Transform"
   :source {:type  :query
            :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
   :target {:type   "table"
            :schema (get-test-schema)
            :name   table-name}})

(defn- python-transform-map
  [table-name]
  {:name   "Python Transform"
   :source {:type            :python
            :body            "print('hello world')"
            :source-tables   []
            :source-database (mt/id)}
   :target {:type     "table"
            :schema   (get-test-schema)
            :name     table-name
            :database (mt/id)}})

(defn- search-transform-ids
  [search-term]
  (into #{}
        (comp (filter #(= "transform" (name (:model %))))
              (map :id))
        (search.tu/search-results search-term)))

(defn- search-api-transform-ids
  [user search-term]
  (let [response (mt/user-http-request user :get 200 "search" :q search-term :models "transform")]
    (set (map :id (:data response)))))

(deftest ^:parallel create-query-transform-requires-feature-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
    (mt/with-premium-features #{:hosting}
      (mt/dataset transforms-dataset/transforms-test
        (let [table-name (str "test_transform_" (u/generate-nano-id))
              response   (mt/user-http-request :crowberto :post 402 "transform"
                                               (query-transform-payload table-name))]
          (is (= "Premium features required for this transform type are not enabled." response)))))))

(deftest ^:parallel update-query-transform-requires-feature-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
    (mt/with-premium-features #{:hosting}
      (mt/dataset transforms-dataset/transforms-test
        (mt/with-temp [:model/Transform {transform-id :id} {}]
          (mt/user-http-request :crowberto :put 403
                                (format "transform/%d" transform-id)
                                {:name "Updated Transform"}))))))

(deftest ^:parallel run-query-transform-requires-feature-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
    (mt/with-premium-features #{:hosting}
      (mt/dataset transforms-dataset/transforms-test
        (mt/with-temp [:model/Transform {transform-id :id} {}]
          (mt/user-http-request :crowberto :post 403
                                (format "transform/%d/run" transform-id)))))))

(deftest ^:parallel get-transform-404-without-feature-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
    (mt/with-premium-features #{:hosting}
      (mt/dataset transforms-dataset/transforms-test
        (mt/with-temp [:model/Transform {transform-id :id} {}]
          (mt/user-http-request :crowberto :get 403 (format "transform/%d" transform-id)))))))

(deftest ^:parallel list-transforms-excludes-python-without-python-feature-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
    (mt/with-premium-features #{:transforms-basic :hosting}
      (mt/dataset transforms-dataset/transforms-test
        (mt/with-temp [:model/Transform {query-id :id} {}
                       :model/Transform {python-id :id} (python-transform-map (str "python_transform_" (u/generate-nano-id)))]
          (let [response (mt/user-http-request :crowberto :get 200 "transform")
                ids      (set (map :id response))]
            (is (contains? ids query-id))
            (is (not (contains? ids python-id)))))))))

(deftest ^:parallel get-python-transform-403-without-python-feature-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
    (mt/with-premium-features #{:transforms-basic}
      (mt/dataset transforms-dataset/transforms-test
        (mt/with-temp [:model/Transform {python-id :id} (python-transform-map (str "python_transform_" (u/generate-nano-id)))]
          (mt/user-http-request :crowberto :get 403 (format "transform/%d" python-id)))))))

(deftest ^:parallel get-python-transform-200-with-python-feature-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
    (mt/with-premium-features #{:transforms-basic :transforms-python :hosting}
      (mt/dataset transforms-dataset/transforms-test
        (mt/with-temp [:model/Transform {python-id :id} (python-transform-map (str "python_transform_" (u/generate-nano-id)))]
          (let [response (mt/user-http-request :crowberto :get 200 (format "transform/%d" python-id))]
            (is (= "python" (:source_type response)))))))))

(deftest create-transform-with-routing-fails-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
    (mt/with-premium-features #{:transforms-basic :database-routing :hosting}
      (mt/dataset transforms-dataset/transforms-test
        (mt/with-db-perm-for-group! (perms-group/all-users) (mt/id) :perms/transforms :yes
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (with-transform-cleanup! [table-name "gadget_products"]
              (mt/with-temp [:model/Database _destination {:engine driver/*driver*
                                                           :router_database_id (mt/id)
                                                           :details {:destination_database true}}
                             :model/DatabaseRouter _ {:database_id (mt/id)
                                                      :user_attribute "db_name"}]
                (is (= "Transforms are not supported on databases with DB routing enabled."
                       (mt/user-http-request :crowberto :post 400 "transform"
                                             (query-transform-payload table-name))))))))))))

(deftest update-transform-with-routing-fails-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
    (mt/with-premium-features #{:transforms-basic :database-routing :hosting}
      (mt/dataset transforms-dataset/transforms-test
        (with-transform-cleanup! [table-name "gadget_products"]
          (mt/with-temp [:model/Database _destination {:engine driver/*driver*
                                                       :router_database_id (mt/id)
                                                       :details {:destination_database true}}
                         :model/DatabaseRouter _ {:database_id (mt/id)
                                                  :user_attribute "db_name"}
                         :model/Transform transform (query-transform-payload table-name)]
            (is (= "Transforms are not supported on databases with DB routing enabled."
                   (mt/user-http-request :crowberto :put 400 (format "transform/%s" (:id transform))
                                         (assoc transform :name "Gadget Products 2"))))))))))

(deftest search-filters-transform-source-types-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
    (mt/dataset transforms-dataset/transforms-test
      ;; the temp index table is created here, before `with-temp` opens its transaction: creating (and
      ;; especially dropping) it inside would run DDL on the ambient connection, which on H2/MySQL
      ;; implicitly commits the transaction, so its rollback could not take the rows back and the
      ;; Transforms would leak to every later test that counts them. The index scope nested inside
      ;; `with-appdb-search-and-legacy-search` reuses this one rather than creating its own. The
      ;; `-if-supported` variant keeps the legacy-search leg running on app dbs that cannot hold an index.
      (search.tu/with-temp-index-table-if-supported
        (let [search-term (str "transform-search-" (u/generate-nano-id))
              query-name  (str search-term "_query")
              python-name (str search-term "_python")]
          (mt/with-temp [:model/Transform {query-id :id} (assoc (query-transform-payload (str "target_" (u/generate-nano-id)))
                                                                :name query-name)
                         :model/Transform {python-id :id} (assoc (python-transform-map (str "target_" (u/generate-nano-id)))
                                                                 :name python-name)]
            (search.tu/with-appdb-search-and-legacy-search
              (testing "no transforms feature"
                (mt/with-premium-features #{}
                  (is (empty? (search-transform-ids search-term)))))
              (testing "transforms only"
                (mt/with-premium-features #{:transforms-basic :hosting}
                  (is (= #{query-id} (search-transform-ids search-term)))))
              (testing "transforms and transforms-python"
                (mt/with-premium-features #{:transforms-basic :transforms-python :hosting}
                  (is (= #{query-id python-id} (search-transform-ids search-term))))))))))))

(deftest search-filtering-updates-with-feature-flips-without-reindex-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
    (mt/dataset transforms-dataset/transforms-test
      ;; see search-filters-transform-source-types-test for why the index scope sits outside `with-temp`
      (search.tu/with-temp-index-table-if-supported
        (let [search-term (str "transform-search-" (u/generate-nano-id))
              query-name  (str search-term "_query")
              python-name (str search-term "_python")]
          (mt/with-temp [:model/Transform {query-id :id} (assoc (query-transform-payload (str "target_" (u/generate-nano-id)))
                                                                :name query-name)
                         :model/Transform {python-id :id} (assoc (python-transform-map (str "target_" (u/generate-nano-id)))
                                                                 :name python-name)]
            (search.tu/with-appdb-search-and-legacy-search
              (mt/with-premium-features #{:transforms-basic :transforms-python :hosting}
                (is (= #{query-id python-id} (search-transform-ids search-term))))
              (mt/with-premium-features #{:transforms-basic :hosting}
                (is (= #{query-id} (search-transform-ids search-term))))
              (mt/with-premium-features #{}
                (is (empty? (search-transform-ids search-term)))))))))))

(deftest search-api-transform-models-empty-without-feature-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
    (mt/with-premium-features #{:hosting}
      (mt/dataset transforms-dataset/transforms-test
        ;; see search-filters-transform-source-types-test for why the index scope sits outside `with-temp`
        (search.tu/with-temp-index-table-if-supported
          (let [search-term (str "transform-search-" (u/generate-nano-id))
                query-name  (str search-term "_query")]
            (mt/with-temp [:model/Transform {query-id :id} (assoc (query-transform-payload (str "target_" (u/generate-nano-id)))
                                                                  :name query-name)]
              (search.tu/with-appdb-search-and-legacy-search
                (let [ids (search-api-transform-ids :crowberto search-term)]
                  (is (empty? ids))
                  (is (not (contains? ids query-id))))))))))))

(deftest run-transform-locked-meter-returns-402-test
  (testing "POST /api/transform/:id/run returns 402 with the structured lock error when the meter is locked.
            Asserted at the API layer — execution is never reached, so no driver setup is needed."
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/with-premium-features #{:hosting :transforms-basic}
        (mt/dataset transforms-dataset/transforms-test
          (mt/with-temp [:model/Transform {transform-id :id} (query-transform-payload
                                                              (str "locked_" (u/generate-nano-id)))]
            (testing "basic-bucket lock returns metabase_transforms_locked 402"
              (mt/with-temporary-setting-values [locked-meters {:transform-basic-runs true}]
                (let [response (mt/user-http-request :crowberto :post 402
                                                     (format "transform/%d/run" transform-id))]
                  (is (= "metabase_transforms_locked" (:error-code response)))
                  (is (string? (:message response)))
                  (is (re-find #"locked" (:message response))))))
            (testing "advanced-bucket lock — same generic error code (no bucket-specific code)"
              ;; Add :writable-connection so the basic-mbql transform routes to advanced bucket.
              (mt/with-premium-features #{:hosting :transforms-basic :writable-connection}
                (mt/with-temporary-setting-values [locked-meters {:transform-advanced-runs true}]
                  (let [response (mt/user-http-request :crowberto :post 402
                                                       (format "transform/%d/run" transform-id))]
                    (is (= "metabase_transforms_locked" (:error-code response)))))))
            (testing "non-metered transform (transform-metered-as → nil) → no 402 even with locks set"
              ;; Realistic scenario: self-hosted EE with only :transforms-basic (no :writable-connection,
              ;; no :transforms-python). check-feature-enabled! passes (the customer has :transforms-basic),
              ;; but transform-metered-as returns nil for native/mbql because is-hosted? is false. The
              ;; fail-open contract requires that lock state is irrelevant for non-metered transforms — even
              ;; if harbormaster somehow sends lock state for such a customer, or the setting gets tampered.
              ;; (Note: pure OSS doesn't reach this branch because check-feature-enabled! 402s earlier on
              ;; missing premium features.)
              (mt/with-dynamic-fn-redefs [premium-features/transform-metered-as (constantly nil)]
                (mt/with-temporary-setting-values [locked-meters {:transform-basic-runs    true
                                                                  :transform-advanced-runs true}]
                  (mt/user-http-request :crowberto :post 202
                                        (format "transform/%d/run" transform-id)))))))))))
