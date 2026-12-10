(ns ^:mb/driver-tests metabase.transforms-rest.api.transform-test
  "Tests for /api/transform endpoints."
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.metadata.jvm :as lib.metadata.jvm]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.query-processor.test :as qp]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms-rest.api.transform]
   [metabase.transforms.core :as transforms.core]
   [metabase.transforms.models.transform :as transform.model]
   [metabase.transforms.query-test-util :as query-test-util]
   [metabase.transforms.test-dataset :as transforms-dataset]
   [metabase.transforms.test-util :as transforms.tu :refer [get-test-schema
                                                            parse-instant
                                                            seconds-from-now-ns
                                                            table-rows
                                                            transform-run-timeout-seconds
                                                            utc-timestamp
                                                            wait-for-table
                                                            with-transform-cleanup!
                                                            with-transforms-api-users!]]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------------------
;;; Assertion Helpers
;;; ------------------------------------------------------------

(defn assert-run-count
  "Assert that the response contains the expected number of runs."
  [response expected-count]
  (is (= expected-count (count (:data response)))
      (str "Expected " expected-count " runs, got " (count (:data response)))))

(defn assert-transform-ids
  "Assert that the response contains runs for exactly the expected transform IDs."
  [response expected-ids]
  (let [actual-ids (set (map :transform_id (:data response)))]
    (is (= expected-ids actual-ids)
        (str "Expected transform IDs " expected-ids ", got " actual-ids))))

(defn- search-transform-ids
  [search-term]
  (into #{}
        (comp (filter #(= "transform" (name (:model %))))
              (map :id))
        (search.tu/search-results search-term)))

(defn- table-query
  [table-id]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp table-id))))

(defn- make-query
  "Create a query filtering products by category, using shared utility.
   Returns a legacy MBQL query structure for API compatibility."
  [category]
  (let [table-name (t2/select-one-fn :name :model/Table :id (mt/id :transforms_products))]
    (query-test-util/make-query
     {:source-table  table-name
      :source-column "category"
      :filter-fn     lib/=
      :filter-values [category]})))

