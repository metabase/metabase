(ns metabase-enterprise.data-testing.fixture-api-test
  "`/api/ee/test-fixture`."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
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

(deftest delete-in-use-test
  (mt/with-premium-features #{:transforms-testing}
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
        (is (=? {:message #"(?s).*Revenue check.*"
                 :tests   [{:test_type "card" :id card-test-id :name "Revenue check"}
                           {:test_type "transform" :id transform-test-id :name "Orders check"}]}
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

(deftest permissions-test
  (mt/with-premium-features data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/TestFixture {fixture-id :id} {:name "Fixture"}]
      (let [path (str "ee/test-fixture/" fixture-id)]
        (testing "a user who cannot enter Data Studio is refused by every endpoint"
          (doseq [request [[:get 403 "ee/test-fixture"]
                           [:post 403 "ee/test-fixture" (body "f")]
                           [:get 403 path]
                           [:put 403 path {:name "t"}]
                           [:delete 403 path]]]
            (apply mt/user-http-request :rasta request)))
        (mt/with-data-analyst-role! (mt/user->id :lucky)
          (mt/with-model-cleanup [:model/TestFixture]
            (testing "a Data Studio user reads, creates, edits and deletes fixtures"
              (mt/user-http-request :lucky :get 200 path)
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
        (testing "update names the changed columns"
          (mt/user-http-request :crowberto :put 200 (str "ee/test-fixture/" id) {:name "Renamed"})
          (is (=? {:details {:previous {:name "Audited"} :new {:name "Renamed"}}
                   :topic   :test-fixture-update}
                  (mt/latest-audit-log-entry :test-fixture-update id))))
        (testing "delete is audited"
          (mt/user-http-request :crowberto :delete 204 (str "ee/test-fixture/" id))
          (is (=? {:topic :test-fixture-delete :details {:name "Renamed"}}
                  (mt/latest-audit-log-entry :test-fixture-delete id))))))))
