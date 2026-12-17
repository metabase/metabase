(ns metabase-enterprise.data-testing.api-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.models.interface :as mi]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.test-util :as perms.tu]
   [metabase.test :as mt]
   [metabase.transforms.test-util :as transforms.tu]
   [toucan2.core :as t2]))

(def ^:private inputs
  [{:table   {:schema "public" :name "people"}
    :format  "rows"
    :columns [{:name "id" :cast_type "INTEGER"} {:name "name" :cast_type "VARCHAR"}]
    :rows    [{"id" 1 "name" "abc"}]}])

(def ^:private expectations
  [{:type "empty" :name "no rows" :sql "SELECT * FROM public.people_summary WHERE id IS NULL"}])

(defn- transform
  "A transform reading the table `inputs` stands in for, writing the table `expectations` reads, so that a test of
  it is one the write endpoints accept."
  []
  {:source {:type  :query
            :query (lib/native-query (mt/metadata-provider) "SELECT id, name FROM public.people")}
   :target {:type "table" :schema "public" :name "people_summary" :database (mt/id)}})

(deftest premium-feature-test
  (testing "every endpoint refuses an instance without the feature"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-temp [:model/Transform     {transform-id :id} {}
                       :model/TransformTest {test-id :id}      {:transform_id transform-id}]
          (let [path (str "ee/transform-test/" test-id)
                body {:transform_id transform-id :name "t" :inputs [] :expectations []}]
            (doseq [request [[:get 402 "ee/transform-test"]
                             [:post 402 "ee/transform-test" body]
                             [:get 402 path]
                             [:put 402 path {:name "t"}]
                             [:delete 402 path]
                             [:post 402 (str path "/run")]]]
              (mt/assert-has-premium-feature-error
               "Transforms Testing"
               (apply mt/user-http-request :crowberto request)))))))))

(deftest run-history-route-removed-test
  (testing "GET /:id/run is gone: run history comes from /api/ee/data-test-run"
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform     {transform-id :id} {}
                     :model/TransformTest {test-id :id}      {:transform_id transform-id}]
        (mt/user-http-request :crowberto :get 404 (str "ee/transform-test/" test-id "/run"))))))

(deftest now-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform {mbql-id :id}   (data-testing.test-util/id-transform :people)
                     :model/Transform {native-id :id} (transform)]
        (mt/with-model-cleanup [:model/TransformTest]
          (let [body    (fn [transform-id]
                          {:transform_id transform-id :name "My test" :inputs inputs :expectations expectations
                           :now          "2026-10-13T09:00:00+09:00"})
                created (mt/user-http-request :crowberto :post 200 "ee/transform-test" (body mbql-id))]
            (testing "POST saves `now` as the moment it names"
              (is (= (t/instant "2026-10-13T00:00:00Z") (t/instant (:now created)))))
            (testing "`now` on a test of a native transform is refused"
              (is (= "transform-test.now-on-native-sql"
                     (:error-code (mt/user-http-request :crowberto :post 501 "ee/transform-test" (body native-id))))))))))))

(deftest put-now-on-native-transform-test-is-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform     {mbql-id :id}        (data-testing.test-util/id-transform :people)
                     :model/Transform     {native-id :id}      (transform)
                     :model/TransformTest {mbql-test-id :id}   {:transform_id mbql-id :inputs inputs :expectations expectations}
                     :model/TransformTest {native-test-id :id} {:transform_id native-id :inputs inputs :expectations expectations}]
        (testing "a PUT that sets only `now` on a test of a native transform is refused, and `now` is not saved"
          (is (= "transform-test.now-on-native-sql"
                 (:error-code (mt/user-http-request :crowberto :put 501 (str "ee/transform-test/" native-test-id)
                                                    {:now "2026-10-13T00:00:00Z"}))))
          (is (nil? (t2/select-one-fn :now :model/TransformTest :id native-test-id))))
        (testing "control: the same PUT on a test of an MBQL transform saves `now`"
          (is (= (t/instant "2026-10-13T00:00:00Z")
                 (t/instant (:now (mt/user-http-request :crowberto :put 200 (str "ee/transform-test/" mbql-test-id)
                                                        {:now "2026-10-13T00:00:00Z"}))))))))))