(defmacro with-transform-db-perms!
  "Run `body` with the database permissions required by transform API tests.

  The All Users group receives transform access and database-wide native-query
  editing. Granting both explicitly prevents stale table-level `create-queries`
  rows from reducing the effective permission to `:query-builder`. The previous
  permissions are restored afterward."
  [& body]
  `(mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms     :yes
                                                                 :perms/create-queries :query-builder-and-native}
     ~@body))

(deftest create-transform-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (with-transforms-api-users! [user]
          (with-transform-db-perms!
            (with-transform-cleanup! [table-name "gadget_products"]
              (let [query        (make-query "Gadget")
                    schema       (get-test-schema)
                    response     (mt/user-http-request user :post 200 "transform"
                                                       {:name   "Gadget Products"
                                                        :source {:type  :query
                                                                 :query query}
                                                        :target {:type   "table"
                                                                 :schema schema
                                                                 :name   table-name}})
                    transform-id (:id response)
                    user-id (mt/user->id user)
                    creator-id   (t2/select-one-fn :creator_id :model/Transform :id transform-id)]
                (testing "Response includes creator_id"
                  (is (= user-id (:creator_id response))))
                (testing "Database record has creator_id set correctly"
                  (is (= user-id creator-id)))
                (testing "Response hydrates creator"
                  (is (map? (:creator response)))
                  (is (= user-id (get-in response [:creator :id]))))
                (testing "Response includes owner_user_id defaulting to creator"
                  (is (= user-id (:owner_user_id response))))
                (testing "Response hydrates owner"
                  (is (map? (:owner response)))
                  (is (= user-id (get-in response [:owner :id]))))
                (testing "Response includes can_run"
                  (is (true? (:can_run response)))
                  (is (not (contains? response :can_execute))))))))))))

(deftest update-transform-without-schema-test
  (testing "Updating a transform to clear its schema is rejected on schemas-supporting databases"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (when (driver.u/supports? driver/*driver* :schemas (mt/db))
            (with-transform-cleanup! [table-name "update_schema_products"]
              (let [query     (make-query "Gadget")
                    schema    (get-test-schema)
                    created   (mt/user-http-request :crowberto :post 200 "transform"
                                                    {:name   "Update Schema Products"
                                                     :source {:type  :query
                                                              :query query}
                                                     :target {:type   "table"
                                                              :schema schema
                                                              :name   table-name}})
                    transform-id (:id created)]
                (testing "PUT with a nil schema in target is rejected"
                  (mt/user-http-request :crowberto :put 400
                                        (format "transform/%s" transform-id)
                                        {:target {:type   "table"
                                                  :schema nil
                                                  :name   table-name}}))
                (testing "PUT with a non-blank schema still succeeds"
                  (let [updated (mt/user-http-request :crowberto :put 200
                                                      (format "transform/%s" transform-id)
                                                      {:name "Renamed"})]
                    (is (= "Renamed" (:name updated)))))))))))))

(def ^:private target-identifiers-message
  "A target schema or table name cannot contain a period or a slash.")

(defn- target-errors
  "The messages that the 400 `body` of a request gives for its target."
  [body]
  (flatten (vals (get-in body [:specific-errors :target]))))

(def ^:private refused-target-errors
  "The `target-errors` of a request whose target has one schema or name with a `.` or a `/`."
  [(re-pattern (str "^" (java.util.regex.Pattern/quote target-identifiers-message) ".*"))])

(defn- refused-target-identifiers
  "Target schemas and names, made from `schema` and `table-name`, with a `.` or a `/`, by what each holds."
  [schema table-name]
  {"a period in the name"   {:schema schema :name (str table-name ".x")}
   "a slash in the name"    {:schema schema :name (str table-name "/x")}
   "a period in the schema" {:schema (str schema ".x") :name table-name}
   "a slash in the schema"  {:schema (str schema "/x") :name table-name}})

(deftest create-transform-target-identifiers-are-checked-test
  (testing "POST /api/transform refuses a target schema or name with a `.` or a `/` (#75973)"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transform-cleanup! [table-name "identifier_products"]
            (let [schema  (get-test-schema)
                  request (fn [identifiers]
                            {:name   "Identifier Products"
                             :source {:type  :query
                                      :query (make-query "Gadget")}
                             :target (assoc identifiers :type "table")})]
              (doseq [[what identifiers] (refused-target-identifiers schema table-name)]
                (testing what
                  (is (=? refused-target-errors
                          (target-errors
                           (mt/user-http-request :crowberto :post 400 "transform" (request identifiers)))))
                  (is (not (t2/exists? :model/Transform :name "Identifier Products")))))
              (testing "an ordinary schema and name are accepted"
                (is (some? (:id (mt/user-http-request :crowberto :post 200 "transform"
                                                      (request {:schema schema :name table-name})))))))))))))

(deftest update-transform-target-identifiers-are-checked-test
  (testing "PUT /api/transform/:id refuses a target schema or name with a `.` or a `/` (#75973)"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transform-cleanup! [table-name "update_identifier_products"]
            (let [schema       (get-test-schema)
                  transform-id (:id (mt/user-http-request :crowberto :post 200 "transform"
                                                          {:name   "Update Identifier Products"
                                                           :source {:type  :query
                                                                    :query (make-query "Gadget")}
                                                           :target {:type   "table"
                                                                    :schema schema
                                                                    :name   table-name}}))
                  url          (format "transform/%s" transform-id)]
              (doseq [[what identifiers] (refused-target-identifiers schema table-name)]
                (testing what
                  (is (=? refused-target-errors
                          (target-errors (mt/user-http-request :crowberto :put 400 url
                                                               {:target (assoc identifiers :type "table")}))))
                  (is (= {:schema schema :name table-name}
                         (t2/select-one-fn #(select-keys (:target %) [:schema :name])
                                           :model/Transform :id transform-id)))))
              (testing "an ordinary new name is accepted"
                (is (= (str table-name "_2")
                       (get-in (mt/user-http-request :crowberto :put 200 url
                                                     {:target {:type   "table"
                                                               :schema schema
                                                               :name   (str table-name "_2")}})
                               [:target :name])))))))))))

(defn- run-until-done!
  "Start a run of the transform with `transform-id` and return its last run once that run has ended."
  [transform-id]
  (mt/user-http-request :crowberto :post 202 (format "transform/%s/run" transform-id))
  (let [deadline (seconds-from-now-ns transform-run-timeout-seconds)]
    (loop []
      (let [last-run (:last_run (mt/user-http-request :crowberto :get 200 (format "transform/%s" transform-id)))]
        (cond
          (not (contains? #{nil "started"} (:status last-run))) last-run
          (> (System/nanoTime) deadline) (throw (ex-info "Transform run timed out" {:last-run last-run}))
          :else (do (Thread/sleep 100) (recur)))))))

(deftest stored-target-with-separators-is-not-run-test
  (testing (str "A transform stored with a `.` in its target name is not run and its table is not dropped until its "
                "target is renamed; a save that sends the stored target is refused (#75973)")
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transform-cleanup! [table-name "stored_identifier_products"]
            ;; The transform schemas refuse the stored target, so dev and test instrumentation would refuse the row
            ;; wherever it is read; production does not instrument.
            (mu/disable-enforcement
              (let [schema      (get-test-schema)
                    source      {:type :query :query (make-query "Gadget")}
                    created     (mt/user-http-request :crowberto :post 200 "transform"
                                                      {:name   "Stored Identifier Products"
                                                       :source source
                                                       :target {:type "table" :schema schema :name table-name}})
                    id          (:id created)
                    url         (format "transform/%s" id)
                    dotted-name (str table-name ".x")
                    ;; A target stored before the schemas refused it.
                    _           (t2/update! :model/Transform :id id
                                            {:target (assoc (:target created) :name dotted-name)})
                    stored      (t2/select-one-fn :target :model/Transform :id id)
                    exists?     #(driver/table-exists? driver/*driver* (driver.u/lib-database (mt/id))
                                                       {:schema schema :name %})]
                (testing "an update that does not send the target succeeds"
                  (is (= "Renamed" (:name (mt/user-http-request :crowberto :put 200 url {:name "Renamed"})))))
                (testing "an update that sends the stored target is refused"
                  (is (=? refused-target-errors
                          (target-errors (mt/user-http-request :crowberto :put 400 url
                                                               {:source source :target stored}))))
                  (is (= stored (t2/select-one-fn :target :model/Transform :id id))))
                (testing "a run fails with the message and writes no table"
                  (is (=? {:status "failed" :message target-identifiers-message}
                          (run-until-done! id)))
                  (is (not-any? exists? [dotted-name table-name])))
                (when schema
                  (testing "a run of a target stored with a `.` in its schema fails before it creates that schema"
                    (let [dotted-schema (str schema "_" (mt/random-name) ".x")]
                      (t2/update! :model/Transform :id id {:target (assoc stored :schema dotted-schema)})
                      (is (=? {:status "failed" :message target-identifiers-message}
                              (run-until-done! id)))
                      (is (not (driver/schema-exists? driver/*driver* (mt/id) dotted-schema))))
                    (t2/update! :model/Transform :id id {:target stored})))
                (testing "dropping its table is refused"
                  (is (= target-identifiers-message
                         (mt/user-http-request :crowberto :delete 400 (format "transform/%s/table" id)))))
                (testing "once its target is renamed to an ordinary name, it runs and its table can be dropped"
                  (mt/user-http-request :crowberto :put 200 url {:target (assoc stored :name table-name)})
                  (is (=? {:status "succeeded"} (run-until-done! id)))
                  (is (exists? table-name))
                  (mt/user-http-request :crowberto :delete 204 (format "transform/%s/table" id))
                  (is (not (exists? table-name))))))))))))

(deftest create-transform-without-schema-test
  (testing "Creating a transform without a schema is rejected on databases that support schemas, and allowed on those that don't"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transforms-api-users! [user]
            (with-transform-db-perms!
              (with-transform-cleanup! [table-name "no_schema_products"]
                (let [query   (make-query "Gadget")
                      request (fn [schema]
                                {:name   "No Schema Products"
                                 :source {:type  :query
                                          :query query}
                                 :target {:type   "table"
                                          :schema schema
                                          :name   table-name}})]
                  (if (driver.u/supports? driver/*driver* :schemas (mt/db))
                    (testing "nil schema is rejected with 400 on schemas-supporting driver"
                      (let [response (mt/user-http-request user :post 400 "transform" (request nil))]
                        (is (nil? (:id response)))))
                    (testing "nil schema is allowed on non-schemas drivers"
                      (let [response (mt/user-http-request user :post 200 "transform" (request nil))]
                        (is (some? (:id response)))))))))))))))

(deftest create-transform-with-param-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (with-transforms-api-users! [user]
          (with-transform-db-perms!
            (with-transform-cleanup! [table-name "gadget_products"]
              (testing "Can create a transform with a param"
                (let [query        (lib/native-query (mt/metadata-provider) "select * from foo [[where {{id}} = id]]")
                      schema       (get-test-schema)
                      response     (mt/user-http-request user :post 200 "transform"
                                                         {:name   "Gadget Products"
                                                          :source {:type  :query
                                                                   :query query}
                                                          :target {:type   "table"
                                                                   :schema schema
                                                                   :name   table-name}})
                      transform-id (:id response)]
                  (is (some? transform-id)))))))))))

(deftest create-transform-with-required-param-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (with-transforms-api-users! [user]
          (with-transform-db-perms!
            (with-transform-cleanup! [table-name "gadget_products"]
              (testing "Cannot create a transform with a required param"
                (let [base-query   (lib/native-query (mt/metadata-provider) "select * from foo where {{id}} = id")
                      tag          (m/find-first #(= (:name %) "id")
                                                 (lib/template-tags base-query))
                      query        (lib/with-template-tags base-query
                                     {"id" (assoc tag :required true)})
                      schema       (get-test-schema)
                      response     (mt/user-http-request user :post 400 "transform"
                                                         {:name   "Gadget Products"
                                                          :source {:type  :query
                                                                   :query query}
                                                          :target {:type   "table"
                                                                   :schema schema
                                                                   :name   table-name}})
                      transform-id (:id response)]
                  (is (nil? transform-id))
                  (is (= "You'll need to pick a value for 'ID' before this query can run."
                         (:message response))))))))))))

(deftest create-transform-with-unofficial-required-param-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (with-transforms-api-users! [user]
          (with-transform-db-perms!
            (with-transform-cleanup! [table-name "gadget_products"]
              (testing "Cannot create a transform with a param that is necessary but not marked as required"
                (let [query   (lib/native-query (mt/metadata-provider) "select * from foo where {{id}} = id")
                      schema       (get-test-schema)
                      response     (mt/user-http-request user :post 400 "transform"
                                                         {:name   "Gadget Products"
                                                          :source {:type  :query
                                                                   :query query}
                                                          :target {:type   "table"
                                                                   :schema schema
                                                                   :name   table-name}})
                      transform-id (:id response)]
                  (is (nil? transform-id))
                  (is (= "Cannot run the query: missing required parameters: #{\"id\"}"
                         (:message response))))))))))))

(deftest create-transform-with-owner-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (testing "Creating a transform with explicit owner_user_id"
          (with-transform-cleanup! [table-name "owner_user_id_test"]
            (let [query (make-query "Gadget")
                  schema (get-test-schema)
                  rasta-id (mt/user->id :rasta)
                  response (mt/user-http-request :crowberto :post 200 "transform"
                                                 {:name "Transform with explicit owner"
                                                  :source {:type :query
                                                           :query query}
                                                  :target {:type "table"
                                                           :schema schema
                                                           :name table-name}
                                                  :owner_user_id rasta-id})]
              (is (= rasta-id (:owner_user_id response))
                  "owner_user_id should match the specified user")
              (is (nil? (:owner_email response))
                  "owner_email should be nil when owner_user_id is set")
              (is (= rasta-id (get-in response [:owner :id]))
                  "Hydrated owner should match the specified user"))))))))

(deftest create-transform-with-external-email-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (testing "Creating a transform with external owner_email"
          (with-transform-cleanup! [table-name "owner_email_test"]
            (let [query (make-query "Gadget")
                  schema (get-test-schema)
                  response (mt/user-http-request :crowberto :post 200 "transform"
                                                 {:name "Transform with external owner"
                                                  :source {:type :query
                                                           :query query}
                                                  :target {:type "table"
                                                           :schema schema
                                                           :name table-name}
                                                  :owner_email "external.owner@example.com"})]
              (is (nil? (:owner_user_id response))
                  "owner_user_id should be nil when owner_email is set")
              (is (= "external.owner@example.com" (:owner_email response))
                  "owner_email should match the specified email")
              (is (= {:email "external.owner@example.com"} (:owner response))
                  "Hydrated owner should be email-only map"))))))))

(deftest update-transform-owner-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (with-transform-cleanup! [table-name "update_owner_test"]
          (let [query (make-query "Gadget")
                schema (get-test-schema)
                created (mt/user-http-request :crowberto :post 200 "transform"
                                              {:name "Transform for owner update"
                                               :source {:type :query
                                                        :query query}
                                               :target {:type "table"
                                                        :schema schema
                                                        :name table-name}})
                transform-id (:id created)
                crowberto-id (mt/user->id :crowberto)
                rasta-id (mt/user->id :rasta)]
            (testing "Initial owner is the creator"
              (is (= crowberto-id (:owner_user_id created))))
            (testing "Update owner to a different user"
              (let [updated (mt/user-http-request :crowberto :put 200
                                                  (format "transform/%s" transform-id)
                                                  {:owner_user_id rasta-id})]
                (is (= rasta-id (:owner_user_id updated)))
                (is (nil? (:owner_email updated)))
                (is (= rasta-id (get-in updated [:owner :id])))))
            (testing "Update owner to external email"
              (let [updated (mt/user-http-request :crowberto :put 200
                                                  (format "transform/%s" transform-id)
                                                  {:owner_email "new.owner@example.com"
                                                   :owner_user_id nil})]
                (is (nil? (:owner_user_id updated)))
                (is (= "new.owner@example.com" (:owner_email updated)))
                (is (= {:email "new.owner@example.com"} (:owner updated)))))
            (testing "Clear owner by setting both to nil"
              (let [updated (mt/user-http-request :crowberto :put 200
                                                  (format "transform/%s" transform-id)
                                                  {:owner_user_id nil
                                                   :owner_email nil})]
                (is (nil? (:owner_user_id updated)))
                (is (nil? (:owner_email updated)))
                (is (nil? (:owner updated)))))))))))

(deftest update-transform-query-with-param-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (with-transform-cleanup! [table-name "update_owner_test"]
          (let [query (make-query "Gadget")
                schema (get-test-schema)
                created (mt/user-http-request :crowberto :post 200 "transform"
                                              {:name "Transform for owner update"
                                               :source {:type :query
                                                        :query query}
                                               :target {:type "table"
                                                        :schema schema
                                                        :name table-name}})
                transform-id (:id created)
                new-query (lib/native-query (mt/metadata-provider) "select * from foo [[where {{id}} = id]]")]
            (testing "Update query to a query with an optional param"
              (mt/user-http-request :crowberto :put 200
                                    (format "transform/%s" transform-id)
                                    {:source {:type :query
                                              :query new-query}}))))))))

(deftest update-transform-query-with-required-param-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (with-transform-cleanup! [table-name "update_owner_test"]
          (testing "Update query to a query with a required param"
            (let [query        (make-query "Gadget")
                  schema       (get-test-schema)
                  created      (mt/user-http-request :crowberto :post 200 "transform"
                                                     {:name "Transform for owner update"
                                                      :source {:type :query
                                                               :query query}
                                                      :target {:type "table"
                                                               :schema schema
                                                               :name table-name}})
                  transform-id (:id created)
                  base-query   (lib/native-query (mt/metadata-provider) "select * from foo where {{id}} = id")
                  tag          (m/find-first #(= (:name %) "id")
                                             (lib/template-tags base-query))
                  new-query        (lib/with-template-tags base-query
                                     {"id" (assoc tag :required true)})
                  response     (mt/user-http-request :crowberto :put 400
                                                     (format "transform/%s" transform-id)
                                                     {:source {:type :query
                                                               :query new-query}})]
              (is (= "You'll need to pick a value for 'ID' before this query can run."
                     (:message response))))))))))

(deftest update-transform-query-with-unofficial-required-param-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (with-transform-cleanup! [table-name "update_owner_test"]
          (testing "Update query to a query with a param that is necessary but not marked as required"
            (let [query        (make-query "Gadget")
                  schema       (get-test-schema)
                  created      (mt/user-http-request :crowberto :post 200 "transform"
                                                     {:name "Transform for owner update"
                                                      :source {:type :query
                                                               :query query}
                                                      :target {:type "table"
                                                               :schema schema
                                                               :name table-name}})
                  transform-id (:id created)
                  new-query   (lib/native-query (mt/metadata-provider) "select * from foo where {{id}} = id")
                  response     (mt/user-http-request :crowberto :put 400
                                                     (format "transform/%s" transform-id)
                                                     {:source {:type :query
                                                               :query new-query}})]
              (is (= "Cannot run the query: missing required parameters: #{\"id\"}"
                     (:message response))))))))))

(deftest transform-type-detection-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "Transform type is automatically detected and set based on source"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transforms-api-users! [user]
            (with-transform-db-perms!
              (testing "MBQL query transforms are detected as :mbql"
                (with-transform-cleanup! [table-name "mbql_transform"]
                  (let [mbql-query (table-query (mt/id :transforms_products))
                        schema (get-test-schema)
                        response (mt/user-http-request user :post 200 "transform"
                                                       {:name   "MBQL Transform"
                                                        :source {:type  :query
                                                                 :query mbql-query}
                                                        :target {:type   "table"
                                                                 :schema schema
                                                                 :name   table-name}})]
                    (is (= "mbql" (:source_type response))))))
              (testing "Native query transforms are detected as :native"
                (with-transform-cleanup! [table-name "native_transform"]
                  (let [schema (get-test-schema)
                        response (mt/user-http-request user :post 200 "transform"
                                                       {:name   "Native Transform"
                                                        :source {:type  :query
                                                                 :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                                                        :target {:type   "table"
                                                                 :schema schema
                                                                 :name   table-name}})]
                    (is (= "native" (:source_type response)))))))))))))

(deftest transform-type-updates-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "Transform type is automatically updated when source changes"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transforms-api-users! [user]
            (with-transform-db-perms!
              (with-transform-cleanup! [table-name "type_update_transform"]
                (let [native-query (lib/native-query (mt/metadata-provider) "SELECT 1")
                      mbql-query (table-query (mt/id :transforms_products))
                      schema (get-test-schema)
                      created (mt/user-http-request user :post 200 "transform"
                                                    {:name   "Native Transform"
                                                     :source {:type  :query
                                                              :query native-query}
                                                     :target {:type   "table"
                                                              :schema schema
                                                              :name   table-name}})]
                  (is (= "native" (:source_type created)))
                  (testing "Type automatically changes to mbql when updating to an MBQL query"
                    (let [updated (mt/user-http-request user :put 200
                                                        (format "transform/%s" (:id created))
                                                        {:source {:type  :query
                                                                  :query mbql-query}})]
                      (is (= "mbql" (:source_type updated))))))))))))))

(deftest create-transform-feature-flag-test
  (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
    (mt/with-premium-features #{:advanced-permissions}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (testing "Creating a query transform succeeds when not hosted"
          (mt/dataset transforms-dataset/transforms-test
            (with-transforms-api-users! [user]
              (with-transform-db-perms!
                (with-transform-cleanup! [table-name "test_transform"]
                  (let [query  (make-query "Gadget")
                        schema (get-test-schema)
                        response (mt/user-http-request user :post 200 "transform"
                                                       {:name   "Test Transform"
                                                        :source {:type  :query
                                                                 :query query}
                                                        :target {:type   "table"
                                                                 :schema schema
                                                                 :name   table-name}})]
                    (is (some? (:id response)))))))))))))

(deftest update-transform-feature-flag-test
  (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
    (mt/with-premium-features #{:advanced-permissions}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transform-db-perms!
            (with-transforms-api-users! [user]
              (testing "Updating a query transform works when not hosted"
                (with-transform-cleanup! [table-name "test_update"]
                  (let [query  (make-query "Gadget")
                        schema (get-test-schema)
                        transform-payload {:name   "Original Transform"
                                           :source {:type  :query
                                                    :query query}
                                           :target {:type   "table"
                                                    :schema schema
                                                    :name   table-name}}
                        created (mt/user-http-request user :post 200 "transform" transform-payload)
                        response (mt/user-http-request user :put 200
                                                       (format "transform/%d" (:id created))
                                                       (assoc transform-payload :name "Updated Transform"))]
                    (is (= "Updated Transform" (:name response)))))))))))))

(deftest run-transform-feature-flag-test
  (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
    (mt/with-premium-features #{:advanced-permissions}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (testing "Running a query transform works when not hosted"
          (mt/dataset transforms-dataset/transforms-test
            (with-transforms-api-users! [user]
              (with-transform-db-perms!
                (with-transform-cleanup! [table-name "test_run"]
                  (let [query  (make-query "Gadget")
                        schema (get-test-schema)
                        transform-payload {:name   "Test Run Transform"
                                           :source {:type  :query
                                                    :query query}
                                           :target {:type   "table"
                                                    :schema schema
                                                    :name   table-name}}
                        created (mt/user-http-request user :post 200 "transform" transform-payload)
                        response (mt/user-http-request user :post 202
                                                       (format "transform/%d/run" (:id created)))]
                    (is (= "Transform run started" (:message response)))))))))))))

(deftest transforms-disabled-blocks-api-operations-test
  (doseq [[features label] [[#{:transforms-basic :hosting} "hosted with transforms features"]
                            [#{} "self-hosted"]]]
    (testing label
      (mt/with-temporary-raw-setting-values [transforms-enabled "false"]
        (mt/with-premium-features features
          (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
            (mt/dataset transforms-dataset/transforms-test
              (testing "POST /api/transform returns 402"
                (let [table-name (str "disabled_transform_" (u/generate-nano-id))
                      response   (mt/user-http-request :crowberto :post 402 "transform"
                                                       {:name   "Disabled Transform"
                                                        :source {:type  :query
                                                                 :query (make-query "Gadget")}
                                                        :target {:type   "table"
                                                                 :schema (get-test-schema)
                                                                 :name   table-name}})]
                  (is (= "Premium features required for this transform type are not enabled."
                         response))))
              (testing "GET /api/transform returns 403"
                (mt/user-http-request :crowberto :get 403 "transform"))
              (testing "POST /api/transform/:id/run returns 403"
                (mt/with-temp [:model/Transform {transform-id :id} {}]
                  (mt/user-http-request :crowberto :post 403
                                        (format "transform/%d/run" transform-id)))))))))))

(mt/when-ee-evailable
 (deftest run-transform-permission-test
   (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
     (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
       (testing "POST /transform/:id/run requires only read permission, not write"
         (mt/dataset transforms-dataset/transforms-test
           (mt/with-data-analyst-role! (mt/user->id :lucky)
             (with-transform-cleanup! [table-name "test_read_run"]
               (mt/with-temp [:model/Transform transform {:name   "Test Read Run Transform"
                                                          :source {:type  :query
                                                                   :query (make-query "Gadget")}
                                                          :target {:type   "table"
                                                                   :schema (get-test-schema)
                                                                   :name   table-name}}]
                 (testing "modifying the transform is forbidden (no write permission)"
                   (mt/user-http-request :lucky :put 403 (format "transform/%d" (:id transform))
                                         {:name "Renamed"}))
                 (testing "running the transform succeeds (only read permission required)"
                   (is (= "Transform run started"
                          (:message (mt/user-http-request :lucky :post 202
                                                          (format "transform/%d/run" (:id transform))))))))))))))))

(deftest list-transforms-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (with-transforms-api-users! [user]
        (testing "Can list without query parameters"
          (with-transform-db-perms!
            (mt/user-http-request user :get 200 "transform")))
        (testing "Can list with query parameters"
          (mt/dataset transforms-dataset/transforms-test
            (with-transform-db-perms!
              (with-transform-cleanup! [table-name "gadget_products"]
                (let [body         {:name        "Gadget Products"
                                    :description "Desc"
                                    :source      {:type  :query
                                                  :query (make-query "Gadget")}
                                    :target      {:type   "table"
                                                  :schema (get-test-schema)
                                                  :name   table-name}}
                      _            (mt/user-http-request user :post 200 "transform" body)
                      list-resp    (mt/user-http-request user :get 200 "transform")
                      user-id (mt/user->id user)]
                  (is (seq list-resp))
                  (testing "List response hydrates creator"
                    (is (every? #(map? (:creator %)) list-resp))
                    (is (some #(= user-id (get-in % [:creator :id])) list-resp)))
                  (testing "List response includes source_readable field"
                    (is (every? #(contains? % :source_readable) list-resp))
                    (is (some #(true? (:source_readable %)) list-resp)
                        "At least one transform should have readable sources")))))))))))

(deftest list-transforms-with-inactive-source-table-test
  (mt/with-premium-features #{:transforms-basic :hosting}
    (testing "a transform reading an inactive table does not break listing or fetching transforms"
      (mt/with-temp [:model/Transform {id :id} {:source {:type  :query
                                                         :query (lib/query (mt/metadata-provider)
                                                                           (lib.metadata/table (mt/metadata-provider)
                                                                                               (mt/id :venues)))}}]
        (mt/with-temp-vals-in-db :model/Table (mt/id :venues) {:active false}
          (is (some #(= id (:id %)) (mt/user-http-request :crowberto :get 200 "transform")))
          (is (= id (:id (mt/user-http-request :crowberto :get 200 (format "transform/%d" id))))))))))

(deftest filter-transforms-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "should be able to filter transforms"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (with-transforms-api-users! [user]
          (mt/with-temp [:model/Transform               {t1-id :id} {}
                         :model/Transform               {t2-id :id} {}
                         :model/TransformTag            {tag1-id :id} {:name "tag1"}
                         :model/TransformTag            {tag2-id :id} {:name "tag2"}
                         :model/TransformTransformTag _ {:transform_id t1-id :tag_id tag1-id :position 1}
                         :model/TransformTransformTag _ {:transform_id t2-id :tag_id tag2-id :position 1}
                         :model/TransformRun _          {:transform_id t1-id :status "started" :run_method "manual"
                                                         :start_time (parse-instant "2025-08-26T10:12:11")
                                                         :end_time nil
                                                         :is_active true}]
            (testing "no filters"
              (is (=? [{:id t1-id} {:id t2-id}]
                      (mt/user-http-request user :get 200 "transform"))))
            (testing "last_run_start_time filter"
              (is (=? [{:id t1-id}]
                      (mt/user-http-request user :get 200 "transform" :last-run-start-time "2025-08-26T10:12:11"))))
            (testing "last_run_statuses filter"
              (is (=? [{:id t1-id}]
                      (mt/user-http-request user :get 200 "transform" :last-run-statuses ["started" "succeeded"]))))
            (testing "tag_ids filter"
              (is (=? [{:id t1-id}]
                      (mt/user-http-request user :get 200 "transform" :tag-ids [tag1-id])))
              (is (=? [{:id t2-id}]
                      (mt/user-http-request user :get 200 "transform" :tag-ids [tag2-id]))))))))))

(deftest get-transforms-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (with-transforms-api-users! [user]
          (with-transform-db-perms!
            (with-transform-cleanup! [table-name "gadget_products"]
              (let [body         {:name        "Gadget Products"
                                  :description "Desc"
                                  :source      {:type  "query"
                                                :query (make-query "Gadget")}
                                  :target      {:type   "table"
                                                :schema (get-test-schema)
                                                :name   table-name}}
                    resp         (mt/user-http-request user :post 200 "transform" body)
                    get-resp     (mt/user-http-request user :get 200 (format "transform/%s" (:id resp)))
                    user-id (mt/user->id user)]
                (is (=? (m/dissoc-in body [:source :query :lib/metadata])
                        (update-in get-resp [:source :query] lib/normalize)))
                (testing "GET response hydrates creator"
                  (is (map? (:creator get-resp)))
                  (is (= user-id (get-in get-resp [:creator :id]))))))))))))

(deftest requestable-indexes-field-test
  ;; withholding `:transforms-basic`/`:hosting` keeps this on the off-cloud path: query transforms need no token
  ;; there, just the `transforms-enabled` setting. `:advanced-permissions` is what entitles the data analyst; the
  ;; superuser reaches the endpoint without it.
  (mt/with-premium-features #{:advanced-permissions}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (testing "GET /transform/:id surfaces the target driver's requestable index methods"
        (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
          (mt/dataset transforms-dataset/transforms-test
            (with-transforms-api-users! [user]
              (with-transform-db-perms!
                (with-transform-cleanup! [table-name "reqidx_products"]
                  (let [body     {:name   "Reqidx Products"
                                  :source {:type :query :query (make-query "Gadget")}
                                  :target {:type "table" :schema (get-test-schema) :name table-name}}
                        created  (mt/user-http-request user :post 200 "transform" body)
                        get-resp (mt/user-http-request user :get 200 (format "transform/%s" (:id created)))
                        kinds    (set (keys (driver/supported-index-methods driver/*driver* (lib.metadata/database (mt/metadata-provider)))))]
                    (testing "the key is always present"
                      (is (contains? get-resp :requestable_indexes)))
                    (if (seq kinds)
                      (testing "each advertised kind appears with a lifecycle and non-empty fields"
                        (is (= kinds (set (keys (:requestable_indexes get-resp)))))
                        (doseq [[_kind v] (:requestable_indexes get-resp)]
                          (is (contains? #{"standalone" "inline"} (:lifecycle v)))
                          (is (seq (:fields v)))))
                      (testing "drivers with no index support report nil"
                        (is (nil? (:requestable_indexes get-resp)))))))))))))))

(mt/when-ee-evailable
 (deftest source-readable-field-test
   (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
     (testing "Transforms API includes source_readable field"
       (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
         (mt/dataset transforms-dataset/transforms-test
           (with-transform-cleanup! [table-name "test_readable"]
             (let [body {:name        "Test Transform"
                         :description "Test"
                         :source      {:type  :query
                                       :query (make-query "Gadget")}
                         :target      {:type   "table"
                                       :schema (get-test-schema)
                                       :name   table-name}}]
               (testing "Users with transforms permission can see source_readable field"
                 (mt/with-data-analyst-role! (mt/user->id :lucky)
                   (with-transform-db-perms!
                     (let [created (mt/user-http-request :lucky :post 200 "transform" body)]
                       (testing "in POST /transform response"
                         (is (contains? created :source_readable))
                         (is (boolean? (:source_readable created))))
                       (testing "in GET /transform response"
                         (let [list-resp (mt/user-http-request :lucky :get 200 "transform")]
                           (is (every? #(contains? % :source_readable) list-resp))
                           (is (every? #(boolean? (:source_readable %)) list-resp))))
                       (testing "in GET /transform/:id response"
                         (let [get-resp (mt/user-http-request :lucky :get 200 (format "transform/%s" (:id created)))]
                           (is (contains? get-resp :source_readable))
                           (is (boolean? (:source_readable get-resp)))))
                       (testing "source_readable is true when user has database read permission"
                         (let [get-resp (mt/user-http-request :lucky :get 200 (format "transform/%s" (:id created)))]
                           (is (true? (:source_readable get-resp))
                               "User with transforms permission should be able to read the source database")))))))))))))))

(defn- ->transform [transform-name query]
  {:source {:type :query,
            :query query}
   :name transform-name
   :target {:schema "public"
            :name "orders_2"
            :type "table"}})

(deftest get-transform-dependencies-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (with-transforms-api-users! [user]
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/with-temp [:model/Table {table :id} {:schema "public", :name "orders_2"}
                       :model/Field _           {:table_id table, :name "foo"}
                       :model/Transform parent  (-> (->transform "transform1" (table-query (mt/id :orders)))
                                                    (assoc :target_table_id table))
                       :model/Transform child   (-> (->transform "transform2" (table-query table))
                                                    (assoc-in [:target :name] "orders_3"))]
          (let [deps-resp (mt/user-http-request user :get 200 (format "transform/%s/dependencies" (:id child)))]
            (is (=? [{:name      "transform1"
                      :source    {:type "query"
                                  :query (mt/obj->json->obj (table-query (mt/id :orders)))}
                      :id        (:id parent)
                      :entity_id (:entity_id parent)
                      :target    {:schema "public", :name "orders_2", :type "table"}}]
                    deps-resp))
            (testing "Dependencies response hydrates creator"
              (is (every? #(map? (:creator %)) deps-resp)))
            (testing "Dependencies response includes can_run"
              (is (every? #(true? (:can_run %)) deps-resp))
              (is (not-any? #(contains? % :can_execute) deps-resp)))))))))

(deftest put-transforms-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (with-transform-db-perms!
          (with-transforms-api-users! [user]
            (with-transform-cleanup! [table-name "gadget_products"]
              (let [query2       (make-query "None")
                    resp         (mt/user-http-request user :post 200 "transform"
                                                       {:name   "Gadget Products"
                                                        :source {:type  :query
                                                                 :query (make-query "Gadget")}
                                                        :target {:type   "table"
                                                                 :schema (get-test-schema)
                                                                 :name   table-name}})
                    transform    {:name        "Gadget Products 2"
                                  :description "Desc"
                                  :source      {:type  "query"
                                                :query query2}
                                  :target      {:type   "table"
                                                :schema (get-test-schema)
                                                :name   table-name}}
                    put-resp     (mt/user-http-request user :put 200 (format "transform/%s" (:id resp))
                                                       transform)
                    user-id (mt/user->id user)]
                (is (=? (m/dissoc-in transform [:source :query :lib/metadata])
                        (update-in put-resp [:source :query] lib/normalize)))
                (testing "PUT response hydrates creator"
                  (is (map? (:creator put-resp)))
                  (is (= user-id (get-in put-resp [:creator :id]))))
                (testing "PUT response includes can_run"
                  (is (true? (:can_run put-resp)))
                  (is (not (contains? put-resp :can_execute))))))))))))

(deftest change-target-table-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (with-transform-db-perms!
          (with-transforms-api-users! [user]
            (with-transform-cleanup! [table1-name "dookey_products"
                                      table2-name "doohickey_products"]
              (let [query2   (make-query "Doohickey")
                    original {:name   "Gadget Products"
                              :source {:type  :query
                                       :query (make-query "Gadget")}
                              :target {:type   "table"
                                       :schema (get-test-schema)
                                       :name   table1-name}}
                    resp     (mt/user-http-request user :post 200 "transform"
                                                   original)
                    updated  {:name        "Doohickey Products"
                              :description "Desc"
                              :source      {:type  "query"
                                            :query query2}
                              :target      {:type   "table"
                                            :schema (get-test-schema)
                                            :name   table2-name}}]
                (is (=? (-> updated
                            (m/dissoc-in [:source :query :lib/metadata]))
                        (-> (mt/user-http-request user :put 200 (format "transform/%s" (:id resp)) updated)
                            (update-in [:source :query] lib/normalize))))
                (is (false? (transforms-base.u/target-table-exists? original)))))))))))

(deftest delete-transforms-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (with-transform-db-perms!
          (with-transforms-api-users! [user]
            (with-transform-cleanup! [table-name "gadget_products"]
              (let [resp (mt/user-http-request user :post 200 "transform"
                                               {:name   "Gadget Products"
                                                :source {:type  :query
                                                         :query (make-query "Gadget")}
                                                :target {:type   "table"
                                                         :schema (get-test-schema)
                                                         :name   table-name}})]
                (mt/user-http-request user :delete 204 (format "transform/%s" (:id resp)))
                (mt/user-http-request user :get 404 (format "transform/%s" (:id resp)))))))))))

(deftest delete-table-transforms-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (with-transform-db-perms!
          (with-transforms-api-users! [user]
            (with-transform-cleanup! [table-name "gadget_products"]
              (let [resp (mt/user-http-request user :post 200 "transform"
                                               {:name   "Gadget Products"
                                                :source {:type  :query
                                                         :query (make-query "Gadget")}
                                                :target {:type   "table"
                                                         :schema (get-test-schema)
                                                         :name   table-name}})]
                (mt/user-http-request user :delete 204 (format "transform/%s/table" (:id resp)))))))))))

(defn- test-run!
  "Run the transform as `user` and block until its target table exists."
  [user transform-id]
  (with-transform-db-perms!
    (let [resp      (mt/user-http-request user :post 202 (format "transform/%s/run" transform-id))
          timeout-s transform-run-timeout-seconds
          deadline  (seconds-from-now-ns timeout-s)]
      (is (=? {:message "Transform run started"}
              resp))
      (loop []
        (when (> (System/nanoTime) deadline)
          (throw (ex-info (str "Transform run timed out after " timeout-s " seconds") {})))
        (let [resp   (mt/user-http-request user :get 200 (format "transform/%s" transform-id))
              status (some-> resp :last_run :status keyword)]
          (when-not (contains? #{:started :succeeded} status)
            (throw (ex-info (str "Transform run failed with status " status) {:resp resp})))
          (when-not (some? (:table resp))
            (Thread/sleep 100)
            (recur)))))))

(defn- check-query-results
  "Verifies that a transform successfully created a table with expected data.

   Uses a simple count-based approach that works reliably across all drivers
   without depending on field metadata being synced.

   Args:
     table-name - Name of the table created by the transform
     ids - Vector of expected product IDs (for count validation)
     category - The category filter used (e.g., \"Gadget\" or \"Doohickey\")"
  [table-name ids category]
  ;; Use the metadata provider to find the table
  (let [mp    (mt/metadata-provider)
        ;; Find the table by name
        table (m/find-first (comp #{table-name} :name)
                            (lib.metadata/tables mp))]
    (when-not table
      (throw (ex-info (str "Table not found in metadata: " table-name)
                      {:table-name table-name})))
    ;; Build a query for the table
    (let [base-query      (lib/query mp table)
          ;; Find the category column
          category-column (m/find-first
                           (comp #{"category"} u/lower-case-en :name)
                           (lib/visible-columns base-query))
          ;; Filter by category and count rows
          filtered-query  (if category-column
                            (lib/filter base-query (lib/= category-column category))
                            base-query)
          count-query     (lib/aggregate filtered-query (lib/count))
          result          (qp/process-query count-query)
          actual-count   (-> (mt/formatted-rows [int] result) first first)]
      ;; Verify we got the expected number of rows
      (is (= (count ids) actual-count)
          (str "Expected " (count ids) " rows with category " category
               " in table " table-name ", but got " actual-count)))))

(deftest execute-transform-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "transform execution with :transforms/table target"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transform-db-perms!
            (with-transforms-api-users! [user]
              (let [schema (t2/select-one-fn :schema :model/Table :id (mt/id :transforms_products))]
                (with-transform-cleanup! [{table1-name :name :as target1} {:type   "table"
                                                                           :schema schema
                                                                           :name   "gadget_products"}
                                          {table2-name :name :as target2} {:type   "table"
                                                                           :schema schema
                                                                           :name   "doohickey_products"}]
                  (let [query2             (make-query "Doohickey")
                        original           {:name   "Gadget Products"
                                            :source {:type  :query
                                                     :query (make-query "Gadget")}
                                            :target target1}
                        {transform-id :id} (mt/user-http-request user :post 200 "transform"
                                                                 original)
                        _                  (do (test-run! user transform-id)
                                               (wait-for-table table1-name 30000))
                        _                  (is (true? (transforms-base.u/target-table-exists? original)))
                        _                  (check-query-results table1-name [5 11 16] "Gadget")
                        updated            {:name        "Doohickey Products"
                                            :description "Desc"
                                            :source      {:type  "query"
                                                          :query query2}
                                            :target      target2}]
                    (is (=? (-> updated
                                (m/dissoc-in [:source :query :lib/metadata]))
                            (->
                             (mt/user-http-request user :put 200 (format "transform/%s" transform-id) updated)
                             (update-in [:source :query] lib/normalize))))
                    (test-run! user transform-id)
                    (wait-for-table table2-name 30000)
                    (is (true? (transforms-base.u/target-table-exists? original)))
                    (is (true? (transforms-base.u/target-table-exists? updated)))
                    (check-query-results table2-name [2 3 4 13] "Doohickey")))))))))))

(deftest get-runs-filter-by-single-transform-id-test
  (mt/with-premium-features #{:advanced-permissions}
    (testing "GET /api/transform/run - filter by single transform ID"
      (with-transforms-api-users! [user]
        (mt/with-temp [:model/Transform transform1 {}
                       :model/Transform transform2 {}
                       :model/TransformRun run1 {:transform_id (:id transform1)}
                       :model/TransformRun run2 {:transform_id (:id transform2)}]
          (testing "Filter by transform1 ID only returns transform1 runs"
            (let [response (mt/user-http-request user :get 200 "transform/run"
                                                 :transform-ids [(:id transform1)])]
              (assert-run-count response 1)
              (assert-transform-ids response #{(:id transform1)})
              (is (= (:id run1) (-> response :data first :id)))))
          (testing "Filter by transform2 ID only returns transform2 runs"
            (let [response (mt/user-http-request user :get 200 "transform/run"
                                                 :transform-ids [(:id transform2)])]
              (assert-run-count response 1)
              (assert-transform-ids response #{(:id transform2)})
              (is (= (:id run2) (-> response :data first :id))))))))))

(deftest get-runs-filter-by-multiple-transform-ids-test
  (mt/with-premium-features #{}
    (testing "GET /api/transform/run - filter by multiple transform IDs"
      (mt/with-temp [:model/Transform transform1 {}
                     :model/Transform transform2 {}
                     :model/Transform transform3 {}
                     :model/TransformRun _run1 {:transform_id (:id transform1)}
                     :model/TransformRun _run2 {:transform_id (:id transform2)}
                     :model/TransformRun _run3 {:transform_id (:id transform3)}]
        (testing "Filter by transform1 and transform2 IDs returns only those runs"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :transform-ids [(:id transform1) (:id transform2)])]
            (assert-run-count response 2)
            (assert-transform-ids response #{(:id transform1) (:id transform2)})))))))

(deftest get-runs-filter-by-single-status-test
  (mt/with-premium-features #{}
    (testing "GET /api/transform/run - filter by single status"
      (mt/with-temp [:model/Transform transform {}
                     :model/TransformRun _run1 {:transform_id (:id transform) :status "succeeded"}
                     :model/TransformRun _run2 {:transform_id (:id transform) :status "failed"}
                     :model/TransformRun _run3 {:transform_id (:id transform) :status "failed"}]
        (testing "Filter by 'failed' status returns only failed runs"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :statuses ["failed"])]
            (is (>= (count (:data response)) 2))
            (is (every? #(= "failed" (:status %))
                        (filter #(= (:id transform) (:transform_id %)) (:data response))))))
        (testing "Filter by 'succeeded' status returns only succeeded runs"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :statuses ["succeeded"])]
            (is (>= (count (:data response)) 1))
            (is (some #(and (= "succeeded" (:status %))
                            (= (:id transform) (:transform_id %)))
                      (:data response)))))))))

(defn- transform-runs
  [our-pred & filters]
  (let [response (apply mt/user-http-request :crowberto :get 200 "transform/run" filters)]
    (filter our-pred (:data response))))

(defn- with-clean-transform-runs-fn [f]
  (let [existing (t2/select :model/TransformRun)]
    (try
      (t2/delete! :model/TransformRun)
      (f)
      (finally
        (t2/delete! :model/TransformRun)
        (when (seq existing)
          (t2/insert! :model/TransformRun existing))))))

(defmacro with-clean-transform-runs [& body]
  `(with-clean-transform-runs-fn (fn [] ~@body)))

