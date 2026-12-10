(ns metabase-enterprise.data-testing.fixture-api-test
  "`/api/ee/test-fixture`."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private columns
  [{:name "ID" :cast_type "INTEGER"} {:name "TOTAL" :cast_type "DECIMAL(10,2)"}])

(def ^:private rows
  [{"ID" 1 "TOTAL" 9.99} {"ID" 2 "TOTAL" nil}])

(defn- body
  [fixture-name]
  {:name fixture-name :format "rows" :columns columns :rows rows})

(deftest premium-feature-test
  (testing "every endpoint refuses an instance without the feature"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/TestFixture {fixture-id :id} {}]
        (let [path (str "ee/test-fixture/" fixture-id)]
          (doseq [request [[:get 402 "ee/test-fixture"]
                           [:post 402 "ee/test-fixture" (body "f")]
                           [:get 402 path]
                           [:get 402 (str path "/tests")]
                           [:put 402 path {:name "g"}]
                           [:delete 402 path]]]
            (mt/assert-has-premium-feature-error
             "Transforms Testing"
             (apply mt/user-http-request :crowberto request))))))))

(deftest crud-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-model-cleanup [:model/TestFixture]
      (let [created (mt/user-http-request :crowberto :post 200 "ee/test-fixture" (body "orders two rows"))
            path    (str "ee/test-fixture/" (:id created))]
        (testing "POST creates the fixture as the current user, with its columns and rows as sent"
          (is (=? {:id         pos-int?
                   :entity_id  string?
                   :name       "orders two rows"
                   :format     "rows"
                   :columns    [{:name "ID" :cast_type "INTEGER"} {:name "TOTAL" :cast_type "DECIMAL(10,2)"}]
                   :rows       [{:ID 1 :TOTAL 9.99} {:ID 2 :TOTAL nil}]
                   :creator_id (mt/user->id :crowberto)}
                  created)))
        (testing "GET returns it, and GET / lists it"
          (is (= created (mt/user-http-request :crowberto :get 200 path)))
          (is (some #{created} (mt/user-http-request :crowberto :get 200 "ee/test-fixture"))))
        (testing "PUT changes only the keys given"
          (is (=? {:name "renamed" :columns [{:name "ID"} {:name "TOTAL"}]}
                  (mt/user-http-request :crowberto :put 200 path {:name "renamed"}))))
        (testing "PUT replaces the rows, which must carry the fixture's columns"
          (is (=? {:rows [{:ID 3 :TOTAL 1}]}
                  (mt/user-http-request :crowberto :put 200 path {:rows [{"ID" 3 "TOTAL" 1}]})))
          (is (str/includes? (str (mt/user-http-request :crowberto :put 400 path {:rows [{"ID" 4}]}))
                             "TOTAL"))
          (is (=? {:rows [{:ID 3 :TOTAL 1}]} (mt/user-http-request :crowberto :get 200 path))
              "the refused update changed nothing"))
        (testing "PUT of columns and rows together replaces both"
          (is (=? {:columns [{:name "ID"}] :rows [{:ID 5}]}
                  (mt/user-http-request :crowberto :put 200 path {:columns [{:name "ID" :cast_type "INTEGER"}]
                                                                  :rows    [{"ID" 5}]}))))
        (testing "DELETE removes it"
          (mt/user-http-request :crowberto :delete 204 path)
          (is (not (t2/exists? :model/TestFixture :id (:id created))))
          (mt/user-http-request :crowberto :get 404 path))))))

(deftest refused-bodies-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/TestFixture {fixture-id :id} {:name "taken"}
                   :model/TestFixture {other-id :id}   {:name "other"}]
      (let [fixtures (t2/count :model/TestFixture)]
        (testing "a row that does not carry exactly the declared columns is refused"
          (mt/user-http-request :crowberto :post 400 "ee/test-fixture" (assoc (body "f") :rows [{"ID" 1}]))
          (mt/user-http-request :crowberto :post 400 "ee/test-fixture" (assoc (body "f") :rows [{"ID" 1 "TOTAL" 1 "X" 1}])))
        (testing "a fixture with no columns is refused"
          (mt/user-http-request :crowberto :post 400 "ee/test-fixture" (assoc (body "f") :columns [] :rows [])))
        (testing "a format other than rows is refused"
          (mt/user-http-request :crowberto :post 400 "ee/test-fixture" (assoc (body "f") :format "sql")))
        (testing "a name another fixture has is refused, on create and on rename"
          (is (str/includes? (str (mt/user-http-request :crowberto :post 400 "ee/test-fixture" (body "taken"))) "taken"))
          (mt/user-http-request :crowberto :put 400 (str "ee/test-fixture/" other-id) {:name "taken"}))
        (testing "control: a fixture keeps its own name on update"
          (mt/user-http-request :crowberto :put 200 (str "ee/test-fixture/" fixture-id) {:name "taken"}))
        (testing "nothing was created"
          (is (= fixtures (t2/count :model/TestFixture))))))))