(deftest crud-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform {transform-id :id} (transform)
                     :model/Transform {other-id :id}     (transform)]
        (let [created (mt/user-http-request :crowberto :post 200 "ee/transform-test"
                                            {:transform_id transform-id
                                             :name         "My test"
                                             :description  "abc"
                                             :inputs       inputs
                                             :expectations expectations})
              path    (str "ee/transform-test/" (:id created))]
          (try
            (testing "POST creates the test as the current user"
              (is (=? {:id           pos-int?
                       :entity_id    string?
                       :transform_id transform-id
                       :creator_id   (mt/user->id :crowberto)
                       :name         "My test"
                       :description  "abc"
                       :inputs       [{:format  "rows"
                                       :columns [{:name "id" :cast_type "INTEGER"} {:name "name" :cast_type "VARCHAR"}]
                                       :rows    [{:id 1 :name "abc"}]}]
                       :expectations expectations}
                      created)))
            (testing "POST of another test of the transform with the name is refused with a 400 naming the test"
              (is (= {:message    (format "This transform already has a test named \"My test\", with id %d." (:id created))
                      :error-code "transform-test.duplicate-name"}
                     (mt/user-http-request :crowberto :post 400 "ee/transform-test"
                                           {:transform_id transform-id
                                            :name         "My test"
                                            :inputs       inputs
                                            :expectations expectations}))))
            (testing "GET returns the test"
              (is (= (assoc created :last_run nil :database_refusal nil :can_run true)
                     (mt/user-http-request :crowberto :get 200 path))))
            (testing "GET / filters by transform"
              (is (= [(:id created)]
                     (map :id (mt/user-http-request :crowberto :get 200 "ee/transform-test" :transform-id transform-id))))
              (is (= [] (mt/user-http-request :crowberto :get 200 "ee/transform-test" :transform-id other-id))))
            (testing "PUT changes only the given keys"
              (is (=? {:name "Renamed" :description "abc" :transform_id other-id}
                      (mt/user-http-request :crowberto :put 200 path {:name "Renamed" :transform_id other-id}))))
            (testing "DELETE removes the test"
              (mt/user-http-request :crowberto :delete 204 path)
              (is (not (t2/exists? :model/TransformTest :id (:id created))))
              (mt/user-http-request :crowberto :get 404 path))
            (finally
              (t2/delete! :model/TransformTest :id (:id created)))))))))

(deftest put-of-a-name-another-test-of-the-transform-has-is-refused-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Transform     {transform-id :id}       {}
                   :model/TransformTest {a :id}                  {:transform_id transform-id :name "A"}
                   :model/TransformTest {b :id b-eid :entity_id} {:transform_id transform-id :name "B"}]
      (let [refused {:message    (format "This transform already has a test named \"A\", with id %d." a)
                     :error-code "transform-test.duplicate-name"}]
        (testing "a rename onto the name of another test of the transform is refused, by id and by entity id"
          (is (= refused (mt/user-http-request :crowberto :put 400 (str "ee/transform-test/" b) {:name "A"})))
          (is (= refused (mt/user-http-request :crowberto :put 400 (str "ee/transform-test/" b-eid) {:name "A"}))))
        (testing "and the refused requests renamed nothing"
          (is (= "B" (t2/select-one-fn :name :model/TransformTest :id b))))
        (testing "control: a rename onto a free name is saved"
          (is (=? {:id b :name "C"} (mt/user-http-request :crowberto :put 200 (str "ee/transform-test/" b) {:name "C"})))
          (is (= "C" (t2/select-one-fn :name :model/TransformTest :id b))))))))

(deftest rows-cells-keep-request-values-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform {transform-id :id} (transform)]
        (let [cells   {"id" 1 "name" "abc" "CODE" "0001" "FLAG" "true" "AMOUNT" "1.50" "RATE" 1.5 "ACTIVE" false "NOTE" nil}
              columns (mapv (fn [column] {:name column :cast_type "VARCHAR"}) (keys cells))
              created (mt/user-http-request :crowberto :post 200 "ee/transform-test"
                                            {:transform_id transform-id
                                             :name         "Cell values"
                                             :inputs       [(assoc (first inputs) :columns columns :rows [cells])]
                                             :expectations [{:type    "equals"
                                                             :name    "cells as written"
                                                             :format  "rows"
                                                             :columns columns
                                                             :rows    [cells]}]})]
          (try
            (testing "strings that read as numbers or booleans stay strings, and other values keep their type"
              (let [expected (update-keys cells keyword)]
                (is (= [expected] (-> created :inputs first :rows)))
                (is (= [expected] (-> created :expectations first :rows)))
                (is (= [expected] (-> (mt/user-http-request :crowberto :get 200 (str "ee/transform-test/" (:id created)))
                                      :inputs first :rows)))))
            (finally
              (t2/delete! :model/TransformTest :id (:id created)))))))))

(deftest write-endpoints-refuse-a-test-that-could-not-run-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform {transform-id :id} (transform)]
        (testing "POST refuses a test the runner would refuse, as that refusal"
          (let [response (mt/user-http-request :crowberto :post 400 "ee/transform-test"
                                               {:transform_id transform-id
                                                :name         "no inputs"
                                                :inputs       []
                                                :expectations expectations})]
            (is (= "transform-test.missing-inputs" (:error-code response)))
            (is (= ["public.people"] (:tables response)))
            (is (not (t2/exists? :model/TransformTest :name "no inputs")))))
        (testing "and an expectation reading a table the test does not stand in for"
          (let [response (mt/user-http-request :crowberto :post 400 "ee/transform-test"
                                               {:transform_id transform-id
                                                :name         "leaky expectation"
                                                :inputs       inputs
                                                :expectations [{:type "empty" :name "leaks"
                                                                :sql  "SELECT * FROM public.orders"}]})]
            (is (= "transform-test.unremapped-reference" (:error-code response)))))
        (testing "PUT refuses an update that would leave the test unrunnable, and changes nothing"
          (mt/with-temp [:model/TransformTest {test-id :id} {:transform_id transform-id
                                                             :name         "My test"
                                                             :inputs       inputs
                                                             :expectations expectations}]
            (let [path     (str "ee/transform-test/" test-id)
                  response (mt/user-http-request :crowberto :put 400 path {:inputs []})]
              (is (= "transform-test.missing-inputs" (:error-code response)))
              (is (= (:inputs (t2/select-one :model/TransformTest :id test-id))
                     (mapv #(update % :format keyword) inputs))))
            (testing "while an update that touches nothing a run reads is let through"
              (is (=? {:name "Renamed"}
                      (mt/user-http-request :crowberto :put 200 (str "ee/transform-test/" test-id)
                                            {:name "Renamed"}))))))))))