(deftest get-runs-filter-by-multiple-statuses-test
  (mt/with-premium-features #{}
    (testing "GET /api/transform/run - filter by multiple statuses"
      (with-clean-transform-runs
        (mt/with-temp [:model/Transform {t0-id :id} {}
                       :model/Transform {t1-id :id} {}
                       :model/TransformRun {r0-id  :id} {:transform_id t0-id :status "timeout" :run_method "cron"
                                                         :start_time (parse-instant "2025-08-25T10:12:11")
                                                         :end_time (parse-instant "2025-08-26T10:52:17")}
                       :model/TransformRun {r1-id  :id} {:transform_id t0-id :status "succeeded" :run_method "manual"
                                                         :start_time (parse-instant "2025-08-26T10:12:11")
                                                         :end_time (parse-instant "2025-08-27T10:52:17")}
                       :model/TransformRun {r2-id :id} {:transform_id t1-id :status "succeeded" :run_method "cron"
                                                        :start_time (parse-instant "2025-08-22T10:12:11")
                                                        :end_time (parse-instant "2025-08-22T10:12:17")}
                       :model/TransformRun {r3-id :id} {:transform_id t1-id :status "succeeded" :run_method "manual"
                                                        :start_time (parse-instant "2025-08-22T23:57:34")
                                                        :end_time (parse-instant "2025-08-23T00:17:41")}
                       :model/TransformRun {_r4-id :id} {:transform_id t1-id :status "failed" :run_method "cron"
                                                         :start_time (parse-instant "2025-08-25T15:22:18")
                                                         :end_time (parse-instant "2025-08-25T19:12:17")}
                       :model/TransformRun {_r5-id :id} {:transform_id t1-id :status "timeout" :run_method "manual"
                                                         :start_time (parse-instant "2025-08-25T20:29:58")
                                                         :end_time (parse-instant "2025-08-25T22:12:17")}
                       :model/TransformRun {_r6-id :id} {:transform_id t1-id :status "started" :run_method "cron"
                                                         :start_time (parse-instant "2025-08-25T23:56:04")
                                                         :end_time nil :is_active true}]
          (let [our-run-pred (comp #{t0-id t1-id} :transform_id)
                t0-runs [{:id r1-id
                          :start_time (utc-timestamp "2025-08-26T10:12:11")
                          :end_time (utc-timestamp "2025-08-27T10:52:17")
                          :run_method "manual"
                          :status "succeeded"
                          :transform {:id t0-id}
                          :transform_id t0-id}
                         {:id r0-id
                          :start_time (utc-timestamp "2025-08-25T10:12:11")
                          :end_time (utc-timestamp "2025-08-26T10:52:17")
                          :run_method "cron"
                          :status "timeout"
                          :transform {:id t0-id}
                          :transform_id t0-id}]]
            (testing "Filter by 'succeeded' and 'failed' returns both types"
              (let [statuses #{"succeeded" "failed" "started"}
                    our-runs (transform-runs our-run-pred :statuses (vec statuses))]
                (is (= 5 (count our-runs)))
                (is (every? #(contains? statuses (:status %)) our-runs))))
            (testing "Filter by 'start_time'"
              (is (=? [{:id r1-id
                        :start_time (utc-timestamp "2025-08-26T10:12:11")
                        :end_time (utc-timestamp "2025-08-27T10:52:17")
                        :run_method "manual"
                        :status "succeeded"
                        :transform {:id t0-id}
                        :transform_id t0-id}]
                      (transform-runs our-run-pred :start-time "2025-08-26~")))
              (let [our-runs (transform-runs our-run-pred :start-time "~2025-08-25")]
                (is (= 6 (count our-runs))))
              (let [our-runs (transform-runs our-run-pred :start-time "2025-08-22~2025-08-23")]
                (is (=? [{:transform {:id t1-id}
                          :run_method "manual"
                          :is_active nil
                          :start_time (utc-timestamp "2025-08-22T23:57:34")
                          :end_time (utc-timestamp "2025-08-23T00:17:41")
                          :transform_id t1-id
                          :status "succeeded"
                          :id r3-id}
                         {:transform {:id t1-id}
                          :run_method "cron"
                          :is_active nil
                          :start_time (utc-timestamp "2025-08-22T10:12:11")
                          :end_time (utc-timestamp "2025-08-22T10:12:17")
                          :transform_id t1-id
                          :status "succeeded"
                          :id r2-id}]
                        our-runs))))
            (testing "Filter by 'end_time'"
              (is (=? t0-runs
                      (transform-runs our-run-pred :end-time "2025-08-26~")))
              (is (empty? (transform-runs our-run-pred :end-time "~2025-08-21"))))
            (testing "Filter by 'run_methods'"
              (let [our-runs (transform-runs our-run-pred :run-methods ["manual"])]
                (is (= 3 (count our-runs)))
                (is (every? (comp #{"manual"} :run_method) our-runs)))
              (let [our-runs (transform-runs our-run-pred :run-methods ["cron"])]
                (is (= 4 (count our-runs)))
                (is (every? (comp #{"cron"} :run_method) our-runs)))
              (let [our-runs (transform-runs our-run-pred :run-methods ["cron" "manual"])]
                (is (= 7 (count our-runs)))))
            (testing "Filter by a combination"
              (is (=? [{:id r3-id
                        :status "succeeded"
                        :run_method "manual"
                        :start_time (utc-timestamp "2025-08-22T23:57:34")
                        :end_time (utc-timestamp "2025-08-23T00:17:41")
                        :transform {:id t1-id}
                        :transform_id t1-id}]
                      (transform-runs our-run-pred :run-methods ["manual"] :start-time "~2025-08-25" :end-time "~2025-08-23"))))))))))

(deftest get-runs-filter-by-single-tag-test
  (mt/with-premium-features #{}
    (testing "GET /api/transform/run - filter by single tag"
      (mt/with-temp [:model/Transform transform1 {}
                     :model/Transform transform2 {}
                     :model/Transform transform3 {}
                     :model/TransformTag tag1 {}
                     :model/TransformTag _tag2 {}
                     :model/TransformTag _tag3 {}
                     :model/TransformTransformTag _ {:transform_id (:id transform1) :tag_id (:id tag1) :position 0}
                     :model/TransformTransformTag _ {:transform_id (:id transform2) :tag_id (:id tag1) :position 0}
                     :model/TransformRun _run1 {:transform_id (:id transform1)}
                     :model/TransformRun _run2 {:transform_id (:id transform2)}
                     :model/TransformRun _run3 {:transform_id (:id transform3)}]
        (testing "Filter by tag1 returns only tagged transforms' runs"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :transform-tag-ids [(:id tag1)])]
            (assert-run-count response 2)
            (assert-transform-ids response #{(:id transform1) (:id transform2)})
            (is (not (contains? (set (map :transform_id (:data response)))
                                (:id transform3))))))))))

(deftest get-runs-filter-by-multiple-tags-test
  (mt/with-premium-features #{}
    (testing "GET /api/transform/run - filter by multiple tags (union)"
      (mt/with-temp [:model/Transform transform1 {:name   "Transform with tag1"
                                                  :source {:type  :query
                                                           :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                                                  :target {:type "table"
                                                           :name (str "test_table_1_" (u/generate-nano-id))}}
                     :model/Transform transform2 {:name   "Transform with both tags"
                                                  :source {:type  :query
                                                           :query (lib/native-query (mt/metadata-provider) "SELECT 2")}
                                                  :target {:type "table"
                                                           :name (str "test_table_2_" (u/generate-nano-id))}}
                     :model/Transform transform3 {:name   "Transform with tag2"
                                                  :source {:type  :query
                                                           :query (lib/native-query (mt/metadata-provider) "SELECT 3")}
                                                  :target {:type "table"
                                                           :name (str "test_table_3_" (u/generate-nano-id))}}
                     :model/Transform transform4 {:name   "Untagged Transform"
                                                  :source {:type  :query
                                                           :query (lib/native-query (mt/metadata-provider) "SELECT 4")}
                                                  :target {:type "table"
                                                           :name (str "test_table_4_" (u/generate-nano-id))}}
                     :model/TransformTag tag1 {}
                     :model/TransformTag tag2 {}
                     :model/TransformTransformTag _ {:transform_id (:id transform1) :tag_id (:id tag1) :position 0}
                     :model/TransformTransformTag _ {:transform_id (:id transform2) :tag_id (:id tag1) :position 0}
                     :model/TransformTransformTag _ {:transform_id (:id transform2) :tag_id (:id tag2) :position 1}
                     :model/TransformTransformTag _ {:transform_id (:id transform3) :tag_id (:id tag2) :position 0}
                     :model/TransformRun _run1 {:transform_id (:id transform1)}
                     :model/TransformRun _run2 {:transform_id (:id transform2)}
                     :model/TransformRun _run3 {:transform_id (:id transform3)}
                     :model/TransformRun _run4 {:transform_id (:id transform4)}]
        ;; Associate tags with transforms
        (testing "Filter by tag1 and tag2 returns union (transforms with either tag)"
          (let [response               (mt/user-http-request :crowberto :get 200 "transform/run"
                                                             :transform-tag-ids [(:id tag1) (:id tag2)])
                returned-transform-ids (set (map :transform_id (:data response)))]
            (assert-run-count response 3)
            (assert-transform-ids response #{(:id transform1) (:id transform2) (:id transform3)})
            (is (not (contains? returned-transform-ids (:id transform4))))))))))

(deftest get-runs-combine-transform-id-and-status-test
  (mt/with-premium-features #{}
    (testing "GET /api/transform/run - combine transform ID and status filters"
      (mt/with-temp [:model/Transform transform1 {:name   "Transform 1"
                                                  :source {:type  :query
                                                           :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                                                  :target {:type "table"
                                                           :name (str "test_table_1_" (u/generate-nano-id))}}
                     :model/Transform transform2 {:name   "Transform 2"
                                                  :source {:type  :query
                                                           :query (lib/native-query (mt/metadata-provider) "SELECT 2")}
                                                  :target {:type "table"
                                                           :name (str "test_table_2_" (u/generate-nano-id))}}
                     :model/TransformRun _run1 {:transform_id (:id transform1) :status "succeeded"}
                     :model/TransformRun _run1 {:transform_id (:id transform1) :status "failed"}
                     :model/TransformRun _run1 {:transform_id (:id transform1) :status "failed"}
                     :model/TransformRun _run1 {:transform_id (:id transform2) :status "failed"}]
        ;; Create multiple runs with different statuses for transform1
        (testing "Filter by transform1 ID and failed status"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :transform-ids [(:id transform1)]
                                               :statuses ["failed"])]
            (assert-run-count response 2)
            (is (every? #(and (= (:id transform1) (:transform_id %))
                              (= "failed" (:status %)))
                        (:data response)))))))))

(deftest get-runs-combine-tag-and-status-test
  (mt/with-premium-features #{}
    (testing "GET /api/transform/run - combine tag and status filters"
      (mt/with-temp [:model/Transform transform1 {}
                     :model/Transform transform2 {}
                     :model/Transform transform3 {}
                     :model/TransformTag tag1 {}
                     :model/TransformTransformTag _ {:transform_id (:id transform1) :tag_id (:id tag1) :position 0}
                     :model/TransformTransformTag _ {:transform_id (:id transform2) :tag_id (:id tag1) :position 0}
                     :model/TransformRun _run1 {:transform_id (:id transform1) :status "succeeded"}
                     :model/TransformRun _run1 {:transform_id (:id transform2) :status "failed"}
                     :model/TransformRun _run1 {:transform_id (:id transform3) :status "failed"}
                     :model/TransformRun _run1 {:transform_id (:id transform2) :status "succeeded"}]
        ;; Associate tag1 with transform1 and transform2
        (testing "Filter by tag1 and failed status returns only failed runs of tagged transforms"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :transform-tag-ids [(:id tag1)]
                                               :statuses ["failed"])]
            (assert-run-count response 1)
            (is (= (:id transform2) (-> response :data first :transform_id)))
            (is (= "failed" (-> response :data first :status)))))))))

(deftest get-runs-intersect-transform-id-and-tag-test
  (mt/with-premium-features #{}
    (testing "GET /api/transform/run - intersection of transform IDs and tags"
      (mt/with-temp [:model/Transform transform1 {}
                     :model/Transform transform2 {}
                     :model/TransformTag tag1 {}
                     :model/TransformTag tag2 {}
                     :model/TransformTransformTag _ {:transform_id (:id transform1) :tag_id (:id tag1) :position 0}
                     :model/TransformTransformTag _ {:transform_id (:id transform2) :tag_id (:id tag2) :position 0}
                     :model/TransformRun _run1 {:transform_id (:id transform1)}
                     :model/TransformRun _run1 {:transform_id (:id transform2)}]
        (testing "Filter by transform1 ID and tag1 returns transform1 (has both)"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :transform-ids [(:id transform1)]
                                               :transform-tag-ids [(:id tag1)])]
            (assert-run-count response 1)
            (assert-transform-ids response #{(:id transform1)})))
        (testing "Filter by transform1 ID and tag2 returns empty (transform1 doesn't have tag2)"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :transform-ids [(:id transform1)]
                                               :transform-tag-ids [(:id tag2)])]
            (assert-run-count response 0)))
        (testing "Filter by both transform IDs and tag1 returns only transform1"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :transform-ids [(:id transform1) (:id transform2)]
                                               :transform-tag-ids [(:id tag1)])]
            (assert-run-count response 1)
            (assert-transform-ids response #{(:id transform1)})))))))

(deftest transform-revisions-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (with-transform-cleanup! [table-name "transform_revisions_test"]
          (let [test-transform-revisions (fn [action url req exp-revisions]
                                           (let [response (mt/user-http-request :crowberto action 200 url req)
                                                 transform-id (:id response)
                                                 ;; Read the updated transform from the DB for accurate comparison
                                                 transform (-> (t2/select-one :model/Transform :id transform-id)
                                                               (t2/hydrate :transform_tag_ids))]
                                             (is (= exp-revisions (t2/count :model/Revision :model "Transform"
                                                                            :model_id transform-id)))
                                             (let [revision (t2/select-one :model/Revision :model "Transform" :model_id transform-id
                                                                           {:order-by [[:id :desc]]})
                                                   rev-transform (:object revision)
                                                   removed #{:id :entity_id :created_at :updated_at}]
                                               (is (every? #(not (contains? rev-transform %)) removed))
                                               ;; Compare revision with DB transform (both have in-memory representation)
                                               (is (=? (dissoc rev-transform :source :owner) transform)))
                                             transform-id))
                gadget-req {:name   "Gadget Products"
                            :description "The gadget products"
                            :source {:type  :query
                                     :query (make-query "Gadget")}
                            :target {:type   "table"
                                     :schema (get-test-schema)
                                     :name   table-name}}
                transform-id (test-transform-revisions :post "transform" gadget-req 1)
                widget-req {:name   "Widget Products"
                            :description "The widget products"
                            :source {:type  :query
                                     :query (make-query "Widget")}
                            :tag_ids [4]
                            :target {:type   "table"
                                     :schema (get-test-schema)
                                     :name   table-name}}]
            (test-transform-revisions :put (str "transform/" transform-id) widget-req 2)))))))

(deftest permissions-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "Transform endpoints require transforms permission"
      (mt/with-temp [:model/Transform transform {}]
        (testing "Regular users without transform permission get 403"
          (mt/user-http-request :rasta :get 403 "transform")
          (mt/user-http-request :rasta :get 403 (str "transform/" (:id transform)))
          (mt/user-http-request :rasta :post 403 "transform"
                                {:name   "Test"
                                 :source {:type  :query
                                          :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                                 :target {:type "table" :name (mt/random-name)}})
          (mt/user-http-request :rasta :put 403 (str "transform/" (:id transform))
                                {:name "Updated"})
          (mt/user-http-request :rasta :delete 403 (str "transform/" (:id transform)))
          (mt/user-http-request :rasta :post 403 (format "transform/%d/run" (:id transform))))
        (mt/when-ee-evailable
         (testing "Data analysts can read transforms"
           (mt/with-data-analyst-role! (mt/user->id :lucky)
             (mt/user-http-request :lucky :get 200 "transform")
             (mt/user-http-request :lucky :get 200 (str "transform/" (:id transform))))))))))

;;; ------------------------------------------------------------
;;; User Attribution Tests
;;; ------------------------------------------------------------

(deftest manual-run-user-attribution-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "Manual runs are attributed to the triggering user, not the owner"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transform-cleanup! [table-name "user_attribution_test"]
            (let [rasta-id (mt/user->id :rasta)
                  crowberto-id (mt/user->id :crowberto)
                  ;; Create transform owned by rasta, but run by crowberto
                  transform (mt/user-http-request :crowberto :post 200 "transform"
                                                  {:name "Attribution Test"
                                                   :source {:type :query
                                                            :query (make-query "Gadget")}
                                                   :target {:type "table"
                                                            :schema (get-test-schema)
                                                            :name table-name}
                                                   :owner_user_id rasta-id})
                  transform-id (:id transform)]
              ;; Verify owner is rasta
              (is (= rasta-id (:owner_user_id transform))
                  "Owner should be rasta")
              ;; Run as crowberto (different from owner)
              (mt/user-http-request :crowberto :post 202
                                    (format "transform/%d/run" transform-id))
              ;; Wait for run to start and check attribution
              (let [run (u/poll {:thunk #(t2/select-one :model/TransformRun :transform_id transform-id)
                                 :done? some?
                                 :timeout-ms 5000})]
                (is (some? run) "Run should exist")
                (is (= crowberto-id (:user_id run))
                    "Run should be attributed to the triggering user (crowberto), not the owner (rasta)")))))))))

;;; ------------------------------------------------------------
;;; Collection Items Integration Tests
;;; ------------------------------------------------------------

(mt/when-ee-evailable
 (deftest collection-items-include-transforms-test
   (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
     (testing "GET /api/collection/:id/items"
       (testing "Includes transforms in collection items"
         (mt/with-data-analyst-role! (mt/user->id :lucky)
           (mt/with-temp [:model/Collection {collection-id :id} {:name "Transforms Collection"
                                                                 :namespace :transforms}
                          :model/Transform  {transform-id :id}
                          {:name "Test Transform"
                           :description "A test transform"
                           :collection_id collection-id}]
             ;; Test 1: Transform appears in unfiltered results
             (let [items (:data (mt/user-http-request :lucky :get 200
                                                      (format "collection/%d/items" collection-id)))]
               (is (= 1 (count items)))
               (is (= "transform" (:model (first items))))
               (is (= "Test Transform" (:name (first items)))))
             ;; Test 2: Transform appears when filtered by models=transform
             (let [items (:data (mt/user-http-request :lucky :get 200
                                                      (format "collection/%d/items" collection-id)
                                                      :models "transform"))]
               (is (= 1 (count items)))
               (is (= transform-id (:id (first items)))))
             ;; Test 3: Transform NOT returned when filtering for other models only
             (let [items (:data (mt/user-http-request :lucky :get 200
                                                      (format "collection/%d/items" collection-id)
                                                      :models "card"))]
               (is (empty? items)))
             ;; Test 4: Non-analysts users don't see transforms
             (perms/grant-collection-read-permissions! (perms/all-users-group) collection-id)
             (let [items (:data (mt/user-http-request :rasta :get 200
                                                      (format "collection/%d/items" collection-id)))]
               (is (empty? items)))
             ;; Test 5: Admins see transforms
             (let [items (:data (mt/user-http-request :crowberto :get 200
                                                      (format "collection/%d/items" collection-id)))]
               (is (= 1 (count items)))
               (is (= "transform" (:model (first items))))
               (is (= "Test Transform" (:name (first items))))))))))))

(deftest create-transform-with-tags-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "POST /api/transform with tag_ids"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transform-db-perms!
            (with-transforms-api-users! [user]
              (let [schema (get-test-schema)]
                (testing "Can create transform with tags"
                  ;; Create tags via API since we're testing transform creation with existing tags
                  (let [tag1 (mt/user-http-request user :post 200 "transform-tag"
                                                   {:name (str "test-tag-1-" (random-uuid))})
                        tag2 (mt/user-http-request user :post 200 "transform-tag"
                                                   {:name (str "test-tag-2-" (random-uuid))})]
                    (try
                      (let [transform-request (-> (merge (mt/with-temp-defaults :model/Transform)
                                                         {:tag_ids [(:id tag1) (:id tag2)]})
                                                  (assoc-in [:target :schema] schema))
                            transform-response (mt/user-http-request user :post 200 "transform"
                                                                     transform-request)]
                        (try
                          (is (= (:name transform-request) (:name transform-response)))
                          (is (= (:tag_ids transform-request) (sort (:tag_ids transform-response))))
                          (finally
                            (t2/delete! :model/Transform :id (:id transform-response)))))
                      (finally
                        (t2/delete! :model/TransformTag :id [:in [(:id tag1) (:id tag2)]])))))
                (testing "Can create transform without tags"
                  (let [transform-request (assoc-in (mt/with-temp-defaults :model/Transform)
                                                    [:target :schema] schema)
                        transform-response (mt/user-http-request user :post 200 "transform"
                                                                 transform-request)]
                    (try
                      (is (= (:name transform-request) (:name transform-response)))
                      (is (= [] (:tag_ids transform-response)))
                      (finally
                        (t2/delete! :model/Transform :id (:id transform-response))))))))))))))