(defn- naming
  "Inputs that name the fixture with `entity-id`."
  [entity-id]
  [{:table {:schema "PUBLIC" :name "ORDERS"} :format :fixture :fixture_id entity-id}])

(deftest tests-using-fixture-test
  (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
    (mt/with-temp [:model/TestFixture {used-id :id used-eid :entity_id} {:name "used"}
                   :model/TestFixture {free-id :id}                     {:name "free"}
                   :model/TestFixture {other-eid :entity_id}            {:name "other"}
                   :model/Card        {card-id :id}                     {}
                   :model/Transform   {transform-id :id}                {}
                   :model/Segment     {segment-id :id}                  (data-testing.test-util/segment-on (mt/id :people) "A segment")
                   :model/Measure     {measure-id :id}                  (data-testing.test-util/measure-on (mt/id :orders) "A measure")
                   :model/TransformTest {transform-test-id :id}         {:transform_id transform-id
                                                                         :name         "Orders check"
                                                                         :inputs       (naming used-eid)}
                   :model/CardTest    {card-test-id :id}                {:card_id card-id
                                                                         :name    "Revenue check"
                                                                         :inputs  (naming used-eid)}
                   :model/SegmentTest {segment-test-id :id}             {:segment_id segment-id
                                                                         :name       "People check"
                                                                         :inputs     (naming used-eid)}
                   :model/MeasureTest {measure-test-id :id}             {:measure_id measure-id
                                                                         :name       "Total check"
                                                                         :inputs     (naming used-eid)}
                   :model/CardTest    _                                 {:card_id card-id
                                                                         :name    "Names another fixture"
                                                                         :inputs  (naming other-eid)}]
      (testing "GET /:id/tests lists the tests that name the fixture, by type and then by name, each with what it tests"
        (is (= {:tests                 [{:test_type "card" :id card-test-id :name "Revenue check" :subject_id card-id}
                                        {:test_type  "measure"
                                         :id         measure-test-id
                                         :name       "Total check"
                                         :subject_id measure-id
                                         :table_id   (mt/id :orders)}
                                        {:test_type  "segment"
                                         :id         segment-test-id
                                         :name       "People check"
                                         :subject_id segment-id
                                         :table_id   (mt/id :people)}
                                        {:test_type  "transform"
                                         :id         transform-test-id
                                         :name       "Orders check"
                                         :subject_id transform-id}]
                :unreadable_test_count 0}
               (mt/user-http-request :crowberto :get 200 (str "ee/test-fixture/" used-id "/tests")))))
      (testing "a fixture that no test names lists none, though other tests name other fixtures"
        (is (= {:tests [] :unreadable_test_count 0}
               (mt/user-http-request :crowberto :get 200 (str "ee/test-fixture/" free-id "/tests")))))
      (testing "a fixture that does not exist is a 404"
        (mt/user-http-request :crowberto :get 404 (str "ee/test-fixture/" Integer/MAX_VALUE "/tests"))))))