(deftest put-checks-a-test-only-when-it-sets-the-transform-or-what-a-run-reads-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform     {transform-id :id} (transform)
                     :model/Transform     {wider-id :id}     (assoc-in (transform) [:source :query]
                                                                       (lib/native-query
                                                                        (mt/metadata-provider)
                                                                        "SELECT id, name, email FROM public.people"))
                     ;; Stored through the model, which does not check a test.
                     :model/TransformTest {broken-id :id}    {:transform_id transform-id
                                                              :name         "No inputs"
                                                              :inputs       []
                                                              :expectations expectations}
                     :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                              :inputs       inputs
                                                              :expectations expectations}]
        (let [broken-path (str "ee/transform-test/" broken-id)
              path        (str "ee/transform-test/" test-id)]
          (testing "premise: the test with no inputs could not run"
            (is (= "transform-test.missing-inputs"
                   (:error-code (mt/user-http-request :crowberto :post 400 (str broken-path "/run"))))))
          (testing "a PUT of its name and description is not checked"
            (is (=? {:name "Renamed" :description "Still no inputs"}
                    (mt/user-http-request :crowberto :put 200 broken-path
                                          {:name "Renamed" :description "Still no inputs"}))))
          (testing "nor is a PUT that sets nothing"
            (is (=? {:name "Renamed"} (mt/user-http-request :crowberto :put 200 broken-path {}))))
          (testing "a PUT that sets only the transform is checked against that transform, and changes nothing"
            (is (=? {:error-code "transform-test.missing-input-columns"}
                    (mt/user-http-request :crowberto :put 400 path {:transform_id wider-id})))
            (is (= transform-id (t2/select-one-fn :transform_id :model/TransformTest :id test-id)))))))))

(deftest no-expectations-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform     {transform-id :id} (transform)
                     :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                              :inputs       inputs
                                                              :expectations expectations}
                     :model/TransformTest {empty-id :id}     {:transform_id transform-id
                                                              :inputs       inputs
                                                              :expectations []}]
        (let [refused (fn [response]
                        (is (= "transform-test.no-expectations" (:error-code response))))]
          (testing "create refuses a test with no expectations"
            (refused (mt/user-http-request :crowberto :post 400 "ee/transform-test"
                                           {:transform_id transform-id :name "t" :inputs inputs :expectations []})))
          (testing "update refuses to remove every expectation"
            (refused (mt/user-http-request :crowberto :put 400 (str "ee/transform-test/" test-id)
                                           {:expectations []})))
          (testing "a saved test with no expectations can still be read"
            (is (=? {:id empty-id :expectations []}
                    (mt/user-http-request :crowberto :get 200 (str "ee/transform-test/" empty-id)))))
          (testing "a saved test with no expectations is refused when it runs"
            (refused (mt/user-http-request :crowberto :post 400 (format "ee/transform-test/%d/run" empty-id)))))))))

(deftest no-expectations-refusal-writes-nothing-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform     {transform-id :id} {:source {:type  :query
                                                                       :query (lib/native-query (mt/metadata-provider)
                                                                                                "SELECT ID FROM public.people")}
                                                              :target {:type     "table"
                                                                       :schema   "public"
                                                                       :name     "people_summary"
                                                                       :database (mt/id)}}
                     :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                              :inputs       inputs
                                                              :expectations expectations}
                     :model/TransformTest {empty-id :id}     {:transform_id transform-id
                                                              :inputs       inputs
                                                              :expectations []}]
        (try
          (testing "a test of the same transform with an expectation runs and passes"
            (is (= "passed" (:status (mt/user-http-request :crowberto :post 200 (format "ee/transform-test/%d/run" test-id))))))
          (testing "a refused create stores no test"
            (let [before (t2/count :model/TransformTest :transform_id transform-id)]
              (mt/user-http-request :crowberto :post "ee/transform-test"
                                    {:transform_id transform-id :name "no expectations" :inputs inputs :expectations []})
              (is (= before (t2/count :model/TransformTest :transform_id transform-id)))))
          (testing "a refused update keeps the stored expectations"
            (mt/user-http-request :crowberto :put (str "ee/transform-test/" test-id) {:expectations []})
            (is (= ["no rows"] (mapv :name (t2/select-one-fn :expectations :model/TransformTest :id test-id)))))
          (testing "a refused saved run records no run"
            (let [before (t2/count :model/DataTestRun :test_type :transform :test_id empty-id)]
              (mt/user-http-request :crowberto :post (format "ee/transform-test/%d/run" empty-id))
              (is (= before (t2/count :model/DataTestRun :test_type :transform :test_id empty-id)))))
          (finally
            (t2/delete! :model/TransformTest :transform_id transform-id :id [:not-in [test-id empty-id]])))))))