(deftest update-transform-tags-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "PUT /api/transform/:id with tag_ids"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (with-transform-db-perms!
          (with-transforms-api-users! [user]
            (mt/with-temp [:model/Transform transform {:name "Test Transform"
                                                       :source {:type :query
                                                                :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                                                       :target {:type "table"
                                                                :name (mt/random-name)}}
                           :model/TransformTag tag1 {:name "update-tag-1"}
                           :model/TransformTag tag2 {:name "update-tag-2"}
                           :model/TransformTag tag3 {:name "update-tag-3"}]
              (testing "Can add tags to transform"
                (let [updated (mt/user-http-request user :put 200 (str "transform/" (:id transform))
                                                    {:tag_ids [(:id tag1) (:id tag2)]})]
                  (is (= [(:id tag1) (:id tag2)] (sort (:tag_ids updated))))))
              (testing "Can update tags on transform"
                (let [updated (mt/user-http-request user :put 200 (str "transform/" (:id transform))
                                                    {:tag_ids [(:id tag2) (:id tag3)]})]
                  (is (= [(:id tag2) (:id tag3)] (sort (:tag_ids updated))))))
              (testing "Can remove all tags from transform"
                (let [updated (mt/user-http-request user :put 200 (str "transform/" (:id transform))
                                                    {:tag_ids []})]
                  (is (= [] (:tag_ids updated))))))))))))

