(ns metabase-enterprise.data-testing.suite-api-test
  "`/api/ee/test-suite`."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.data-testing.models.test-suite :as test-suite]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.lib.core :as lib]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest premium-feature-test
  (testing "every CRUD endpoint refuses an instance without the feature"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/TestSuite {suite-id :id} {}]
        (let [path (str "ee/test-suite/" suite-id)]
          (doseq [request [[:get 402 "ee/test-suite"]
                           [:post 402 "ee/test-suite" {:name "s" :members []}]
                           [:get 402 path]
                           [:put 402 path {:name "t"}]
                           [:delete 402 path]]]
            (mt/assert-has-premium-feature-error
             "Transforms Testing"
             (apply mt/user-http-request :crowberto request))))))))

(deftest crud-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-temp [:model/Card     {card-id :id}  {}
                   :model/CardTest {test-a :id
                                    eid-a  :entity_id} {:card_id card-id :name "A"}
                   :model/CardTest {test-b :id
                                    eid-b  :entity_id} {:card_id card-id :name "B"}]
      (let [created (mt/user-http-request :crowberto :post 200 "ee/test-suite"
                                          {:name        "Nightly"
                                           :description "abc"
                                           :members     [{:test_type "card" :test_id test-b}
                                                         {:test_type "card" :test_id test-a}]})
            path    (str "ee/test-suite/" (:id created))]
        (try
          (testing "POST creates the suite as the current user, with its members in the order given"
            (is (=? {:id          pos-int?
                     :entity_id   string?
                     :name        "Nightly"
                     :description "abc"
                     :creator_id  (mt/user->id :crowberto)
                     :members     [{:test_type "card" :test_entity_id eid-b :test_id test-b :name "B"
                                    :subject_id card-id :position 0 :status "readable"}
                                   {:test_type "card" :test_entity_id eid-a :test_id test-a :name "A"
                                    :subject_id card-id :position 1 :status "readable"}]}
                    created)))
          (testing "GET returns the suite"
            (is (= created (mt/user-http-request :crowberto :get 200 path))))
          (testing "GET / lists it"
            (is (some #{created} (mt/user-http-request :crowberto :get 200 "ee/test-suite"))))
          (testing "PUT without members changes only the given keys"
            (is (=? {:name "Renamed" :description "abc" :members [{:test_id test-b} {:test_id test-a}]}
                    (mt/user-http-request :crowberto :put 200 path {:name "Renamed"}))))
          (testing "PUT with members replaces them, in the new order, by id or by entity id"
            (is (=? {:members [{:test_id test-a :position 0} {:test_id test-b :position 1}]}
                    (mt/user-http-request :crowberto :put 200 path
                                          {:members [{:test_type "card" :test_entity_id eid-a}
                                                     {:test_type "card" :test_id test-b}]})))
            (is (= [[:card eid-a]] (do (mt/user-http-request :crowberto :put 200 path
                                                             {:members [{:test_type "card" :test_id test-a}]})
                                       (data-testing.test-util/member-refs (:id created))))))
          (testing "DELETE removes the suite and its members"
            (mt/user-http-request :crowberto :delete 204 path)
            (is (not (t2/exists? :model/TestSuite :id (:id created))))
            (is (= [] (data-testing.test-util/member-refs (:id created))))
            (mt/user-http-request :crowberto :get 404 path))
          (finally
            (t2/delete! :model/TestSuite :id (:id created))))))))

(deftest refused-members-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-temp [:model/Card      {card-id :id}             {}
                   :model/CardTest  {test-id :id
                                     eid     :entity_id}      {:card_id card-id}
                   :model/TestSuite {suite-id :id}            {}]
      (let [missing-id (inc (t2/select-one-fn :max-id [:model/CardTest [[:max :id] :max-id]]))
            path       (str "ee/test-suite/" suite-id)
            suites     (t2/count :model/TestSuite)]
        (testing "a test id that names no test is refused"
          (mt/user-http-request :crowberto :post 400 "ee/test-suite"
                                {:name "s" :members [{:test_type "card" :test_id missing-id}]})
          (mt/user-http-request :crowberto :put 400 path {:members [{:test_type "card" :test_id missing-id}]}))
        (testing "an entity id that names no test and no member of the suite is refused"
          (mt/user-http-request :crowberto :put 400 path {:members [{:test_type "card" :test_entity_id (u/generate-nano-id)}]}))
        (testing "a test of another type with the same entity id is a different test"
          (mt/user-http-request :crowberto :put 400 path {:members [{:test_type "transform" :test_entity_id eid}]}))
        (testing "a test named once by id and once by entity id is refused as a duplicate"
          (mt/user-http-request :crowberto :put 400 path {:members [{:test_type "card" :test_id test-id}
                                                                    {:test_type "card" :test_entity_id eid}]}))
        (testing "a member with both an id and an entity id is refused"
          (mt/user-http-request :crowberto :put 400 path {:members [{:test_type "card" :test_id test-id :test_entity_id eid}]}))
        (testing "nothing was written: no suite was created, and no member was written to the suite"
          (is (= suites (t2/count :model/TestSuite)))
          (is (= [] (data-testing.test-util/member-refs suite-id))))))))