(deftest validation-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Transform     {transform-id :id} {}
                   :model/TransformTest {test-id :id}      {:transform_id transform-id}]
      (let [valid {:transform_id transform-id :name "t" :inputs [] :expectations []}]
        (testing "inputs and expectations are required on create"
          (mt/user-http-request :crowberto :post 400 "ee/transform-test" (dissoc valid :inputs :expectations)))
        (testing "rows data needs columns"
          (mt/user-http-request :crowberto :post 400 "ee/transform-test"
                                (assoc valid :inputs [{:table {:name "people"} :format "rows" :rows []}])))
        (testing "expectations need a name"
          (mt/user-http-request :crowberto :post 400 "ee/transform-test"
                                (assoc valid :expectations [{:type "empty" :sql "SELECT 1"}])))
        (testing "transform must exist"
          (mt/user-http-request :crowberto :post 403 "ee/transform-test" (assoc valid :transform_id Integer/MAX_VALUE))
          (mt/user-http-request :crowberto :put 403 (str "ee/transform-test/" test-id) {:transform_id Integer/MAX_VALUE}))))))

(deftest run-transform-test-endpoint-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform {transform-id :id}
                     {:source {:type  :query
                               :query (lib/native-query (mt/metadata-provider) "SELECT id, name FROM public.people")}
                      :target {:type "table" :schema "public" :name "people_summary" :database (mt/id)}}]
        (let [run (fn [expected-status transform-test]
                    (mt/with-temp [:model/TransformTest {test-id :id} (assoc transform-test :transform_id transform-id)]
                      (mt/user-http-request :crowberto :post expected-status (format "ee/transform-test/%d/run" test-id))))
              input {:table {:schema "public" :name "people"} :format :sql :sql "SELECT 1 AS id, 'abc' AS name"}]
          (testing "returns passed when every expectation passes"
            (let [result (run 200 {:inputs       [input]
                                   :expectations [{:type :empty :name "one id" :sql "SELECT * FROM public.people_summary WHERE id <> 1"}]})]
              (is (= "passed" (:status result)))
              (is (= [{:name "one id" :type "empty" :status "passed"}]
                     (:expectations result)))))
          (testing "returns failed when an expectation fails"
            (let [result (run 200 {:inputs       [input]
                                   :expectations [{:type :empty :name "no abc" :sql "SELECT * FROM public.people_summary WHERE name = 'abc'"}]})]
              (is (= "failed" (:status result)))
              (is (= ["no abc"] (mapv :name (:expectations result))))
              (testing "the sample names its cells rather than making the reader zip them"
                (is (= [{:id 1 :name "abc"}] (mapv (comp first :sample) (:expectations result)))))
              (testing "and the columns carry the warehouse's own type for each"
                (is (= [[{:name "id" :database_type "int4"}
                         {:name "name" :database_type "text"}]]
                       (mapv :columns (:expectations result)))))))
          (testing "rejects a test that doesn't replace every table the transform reads"
            (run 400 {:inputs [] :expectations []})))))))

(defn- table-transform
  "A transform whose source is an MBQL query of the Table `table-id` of the Database `db-id`."
  [db-id table-id]
  (let [mp (lib-be/application-database-metadata-provider db-id)]
    {:source {:type :query :query (lib/query mp (lib.metadata/table mp table-id))}
     :target {:type "table" :schema "PUBLIC" :name "OTHER_SUMMARY" :database db-id}}))

(deftest moving-transform-test-needs-native-queries-on-new-source-database-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Database      {other-db :id}     {:engine :h2 :details (:details (mt/db))}
                   :model/Table         {other-table :id}  {:db_id other-db :name "OTHER" :schema "PUBLIC" :active true}
                   :model/Transform     {transform-id :id} (data-testing.test-util/id-transform :people)
                   :model/Transform     other-transform    (table-transform other-db other-table)
                   :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                            :inputs       inputs
                                                            :expectations expectations}]
      (mt/with-data-analyst-role! (mt/user->id :lucky)
        (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms     :yes
                                                                      :perms/create-queries :query-builder-and-native}
          (mt/with-db-perms-for-group! (perms-group/all-users) other-db {:perms/view-data      :unrestricted
                                                                         :perms/create-queries :query-builder}
            (testing "premise: the analyst may edit the test and run the other transform"
              (mt/with-current-user (mt/user->id :lucky)
                (is (true? (boolean (mi/can-write? (t2/hydrate (t2/select-one :model/TransformTest :id test-id)
                                                               :can_write)))))
                (is (true? (boolean (mi/can-query? (t2/hydrate other-transform :can_query)))))))
            (testing "a PUT that moves the test to a transform on a database without native queries is refused"
              (mt/user-http-request :lucky :put 403 (str "ee/transform-test/" test-id)
                                    {:transform_id (:id other-transform)})
              (is (= transform-id (t2/select-one-fn :transform_id :model/TransformTest :id test-id))))))))))