(deftest get-transform-with-tags-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "GET /api/transform/:id returns tag_ids"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (with-transform-db-perms!
          (with-transforms-api-users! [user]
            (mt/with-temp [:model/Transform transform {:name "Transform With Tags"
                                                       :source {:type :query
                                                                :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                                                       :target {:type "table"
                                                                :name "tagged_table"}}
                           :model/TransformTag tag1 {:name "get-tag-1"}
                           :model/TransformTag tag2 {:name "get-tag-2"}]
              ;; Add tags to transform
              (transform.model/update-transform! (:id transform) {:tag_ids [(:id tag1) (:id tag2)]})
              (testing "Single transform returns tag_ids"
                (let [fetched (mt/user-http-request user :get 200 (str "transform/" (:id transform)))]
                  (is (= [(:id tag1) (:id tag2)] (sort (:tag_ids fetched))))))
              (testing "Transform without tags returns empty array"
                (mt/with-temp [:model/Transform transform2 {:name "Transform Without Tags"
                                                            :source {:type :query
                                                                     :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                                                            :target {:type "table"
                                                                     :name "untagged_table"}}]
                  (let [fetched (mt/user-http-request user :get 200 (str "transform/" (:id transform2)))]
                    (is (= [] (:tag_ids fetched)))))))))))))

(deftest list-transforms-with-tags-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "GET /api/transform returns transforms with tag_ids"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (with-transforms-api-users! [user]
          (mt/with-temp [:model/Transform transform1 {:name "Transform 1"
                                                      :source {:type :query
                                                               :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                                                      :target {:type "table"
                                                               :name "list_table_1"}}
                         :model/Transform transform2 {:name "Transform 2"
                                                      :source {:type :query
                                                               :query (lib/native-query (mt/metadata-provider) "SELECT 2")}
                                                      :target {:type "table"
                                                               :name "list_table_2"}}
                         :model/TransformTag tag1 {:name "list-tag-1"}
                         :model/TransformTag tag2 {:name "list-tag-2"}]
            ;; Add tags to transforms
            (transform.model/update-transform! (:id transform1) {:tag_ids [(:id tag1)]})
            (transform.model/update-transform! (:id transform2) {:tag_ids [(:id tag1) (:id tag2)]})
            (testing "List endpoint returns all transforms with their tag_ids"
              (let [transforms (mt/user-http-request user :get 200 "transform")
                    t1 (some #(when (= (:id %) (:id transform1)) %) transforms)
                    t2 (some #(when (= (:id %) (:id transform2)) %) transforms)]
                (is (= [(:id tag1)] (:tag_ids t1)))
                (is (= [(:id tag1) (:id tag2)] (sort (:tag_ids t2))))))))))))

(deftest delete-tag-removes-associations-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "Deleting a tag removes it from all transforms"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (with-transform-db-perms!
          (with-transforms-api-users! [user]
            (mt/with-temp [:model/Transform transform {:name   "Transform for Delete Test"
                                                       :source {:type  :query
                                                                :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                                                       :target {:type "table"
                                                                :name "delete_test_table"}}
                           :model/TransformTag tag2 {:name "tag-to-keep"}]
              ;; Create tag1 via API since we're testing its deletion
              (let [tag1 (mt/user-http-request user :post 200 "transform-tag"
                                               {:name "tag-to-delete"})]
                (try
                  ;; Add both tags to transform
                  (transform.model/update-transform! (:id transform) {:tag_ids [(:id tag1) (:id tag2)]})
                  ;; Verify tags are associated
                  (let [fetched (mt/user-http-request user :get 200 (str "transform/" (:id transform)))]
                    (is (= (set [(:id tag1) (:id tag2)]) (set (:tag_ids fetched)))))
                  ;; Delete tag1
                  (mt/user-http-request user :delete 204 (str "transform-tag/" (:id tag1)))
                  ;; Verify tag1 is removed but tag2 remains
                  (let [fetched (mt/user-http-request user :get 200 (str "transform/" (:id transform)))]
                    (is (= [(:id tag2)] (vec (:tag_ids fetched)))))
                  (finally
                    (t2/delete! :model/TransformTag :id (:id tag1))))))))))))

(deftest preserve-tag-order-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "Tag order is preserved when adding/updating transform tags"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transform-db-perms!
            (with-transforms-api-users! [user]
              (mt/with-temp [:model/TransformTag tag1 {:name "order-tag-1"}
                             :model/TransformTag tag2 {:name "order-tag-2"}
                             :model/TransformTag tag3 {:name "order-tag-3"}]
                (let [schema (get-test-schema)]
                  (testing "Creating transform with specific tag order preserves that order"
                    (let [transform-request (-> (merge (mt/with-temp-defaults :model/Transform)
                                                       {:tag_ids [(:id tag3) (:id tag1) (:id tag2)]})
                                                (assoc-in [:target :schema] schema))
                          transform (mt/user-http-request user :post 200 "transform"
                                                          transform-request)]
                      (try
                        ;; Should preserve the exact order: tag3, tag1, tag2
                        (is (= [(:id tag3) (:id tag1) (:id tag2)] (:tag_ids transform)))
                        ;; Verify order is preserved when fetching
                        (let [fetched (mt/user-http-request user :get 200 (str "transform/" (:id transform)))]
                          (is (= [(:id tag3) (:id tag1) (:id tag2)] (:tag_ids fetched))))
                        ;; Update with different order
                        (let [updated (mt/user-http-request user :put 200 (str "transform/" (:id transform))
                                                            {:tag_ids [(:id tag2) (:id tag3) (:id tag1)]})]
                          ;; Should now have the new order: tag2, tag3, tag1
                          (is (= [(:id tag2) (:id tag3) (:id tag1)] (:tag_ids updated))))
                        ;; Verify new order persists
                        (let [fetched-again (mt/user-http-request user :get 200 (str "transform/" (:id transform)))]
                          (is (= [(:id tag2) (:id tag3) (:id tag1)] (:tag_ids fetched-again))))
                        (finally
                          (t2/delete! :model/Transform :id (:id transform))))))
                  (testing "Duplicate tag IDs are handled correctly"
                    (let [transform-request (-> (merge (mt/with-temp-defaults :model/Transform)
                                                       {:tag_ids [(:id tag1) (:id tag2) (:id tag1)]})
                                                (assoc-in [:target :schema] schema))
                          transform (mt/user-http-request user :post 200 "transform"
                                                          transform-request)]
                      (try
                        ;; Should only have each tag once, but preserve relative order
                        (is (= [(:id tag1) (:id tag2)] (:tag_ids transform)))
                        (finally
                          (t2/delete! :model/Transform :id (:id transform)))))))))))))))

(deftest root-collection-items-include-transforms-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "GET /api/collection/root/items"
      (testing "Includes transforms in root collection items"
        (mt/with-temp [:model/Transform {transform-id :id}
                       {:name "Root Transform"
                        :description "A transform at root"}]
          (testing "Transform appears in unfiltered results"
            (let [items (->> (:data (mt/user-http-request :crowberto :get 200
                                                          "collection/root/items"
                                                          :namespace "transforms"))
                             (filter #(= "transform" (:model %))))]
              (is (= 1 (count items)))
              (is (= "transform" (:model (first items))))
              (is (= "Root Transform" (:name (first items))))))
          (testing "Transform appears when filtered by models=trans form"
            (let [items (:data (mt/user-http-request :crowberto :get 200
                                                     "collection/root/items"
                                                     :namespace "transforms"
                                                     :models "transform"))]
              (is (= 1 (count items)))
              (is (= transform-id (:id (first items))))))
          (testing "Transform NOT returned when filtering for other models only"
            (let [items (:data (mt/user-http-request :crowberto :get 200
                                                     "collection/root/items"
                                                     :namespace "transforms"
                                                     :models "card"))]
              (is (empty? items))))
          (testing "Non-admin users don't see transforms"
            (let [items (->> (:data (mt/user-http-request :rasta :get 200
                                                          "collection/root/items"
                                                          :namespace "transforms"))
                             (filter #(= "transform" (:model %))))]
              (is (empty? items)))))))))

(deftest transforms-appear-in-here-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "GET /api/collection/:id/items"
      (testing "Transforms in a collection appear in its :here field"
        (mt/with-temp [:model/Collection {parent-id :id} {:name "Parent"
                                                          :namespace :transforms}
                       :model/Collection {child-id :id} {:name "Child"
                                                         :location (format "/%d/" parent-id)
                                                         :namespace :transforms}
                       :model/Transform _ {:name "Test Transform"
                                           :collection_id child-id}]
          ;; Check child collection shows transform in :here
          (let [child-coll (first (:data (mt/user-http-request :crowberto :get 200
                                                               (format "collection/%d/items" parent-id))))]
            (is (= ["transform"] (:here child-coll)))))))))

(deftest transforms-appear-in-below-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "GET /api/collection/:id/items"
      (testing "Transforms in descendant collections appear in :below field"
        (mt/with-temp [:model/Collection {parent-id :id} {:name "Parent"
                                                          :namespace :transforms}
                       :model/Collection {child-id :id} {:name "Child"
                                                         :location (format "/%d/" parent-id)
                                                         :namespace :transforms}
                       :model/Collection {grandchild-id :id} {:name "Grandchild"
                                                              :location (format "/%d/%d/" parent-id child-id)
                                                              :namespace :transforms}
                       :model/Transform _ {:name "Nested Transform"
                                           :collection_id grandchild-id}]
          ;; Check child collection shows transform in :below
          (let [child-coll (first (:data (mt/user-http-request :crowberto :get 200
                                                               (format "collection/%d/items" parent-id))))]
            (is (= ["collection"] (:here child-coll)))
            (is (= ["transform"] (:below child-coll)))))))))