(deftest missing-members-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-temp [:model/Card      {card-id :id}        {}
                   :model/CardTest  {test-id :id}        {:card_id card-id}
                   :model/TestSuite {suite-id :id}       {}]
      ;; A suite pulled from git can name a test this instance lacks.
      (let [missing-eid (u/generate-nano-id)
            path        (str "ee/test-suite/" suite-id)]
        (t2/insert! :model/TestSuiteMember {:suite_id suite-id :test_type :card :test_entity_id missing-eid :position 0})
        (testing "a member that names no test is reported as missing, by type and entity id only"
          (is (= [{:test_type "card" :test_entity_id missing-eid :position 0 :status "missing"}]
                 (:members (mt/user-http-request :crowberto :get 200 path)))))
        (testing "an update can keep the missing member by its entity id"
          (is (=? {:members [{:status "missing" :test_entity_id missing-eid} {:status "readable" :test_id test-id}]}
                  (mt/user-http-request :crowberto :put 200 path
                                        {:members [{:test_type "card" :test_entity_id missing-eid}
                                                   {:test_type "card" :test_id test-id}]}))))))))

(deftest member-subjects-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/Card        {card-id :id}         {}
                   :model/CardTest    {card-eid :entity_id} {:card_id card-id :name "Puffin"}
                   :model/Segment     {segment-id :id}      (data-testing.test-util/segment-on (mt/id :people) "Herons")
                   :model/SegmentTest {segment-eid :entity_id} {:segment_id segment-id :name "Heron"}
                   :model/Measure     {measure-id :id}      (data-testing.test-util/measure-on (mt/id :venues) "Owls")
                   :model/MeasureTest {measure-eid :entity_id} {:measure_id measure-id :name "Owl"}
                   :model/TestSuite   {suite-id :id}        {:name "Aviary"}]
      (t2/insert! :model/TestSuiteMember
                  [{:suite_id suite-id :test_type :card :test_entity_id card-eid :position 0}
                   {:suite_id suite-id :test_type :segment :test_entity_id segment-eid :position 1}
                   {:suite_id suite-id :test_type :measure :test_entity_id measure-eid :position 2}])
      (let [table  (fn [table-id] (into {} (t2/select-one [:model/Table :id :db_id :schema] :id table-id)))
            members [{:test_entity_id card-eid :subject_id card-id}
                     {:test_entity_id segment-eid :subject_id segment-id :table (table (mt/id :people))}
                     {:test_entity_id measure-eid :subject_id measure-id :table (table (mt/id :venues))}]]
        (testing "GET gives each readable member the id of what its test checks, and a Segment or Measure test's Table"
          (is (= members
                 (map #(select-keys % [:test_entity_id :subject_id :table])
                      (:members (mt/user-http-request :crowberto :get 200 (str "ee/test-suite/" suite-id)))))))
        (testing "GET / gives the same"
          (is (= members
                 (->> (mt/user-http-request :crowberto :get 200 "ee/test-suite")
                      (m/find-first #(= suite-id (:id %)))
                      :members
                      (map #(select-keys % [:test_entity_id :subject_id :table]))))))))))

(deftest permissions-test
  (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {coll-id :id}        {}
                     :model/Collection {hidden-coll-id :id} {}
                     :model/Card       {card-id :id}        {:collection_id coll-id}
                     :model/Card       {hidden-card-id :id} {:collection_id hidden-coll-id}
                     :model/CardTest   {test-id :id
                                        eid     :entity_id}  {:card_id card-id :name "Readable"}
                     :model/CardTest   {hidden-id :id
                                        hidden-eid :entity_id} {:card_id hidden-card-id :name "Hidden"}
                     :model/TestSuite  {suite-id :id}       {:name "Suite"}]
        (t2/insert! :model/TestSuiteMember [{:suite_id suite-id :test_type :card :test_entity_id eid :position 0}
                                            {:suite_id suite-id :test_type :card :test_entity_id hidden-eid :position 1}])
        (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
        (let [path (str "ee/test-suite/" suite-id)]
          (testing "a user who cannot enter Data Studio is refused by every CRUD endpoint"
            (doseq [request [[:get 403 "ee/test-suite"]
                             [:post 403 "ee/test-suite" {:name "s" :members []}]
                             [:get 403 path]
                             [:put 403 path {:name "t"}]
                             [:delete 403 path]]]
              (apply mt/user-http-request :rasta request)))
          (testing "a user who cannot enter Data Studio gets the same answer for a suite that does not exist"
            (let [no-path (str "ee/test-suite/" (inc (t2/select-one-fn :max-id [:model/TestSuite [[:max :id] :max-id]])))]
              (doseq [request [[:get 403 no-path]
                               [:put 403 no-path {:name "t"}]
                               [:delete 403 no-path]
                               [:post 403 (str no-path "/run")]
                               [:get 403 (str no-path "/runs")]]]
                (apply mt/user-http-request :rasta request))))
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (testing "a member the user cannot read is shown by type and entity id only"
              (is (= [{:test_type "card" :test_entity_id eid :test_id test-id :name "Readable"
                       :subject_id card-id :position 0 :status "readable"}
                      {:test_type "card" :test_entity_id hidden-eid :position 1 :status "unreadable"}]
                     (:members (mt/user-http-request :lucky :get 200 path)))))
            (testing "the list shows the same"
              (is (= ["unreadable"]
                     (->> (mt/user-http-request :lucky :get 200 "ee/test-suite")
                          (filter #(= suite-id (:id %)))
                          first :members (keep #(when (= hidden-eid (:test_entity_id %)) (:status %)))))))
            (testing "a test the user cannot read cannot be added by id, and the refusal does not say it exists"
              (let [missing-id (inc (t2/select-one-fn :max-id [:model/CardTest [[:max :id] :max-id]]))]
                (is (= (mt/user-http-request :lucky :put 400 path {:members [{:test_type "card" :test_id missing-id}]})
                       (-> (mt/user-http-request :lucky :put 400 path {:members [{:test_type "card" :test_id hidden-id}]})
                           (str/replace (str hidden-id) (str missing-id)))))))
            (testing "an update can keep a member the user cannot read, by its entity id"
              (is (=? {:name    "Edited"
                       :members [{:status "unreadable" :test_entity_id hidden-eid}]}
                      (mt/user-http-request :lucky :put 200 path
                                            {:name    "Edited"
                                             :members [{:test_type "card" :test_entity_id hidden-eid}]}))))
            (testing "a Data Studio user may delete the suite"
              (mt/user-http-request :lucky :delete 204 path)
              (is (not (t2/exists? :model/TestSuite :id suite-id))))))))))

(defn- put-members-concurrently!
  "PUT `first-members` and then `second-members` to `path`, as crowberto. The first request's transaction stays open
  until the second request has waited a second inside `update-test-suite!`. Returns the status and error message of
  both responses, and whether the second request was still waiting when the first was released."
  [path first-members second-members]
  (let [original       (mt/original-fn #'test-suite/update-test-suite!)
        calls          (atom 0)
        first-wrote    (promise)
        second-entered (promise)
        release        (promise)
        put!           #(let [{:keys [status body]} (mt/user-http-request-full-response :crowberto :put path {:members %})]
                          {:status status :message (:message body)})]
    (mt/with-dynamic-fn-redefs [test-suite/update-test-suite!
                                (fn [& args]
                                  (if (= 1 (swap! calls inc))
                                    (t2/with-transaction [_conn]
                                      (u/prog1 (apply original args)
                                        (deliver first-wrote true)
                                        (deref release 30000 nil)))
                                    (do (deliver second-entered true)
                                        (apply original args))))]
      (let [first-response  (future (put! first-members))
            _               (deref first-wrote 30000 nil)
            second-response (future (put! second-members))
            _               (deref second-entered 30000 nil)
            _               (Thread/sleep 1000)
            second-waited?  (not (realized? second-response))]
        (deliver release true)
        {:first          (deref first-response 30000 :timeout)
         :second         (deref second-response 30000 :timeout)
         :second-waited? second-waited?}))))

(deftest concurrent-member-updates-test
  ;; Postgres only: how the second request waits on the first depends on the app DB's locking.
  ;; Global values: each request needs its own connection and transaction, so the fixtures must be committed.
  (when (= :postgres (mdb/db-type))
    (mt/test-helpers-set-global-values!
      (data-testing.test-util/with-test-features #{:transforms-testing}
        (mt/with-temp [:model/Card     {card-id :id}                 {}
                       :model/CardTest {test-a :id eid-a :entity_id} {:card_id card-id :name "A"}
                       :model/CardTest {test-b :id eid-b :entity_id} {:card_id card-id :name "B"}
                       :model/CardTest {test-c :id eid-c :entity_id} {:card_id card-id :name "C"}
                       :model/CardTest {test-d :id eid-d :entity_id} {:card_id card-id :name "D"}]
          (let [ref       (fn [test-id] {:test_type "card" :test_id test-id})
                suite-ids (atom [])
                new-suite (fn []
                            (u/prog1 (:id (mt/user-http-request :crowberto :post 200 "ee/test-suite"
                                                                {:name "Concurrent" :members [(ref test-a)]}))
                              (swap! suite-ids conj <>)))]
            (try
              (doseq [[case-name first-ids second-ids expected-eids]
                      [["lists with no test in common" [test-a test-b] [test-c test-d] [eid-c eid-d]]
                       ["lists that share a test"      [test-a test-b] [test-b test-a] [eid-b eid-a]]]
                      :let [expected (mapv (partial vector :card) expected-eids)]]
                (testing case-name
                  (testing "one PUT after the other leaves the second list"
                    (let [suite-id (new-suite)
                          path     (str "ee/test-suite/" suite-id)]
                      (mt/user-http-request :crowberto :put 200 path {:members (map ref first-ids)})
                      (mt/user-http-request :crowberto :put 200 path {:members (map ref second-ids)})
                      (is (= expected (data-testing.test-util/member-refs suite-id)))))
                  (testing "two concurrent PUTs both succeed, and the second replaces the first"
                    (let [suite-id  (new-suite)
                          responses (put-members-concurrently! (str "ee/test-suite/" suite-id)
                                                               (map ref first-ids)
                                                               (map ref second-ids))]
                      (is (:second-waited? responses))
                      (is (=? {:status 200} (:first responses)))
                      (is (=? {:status 200} (:second responses)))
                      (is (= expected (data-testing.test-util/member-refs suite-id)))))))
              (finally
                (t2/delete! :model/TestSuite :id [:in @suite-ids])))))))))

(deftest suite-entity-id-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (testing "GET, PUT and DELETE /api/ee/test-suite/:id accept an entity id"
      (mt/with-temp [:model/TestSuite {suite-id :id entity-id :entity_id} {:name "Entity id suite"}]
        (testing "GET"
          (is (=? {:id suite-id :name "Entity id suite"}
                  (mt/user-http-request :crowberto :get 200 (str "ee/test-suite/" entity-id)))))
        (testing "PUT"
          (is (=? {:id suite-id :name "Renamed by entity id"}
                  (mt/user-http-request :crowberto :put 200 (str "ee/test-suite/" entity-id)
                                        {:name "Renamed by entity id"}))))
        (testing "an unknown entity id is a 404"
          (is (= "Not found."
                 (mt/user-http-request :crowberto :get 404 "ee/test-suite/aaaaaaaaaaaaaaaaaaaaa"))))
        (testing "DELETE"
          (mt/user-http-request :crowberto :delete 204 (str "ee/test-suite/" entity-id))
          (is (not (t2/exists? :model/TestSuite :id suite-id))))))))

(deftest last-run-test
  (mt/with-premium-features #{:transforms-testing}
    (let [now       (t/instant)
          at        #(t/plus now (t/minutes %))
          suite     (fn [suite-id] (mt/user-http-request :crowberto :get 200 (str "ee/test-suite/" suite-id)))
          listed    (fn [suite-id] (m/find-first #(= suite-id (:id %))
                                                 (mt/user-http-request :crowberto :get 200 "ee/test-suite")))
          last-runs (fn [suite-id] [(:last_run (suite suite-id)) (:last_run (listed suite-id))])]
      (mt/with-temp [:model/TestSuite {suite-id :id} {}
                     :model/TestSuite {other-id :id} {}]
        (testing "a suite that has never run has a nil last_run"
          (is (= [nil nil] (last-runs suite-id))))
        (mt/with-temp [:model/TestSuiteRun _             {:suite_id suite-id :status :passed
                                                          :start_time (at 1) :end_time (at 2)}
                       :model/TestSuiteRun {tied-id :id} {:suite_id suite-id :status :failed
                                                          :start_time (at 5) :end_time (at 6)}
                       :model/TestSuiteRun {newest :id}  {:suite_id suite-id :status :started
                                                          :start_time (at 5) :end_time nil}
                       :model/TestSuiteRun {late :id}    {:suite_id suite-id :status :error
                                                          :start_time (at 3) :end_time (at 4)}
                       :model/TestSuiteRun {other :id}   {:suite_id other-id :status :passed
                                                          :start_time (at 9) :end_time (at 10)}]
          (testing "setup: the newest run shares its start time with an older id, and a later id started earlier"
            (is (< tied-id newest late)))
          (testing "last_run is the newest run by start time and then id, the first run GET /:id/runs lists"
            (let [first-listed (-> (mt/user-http-request :crowberto :get 200 (str "ee/test-suite/" suite-id "/runs"))
                                   :data first)]
              (is (= newest (:id first-listed)))
              (is (= [(select-keys first-listed [:id :status :start_time :end_time])
                      (select-keys first-listed [:id :status :start_time :end_time])]
                     (last-runs suite-id)))
              (is (=? {:id newest :status "started" :start_time string? :end_time nil}
                      (:last_run (suite suite-id))))))
          (testing "each suite has its own last_run"
            (is (= [other other] (map :id (last-runs other-id))))))))))

(deftest list-statement-count-test
  (mt/with-premium-features #{:transforms-testing}
    (let [calls (fn []
                  (t2/with-call-count [call-count]
                    (mt/user-http-request :crowberto :get 200 "ee/test-suite")
                    (call-count)))]
      (mt/with-temp [:model/TestSuite    {suite-1 :id} {}
                     :model/TestSuiteRun _             {:suite_id suite-1}]
        (calls)
        (let [one-suite (calls)]
          (mt/with-temp [:model/TestSuite    {suite-2 :id} {}
                         :model/TestSuite    {suite-3 :id} {}
                         :model/TestSuiteRun _             {:suite_id suite-2}
                         :model/TestSuiteRun _             {:suite_id suite-3}]
            (testing "premise: each of the three suites has its last run"
              (is (= #{suite-1 suite-2 suite-3}
                     (->> (mt/user-http-request :crowberto :get 200 "ee/test-suite")
                          (filter :last_run)
                          (into #{} (comp (map :id) (filter #{suite-1 suite-2 suite-3})))))))
            (testing "listing three suites with runs sends as many statements as listing one"
              (is (= one-suite (calls))))))))))

(defn- member-of
  "The member with `eid` of the suite `suite-id`, as `user` gets it from GET /:id."
  [user suite-id eid]
  (some #(when (= eid (:test_entity_id %)) %)
        (:members (mt/user-http-request user :get 200 (str "ee/test-suite/" suite-id)))))

(deftest transform-and-action-members-have-subject-id-test
  (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-temp [:model/Transform     {transform-id :id}
                     {:name   "Transform"
                      :source {:type :query, :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                      :target {:type "table", :schema "PUBLIC", :name "suite_member_out", :database (mt/id)}}
                     :model/TransformTest {transform-eid :entity_id} {:transform_id transform-id :name "Transform"}
                     :model/Card          {model-id :id}
                     {:type :model, :dataset_query (data-testing.test-util/table-query :venues)}
                     :model/Action        {action-id :id}            {:type :implicit :model_id model-id :name "Action"
                                                                      :parameters [] :visualization_settings {}}
                     :model/ImplicitAction _                         {:action_id action-id :kind "row/create"}
                     :model/ActionTest    {action-eid :entity_id}    {:action_id action-id :name "Action test"}
                     :model/TestSuite     {suite-id :id}             {:name "Suite"}]
        (t2/insert! :model/TestSuiteMember
                    [{:suite_id suite-id :test_type :transform :test_entity_id transform-eid :position 0}
                     {:suite_id suite-id :test_type :action :test_entity_id action-eid :position 1}])
        (testing "premise: both members are readable to the admin"
          (is (= ["readable" "readable"]
                 (->> (mt/user-http-request :crowberto :get 200 (str "ee/test-suite/" suite-id))
                      :members
                      (map :status)))))
        (testing "a transform member has the id of its transform, and no table"
          (is (= {:subject_id transform-id}
                 (select-keys (member-of :crowberto suite-id transform-eid) [:subject_id :table]))))
        (testing "an action member has the id of its action, and no table"
          (is (= {:subject_id action-id}
                 (select-keys (member-of :crowberto suite-id action-eid) [:subject_id :table]))))))))

(deftest list-statements-do-not-grow-with-segment-and-measure-members-test
  (mt/with-premium-features #{:transforms-testing}
    (let [calls      (fn []
                       (t2/with-call-count [call-count]
                         (mt/user-http-request :crowberto :get 200 "ee/test-suite")
                         (call-count)))
          add-member (fn [suite-id test-type eid position]
                       (t2/insert! :model/TestSuiteMember {:suite_id suite-id :test_type test-type
                                                           :test_entity_id eid :position position}))]
      (mt/with-temp [:model/Segment     {segment-1 :id}
                     (data-testing.test-util/segment-on (mt/id :people) "Segment 1")
                     :model/SegmentTest {seg-eid-1 :entity_id} {:segment_id segment-1 :name "S1"}
                     :model/Measure     {measure-1 :id}
                     (data-testing.test-util/measure-on (mt/id :venues) "Measure 1")
                     :model/MeasureTest {mea-eid-1 :entity_id} {:measure_id measure-1 :name "M1"}
                     :model/TestSuite   {suite-1 :id}     {:name "Suite 1"}]
        (add-member suite-1 :segment seg-eid-1 0)
        (add-member suite-1 :measure mea-eid-1 1)
        (calls)
        (let [one-each (calls)]
          (mt/with-temp [:model/Segment     {segment-2 :id}
                         (data-testing.test-util/segment-on (mt/id :people) "Segment 2")
                         :model/Segment     {segment-3 :id}
                         (data-testing.test-util/segment-on (mt/id :checkins) "Segment 3")
                         :model/SegmentTest {seg-eid-2 :entity_id} {:segment_id segment-2 :name "S2"}
                         :model/SegmentTest {seg-eid-3 :entity_id} {:segment_id segment-3 :name "S3"}
                         :model/Measure     {measure-2 :id}
                         (data-testing.test-util/measure-on (mt/id :venues) "Measure 2")
                         :model/MeasureTest {mea-eid-2 :entity_id} {:measure_id measure-2 :name "M2"}
                         :model/TestSuite   {suite-2 :id}     {:name "Suite 2"}]
            (add-member suite-1 :segment seg-eid-2 2)
            (add-member suite-2 :segment seg-eid-3 0)
            (add-member suite-2 :measure mea-eid-2 1)
            (testing "each segment and measure member has the Table of its own subject"
              (is (= {seg-eid-1 (mt/id :people)
                      seg-eid-2 (mt/id :people)
                      seg-eid-3 (mt/id :checkins)
                      mea-eid-1 (mt/id :venues)
                      mea-eid-2 (mt/id :venues)}
                     (->> (mt/user-http-request :crowberto :get 200 "ee/test-suite")
                          (filter (comp #{suite-1 suite-2} :id))
                          (mapcat :members)
                          (into {} (map (juxt :test_entity_id (comp :id :table))))))))
            (testing "listing suites with more segment and measure members sends as many statements"
              (is (= one-each (calls))))))))))

(deftest unreadable-members-have-neither-subject-id-nor-table-test
  (let [absent (symbol "nil #_\"key is not present.\"")]
    (mt/with-premium-features data-testing.test-util/data-analyst-features
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-non-admin-groups-no-root-collection-perms
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (mt/with-temp [:model/Collection    {coll-id :id}        {}
                           :model/Collection    {hidden-coll-id :id} {}
                           :model/Segment       {open-segment :id}
                           (data-testing.test-util/segment-on (mt/id :venues) "Readable segment")
                           :model/Segment       {shut-segment :id}
                           (data-testing.test-util/segment-on (mt/id :people) "Unreadable segment")
                           :model/SegmentTest   {open-segment-eid :entity_id}
                           {:segment_id open-segment :name "Readable"}
                           :model/SegmentTest   {shut-segment-eid :entity_id}
                           {:segment_id shut-segment :name "Unreadable"}
                           :model/Measure       {open-measure :id}
                           (data-testing.test-util/measure-on (mt/id :venues) "Readable measure")
                           :model/Measure       {shut-measure :id}
                           (data-testing.test-util/measure-on (mt/id :people) "Unreadable measure")
                           :model/MeasureTest   {open-measure-eid :entity_id}
                           {:measure_id open-measure :name "Readable"}
                           :model/MeasureTest   {shut-measure-eid :entity_id}
                           {:measure_id shut-measure :name "Unreadable"}
                           :model/Transform     {transform-id :id}   {}
                           :model/TransformTest {transform-eid :entity_id}
                           {:transform_id transform-id :name "Transform"}
                           :model/TestSuite     {suite-id :id}       {:name "Suite"}]
              (mt/with-actions [_ {:type          :model
                                   :dataset_query (data-testing.test-util/table-query :categories)
                                   :collection_id coll-id}
                                {open-action :action-id} {:type :implicit :kind "row/update"}]
                (mt/with-actions [_ {:type          :model
                                     :dataset_query (data-testing.test-util/table-query :categories)
                                     :collection_id hidden-coll-id}
                                  {shut-action :action-id} {:type :implicit :kind "row/update"}]
                  (mt/with-temp [:model/ActionTest {open-action-eid :entity_id}
                                 {:action_id open-action :name "Readable"}
                                 :model/ActionTest {shut-action-eid :entity_id}
                                 {:action_id shut-action :name "Unreadable"}]
                    (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
                    (t2/insert! :model/TestSuiteMember
                                [{:suite_id suite-id :test_type :segment :test_entity_id open-segment-eid :position 0}
                                 {:suite_id suite-id :test_type :segment :test_entity_id shut-segment-eid :position 1}
                                 {:suite_id suite-id :test_type :measure :test_entity_id open-measure-eid :position 2}
                                 {:suite_id suite-id :test_type :measure :test_entity_id shut-measure-eid :position 3}
                                 {:suite_id suite-id :test_type :transform :test_entity_id transform-eid :position 4}
                                 {:suite_id suite-id :test_type :action :test_entity_id open-action-eid :position 5}
                                 {:suite_id suite-id :test_type :action :test_entity_id shut-action-eid :position 6}])
                    (let [members-of (fn []
                                       (let [by-eid (fn [members] (m/index-by :test_entity_id members))]
                                         [(->> (mt/user-http-request :lucky :get 200 (str "ee/test-suite/" suite-id))
                                               :members
                                               by-eid)
                                          (->> (mt/user-http-request :lucky :get 200 "ee/test-suite")
                                               (m/find-first #(= suite-id (:id %)))
                                               :members
                                               by-eid)]))
                          orig-can-read (mt/original-fn #'collection/hydrate-table-content-can-read)
                          hide-people (fn [row]
                                        (cond-> row
                                          (and row (= (mt/id :people) (:table_id row)))
                                          (vary-meta assoc :can_read false)))
                          without-people (fn [thunk]
                                           (mt/with-dynamic-fn-redefs [collection/hydrate-table-content-can-read
                                                                       #(map hide-people (orig-can-read %))]
                                             (thunk)))
                          table        (fn [table-id]
                                         (into {} (t2/select-one [:model/Table :id :db_id :schema] :id table-id)))]
                      (doseq [[endpoint members] (map vector ["GET /:id" "GET /"] (without-people members-of))]
                        (testing endpoint
                          (testing "a Segment or Measure test on an unreadable Table has neither subject_id nor table"
                            (is (=? {shut-segment-eid {:status "unreadable" :subject_id absent :table absent}
                                     shut-measure-eid {:status "unreadable" :subject_id absent :table absent}}
                                    (select-keys members [shut-segment-eid shut-measure-eid]))))
                          (testing "control: those of a Table the user reads have both"
                            (let [venues (table (mt/id :venues))]
                              (is (=? {open-segment-eid {:status "readable" :subject_id open-segment :table venues}
                                       open-measure-eid {:status "readable" :subject_id open-measure :table venues}}
                                      (select-keys members [open-segment-eid open-measure-eid])))))
                          (testing "an action test of a Model the user cannot read has neither subject_id nor table"
                            (is (=? {shut-action-eid {:status "unreadable" :subject_id absent :table absent}}
                                    (select-keys members [shut-action-eid]))))
                          (testing "control: an action test of a Model the user reads has subject_id and no table"
                            (is (=? {open-action-eid {:status "readable" :subject_id open-action :table absent}}
                                    (select-keys members [open-action-eid]))))
                          (testing "control: a transform test the user can read has subject_id and no table"
                            (is (=? {transform-eid {:status "readable" :subject_id transform-id :table absent}}
                                    (select-keys members [transform-eid]))))))
                      (testing "a transform test the user cannot read has neither subject_id nor table"
                        (doseq [members (mt/with-no-data-perms-for-all-users! (members-of))]
                          (is (=? {transform-eid {:status "unreadable" :subject_id absent :table absent}}
                                  (select-keys members [transform-eid]))))))))))))))))