(deftest permissions-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform     {transform-id :id} (data-testing.test-util/id-transform :people)
                     :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                              :inputs       inputs
                                                              :expectations expectations}]
        (let [path  (str "ee/transform-test/" test-id)
              body  {:transform_id transform-id :name "nope" :inputs inputs :expectations expectations}
              refused-writes (fn [user]
                               (mt/user-http-request user :post 403 "ee/transform-test" body)
                               (mt/user-http-request user :put 403 path {:name "nope"})
                               (mt/user-http-request user :delete 403 path))]
          (try
            (testing "users without transform access can't read, change, or run transform tests"
              (mt/user-http-request :rasta :get 403 "ee/transform-test")
              (mt/user-http-request :rasta :get 403 path)
              (mt/user-http-request :rasta :post 403 (str path "/run"))
              (refused-writes :rasta))
            (mt/with-data-analyst-role! (mt/user->id :lucky)
              (testing "data analysts who can read transform can read its tests"
                (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms     :no
                                                                              :perms/create-queries :query-builder}
                  (is (some #{test-id} (map :id (mt/user-http-request :lucky :get 200 "ee/transform-test"))))
                  (mt/user-http-request :lucky :get 200 path)
                  (testing "but may not run them without native access to the source database"
                    (let [runs-before (t2/count :model/DataTestRun :test_type "transform" :test_id test-id)]
                      (mt/user-http-request :lucky :post 403 (str path "/run"))
                      (is (= runs-before (t2/count :model/DataTestRun :test_type "transform" :test_id test-id)))))))
              (testing "data analysts who can read transform and write native queries on its source database can run its tests"
                (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms     :no
                                                                              :perms/create-queries :query-builder-and-native}
                  (is (= "passed" (:status (mt/user-http-request :lucky :post 200 (str path "/run")))))))
              (testing "creating a test needs native access and permission to run the transform, editing or deleting one needs transforms permission"
                (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms     :no
                                                                              :perms/create-queries :query-builder-and-native}
                  (mt/with-model-cleanup [:model/TransformTest]
                    (mt/user-http-request :lucky :post 200 "ee/transform-test" body))
                  (mt/user-http-request :lucky :put 403 path {:name "nope"})
                  (mt/user-http-request :lucky :delete 403 path)))
              (testing "saving or deleting tests needs native access to source database, which transforms permission needs"
                (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/create-queries :query-builder}
                  (refused-writes :lucky)))
              (testing "with both, data analysts can change tests"
                (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms     :yes
                                                                              :perms/create-queries :query-builder-and-native}
                  (is (=? {:name "renamed"} (mt/user-http-request :lucky :put 200 path {:name "renamed"}))))))
            (is (t2/exists? :model/TransformTest :id test-id))
            (finally
              (t2/delete! :model/DataTestRun :initiated_by (mt/user->id :lucky)))))))))

(def ^:private orders-input
  [{:table  {:schema "public" :name "people"}
    :format "sql"
    :sql    "SELECT id FROM public.orders WHERE id <= 3"}])

(deftest save-respects-tables-blocked-by-other-group-test
  (mt/test-driver :postgres
    (testing "tests cannot be saved when another group of caller blocks table of source database"
      (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
        (mt/with-temp [:model/Transform {transform-id :id} (data-testing.test-util/id-transform :people)]
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (perms.tu/with-no-data-perms-for-all-users!
              (perms.tu/with-restored-data-perms-for-group! (:id (perms-group/all-users))
                (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                               :model/PermissionsGroupMembership _              {:group_id group-id :user_id (mt/user->id :lucky)}]
                  (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
                  (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :query-builder-and-native)
                  (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/transforms :yes)
                  (data-perms/set-table-permission! (perms-group/all-users) (mt/id :orders) :perms/view-data :legacy-no-self-service)
                  (data-perms/set-database-permission! group-id (mt/id) :perms/view-data :unrestricted)
                  (data-perms/set-table-permission! group-id (mt/id :orders) :perms/view-data :blocked)
                  (mt/user-http-request :lucky :post 403 "ee/transform-test"
                                        {:transform_id transform-id :name "t" :inputs orders-input :expectations expectations}))))))))))

(deftest update-transform-id-needs-access-to-both-transforms-test
  (mt/test-driver :postgres
    (testing "moving test to another transform needs permission to save tests of both transforms"
      (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
        (mt/with-temp [:model/Database      {other-db-id :id}  {}
                       :model/Transform     {transform-id :id} (data-testing.test-util/id-transform :people)
                       :model/Transform     {other-id :id}     {:source {:type  :query
                                                                         :query (lib/native-query (lib-be/application-database-metadata-provider other-db-id) "SELECT 1")}}
                       :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                                :inputs       inputs
                                                                :expectations expectations}]
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (perms.tu/with-no-data-perms-for-all-users!
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                            :perms/transforms     :yes
                                                                            :perms/create-queries :query-builder-and-native}
                (let [path (str "ee/transform-test/" test-id)]
                  (mt/user-http-request :lucky :put 403 path {:transform_id other-id})
                  (is (= transform-id (t2/select-one-fn :transform_id :model/TransformTest :id test-id)))
                  (is (=? {:name "renamed"} (mt/user-http-request :lucky :put 200 path {:name "renamed"}))))))))))))