(deftest incremental-column-type-validated-on-create-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "POST /api/transform column type validation with checkpoint-filter-field-id"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (let [schema (get-test-schema)
                name-field-id (t2/select-one-pk :model/Field :name "name" :table_id (mt/id :transforms_products))]
            (testing "Rejects unsupported checkpoint column type (text)"
              (let [response (mt/user-http-request :crowberto :post 400 "transform"
                                                   {:name "Invalid Incremental Transform"
                                                    :source {:type :query
                                                             :query (lib/native-query (mt/metadata-provider)
                                                                                      "SELECT id, name, category, price FROM transforms_products")
                                                             :source-incremental-strategy {:type "checkpoint"
                                                                                           :checkpoint-filter-field-id name-field-id}}
                                                    :target {:type "table-incremental"
                                                             :schema schema
                                                             :name "invalid_incremental"
                                                             :target-incremental-strategy {:type "append"}}})]
                (is (string? response))
                (is (re-find #"unsupported type" response))))))))))

(deftest incremental-column-type-validated-on-update-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "PUT /api/transform column type validation with checkpoint-filter-field-id"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (let [schema (get-test-schema)
                category-field-id (t2/select-one-pk :model/Field :name "category" :table_id (mt/id :transforms_products))]
            (with-transform-cleanup! [table-name "update_incremental_test"]
              (let [;; Create a non-incremental transform first
                    created (mt/user-http-request :crowberto :post 200 "transform"
                                                  {:name "Test Transform"
                                                   :source {:type :query
                                                            :query (lib/native-query (mt/metadata-provider)
                                                                                     "SELECT id, name, category FROM transforms_products")}
                                                   :target {:type "table"
                                                            :schema schema
                                                            :name table-name}})]
                (testing "Rejects update to unsupported checkpoint column type (text)"
                  (let [response (mt/user-http-request :crowberto :put 400
                                                       (format "transform/%d" (:id created))
                                                       {:source {:type :query
                                                                 :query (lib/native-query (mt/metadata-provider)
                                                                                          "SELECT id, name, category FROM transforms_products")
                                                                 :source-incremental-strategy {:type "checkpoint"
                                                                                               :checkpoint-filter-field-id category-field-id}}
                                                        :target {:type "table-incremental"
                                                                 :schema schema
                                                                 :name table-name
                                                                 :target-incremental-strategy {:type "append"}}})]
                    (is (string? response))
                    (is (re-find #"unsupported type" response))))))))))))

(deftest update-tag-ids-with-stale-checkpoint-field-test
  (testing "Updating only tag_ids succeeds even when the checkpoint field has since been deleted (GDGT-2410)"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (let [schema (get-test-schema)]
            (with-transform-cleanup! [table-name "stale_checkpoint_test"]
              ;; Insert directly to simulate a legacy broken transform whose checkpoint field was
              ;; later deleted (e.g. its source table was re-synced), as happened with production
              ;; transform 2344. A non-existent field id is equivalent to a deleted field: the
              ;; validator's (select-one :model/Field id) returns nil either way. Such transforms
              ;; predate the table-tag/checkpoint validation and can no longer be created via the API.
              (mt/with-temp [:model/TransformTag {tag-id :id} {:name "stale-checkpoint-tag"}
                             :model/Transform {transform-id :id}
                             {:name   "Stale Checkpoint Transform"
                              :source {:type  :query
                                       :query (lib/native-query (mt/metadata-provider)
                                                                "SELECT id, name, category FROM transforms_products")
                                       :source-incremental-strategy {:type "checkpoint"
                                                                     :checkpoint-filter-field-id Integer/MAX_VALUE}}
                              :target {:type "table-incremental"
                                       :schema schema
                                       :name table-name
                                       :target-incremental-strategy {:type "append"}}}]
                (transform.model/update-transform! transform-id {:tag_ids [tag-id]})
                (testing "removing the tag (tag_ids-only update) should not re-validate the stale checkpoint field"
                  (let [updated (mt/user-http-request :crowberto :put 200
                                                      (format "transform/%d" transform-id)
                                                      {:tag_ids []})]
                    (is (= [] (:tag_ids updated)))))))))))))

(defn- native-query-with-table-tag
  "Build a native query with a `source_table` table template tag referring to `table-id`."
  [sql table-id]
  (lib/with-template-tags (lib/native-query (mt/metadata-provider) sql)
    {"source_table" {:id           "source_table"
                     :name         "source_table"
                     :display-name "Source Table"
                     :type         :table
                     :table-id     table-id
                     :required     true}}))

(deftest incremental-table-tag-validated-on-create-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "POST /api/transform rejects a table-incremental native query with no table template tag (GDGT-2524)"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (let [schema      (get-test-schema)
                id-field-id (mt/id :transforms_products :id)]
            (testing "with a checkpoint field selected"
              (let [response (mt/user-http-request :crowberto :post 400 "transform"
                                                   {:name   "No Table Tag"
                                                    :source {:type  :query
                                                             :query (lib/native-query (mt/metadata-provider)
                                                                                      "SELECT id, name FROM transforms_products")
                                                             :source-incremental-strategy {:type "checkpoint"
                                                                                           :checkpoint-filter-field-id id-field-id}}
                                                    :target {:type "table-incremental"
                                                             :schema schema
                                                             :name "no_table_tag"
                                                             :target-incremental-strategy {:type "append"}}})]
                (is (string? response))
                (is (re-find #"requires a table variable" response))))
            (testing "even without a checkpoint field selected"
              (let [response (mt/user-http-request :crowberto :post 400 "transform"
                                                   {:name   "No Table Tag No Checkpoint"
                                                    :source {:type  :query
                                                             :query (lib/native-query (mt/metadata-provider)
                                                                                      "SELECT id, name FROM transforms_products")}
                                                    :target {:type "table-incremental"
                                                             :schema schema
                                                             :name "no_table_tag_no_checkpoint"
                                                             :target-incremental-strategy {:type "append"}}})]
                (is (string? response))
                (is (re-find #"requires a table variable" response))))))))))

(deftest incremental-table-tag-validated-on-update-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "PUT /api/transform rejects removing the table tag from an incremental transform (GDGT-2524)"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (let [schema      (get-test-schema)
                id-field-id (mt/id :transforms_products :id)]
            (testing "removing the table tag from the source query of an existing incremental transform"
              (with-transform-cleanup! [table-name "remove_table_tag_test"]
                (mt/with-temp [:model/Transform {transform-id :id}
                               {:name   "Has Table Tag"
                                :source {:type  :query
                                         :query (native-query-with-table-tag
                                                 "SELECT id, name FROM {{source_table}}"
                                                 (mt/id :transforms_products))
                                         :source-incremental-strategy {:type "checkpoint"
                                                                       :checkpoint-filter-field-id id-field-id}}
                                :target {:type "table-incremental"
                                         :schema schema
                                         :name table-name
                                         :target-incremental-strategy {:type "append"}}}]
                  (let [response (mt/user-http-request :crowberto :put 400
                                                       (format "transform/%d" transform-id)
                                                       {:source {:type  :query
                                                                 :query (lib/native-query (mt/metadata-provider)
                                                                                          "SELECT id, name FROM transforms_products")
                                                                 :source-incremental-strategy {:type "checkpoint"
                                                                                               :checkpoint-filter-field-id id-field-id}}})]
                    (is (string? response))
                    (is (re-find #"requires a table variable" response))))))
            (testing "switching a non-incremental transform to incremental without a table tag"
              (with-transform-cleanup! [table-name "switch_no_tag_test"]
                (mt/with-temp [:model/Transform {transform-id :id}
                               {:name   "Plain Transform"
                                :source {:type  :query
                                         :query (lib/native-query (mt/metadata-provider)
                                                                  "SELECT id, name FROM transforms_products")}
                                :target {:type "table" :schema schema :name table-name}}]
                  (let [response (mt/user-http-request :crowberto :put 400
                                                       (format "transform/%d" transform-id)
                                                       {:source {:type  :query
                                                                 :query (lib/native-query (mt/metadata-provider)
                                                                                          "SELECT id, name FROM transforms_products")
                                                                 :source-incremental-strategy {:type "checkpoint"
                                                                                               :checkpoint-filter-field-id id-field-id}}
                                                        :target {:type "table-incremental"
                                                                 :schema schema
                                                                 :name table-name
                                                                 :target-incremental-strategy {:type "append"}}})]
                    (is (string? response))
                    (is (re-find #"requires a table variable" response))))))))))))

(deftest lookback-validated-on-create-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "POST /api/transform lookback window validation (GDGT-2868)"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (let [schema        (get-test-schema)
                query         (native-query-with-table-tag
                               "SELECT id, name, price, created_at FROM {{source_table}}"
                               (mt/id :transforms_products))
                ts-field-id   (mt/id :transforms_products :created_at)
                num-field-id  (mt/id :transforms_products :price)
                payload       (fn [table-name checkpoint-field-id lookback target-strategy]
                                {:name   "Lookback Transform"
                                 :source {:type  :query
                                          :query query
                                          :source-incremental-strategy {:type "checkpoint"
                                                                        :checkpoint-filter-field-id checkpoint-field-id
                                                                        :lookback lookback}}
                                 :target {:type "table-incremental"
                                          :schema schema
                                          :name table-name
                                          :target-incremental-strategy target-strategy}})
                merge-target  {:type "merge" :unique-key [{:name "id"}]}]
            (testing "a lookback window without a unit is rejected by the schema"
              (mt/user-http-request :crowberto :post 400 "transform"
                                    (payload "lookback_no_unit" ts-field-id
                                             {:value 4}
                                             merge-target)))
            (testing "a lookback window on a numeric checkpoint column is rejected"
              (let [response (mt/user-http-request :crowberto :post 400 "transform"
                                                   (payload "lookback_num" num-field-id
                                                            {:value 4 :unit "day"}
                                                            merge-target))]
                (is (string? response))
                (is (re-find #"only supported for date or datetime" response))))
            (testing "an unknown lookback unit is rejected by the schema"
              (mt/user-http-request :crowberto :post 400 "transform"
                                    (payload "lookback_bad_unit" ts-field-id
                                             {:value 4 :unit "fortnight"}
                                             merge-target)))
            (testing "a valid temporal lookback with a merge target is accepted"
              (with-transform-cleanup! [table-name "lookback_ok"]
                (let [created (mt/user-http-request :crowberto :post 200 "transform"
                                                    (payload table-name ts-field-id
                                                             {:value 4 :unit "day"}
                                                             merge-target))]
                  (is (= {:value 4 :unit "day"}
                         (get-in created [:source :source-incremental-strategy :lookback]))))))
            (testing "a valid temporal lookback with an append target is accepted"
              (with-transform-cleanup! [table-name "lookback_append_ok"]
                (let [created (mt/user-http-request :crowberto :post 200 "transform"
                                                    (payload table-name ts-field-id
                                                             {:value 4 :unit "day"}
                                                             {:type "append"}))]
                  (is (= {:value 4 :unit "day"}
                         (get-in created [:source :source-incremental-strategy :lookback]))))))))))))

(deftest lookback-validated-on-update-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "PUT /api/transform lookback window validation (GDGT-2868)"
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (let [schema      (get-test-schema)
                query        (native-query-with-table-tag
                              "SELECT id, name, created_at FROM {{source_table}}"
                              (mt/id :transforms_products))
                ts-field-id  (mt/id :transforms_products :created_at)
                num-field-id (mt/id :transforms_products :price)]
            (with-transform-cleanup! [table-name "lookback_update"]
              (mt/with-temp [:model/Transform {transform-id :id}
                             {:name   "Append Incremental"
                              :source {:type  :query
                                       :query query
                                       :source-incremental-strategy {:type "checkpoint"
                                                                     :checkpoint-filter-field-id ts-field-id}}
                              :target {:type "table-incremental"
                                       :schema schema
                                       :name table-name
                                       :target-incremental-strategy {:type "append"}}}]
                (testing "adding a lookback to an existing incremental transform is accepted"
                  (let [updated (mt/user-http-request :crowberto :put 200
                                                      (format "transform/%d" transform-id)
                                                      {:source {:type  :query
                                                                :query query
                                                                :source-incremental-strategy {:type "checkpoint"
                                                                                              :checkpoint-filter-field-id ts-field-id
                                                                                              :lookback {:value 4 :unit "day"}}}})]
                    (is (= {:value 4 :unit "day"}
                           (get-in updated [:source :source-incremental-strategy :lookback])))))
                (testing "switching the checkpoint to a numeric column while a lookback is set is rejected"
                  (let [response (mt/user-http-request :crowberto :put 400
                                                       (format "transform/%d" transform-id)
                                                       {:source {:type  :query
                                                                 :query query
                                                                 :source-incremental-strategy {:type "checkpoint"
                                                                                               :checkpoint-filter-field-id num-field-id
                                                                                               :lookback {:value 4 :unit "day"}}}})]
                    (is (string? response))
                    (is (re-find #"only supported for date or datetime" response))))
                (testing "adding a lookback together with a switch to the merge strategy is accepted"
                  (let [updated (mt/user-http-request :crowberto :put 200
                                                      (format "transform/%d" transform-id)
                                                      {:source {:type  :query
                                                                :query query
                                                                :source-incremental-strategy {:type "checkpoint"
                                                                                              :checkpoint-filter-field-id ts-field-id
                                                                                              :lookback {:value 4 :unit "day"}}}
                                                       :target {:type "table-incremental"
                                                                :schema schema
                                                                :name table-name
                                                                :target-incremental-strategy {:type "merge"
                                                                                              :unique-key [{:name "id"}]}}})]
                    (is (= {:value 4 :unit "day"}
                           (get-in updated [:source :source-incremental-strategy :lookback])))))))))))))

(deftest search-filters-transform-source-types-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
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
                python-name (str search-term "_python")
                query-source {:type  :query
                              :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                python-source {:type            :python
                               :body            "print('hello world')"
                               :source-tables   []
                               :source-database (mt/id)}]
            (mt/with-temp [:model/Transform {query-id :id} {:name query-name
                                                            :source query-source
                                                            :target {:type   "table"
                                                                     :schema (get-test-schema)
                                                                     :name   (str "target_" (u/generate-nano-id))}}
                           :model/Transform {python-id :id} {:name python-name
                                                             :source python-source
                                                             :target {:type     "table"
                                                                      :schema   (get-test-schema)
                                                                      :name     (str "target_" (u/generate-nano-id))
                                                                      :database (mt/id)}}]
              (search.tu/with-appdb-search-and-legacy-search
                (let [transform-ids (search-transform-ids search-term)]
                  (is (contains? transform-ids query-id))
                  (is (not (contains? transform-ids python-id))))))))))))

(deftest search-hides-transforms-for-non-superusers-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        ;; see search-filters-transform-source-types-test for why the index scope sits outside `with-temp`
        (search.tu/with-temp-index-table-if-supported
          (let [search-term (str "transform-search-" (u/generate-nano-id))
                query-name  (str search-term "_query")
                query-source {:type  :query
                              :query (lib/native-query (mt/metadata-provider) "SELECT 1")}]
            (mt/with-temp [:model/Transform {transform-id :id} {:name   query-name
                                                                :source query-source
                                                                :target {:type   "table"
                                                                         :schema (get-test-schema)
                                                                         :name   (str "target_" (u/generate-nano-id))}}]
              (search.tu/with-appdb-search-and-legacy-search
                (let [results (mt/user-http-request :rasta :get 200 "search" :q search-term :models "transform")
                      ids     (set (map :id (:data results)))]
                  (is (empty? ids))
                  (is (not (contains? ids transform-id))))))))))))

(deftest search-includes-native-and-mbql-query-transforms-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        ;; see search-filters-transform-source-types-test for why the index scope sits outside `with-temp`
        (search.tu/with-temp-index-table-if-supported
          (let [search-term (str "transform-search-" (u/generate-nano-id))
                native-name (str search-term "_native")
                mbql-name   (str search-term "_mbql")
                native-source {:type  :query
                               :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                mbql-source {:type  :query
                             :query (table-query (mt/id :transforms_products))}]
            (mt/with-temp [:model/Transform {native-id :id} {:name   native-name
                                                             :source native-source
                                                             :target {:type   "table"
                                                                      :schema (get-test-schema)
                                                                      :name   (str "target_" (u/generate-nano-id))}}
                           :model/Transform {mbql-id :id} {:name   mbql-name
                                                           :source mbql-source
                                                           :target {:type   "table"
                                                                    :schema (get-test-schema)
                                                                    :name   (str "target_" (u/generate-nano-id))}}]
              (search.tu/with-appdb-search-and-legacy-search
                (is (= #{native-id mbql-id}
                       (search-transform-ids search-term)))))))))))

(deftest get-runs-sort-by-duration-test
  (testing "GET /api/transform/run supports sort-column=duration"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/Transform     {tid :id}        {}
                     ;; 1s short run
                     :model/TransformRun  {short-id :id}   {:transform_id tid
                                                            :status :succeeded
                                                            :start_time #t "2026-01-01T00:00:00Z"
                                                            :end_time   #t "2026-01-01T00:00:01Z"
                                                            :run_method "cron"}
                     ;; 10s longer run
                     :model/TransformRun  {long-id :id}    {:transform_id tid
                                                            :status :succeeded
                                                            :start_time #t "2026-01-01T00:00:00Z"
                                                            :end_time   #t "2026-01-01T00:00:10Z"
                                                            :run_method "cron"}
                     ;; in-progress run (no end_time, no measurable duration)
                     :model/TransformRun  {running-id :id} {:transform_id tid
                                                            :status :started
                                                            :start_time #t "2026-01-01T00:00:00Z"
                                                            :end_time   nil
                                                            :is_active true
                                                            :run_method "cron"}]
        (let [run-id?      #{short-id long-id running-id}
              seed-runs    (fn [data] (filter (comp run-id? :id) data))]
          (testing "desc — longest completed runs first; in-progress (null duration) sinks to the bottom"
            (let [resp (mt/user-http-request :crowberto :get 200 "transform/run"
                                             :transform-ids [tid]
                                             :sort-column "duration"
                                             :sort-direction "desc")
                  ids  (map :id (seed-runs (:data resp)))]
              (is (= [long-id short-id running-id] ids))))
          (testing "asc — shortest completed runs first; in-progress run still last"
            (let [resp (mt/user-http-request :crowberto :get 200 "transform/run"
                                             :transform-ids [tid]
                                             :sort-column "duration"
                                             :sort-direction "asc")
                  ids  (map :id (seed-runs (:data resp)))]
              (is (= [short-id long-id running-id] ids))))
          (testing "unknown sort-column is rejected with a 400"
            (mt/user-http-request :crowberto :get 400 "transform/run"
                                  :sort-column "bogus"
                                  :sort-direction "asc")))))))

(deftest execute-transform-with-field-filter-template-tag-test
  (testing "a required field-filter (:dimension) template tag resolves via its default value at unattended execution"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transform-db-perms!
            (with-transforms-api-users! [user]
              (with-transform-cleanup! [table-name "field_filter_default_output"]
                (let [mp                                  (mt/metadata-provider)
                      category-col                        (lib.metadata/field mp (mt/id :transforms_products :category))
                      [source-schema source-table-name]    (t2/select-one-fn (juxt :schema :name) :model/Table
                                                                             :id (mt/id :transforms_products))
                      ;; Qualify the FROM clause with its schema so that drivers which require the WHERE clause's
                      ;; field-filter substitution (a fully qualified `schema.table.column` reference) to agree with
                      ;; the table expression named in FROM (e.g. ClickHouse) can resolve the query. An unqualified
                      ;; `FROM transforms_products` combined with a qualified WHERE reference is invalid there.
                      qualified-source-table              (sql.u/quote-name driver/*driver* :table
                                                                            source-schema source-table-name)
                      query        (lib/with-template-tags
                                     (lib/native-query mp (format "SELECT * FROM %s WHERE {{ cat }}" qualified-source-table))
                                     {"cat" {:id "cat" :name "cat" :display-name "Cat"
                                             :type :dimension :widget-type :string/=
                                             :field-id  (:id category-col)
                                             :required true :default ["Gadget"]}})
                      {id :id}     (mt/user-http-request user :post 200 "transform"
                                                         {:name   "Field Filter Transform"
                                                          :source {:type :query :query query}
                                                          :target {:type   "table"
                                                                   :schema (get-test-schema)
                                                                   :name   table-name}})]
                  (test-run! user id)
                  (check-query-results table-name [5 11 16] "Gadget"))))))))))

(deftest execute-transform-with-table-template-tag-test
  (testing "a table (table-variable) template tag substitutes a schema-qualified identifier at unattended execution"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transform-db-perms!
            (with-transforms-api-users! [user]
              (with-transform-cleanup! [table-name "table_tag_output"]
                (let [source-table-id (mt/id :transforms_products)
                      query           (lib/with-template-tags
                                        (lib/native-query (mt/metadata-provider) "SELECT * FROM {{ tbl }}")
                                        {"tbl" {:id "tbl" :name "tbl" :display-name "Tbl" :type :table
                                                :table-id source-table-id}})
                      {id :id}        (mt/user-http-request user :post 200 "transform"
                                                            {:name   "Table Tag Transform"
                                                             :source {:type :query :query query}
                                                             :target {:type   "table"
                                                                      :schema (get-test-schema)
                                                                      :name   table-name}})]
                  (test-run! user id)
                  (wait-for-table table-name 30000)
                  (is (= (count (table-rows "transforms_products"))
                         (count (table-rows table-name)))))))))))))

(deftest reject-target-name-collision-test
  (testing "target-name collision with a pre-existing, non-transform table is rejected"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transform-db-perms!
            (with-transforms-api-users! [user]
              (let [schema               (get-test-schema)
                    existing-table-name  (t2/select-one-fn :name :model/Table :id (mt/id :transforms_products))
                    other-existing-name  (t2/select-one-fn :name :model/Table :id (mt/id :transforms_orders))]
                (testing "POST /api/transform"
                  (mt/user-http-request user :post 409 "transform"
                                        {:name   "Colliding Transform"
                                         :source {:type :query :query (make-query "Gadget")}
                                         :target {:type   "table"
                                                  :schema schema
                                                  :name   existing-table-name}}))
                (testing "PUT /api/transform/:id (target-change collision)"
                  (with-transform-cleanup! [table-name "collision_source"]
                    (let [created (mt/user-http-request user :post 200 "transform"
                                                        {:name   "Non-colliding Transform"
                                                         :source {:type :query :query (make-query "Gadget")}
                                                         :target {:type   "table"
                                                                  :schema schema
                                                                  :name   table-name}})]
                      (mt/user-http-request user :put 409 (format "transform/%d" (:id created))
                                            {:target {:type   "table"
                                                      :schema schema
                                                      :name   other-existing-name}}))))))))))))

(deftest reject-target-that-is-source-table-as-cycle-test
  (testing "PUT /api/transform/:id moving the target onto the source table is a cycle, not a name collision"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transform-db-perms!
            (with-transforms-api-users! [user]
              (with-transform-cleanup! [table-name "cycle_source"]
                (let [schema (get-test-schema)
                      source (t2/select-one-fn :name :model/Table :id (mt/id :transforms_products))
                      {id :id} (mt/user-http-request user :post 200 "transform"
                                                     {:name   "Cycle Transform"
                                                      :source {:type :query :query (make-query "Gadget")}
                                                      :target {:type "table" :schema schema :name table-name}})]
                  (is (=? #"Cyclic transform definitions detected.*"
                          (mt/user-http-request user :put 400 (format "transform/%d" id)
                                                {:target {:type "table" :schema schema :name source}}))))))))))))

(deftest delete-target-then-recreate-same-name-test
  (testing "re-running after DELETE /api/transform/:id/table recreates the same target name"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transforms-api-users! [user]
            (with-transform-db-perms!
              (with-transform-cleanup! [table-name "gadget_products_recreate"]
                (let [target     {:type "table" :schema (get-test-schema) :name table-name}
                      definition {:name   "Recreate Target Transform"
                                  :source {:type :query :query (make-query "Gadget")}
                                  :target target}
                      {id :id}   (mt/user-http-request user :post 200 "transform" definition)]
                  (test-run! user id)
                  (is (true? (transforms-base.u/target-table-exists? definition)))
                  (mt/user-http-request user :delete 204 (format "transform/%s/table" id))
                  (is (false? (transforms-base.u/target-table-exists? definition)))
                  (test-run! user id)
                  (is (true? (transforms-base.u/target-table-exists? definition))))))))))))

(deftest cancel-transform-run-endpoint-test
  (testing "POST /api/transform/:id/cancel"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/test-driver :postgres
        (mt/dataset transforms-dataset/transforms-test
          (with-transform-cleanup! [table-name "cancel_endpoint_output"]
            (let [query      (lib/native-query (mt/metadata-provider)
                                               "SELECT a FROM (SELECT pg_sleep(5)) x, generate_series(1, 5) a")
                  {id :id}   (mt/user-http-request :crowberto :post 200 "transform"
                                                   {:name   "Slow Transform"
                                                    :source {:type :query :query query}
                                                    :target {:type   "table"
                                                             :schema (get-test-schema)
                                                             :name   table-name}})]
              (testing "cancelling a running transform synchronously marks the run canceling"
                (mt/user-http-request :crowberto :post 202 (format "transform/%s/run" id))
                (mt/user-http-request :crowberto :post 204 (format "transform/%s/cancel" id))
                ;; A background poller (every 20s, see metabase.transforms.canceling/CancelRuns) drives
                ;; the same transition, so an unlucky race can already land the run in "canceled" by the
                ;; time we check here.
                (is (contains? #{"canceling" "canceled"}
                               (-> (mt/user-http-request :crowberto :get 200 (format "transform/%s" id))
                                   :last_run :status))))
              ;; Drive the cancelation to completion directly instead of waiting on the 20s background
              ;; poller — the same mechanism metabase.transforms.canceling-test uses to settle a run
              ;; synchronously. `running-run-for-transform-id` returns nil if the poller already beat us
              ;; to it, in which case there's nothing left to do.
              (when-let [run (transforms.core/running-run-for-transform-id id)]
                (transforms.core/cancel-run! run (java.time.OffsetDateTime/now)))
              (is (= "canceled"
                     (-> (mt/user-http-request :crowberto :get 200 (format "transform/%s" id))
                         :last_run :status)))
              (testing "cancelling a transform with no running run is a 404"
                (mt/user-http-request :crowberto :post 404 (format "transform/%s/cancel" id))))))))))

(deftest force-cancel-transform-run-endpoint-test
  (testing "POST /api/transform/:id/cancel?force=true"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      ;; A run that is active and that no process executes: what a process killed while it ran a transform leaves.
      (mt/with-temp [:model/Transform    {id :id}     {:source {:type  :query
                                                                :query (lib/query (mt/metadata-provider)
                                                                                  (lib.metadata/table (mt/metadata-provider)
                                                                                                      (mt/id :venues)))}}
                     :model/TransformRun {run-id :id} {:transform_id id
                                                       :status       :started
                                                       :is_active    true
                                                       :run_method   :manual
                                                       :start_time   (parse-instant "2025-09-01T10:00:00")}]
        (let [run    #(t2/select-one [:model/TransformRun :status :is_active :message] :id run-id)
              cancel (fn [user status & params]
                       (apply mt/user-http-request user :post status (format "transform/%s/cancel" id) params))]
          (testing "a cancel is only a request, which no process acts on, so the run stays active"
            (cancel :crowberto 204)
            (is (true? (:is_active (run))))
            (is (some? (transforms.core/running-run-for-transform-id id))))
          ;; Only EE has a user who may cancel a run and is not a superuser: a data analyst reaches the transforms
          ;; API with `advanced-permissions`, which no OSS build can have.
          (mt/when-ee-evailable
           (with-transform-db-perms!
             (mt/with-data-analyst-role! (mt/user->id :lucky)
               (testing "a user who may cancel a run may not force it unless they are a superuser"
                 (cancel :lucky 204)
                 (cancel :lucky 403 :force true)
                 (is (true? (:is_active (run))))))))
          (testing "a forced cancel finishes the run, so the transform can run again"
            (cancel :crowberto 204 :force true)
            (is (= {:status :canceled, :is_active nil, :message "Canceled by force"}
                   (run)))
            (is (nil? (transforms.core/running-run-for-transform-id id)))
            (is (not (t2/exists? :model/TransformRunCancelation :run_id run-id))))
          (testing "with no active run it is a 404, forced or not"
            (cancel :crowberto 404 :force true)))))))

;;; ------------------------------------------------------------
;;; DELETE /api/transform/collection/:id
;;; ------------------------------------------------------------

(deftest delete-transforms-folder-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/with-temp [:model/Collection {folder-id :id}    {:name "Folder" :namespace :transforms}
                   :model/Collection {subfolder-id :id} {:name      "Subfolder"
                                                         :namespace :transforms
                                                         :location  (format "/%d/" folder-id)}
                   :model/Transform  {transform-id :id} {:collection_id folder-id}
                   :model/Transform  {nested-id :id}    {:collection_id subfolder-id}]
      (mt/user-http-request :crowberto :delete 204 (format "transform/collection/%d" folder-id))
      (testing "the folder, its subfolder and the transforms in them are gone"
        (is (false? (t2/exists? :model/Collection :id [:in [folder-id subfolder-id]])))
        (is (false? (t2/exists? :model/Transform :id [:in [transform-id nested-id]])))))))

(deftest delete-empty-transforms-folder-test
  (mt/with-temp [:model/Collection {folder-id :id} {:name "Folder" :namespace :transforms}]
    (mt/user-http-request :crowberto :delete 204 (format "transform/collection/%d" folder-id))
    (is (false? (t2/exists? :model/Collection :id folder-id)))))

(deftest delete-transforms-folder-rejects-other-collections-test
  (mt/with-temp [:model/Collection {collection-id :id} {:name "Not a transforms folder"}]
    (is (= "Only a transforms folder can be deleted this way."
           (mt/user-http-request :crowberto :delete 400 (format "transform/collection/%d" collection-id))))
    (is (t2/exists? :model/Collection :id collection-id))))

(mt/when-ee-evailable
 (deftest delete-transforms-folder-needs-write-permission-on-its-transforms-test
   (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting :audit-app}
     (mt/with-temp [:model/Collection {folder-id :id}    {:name "Folder" :namespace :transforms}
                    :model/Collection {subfolder-id :id} {:name      "Subfolder"
                                                          :namespace :transforms
                                                          :location  (format "/%d/" folder-id)}
                    :model/Transform  {transform-id :id} {:collection_id subfolder-id}]
       (let [url (format "transform/collection/%d" folder-id)]
         (testing "a user who is not a data analyst cannot delete the folder"
           (mt/user-http-request :rasta :delete 403 url)
           (is (t2/exists? :model/Transform :id transform-id)))
         (mt/with-data-analyst-role! (mt/user->id :lucky)
           (testing "an analyst without transforms permission on the database cannot delete the folder"
             (mt/user-http-request :lucky :delete 403 url)
             (is (t2/exists? :model/Collection :id subfolder-id))
             (is (t2/exists? :model/Transform :id transform-id))
             (testing "the audit log records the refused transform, as for the single delete"
               (is (=? {:topic    :write-permission-failure
                        :user_id  (mt/user->id :lucky)
                        :model    "Transform"
                        :model_id transform-id}
                       (mt/latest-audit-log-entry :write-permission-failure transform-id)))))
           (with-transform-db-perms!
             (testing "with transforms permission the analyst can delete the folder"
               (mt/user-http-request :lucky :delete 204 url)
               (is (false? (t2/exists? :model/Collection :id [:in [folder-id subfolder-id]])))
               (is (false? (t2/exists? :model/Transform :id transform-id)))))))))))

(deftest delete-transforms-folder-needs-write-permission-on-its-subfolders-test
  ;; A data analyst can write every transforms folder, so the case is a user without that role whose group got write
  ;; on the folder and only view on a subfolder.
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting :audit-app}
    (mt/with-temp [:model/Collection {folder-id :id}    {:name "Folder" :namespace :transforms}
                   :model/Collection {subfolder-id :id} {:name      "View-only subfolder"
                                                         :namespace :transforms
                                                         :location  (format "/%d/" folder-id)}]
      (let [url       (format "transform/collection/%d" folder-id)
            group-ids (t2/select-fn-set :group_id :model/PermissionsGroupMembership :user_id (mt/user->id :rasta))]
        (doseq [group-id group-ids]
          (perms/grant-collection-readwrite-permissions! group-id folder-id)
          (perms/revoke-collection-permissions! group-id subfolder-id)
          (perms/grant-collection-read-permissions! group-id subfolder-id))
        (testing "a user who can only view a subfolder cannot delete its parent folder"
          (mt/user-http-request :rasta :delete 403 url)
          (is (= 2 (t2/count :model/Collection :id [:in [folder-id subfolder-id]]))))
        (testing "with write permission on the subfolder the user can delete the folder"
          (doseq [group-id group-ids]
            (perms/grant-collection-readwrite-permissions! group-id subfolder-id))
          (mt/user-http-request :rasta :delete 204 url)
          (is (false? (t2/exists? :model/Collection :id [:in [folder-id subfolder-id]]))))))))

(defn- transforms-folder!
  "Insert a transforms folder with `n` subfolders, give All Users write on each, and return the folder's id and the
  subfolders' ids."
  [n prefix]
  (let [folder-id     (t2/insert-returning-pk! :model/Collection {:name (str prefix " folder") :namespace :transforms})
        subfolder-ids (t2/insert-returning-pks! :model/Collection (for [i (range n)]
                                                                    {:name      (str prefix " subfolder " i)
                                                                     :namespace :transforms
                                                                     :location  (format "/%d/" folder-id)}))]
    (doseq [collection-id (cons folder-id subfolder-ids)]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id))
    [folder-id subfolder-ids]))

(deftest delete-transforms-folder-statement-count-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/with-model-cleanup [:model/Collection]
      (let [statements (fn [n]
                         (let [[folder-id subfolder-ids] (transforms-folder! n (str "Statements " n))]
                           (t2/with-call-count [call-count]
                             (mt/user-http-request :rasta :delete 204 (format "transform/collection/%d" folder-id))
                             (u/prog1 (call-count)
                               (is (false? (t2/exists? :model/Collection :id [:in (cons folder-id subfolder-ids)])))))))]
        (statements 2)
        (testing "DELETE /api/transform/collection/:id costs as many statements for 10 subfolders as for 40"
          (is (= (statements 10) (statements 40))))
        (testing "a folder with one subfolder user can only view is not deleted"
          (let [[folder-id subfolder-ids] (transforms-folder! 3 "Refused")]
            (perms/revoke-collection-permissions! (perms-group/all-users) (second subfolder-ids))
            (perms/grant-collection-read-permissions! (perms-group/all-users) (second subfolder-ids))
            (mt/user-http-request :rasta :delete 403 (format "transform/collection/%d" folder-id))
            (is (= 4 (t2/count :model/Collection :id [:in (cons folder-id subfolder-ids)])))))))))

(mt/when-ee-evailable
 (deftest delete-transforms-folder-with-transforms-statement-count-test
   (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
     (mt/with-model-cleanup [:model/Collection :model/Transform]
       (mt/with-data-analyst-role! (mt/user->id :lucky)
         (with-transform-db-perms!
           (let [statements (fn [n]
                              (let [[folder-id] (transforms-folder! 0 (str "Transforms " n))
                                    ids         (t2/insert-returning-pks! :model/Transform
                                                                          (for [i (range n)]
                                                                            (assoc (mt/with-temp-defaults :model/Transform)
                                                                                   :name          (str "Transform " n " " i)
                                                                                   :collection_id folder-id)))]
                                (t2/with-call-count [call-count]
                                  (mt/user-http-request :lucky :delete 204 (format "transform/collection/%d" folder-id))
                                  (u/prog1 (call-count)
                                    (is (false? (t2/exists? :model/Transform :id [:in ids])))))))]
             (statements 2)
             (testing "DELETE /api/transform/collection/:id costs as many statements for 10 transforms as for 40"
               (is (= (statements 10) (statements 40)))))))))))

(deftest delete-transforms-folder-blocked-by-transform-without-premium-feature-test
  (mt/with-temp [:model/Collection {folder-id :id}    {:name "Folder" :namespace :transforms}
                 :model/Transform  {transform-id :id} {:collection_id folder-id}]
    (mt/with-premium-features #{}
      (testing "a transform whose premium feature is off blocks the delete of its folder, also for a superuser"
        (mt/user-http-request :crowberto :delete 403 (format "transform/collection/%d" folder-id))
        (is (t2/exists? :model/Collection :id folder-id))
        (is (t2/exists? :model/Transform :id transform-id))))))

(defn- create-and-run-transform!
  "Create a transform in the folder `folder-id` that writes the table `table-name`, run it as `user`, and return its
  definition with the `:id` the API gave it."
  [user folder-id table-name]
  (let [definition {:name          table-name
                    :collection_id folder-id
                    :source        {:type :query :query (make-query "Gadget")}
                    :target        {:type "table" :schema (get-test-schema) :name table-name}}
        {id :id}   (mt/user-http-request user :post 200 "transform" definition)]
    (test-run! user id)
    (assoc definition :id id)))

(deftest delete-transforms-folder-with-tables-test
  (testing "DELETE /api/transform/collection/:id keeps the output tables, unless delete-tables=true"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transforms-api-users! [user]
            (with-transform-db-perms!
              (with-transform-cleanup! [kept-table    "folder_kept_table"
                                        dropped-table "folder_dropped_table"]
                (mt/with-temp [:model/Collection {kept-folder-id :id}    {:name "Kept tables" :namespace :transforms}
                               :model/Collection {dropped-folder-id :id} {:name "Dropped tables" :namespace :transforms}]
                  (let [kept    (create-and-run-transform! user kept-folder-id kept-table)
                        dropped (create-and-run-transform! user dropped-folder-id dropped-table)]
                    (testing "without delete-tables, the transform is gone and its table stays"
                      (mt/user-http-request user :delete 204 (format "transform/collection/%d" kept-folder-id))
                      (is (false? (t2/exists? :model/Transform :id (:id kept))))
                      (is (true? (transforms-base.u/target-table-exists? kept))))
                    (testing "with delete-tables=true, the transform and its table are gone"
                      (mt/user-http-request user :delete 204
                                            (format "transform/collection/%d?delete-tables=true" dropped-folder-id))
                      (is (false? (t2/exists? :model/Transform :id (:id dropped))))
                      (is (false? (transforms-base.u/target-table-exists? dropped))))))))))))))

(deftest delete-transforms-folder-with-tables-checks-every-target-first-test
  (testing (str "DELETE /api/transform/collection/:id?delete-tables=true drops no table when one transform's stored "
                "target has a `.` in its name (#75973)")
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (with-transform-cleanup! [plain-table  "folder_plain_table"
                                    dotted-table "folder_dotted_table"]
            (mt/with-temp [:model/Collection {folder-id :id} {:name "Mixed targets" :namespace :transforms}]
              (let [plain   (create-and-run-transform! :crowberto folder-id plain-table)
                    created (mt/user-http-request :crowberto :post 200 "transform"
                                                  {:name          dotted-table
                                                   :collection_id folder-id
                                                   :source        {:type :query :query (make-query "Gadget")}
                                                   :target        {:type   "table"
                                                                   :schema (get-test-schema)
                                                                   :name   dotted-table}})]
                ;; A target stored before the schemas refused it.
                (t2/update! :model/Transform :id (:id created)
                            {:target (update (:target created) :name str ".x")})
                ;; Dev and test instrumentation would refuse the stored row wherever it is read; production does not
                ;; instrument.
                (is (= target-identifiers-message
                       (mu/disable-enforcement
                         (mt/user-http-request :crowberto :delete 400
                                               (format "transform/collection/%d?delete-tables=true" folder-id)))))
                (is (true? (transforms-base.u/target-table-exists? plain)))
                (is (= 2 (t2/count :model/Transform :collection_id folder-id)))))))))))

(deftest transform-run-bookkeeping-records-no-audit-row-or-revision-test
  (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
    (mt/with-premium-features #{:transforms-basic :audit-app}
      (mt/with-temp [:model/Table {table-id :id} {}
                     :model/Transform {id :id} {:name "Bookkept"}]
        (let [audit-rows (fn [] (t2/count :model/AuditLog :model "Transform" :model_id id))
              revisions  (fn [] (t2/count :model/Revision :model "Transform" :model_id id))
              before     [(audit-rows) (revisions)]]
          (mt/with-current-user (mt/user->id :crowberto)
            (testing "a run saving its checkpoint and its target table"
              (transform.model/update-transforms! [{:id id :last_checkpoint_value "5"}])
              (transform.model/update-transforms! [{:id id :target_table_id table-id}])
              (is (= before [(audit-rows) (revisions)]))))
          (testing "resetting the checkpoint"
            (mt/user-http-request :crowberto :post 204 (format "transform/%s/reset-checkpoint" id))
            (is (nil? (t2/select-one-fn :last_checkpoint_value :model/Transform :id id)))
            (is (= before [(audit-rows) (revisions)])))
          (testing "an edit by a user still records"
            (mt/with-current-user (mt/user->id :crowberto)
              (transform.model/update-transforms! [{:id id :name "Renamed"}]))
            (is (= [(inc (first before)) (inc (second before))] [(audit-rows) (revisions)]))))))))

(deftest reverting-transform-keeps-computed-columns-test
  (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/Table {table-id :id} {}
                     :model/Transform {id :id} {:name "Original"}]
        (mt/with-current-user (mt/user->id :crowberto)
          (transform.model/update-transforms! [{:id id :name "Edited"}]))
        (let [revision (t2/select-one :model/Revision :model "Transform" :model_id id {:order-by [[:id :desc]]})]
          (testing "a revision holds no computed column"
            (is (not-any? #(contains? (:object revision) %) [:last_checkpoint_value :target_table_id :table_dependencies])))
          (transform.model/update-transforms! [{:id id :last_checkpoint_value "9" :target_table_id table-id}])
          (mt/with-current-user (mt/user->id :crowberto)
            (transform.model/update-transforms! [{:id id :name "Edited again"}]))
          (testing "reverting an old revision that holds computed columns does not write them back"
            (let [legacy-id (t2/insert-returning-pk! :model/Revision
                                                     {:model "Transform" :model_id id :user_id (mt/user->id :crowberto)
                                                      :object (assoc (:object revision) :last_checkpoint_value "old" :target_table_id nil)
                                                      :is_creation false :is_reversion false})]
              (mt/user-http-request :crowberto :post 200 "revision/revert"
                                    {:entity "transform" :id id :revision_id legacy-id})
              (is (=? {:name "Edited" :last_checkpoint_value "9" :target_table_id table-id}
                      (t2/select-one :model/Transform :id id))))))))))

(deftest reverting-to-a-target-with-separators-is-refused-test
  (testing "POST /api/revision/revert refuses a Revision whose target name has a `.` or a `/` (#75973)"
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-premium-features #{:transforms-basic}
        (mt/with-temp [:model/Transform {id :id} {:name "Original"}]
          (mt/with-current-user (mt/user->id :crowberto)
            (transform.model/update-transforms! [{:id id :name "Edited"}]))
          (let [snapshot (:object (t2/select-one :model/Revision :model "Transform" :model_id id
                                                 {:order-by [[:id :desc]]}))
                stored   (t2/select-one :model/Transform :id id)
                revert   (fn [target status]
                           (let [revision-id (t2/insert-returning-pk! :model/Revision
                                                                      {:model       "Transform"
                                                                       :model_id    id
                                                                       :user_id     (mt/user->id :crowberto)
                                                                       :object      (assoc snapshot :name "Reverted"
                                                                                           :target target)
                                                                       :is_creation false
                                                                       :is_reversion false})]
                             ;; The revert checks permissions on the row merged with the snapshot before it decodes
                             ;; the snapshot, and dev and test instrumentation would refuse that row; production does
                             ;; not instrument.
                             (mu/disable-enforcement
                               (mt/user-http-request :crowberto :post status "revision/revert"
                                                     {:entity "transform" :id id :revision_id revision-id}))))]
            (doseq [target [(assoc (:target stored) :name "reverted.x")
                            (assoc (:target stored) :name "reverted/x")]]
              (testing (pr-str target)
                (is (re-find #"A target schema or table name cannot contain a period or a slash"
                             (str (revert target 400))))
                (is (= (select-keys stored [:name :target])
                       (select-keys (t2/select-one :model/Transform :id id) [:name :target])))))
            (testing "a Revision with an ordinary target name is reverted to"
              (revert (assoc (:target stored) :name "reverted_x") 200)
              (is (=? {:name "Reverted" :target {:name "reverted_x"}}
                      (t2/select-one :model/Transform :id id))))))))))

(deftest transform-entity-id-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "GET and DELETE /api/transform/:id accept an entity id"
      (mt/with-temp [:model/Transform {transform-id :id entity-id :entity_id} {:name "Entity id transform"}]
        (testing "GET"
          (is (=? {:id transform-id :name "Entity id transform"}
                  (mt/user-http-request :crowberto :get 200 (str "transform/" entity-id)))))
        (testing "an unknown entity id is a 404"
          (is (= "Not found."
                 (mt/user-http-request :crowberto :get 404 "transform/aaaaaaaaaaaaaaaaaaaaa"))))
        (testing "DELETE"
          (mt/user-http-request :crowberto :delete 204 (str "transform/" entity-id))
          (is (not (t2/exists? :model/Transform :id transform-id))))))
    (testing "PUT /api/transform/:id accepts an entity id"
      ;; An update checks that the database supports the transform, so it needs a driver that does.
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/with-temp [:model/Transform {transform-id :id entity-id :entity_id}
                       {:name   "Entity id transform"
                        :source {:type  :query
                                 :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                        :target {:type "table"
                                 :name (mt/random-name)}}]
          (is (=? {:id transform-id :name "Renamed by entity id"}
                  (mt/user-http-request :crowberto :put 200 (str "transform/" entity-id)
                                        {:name "Renamed by entity id"}))))))))

(deftest list-transforms-statement-count-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-model-cleanup [:model/Transform]
        (with-transforms-api-users! [user]
          (with-transform-db-perms!
            (let [[few many] (transforms.tu/statements-at-two-sizes
                              (fn [n]
                                (transforms.tu/create-count-test-transforms! n)
                                #(mt/user-http-request user :get 200 "transform")))]
              (is (= few many)))))))))

(deftest list-transforms-different-queries-statement-count-test
  (testing "GET /api/transform runs as many statements for 3 transforms of different SQL as for 9"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-model-cleanup [:model/Transform]
          (with-transforms-api-users! [user]
            (with-transform-db-perms!
              (let [[few many] (transforms.tu/statements-at-two-sizes
                                (fn [n]
                                  (mt/with-current-user (mt/user->id :crowberto)
                                    (transform.model/create-transforms!
                                     (vec (transforms.tu/count-test-transform-rows
                                           n (lib/native-query (mt/metadata-provider) "SELECT 1 AS num")
                                           (fn [i] {:source {:type  :query
                                                             :query (lib/native-query (mt/metadata-provider)
                                                                                      (str "SELECT " i " AS num"))}})))))
                                  #(mt/user-http-request user :get 200 "transform")))]
                (is (= few many))))))))))

(deftest list-transforms-source-readable-matches-single-answer-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-model-cleanup [:model/Transform]
        (with-transforms-api-users! [user]
          (mt/with-temp [:model/Database {other-db-id :id} {:engine :h2}]
            (with-transform-db-perms!
              (mt/with-db-perms-for-group! (perms-group/all-users) other-db-id {:perms/view-data      :blocked
                                                                                :perms/create-queries :no}
                (let [readable-query  (lib/native-query (mt/metadata-provider) "SELECT 1 AS num")
                      forbidden-query (lib/native-query (lib.metadata.jvm/application-database-metadata-provider other-db-id)
                                                        "SELECT 1 AS num")
                      [readable-ids forbidden-ids]
                      (mt/with-current-user (mt/user->id :crowberto)
                        (let [created (transform.model/create-transforms!
                                       (vec (concat (transforms.tu/count-test-transform-rows 2 readable-query nil)
                                                    (map #(update-in % [:target :name] str "_other")
                                                         (transforms.tu/count-test-transform-rows 1 forbidden-query nil)))))]
                          [(into #{} (map :id) (take 2 created)) (into #{} (map :id) (drop 2 created))]))
                      listed          (into {} (map (juxt :id :source_readable))
                                            (mt/user-http-request user :get 200 "transform"))]
                  (is (every? #(true? (get listed %)) readable-ids))
                  (is (every? #(= (= user :crowberto) (get listed %)) forbidden-ids)
                      "a superuser reads every source and a data analyst without access to the database does not"))))))))))

(mt/when-ee-evailable
 (deftest dag-transforms-statement-count-test
   (mt/with-premium-features #{:advanced-permissions :transforms-basic :transforms-python :hosting}
     (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
       (mt/with-model-cleanup [:model/Transform]
         (with-transforms-api-users! [user]
           (with-transform-db-perms!
             (let [[few many] (transforms.tu/statements-at-two-sizes
                               (fn [n]
                                 (let [seed-id (first (transforms.tu/create-count-test-transforms!
                                                       n {:source {:type :python :source-tables [] :body "pass"}}))]
                                   #(mt/user-http-request user :get 200 (format "transform/%d/dag-transforms" seed-id)
                                                          :direction "downstream")))
                               #(t2/update! (t2/table-name :model/Transform) {:table_dependencies nil}))]
               (is (= few many))))))))))

(deftest delete-target-table-uses-write-connection-test
  (mt/test-driver :h2
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-temp [:model/Transform {transform-id :id} {:target {:type     "table"
                                                                     :schema   "PUBLIC"
                                                                     :name     "write_connection_drop_target"
                                                                     :database (mt/id)}}]
          (let [drop-connection-types (atom [])]
            (with-redefs [driver/drop-transform-target! (fn [_driver _database _target]
                                                          (swap! drop-connection-types conj
                                                                 @#'driver.conn/*connection-type*))]
              (mt/user-http-request :crowberto :delete 204 (format "transform/%d/table" transform-id)))
            (is (= [:write-data] @drop-connection-types))))))))

(deftest run-transform-in-worktree-test
  (when config/ee-available?
    (mt/test-driver :h2
      (worktree.tu/with-worktree [worktree-id]
        (mt/with-additional-premium-features #{:transforms-basic}
          (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
            (mdb/with-worktree-scope worktree-id
              (mt/with-temp [:model/Transform {transform-id :id} {}]
                (let [opts (worktree.tu/worktree-request-options worktree-id)]
                  (testing "worktree transform is read and cannot be run"
                    (is (=? {:id transform-id :can_run false}
                            (mt/user-http-request :crowberto :get 200 (format "transform/%d" transform-id) opts))))
                  (testing "run in worktree is refused and starts nothing"
                    (mt/user-http-request :crowberto :post 403 (format "transform/%d/run" transform-id) opts)
                    (is (not (t2/exists? :model/TransformRun :transform_id transform-id))))))
              (mt/with-temp [:model/Transform {transform-id :id} {:target {:type     "table"
                                                                           :schema   "PUBLIC"
                                                                           :name     "worktree_drop_target"
                                                                           :database (mt/id)}}]
                (testing "target table delete in worktree is refused and drops nothing"
                  (let [drops (atom [])]
                    (with-redefs [driver/drop-transform-target! (fn [_driver _database target] (swap! drops conj target))]
                      (mt/user-http-request :crowberto :delete 400 (format "transform/%d/table" transform-id)
                                            (worktree.tu/worktree-request-options worktree-id)))
                    (is (empty? @drops))))))))))))