(deftest tests-using-fixture-counts-unreadable-tests-test
  (mt/with-premium-features data-testing.test-util/data-analyst-features
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection  {coll-id :id}                           {}
                     :model/Collection  {hidden-coll-id :id}                    {}
                     :model/Card        {card-id :id}                           {:collection_id coll-id}
                     :model/Card        {hidden-card-id :id}                    {:collection_id hidden-coll-id}
                     :model/TestFixture {fixture-id :id fixture-eid :entity_id} {:name "used"}
                     :model/CardTest    {test-id :id}                           {:card_id card-id
                                                                                 :name    "Visible check"
                                                                                 :inputs  (naming fixture-eid)}
                     :model/CardTest    {hidden-test-id :id}                    {:card_id hidden-card-id
                                                                                 :name    "Hidden check"
                                                                                 :inputs  (naming fixture-eid)}]
        (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
        (let [path (str "ee/test-fixture/" fixture-id "/tests")]
          (testing "control: an admin reads both tests"
            (is (= {:tests                 [{:test_type "card" :id hidden-test-id :name "Hidden check" :subject_id hidden-card-id}
                                            {:test_type "card" :id test-id :name "Visible check" :subject_id card-id}]
                    :unreadable_test_count 0}
                   (mt/user-http-request :crowberto :get 200 path))))
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (testing "a user who cannot read one of the tests gets the test they read, and the number of the others"
              (is (= {:tests                 [{:test_type "card" :id test-id :name "Visible check" :subject_id card-id}]
                      :unreadable_test_count 1}
                     (mt/user-http-request :lucky :get 200 path))))))))))

(deftest delete-in-use-test
  ;; A transform test is readable only where transforms are enabled.
  (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
    (mt/with-temp [:model/TestFixture {used-id :id used-eid :entity_id} {:name "used"}
                   :model/TestFixture {free-id :id}                     {:name "free"}
                   :model/TestFixture {other-eid :entity_id}            {:name "other"}
                   :model/Card        {card-id :id}                     {}
                   :model/Transform   {transform-id :id}                {}
                   :model/CardTest    {card-test-id :id}                {:card_id card-id
                                                                         :name    "Revenue check"
                                                                         :inputs  (naming used-eid)}
                   :model/TransformTest {transform-test-id :id}         {:transform_id transform-id
                                                                         :name         "Orders check"
                                                                         :inputs       (naming used-eid)}
                   :model/CardTest    _                                 {:card_id card-id
                                                                         :name    "Names another fixture"
                                                                         :inputs  (naming other-eid)}]
      (testing "a fixture that tests name is not deleted, and the refusal names every such test"
        (is (=? {:message               #"(?s).*Revenue check.*"
                 :tests                 [{:test_type "card" :id card-test-id :name "Revenue check"}
                                         {:test_type "transform" :id transform-test-id :name "Orders check"}]
                 :unreadable_test_count 0}
                (mt/user-http-request :crowberto :delete 400 (str "ee/test-fixture/" used-id))))
        (is (t2/exists? :model/TestFixture :id used-id)))
      (testing "control: a fixture that no test names is deleted, though other tests name other fixtures"
        (mt/user-http-request :crowberto :delete 204 (str "ee/test-fixture/" free-id))
        (is (not (t2/exists? :model/TestFixture :id free-id))))
      (testing "once no test names the fixture, it is deleted"
        (t2/delete! :model/CardTest :id card-test-id)
        (t2/delete! :model/TransformTest :id transform-test-id)
        (mt/user-http-request :crowberto :delete 204 (str "ee/test-fixture/" used-id))
        (is (not (t2/exists? :model/TestFixture :id used-id)))))))

(deftest delete-in-use-lists-readable-tests-test
  (mt/with-premium-features data-testing.test-util/data-analyst-features
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection  {coll-id :id}                     {}
                     :model/Collection  {hidden-coll-id :id}              {}
                     :model/Card        {card-id :id}                     {:collection_id coll-id}
                     :model/Card        {hidden-card-id :id}              {:collection_id hidden-coll-id}
                     :model/TestFixture {fixture-id :id fixture-eid :entity_id} {:name "used"}
                     :model/CardTest    {test-id :id}                     {:card_id card-id
                                                                           :name    "Visible check"
                                                                           :inputs  (naming fixture-eid)}
                     :model/CardTest    {hidden-test-id :id}              {:card_id hidden-card-id
                                                                           :name    "Hidden check"
                                                                           :inputs  (naming fixture-eid)}]
        (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
        (let [path (str "ee/test-fixture/" fixture-id)]
          (testing "control: an admin reads both tests, so the refusal lists both and counts no others"
            (let [refusal (mt/user-http-request :crowberto :delete 400 path)]
              (is (=? [{:id hidden-test-id :name "Hidden check"} {:id test-id :name "Visible check"}]
                      (:tests refusal)))
              (is (= 0 (:unreadable_test_count refusal)))))
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (testing "a user who cannot read one of the tests gets the test they read, and the number of the others"
              (let [refusal (mt/user-http-request :lucky :delete 400 path)]
                (is (=? [{:test_type "card" :id test-id :name "Visible check"}] (:tests refusal)))
                (is (= 1 (:unreadable_test_count refusal)))
                (testing "and the message does not name the test they cannot read"
                  (is (str/includes? (:message refusal) "Visible check"))
                  (is (not (str/includes? (:message refusal) "Hidden check"))))))
            (is (t2/exists? :model/TestFixture :id fixture-id))))))))