(deftest last-run-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Transform        {transform-id :id} {}
                   :model/TransformTest    {test-id :id}      {:transform_id transform-id :name "a"
                                                               :created_at   #t "2025-01-01T00:00:00Z"}
                   :model/TransformTest    {never-id :id}     {:transform_id transform-id :name "b"}
                   :model/DataTestRun _                  {:test_type :transform
                                                          :test_id test-id
                                                          :status            :passed
                                                          :start_time        #t "2026-01-01T10:00:00Z"}
                   :model/DataTestRun {new-id :id}       {:test_type :transform
                                                          :test_id test-id
                                                          :status            :failed
                                                          :start_time        #t "2026-02-01T10:00:00Z"}]
      (testing "the list carries each test's newest run"
        (is (=? [{:id test-id :last_run {:id new-id :status "failed"}}
                 {:id never-id :last_run nil}]
                (mt/user-http-request :crowberto :get 200 "ee/transform-test" :transform-id transform-id))))
      (testing "a single test carries its newest run"
        (is (=? {:id test-id :last_run {:id new-id}}
                (mt/user-http-request :crowberto :get 200 (str "ee/transform-test/" test-id))))))))

(deftest a-test-whose-input-lacks-a-column-the-transform-reads-is-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform     {transform-id :id} (transform)
                     :model/TransformTest {saved-id :id}     {:transform_id transform-id
                                                              :inputs       [(assoc (first inputs)
                                                                                    :columns [{:name "id" :cast_type "INTEGER"}]
                                                                                    :rows    [{"id" 1}])]
                                                              :expectations expectations}]
        (let [id-only [(assoc (first inputs) :columns [{:name "id" :cast_type "INTEGER"}] :rows [{"id" 1}])]]
          (testing "create refuses an input lacking a column the transform reads, naming it"
            (is (=? {:error-code "transform-test.missing-input-columns"
                     :columns    {:public.people ["name"]}}
                    (mt/user-http-request :crowberto :post 400 "ee/transform-test"
                                          {:transform_id transform-id :name "id only" :inputs id-only
                                           :expectations expectations})))
            (is (not (t2/exists? :model/TransformTest :name "id only"))))
          (testing "a saved test with such an input is refused when it runs"
            (is (= "transform-test.missing-input-columns"
                   (:error-code (mt/user-http-request :crowberto :post 400 (str "ee/transform-test/" saved-id "/run"))))))
          (testing "control: an input declaring every column the transform reads is saved"
            (let [created (mt/user-http-request :crowberto :post 200 "ee/transform-test"
                                                {:transform_id transform-id :name "complete" :inputs inputs
                                                 :expectations expectations})]
              (t2/delete! :model/TransformTest :id (:id created)))))))))

(deftest an-input-without-a-schema-is-checked-against-the-table-in-the-default-schema-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform {transform-id :id} (assoc-in (transform) [:source :query]
                                                                   (lib/native-query (mt/metadata-provider)
                                                                                     "SELECT id, name FROM people"))]
        (let [no-schema (fn [& column-names]
                          [{:table   {:name "people"}
                            :format  "rows"
                            :columns (mapv (fn [n] {:name n :cast_type "VARCHAR"}) column-names)
                            :rows    []}])
              create    (fn [status test-name test-inputs]
                          (mt/user-http-request :crowberto :post status "ee/transform-test"
                                                {:transform_id transform-id :name test-name :inputs test-inputs
                                                 :expectations expectations}))]
          (testing "an input naming its table without a schema, lacking a column the transform reads, is refused, naming the column"
            (is (=? {:error-code "transform-test.missing-input-columns"
                     :columns    {:people ["name"]}}
                    (create 400 "id only" (no-schema "id"))))
            (is (not (t2/exists? :model/TransformTest :name "id only"))))
          (testing "control: the same input declaring every column the transform reads is saved"
            (t2/delete! :model/TransformTest :id (:id (create 200 "complete" (no-schema "id" "name"))))))))))