(deftest permissions-test
  (mt/with-premium-features data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/TestFixture {fixture-id :id} {:name "Fixture"}]
      (let [path (str "ee/test-fixture/" fixture-id)]
        (testing "a user who cannot enter Data Studio is refused by every endpoint"
          (doseq [request [[:get 403 "ee/test-fixture"]
                           [:post 403 "ee/test-fixture" (body "f")]
                           [:get 403 path]
                           [:get 403 (str path "/tests")]
                           [:put 403 path {:name "t"}]
                           [:delete 403 path]]]
            (apply mt/user-http-request :rasta request)))
        (mt/with-data-analyst-role! (mt/user->id :lucky)
          (mt/with-model-cleanup [:model/TestFixture]
            (testing "a Data Studio user reads, creates, edits and deletes fixtures"
              (mt/user-http-request :lucky :get 200 path)
              (mt/user-http-request :lucky :get 200 (str path "/tests"))
              (mt/user-http-request :lucky :post 200 "ee/test-fixture" (body "by lucky"))
              (mt/user-http-request :lucky :put 200 path {:name "Edited"})
              (mt/user-http-request :lucky :delete 204 path))))))))

(deftest read-only-remote-sync-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/TestFixture fixture {:name "Fixture"}]
      (remote-sync.tu/with-remote-sync ["file:///nonexistent/remote-sync-test-fixture" :read-only]
        (let [path (str "ee/test-fixture/" (:id fixture))]
          (testing "on a read-only instance, a superuser cannot create, update, or delete a fixture"
            (mt/user-http-request :crowberto :post 403 "ee/test-fixture" (body "New"))
            (mt/user-http-request :crowberto :put 403 path {:name "Renamed"})
            (mt/user-http-request :crowberto :delete 403 path)
            (is (= "Fixture" (t2/select-one-fn :name :model/TestFixture :id (:id fixture)))))
          (testing "but can read it"
            (mt/user-http-request :crowberto :get 200 path)))))))

(deftest audit-events-test
  (mt/with-premium-features #{:audit-app :transforms-testing}
    (mt/with-model-cleanup [:model/TestFixture]
      (let [{id :id} (mt/user-http-request :crowberto :post 200 "ee/test-fixture" (body "Audited"))]
        (testing "create names the acting user and the fixture, and redacts its rows"
          (is (=? {:model_id id
                   :user_id  (mt/user->id :crowberto)
                   :details  {:name "Audited" :format "rows"}
                   :topic    :test-fixture-create
                   :model    "TestFixture"}
                  (mt/latest-audit-log-entry :test-fixture-create id)))
          (is (not (str/includes? (str (mt/latest-audit-log-entry :test-fixture-create id)) "9.99"))))
        (testing "update names the changed fields"
          (mt/user-http-request :crowberto :put 200 (str "ee/test-fixture/" id) {:name "Renamed"})
          (is (=? {:details {:previous {:name "Audited"} :new {:name "Renamed"}}
                   :topic   :test-fixture-update}
                  (mt/latest-audit-log-entry :test-fixture-update id))))
        (testing "delete is audited"
          (mt/user-http-request :crowberto :delete 204 (str "ee/test-fixture/" id))
          (is (=? {:topic :test-fixture-delete :details {:name "Renamed"}}
                  (mt/latest-audit-log-entry :test-fixture-delete id))))))))