(deftest a-revert-to-a-state-that-an-edit-would-refuse-is-refused-transform-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform {subject-id :id} (transform)]
        ;; Created through the model, which does not validate, so that its creation revision has no inputs. A revision is
        ;; recorded only under a current user.
        (let [test-id     (mt/with-current-user (mt/user->id :crowberto)
                            (:id (first (data-testing.models/create-transform-tests! [{:transform_id subject-id
                                                                                       :name         "No inputs"
                                                                                       :inputs       []
                                                                                       :expectations (mapv #(update % :type keyword) expectations)
                                                                                       :creator_id   (mt/user->id :crowberto)}]))))
              path        (str "ee/transform-test/" test-id)
              creation-id (->> (mt/user-http-request :crowberto :get 200 (str "revision/transform-test/" test-id))
                               (m/find-first :is_creation)
                               :id)]
          (try
            (is (pos-int? creation-id) "premise: the test has a creation revision")
            (mt/user-http-request :crowberto :put 200 path {:inputs inputs})
            (testing "control: an edit back to no inputs is refused"
              (is (=? {:error-code "transform-test.missing-inputs"}
                      (mt/user-http-request :crowberto :put 400 path {:inputs []}))))
            (testing "a revert to the creation revision is refused the same way, and leaves the inputs"
              (is (=? {:error-code "transform-test.missing-inputs"}
                      (mt/user-http-request :crowberto :post 400 "revision/revert"
                                            {:entity "transform-test" :id test-id :revision_id creation-id})))
              (is (= 1 (count (:inputs (t2/select-one :model/TransformTest :id test-id))))))
            (testing "a revert of the name alone is not validated, so it succeeds where an edit of the inputs is refused"
              (let [revision-id (-> (mt/user-http-request :crowberto :get 200 (str "revision/transform-test/" test-id))
                                    first
                                    :id)]
                (mt/user-http-request :crowberto :put 200 path {:name "Renamed"})
                ;; The transform now reads a column that the inputs lack.
                (t2/update! :model/Transform :id subject-id
                            {:source {:type  :query
                                      :query (lib/native-query (mt/metadata-provider)
                                                               "SELECT id, name, email FROM public.people")}})
                (testing "premise: an edit of the inputs is refused"
                  (is (=? {:error-code "transform-test.missing-input-columns"}
                          (mt/user-http-request :crowberto :put 400 path {:inputs (data-testing.test-util/changed-inputs inputs)}))))
                (mt/user-http-request :crowberto :post 200 "revision/revert"
                                      {:entity "transform-test" :id test-id :revision_id revision-id})
                (is (= "No inputs" (t2/select-one-fn :name :model/TransformTest :id test-id)))))
            (finally
              (t2/delete! :model/TransformTest :id test-id))))))))

(deftest transform-test-entity-id-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (testing "GET, PUT and DELETE /api/ee/transform-test/:id accept an entity id"
      (mt/with-temp [:model/Transform     {transform-id :id}                  {}
                     :model/TransformTest {test-id :id entity-id :entity_id} {:transform_id transform-id
                                                                              :name         "Entity id test"}]
        (testing "GET"
          (is (=? {:id test-id :name "Entity id test"}
                  (mt/user-http-request :crowberto :get 200 (str "ee/transform-test/" entity-id)))))
        (testing "PUT"
          (is (=? {:id test-id :name "Renamed by entity id"}
                  (mt/user-http-request :crowberto :put 200 (str "ee/transform-test/" entity-id)
                                        {:name "Renamed by entity id"}))))
        (testing "an unknown entity id is a 404"
          (is (= "Not found."
                 (mt/user-http-request :crowberto :get 404 "ee/transform-test/aaaaaaaaaaaaaaaaaaaaa"))))
        (testing "DELETE"
          (mt/user-http-request :crowberto :delete 204 (str "ee/transform-test/" entity-id))
          (is (not (t2/exists? :model/TransformTest :id test-id))))))))

(deftest list-transform-tests-statement-count-test
  (data-testing.test-util/with-transforms-enabled #{:transforms-testing :transforms :transforms-basic :advanced-permissions}
    (mt/with-model-cleanup [:model/Transform :model/TransformTest]
      (mt/with-data-analyst-role! (mt/user->id :lucky)
        (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms     :yes
                                                                      :perms/create-queries :query-builder-and-native}
          (doseq [user [:crowberto :lucky]]
            (testing (str "as " (name user))
              (let [[few many] (transforms.tu/statements-at-two-sizes
                                (fn [n]
                                  (doseq [transform-id (transforms.tu/create-count-test-transforms! n)]
                                    (t2/insert! :model/TransformTest
                                                (merge (mt/with-temp-defaults :model/TransformTest)
                                                       {:transform_id transform-id})))
                                  #(mt/user-http-request user :get 200 "ee/transform-test")))]
                (is (= few many))))))))))

(deftest a-test-with-a-statement-the-parser-keeps-as-text-is-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (let [call           "CALL data_test_no_such_procedure()"
            transform-of   (fn [sql]
                             (assoc-in (transform) [:source :query] (lib/native-query (mt/metadata-provider) sql)))
            calls          (fn [sql]
                             [{:type "empty" :name "calls" :sql sql}])
            refused        (fn [whose word]
                             {:error-code "transform-test.unreadable-statement"
                              :statements [word]
                              :message    (data-testing.test-util/unreadable-statement-message whose word)})
            transform-runs #(t2/count :model/DataTestRun :test_type "transform")]
        (mt/with-temp [:model/Transform {transform-id :id} (transform)
                       :model/Transform {call-id :id}      (transform-of call)
                       :model/Transform {after-id :id}     (transform-of (str "SELECT id, name FROM public.people; " call))]
          (mt/with-model-cleanup [:model/TransformTest]
            (let [body          (fn [id]
                                  {:transform_id id :name "My test" :inputs inputs :expectations expectations})
                  {test-id :id} (mt/user-http-request :crowberto :post 200 "ee/transform-test" (body transform-id))
                  path          (str "ee/transform-test/" test-id)
                  tests-before  (t2/count :model/TransformTest)]
              (try
                (testing "control: a test of a SELECT, with an expectation that is a SELECT, is saved and runs"
                  (is (=? {:status "passed"} (mt/user-http-request :crowberto :post 200 (str path "/run")))))
                (testing "the save refuses a test of a transform whose SQL is such a statement"
                  (is (= (refused "the query under test" "CALL")
                         (mt/user-http-request :crowberto :post 400 "ee/transform-test"
                                               (assoc (body call-id) :inputs [])))))
                (testing "and of a transform whose SQL holds one after a SELECT"
                  (is (= (refused "the query under test" "CALL")
                         (mt/user-http-request :crowberto :post 400 "ee/transform-test" (body after-id)))))
                (testing "the save refuses an expectation whose SQL is, or holds, such a statement, naming the expectation"
                  (is (= (refused "expectation \"calls\"" "CALL")
                         (mt/user-http-request :crowberto :post 400 "ee/transform-test"
                                               (assoc (body transform-id) :expectations (calls call)))))
                  (is (= (refused "expectation \"calls\"" "CALL")
                         (mt/user-http-request :crowberto :post 400 "ee/transform-test"
                                               (assoc (body transform-id)
                                                      :expectations (calls (str (:sql (first expectations)) "; " call))))))
                  (is (= (refused "expectation \"calls\"" "SHOW")
                         (mt/user-http-request :crowberto :post 400 "ee/transform-test"
                                               (assoc (body transform-id) :expectations (calls "SHOW search_path"))))))
                (testing "an update that gives the test such an expectation is refused, and the test keeps its expectations"
                  (is (= (refused "expectation \"calls\"" "CALL")
                         (mt/user-http-request :crowberto :put 400 path {:expectations (calls call)})))
                  (is (= ["no rows"] (map :name (t2/select-one-fn :expectations :model/TransformTest :id test-id)))))
                (testing "the refused saves stored no test"
                  (is (= tests-before (t2/count :model/TransformTest))))
                (testing "the run of a stored test is refused the same way, and records no run"
                  (mt/with-temp [:model/TransformTest {of-call :id} {:transform_id call-id
                                                                     :inputs       []
                                                                     :expectations expectations}
                                 :model/TransformTest {calling :id} {:transform_id transform-id
                                                                     :inputs       inputs
                                                                     :expectations (calls call)}]
                    (let [runs-before (transform-runs)]
                      (is (= (refused "the query under test" "CALL")
                             (mt/user-http-request :crowberto :post 400 (format "ee/transform-test/%d/run" of-call))))
                      (is (= (refused "expectation \"calls\"" "CALL")
                             (mt/user-http-request :crowberto :post 400 (format "ee/transform-test/%d/run" calling))))
                      (is (= runs-before (transform-runs))))))
                (finally
                  (t2/delete! :model/DataTestRun :test_type "transform" :test_id test-id))))))))))

(deftest a-test-with-input-sql-that-holds-a-statement-the-parser-keeps-as-text-is-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (let [one            "SELECT 1 AS id, 'abc' AS name"
            calling        (str one "; CALL data_test_no_such_procedure()")
            input          (fn [sql]
                             [{:table {:schema "public" :name "people"} :format "sql" :sql sql}])
            refused        {:error-code "transform-test.unreadable-statement"
                            :statements ["CALL"]
                            :message    (data-testing.test-util/unreadable-input-statement-message "public.people" "CALL")}
            transform-runs #(t2/count :model/DataTestRun :test_type "transform")]
        (mt/with-temp [:model/Transform {transform-id :id} (transform)]
          (mt/with-model-cleanup [:model/TransformTest]
            (let [body          (fn [sql]
                                  {:transform_id transform-id :name "My test" :inputs (input sql) :expectations expectations})
                  {test-id :id} (mt/user-http-request :crowberto :post 200 "ee/transform-test" (body one))
                  tests-before  (t2/count :model/TransformTest)]
              (try
                (testing "control: a test whose input is the rows of a SELECT is saved and runs"
                  (is (=? {:status "passed"}
                          (mt/user-http-request :crowberto :post 200 (format "ee/transform-test/%d/run" test-id)))))
                (testing "the save refuses an input whose SQL holds such a statement after a SELECT, naming the input"
                  (is (= refused (mt/user-http-request :crowberto :post 400 "ee/transform-test" (body calling))))
                  (is (= tests-before (t2/count :model/TransformTest))))
                (testing "the run of a stored test with such an input is refused, and records no run"
                  (mt/with-temp [:model/TransformTest {stored :id} (dissoc (body calling) :name)]
                    (let [runs-before (transform-runs)]
                      (is (= refused
                             (mt/user-http-request :crowberto :post 400 (format "ee/transform-test/%d/run" stored))))
                      (is (= runs-before (transform-runs))))))
                (finally
                  (t2/delete! :model/DataTestRun :test_type "transform" :test_id test-id))))))))))
