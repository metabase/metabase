(ns metabase-enterprise.data-testing.saved-test-models-test
  "What the four saved-test models share and where they differ: reading and writing a test through its subject, who
  may create, change and run a transform test and an action test, the remote-sync rule only transform tests follow,
  which revisions a user may read, a test's newest run, the statements their hydrations run, the topics of their
  lifecycle events, and the run cleanup of their delete."
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.models.action-test]
   [metabase-enterprise.data-testing.models.card-test]
   [metabase-enterprise.data-testing.models.data-test-run]
   [metabase-enterprise.data-testing.models.segment-test]
   [metabase-enterprise.data-testing.run-tracking :as data-testing.run-tracking]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util :refer [refusal]]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase.app-db.core :as mdb]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.permissions.test-util :as perms.tu]
   [metabase.revisions.models.revision :as revision]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.test :as mt]
   [metabase.transforms.models.transform :as transforms.models.transform]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private test-types
  "Each saved-test model, with its test type, the column that holds its subject's id, and the function that loads
  subjects by their ids."
  [{:model :model/TransformTest :test-type :transform :subject-key :transform_id :subjects data-testing.db/transforms}
   {:model :model/CardTest      :test-type :card      :subject-key :card_id      :subjects data-testing.db/cards-by-ids}
   {:model :model/SegmentTest   :test-type :segment   :subject-key :segment_id   :subjects data-testing.db/segments-by-ids}
   {:model :model/ActionTest    :test-type :action    :subject-key :action_id    :subjects data-testing.db/actions-by-ids}
   {:model :model/MeasureTest   :test-type :measure   :subject-key :measure_id   :subjects data-testing.db/measures-by-ids}])

(defn- do-with-subject!
  "Call `f` with the id of a new subject of `test-type` that an admin may read and write."
  [test-type f]
  (case test-type
    :transform (mt/with-temp [:model/Transform {id :id} {}] (f id))
    ;; The card has a query: a test of a card with none names no database, so no one may create or run it.
    :card      (mt/with-temp [:model/Card {id :id} {:dataset_query (data-testing.test-util/table-query :venues)}]
                 (f id))
    :segment   (mt/with-temp [:model/Segment {id :id} (data-testing.test-util/from-google-segment)] (f id))
    :measure   (mt/with-temp [:model/Measure {id :id} (data-testing.test-util/from-google-measure)] (f id))
    ;; Actions are on: a test of an action on a database with actions off cannot run.
    :action    (mt/with-actions-enabled
                 (mt/with-actions [_ {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                                   {:keys [action-id]} {}]
                   (f action-id)))))

(defn- do-with-subjects!
  "Call `f` with the ids of `n` new subjects of `test-type`."
  ([test-type n f]
   (do-with-subjects! test-type n [] f))
  ([test-type n subject-ids f]
   (if (zero? n)
     (f subject-ids)
     (do-with-subject! test-type #(do-with-subjects! test-type (dec n) (conj subject-ids %) f)))))

(defn- do-with-each-test-type!
  "Call `f` with each of [[test-types]] and the id of a saved test of a new subject, in a `testing` naming the model.
  Rasta has no collection or data permissions and is not a data analyst, so may read no subject."
  [f]
  (data-testing.test-util/with-test-features #{:transforms-basic :transforms-testing}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-non-admin-groups-no-root-collection-perms
        (perms.tu/with-no-data-perms-for-all-users!
          (doseq [{:keys [model test-type subject-key] :as spec} test-types]
            (testing model
              (do-with-subject!
               test-type
               (fn [subject-id]
                 (mt/with-temp [model {test-id :id} {subject-key subject-id :name "A test"}]
                   (f (assoc spec :subject-id subject-id :test-id test-id))))))))))))

(defn- hydrated
  "The rows of `model` with `ids`, in that order, hydrated together with `k`."
  [model ids k]
  (t2/hydrate (mapv #(t2/select-one model :id %) ids) k))

(defn- hydrated?
  "Whether the saved test `test-id` of `model`, hydrated with `k`, passes `check`, for `user`."
  [user model test-id k check]
  (mt/with-test-user user
    (boolean (check (first (hydrated model [test-id] k))))))

(defn- can-update?
  "Whether `user` may make `changes` to `saved-test`."
  [user saved-test changes]
  (mt/with-test-user user
    (boolean (mi/can-update? (t2/hydrate saved-test :can_write) changes))))

(deftest every-test-type-names-its-model-test
  (doseq [{:keys [model test-type]} test-types]
    (testing model
      (is (= model (:model (data-testing.test-type/spec test-type)))))))

(deftest every-saved-test-spec-matches-its-schema-test
  (doseq [{:keys [model test-type subject-key]} test-types]
    (testing model
      (let [spec (data-testing.models/saved-test-spec model)]
        (is (nil? (mr/explain ::data-testing.models/saved-test-spec spec)))
        (is (= {:test-type test-type :subject-key subject-key}
               (select-keys spec [:test-type :subject-key]))))))
  (testing "only transform tests have the remote-sync guard"
    (is (= [:model/TransformTest]
           (filter (comp :remote-sync-guard? data-testing.models/saved-test-spec) (map :model test-types)))))
  (testing "control: the schema refuses a spec with a key it does not name"
    (is (some? (mr/explain ::data-testing.models/saved-test-spec
                           (assoc (data-testing.models/saved-test-spec :model/CardTest) :can-save? any?))))))

(deftest a-test-is-read-and-written-through-its-subject-test
  (do-with-each-test-type!
   (fn [{:keys [model subject-key test-id]}]
     (testing "an admin may read and write the test"
       (is (true? (hydrated? :crowberto model test-id :can_read mi/can-read?)))
       (is (true? (hydrated? :crowberto model test-id :can_write mi/can-write?))))
     (testing "a user who may not read the subject may neither read nor write the test"
       (is (false? (hydrated? :rasta model test-id :can_read mi/can-read?)))
       (is (false? (hydrated? :rasta model test-id :can_write mi/can-write?))))
     (testing "nobody, not even an admin, may read a test whose subject no longer exists"
       (is (false? (mt/with-test-user :crowberto
                     (mi/can-read? (t2/hydrate (t2/instance model {:id test-id subject-key Integer/MAX_VALUE})
                                               :can_read))))))
     (testing "an admin may rename the test; a user who may not read the subject may not"
       (let [saved-test (t2/select-one model :id test-id)]
         (is (true? (can-update? :crowberto saved-test {:name "Renamed"})))
         (is (false? (can-update? :rasta saved-test {:name "Renamed"})))))
     (testing "an admin may create a test of the subject; a user who may not read it may not"
       (let [new-test (dissoc (t2/select-one model :id test-id) :id)]
         (is (true? (mt/with-test-user :crowberto (boolean (mi/can-create? model new-test)))))
         (is (false? (mt/with-test-user :rasta (boolean (mi/can-create? model new-test))))))))))

(deftest a-batch-gives-each-test-the-answer-for-its-own-subject-test
  ;; Card tests only: a card's permissions come from its collection, so one user can be given a writable, a read-only
  ;; and a hidden subject.
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {writable :id}       {}
                     :model/Collection {read-only :id}      {}
                     :model/Collection {hidden :id}         {}
                     :model/Card       {writable-card :id}  {:collection_id writable
                                                             :dataset_query (data-testing.test-util/table-query :categories)}
                     :model/Card       {read-only-card :id} {:collection_id read-only
                                                             :dataset_query (data-testing.test-util/table-query :categories)}
                     :model/Card       {hidden-card :id}    {:collection_id hidden
                                                             :dataset_query (data-testing.test-util/table-query :categories)}
                     :model/CardTest   {writable-test :id}  {:card_id writable-card :name "On the writable card"}
                     :model/CardTest   {read-only-test :id} {:card_id read-only-card :name "On the read-only card"}
                     :model/CardTest   {hidden-test :id}    {:card_id hidden-card :name "On the hidden card"}
                     :model/CardTest   {hidden-test-2 :id}  {:card_id hidden-card :name "Also on the hidden card"}]
        (perms/grant-collection-readwrite-permissions! (perms/all-users-group) writable)
        (perms/grant-collection-read-permissions! (perms/all-users-group) read-only)
        (let [batch (fn [user k check test-ids]
                      (mt/with-test-user user
                        (mapv (comp boolean check) (hydrated :model/CardTest test-ids k))))]
          (testing "premise: hydrated alone, Rasta may write the test of the writable card and not the other"
            (is (true? (hydrated? :rasta :model/CardTest writable-test :can_write mi/can-write?)))
            (is (false? (hydrated? :rasta :model/CardTest read-only-test :can_write mi/can-write?))))
          (testing "premise: hydrated alone, Rasta may read the test of the read-only card and not of the hidden one"
            (is (true? (hydrated? :rasta :model/CardTest read-only-test :can_read mi/can-read?)))
            (is (false? (hydrated? :rasta :model/CardTest hidden-test :can_read mi/can-read?))))
          (testing "in one batch, each test gets the answer for its own card, whichever comes first"
            (is (= [true false] (batch :rasta :can_write mi/can-write? [writable-test read-only-test])))
            (is (= [false true] (batch :rasta :can_write mi/can-write? [read-only-test writable-test])))
            (is (= [true false true false]
                   (batch :rasta :can_read mi/can-read? [read-only-test hidden-test writable-test hidden-test-2])))
            (is (= [false true false]
                   (batch :rasta :can_read mi/can-read? [hidden-test-2 read-only-test hidden-test]))))
          (testing "control: an admin may read and write every test of the batch"
            (is (= [true true] (batch :crowberto :can_write mi/can-write? [writable-test read-only-test])))
            (is (= [true true true]
                   (batch :crowberto :can_read mi/can-read? [hidden-test read-only-test writable-test])))))))))

(deftest only-transform-tests-are-read-only-on-a-read-only-instance-test
  (do-with-each-test-type!
   (fn [{:keys [model test-type test-id]}]
     (remote-sync.tu/with-remote-sync ["file:///nonexistent/saved-test-models-test" :read-only]
       (let [saved-test  (t2/select-one model :id test-id)
             can-create? #(mt/with-test-user :crowberto
                            (boolean (mi/can-create? model (dissoc saved-test :id))))]
         (if (= :transform test-type)
           (testing "the transform itself may not be written, so an admin may neither write nor change its test"
             (is (false? (hydrated? :crowberto model test-id :can_write mi/can-write?)))
             (is (false? (can-update? :crowberto saved-test {:name "Renamed"})))
             (is (false? (can-update? :crowberto saved-test {:name (:name saved-test)})))
             (testing "nor apply a change that names no column"
               (is (false? (can-update? :crowberto saved-test {}))))
             (testing "nor create another test of it"
               (is (false? (can-create?)))))
           (do
             (testing "the subject is not synced, so an admin may write the test"
               (is (true? (hydrated? :crowberto model test-id :can_write mi/can-write?))))
             (testing "the subject is not synced, so an admin may rename the test"
               (is (true? (can-update? :crowberto saved-test {:name "Renamed"}))))
             (testing "the subject is not synced, so an admin may create another test of it"
               (is (true? (can-create?)))))))))))

(deftest transform-tests-follow-the-read-only-rule-on-their-own-test
  ;; On a read-only instance nobody may write a transform, which alone makes its tests read-only. With the transform
  ;; made writable, what remains is the rule of the tests themselves.
  (data-testing.test-util/with-test-features #{:transforms-basic :transforms-testing}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-temp [:model/Transform     {transform-id :id} {}
                     :model/TransformTest {test-id :id}      {:transform_id transform-id :name "A test"}]
        (remote-sync.tu/with-remote-sync ["file:///nonexistent/saved-test-models-test" :read-only]
          (let [saved-test (t2/select-one :model/TransformTest :id test-id)]
            (testing "premise: the transform is not writable, and no change to its test is allowed"
              (is (false? (hydrated? :crowberto :model/Transform transform-id :can_write mi/can-write?)))
              (is (false? (can-update? :crowberto saved-test {}))))
            (with-redefs [transforms.models.transform/permission-preds
                          (assoc @#'transforms.models.transform/permission-preds :can_write (constantly true))]
              (testing "premise: the transform is now writable"
                (is (true? (hydrated? :crowberto :model/Transform transform-id :can_write mi/can-write?))))
              (testing "its test is still not writable"
                (is (false? (hydrated? :crowberto :model/TransformTest test-id :can_write mi/can-write?))))
              (testing "a change to a column that remote sync exports is refused"
                (is (false? (can-update? :crowberto saved-test {:name "Renamed"}))))
              (testing "a change that changes no such column is allowed"
                (is (true? (can-update? :crowberto saved-test {:name (:name saved-test)})))
                (is (true? (can-update? :crowberto saved-test {})))))))))))

(deftest a-test-is-writable-on-a-read-write-instance-test
  (do-with-each-test-type!
   (fn [{:keys [model test-id]}]
     (remote-sync.tu/with-remote-sync ["file:///nonexistent/saved-test-models-test" :read-write]
       (testing "control: on a read-write instance an admin may write and rename every kind of test"
         (is (true? (hydrated? :crowberto model test-id :can_write mi/can-write?)))
         (is (true? (can-update? :crowberto (t2/select-one model :id test-id) {:name "Renamed"}))))))))

(deftest revisions-are-readable-through-their-subject-test
  (do-with-each-test-type!
   (fn [{:keys [model subject-key subject-id]}]
     (let [objects [{subject-key subject-id :name "On the subject"}
                    {subject-key Integer/MAX_VALUE :name "On a deleted subject"}]
           readable (fn [user]
                      (mt/with-test-user user
                        (mapv boolean (revision/revisions-readable? model objects))))]
       (testing "an admin may read a revision about the subject, and not one about a subject that no longer exists"
         (is (= [true false] (readable :crowberto))))
       (testing "a user who may not read the subject may read neither"
         (is (= [false false] (readable :rasta))))))))

(deftest last-run-is-the-newest-run-of-the-test-itself-test
  (do-with-each-test-type!
   (fn [{:keys [model test-type subject-key subject-id] never-id :test-id}]
     ;; The run of another test type is the newest row, so a lookup that ignored the test type would find it.
     (mt/with-temp [model              {test-id :id} {subject-key subject-id :name "With runs"}
                    :model/DataTestRun _             {:test_type test-type :test_id test-id}
                    :model/DataTestRun {newest :id}  {:test_type test-type :test_id test-id}
                    :model/DataTestRun _             {:test_type (if (= :card test-type) :transform :card)
                                                      :test_id   test-id}]
       (let [last-run-ids (fn [test-ids]
                            (mapv (comp :id :last_run) (hydrated model test-ids :last_run)))]
         (testing "the newest run of the test, not an older one or a run of another test type with the same id"
           (is (= [newest] (last-run-ids [test-id]))))
         (testing "a test with no runs has none"
           (is (= [nil] (last-run-ids [never-id]))))
         (testing "in one batch, each test gets its own newest run, or none"
           (is (= [nil newest] (last-run-ids [never-id test-id])))))))))

(deftest lifecycle-topics-and-run-cleanup-test
  (data-testing.test-util/with-test-features #{:transforms-basic :transforms-testing}
    (doseq [{:keys [model test-type subject-key]} test-types
            :let [topic   #(keyword "event" (str (name test-type) "-test-" %))
                  creator (mt/user->id :crowberto)]]
      (testing model
        (testing "a write publishes the lifecycle event named after the test type"
          (is (= {:create (topic "create") :update (topic "update") :delete (topic "delete")}
                 (get @#'data-testing.models/saved-test-topics model))))
        (do-with-subject!
         test-type
         (fn [subject-id]
           (let [test-id (t2/insert-returning-pk! model {subject-key  subject-id
                                                         :creator_id   creator
                                                         :name         "A test"
                                                         :inputs       []
                                                         :expectations []})
                 run-id  (:id (data-testing.run-tracking/start-run! test-type test-id creator))]
             (try
               (testing "a delete through the model's write function clears the test id of the test's runs"
                 ((:delete! (serialization.spec/spec model)) [test-id])
                 (is (= {:test_type test-type :test_id nil}
                        (t2/select-one [:model/DataTestRun :test_type :test_id] :id run-id))))
               (finally
                 (t2/delete! :model/DataTestRun :id run-id)
                 (t2/delete! model :id test-id))))))))))

(deftest a-batch-keeps-its-order-and-its-gaps-test
  (mt/test-driver :postgres
    (do-with-each-test-type!
     (fn [{:keys [model subject-key test-id]}]
       (let [saved-test (t2/select-one model :id test-id)
             orphan     (t2/instance model {:id Integer/MAX_VALUE subject-key Integer/MAX_VALUE})
             answers    (fn [k check]
                          (mt/with-test-user :crowberto
                            (mapv #(some-> % check boolean) (t2/hydrate [saved-test nil orphan] k))))]
         (testing "an admin's answer for a test, for no test, and for a test whose subject no longer exists"
           (is (= [true nil false] (answers :can_read mi/can-read?)))
           (is (= [true nil false] (answers :can_write mi/can-write?)))
           (is (= [true nil false] (answers :can_query mi/can-query?)))
           (is (= [true nil false] (answers :can_run :can_run)))))))))

(deftest hydration-statements-do-not-grow-with-tests-test
  (data-testing.test-util/with-test-features #{:transforms-basic :transforms-testing}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (doseq [{:keys [model test-type subject-key subjects]} test-types]
        (testing model
          (do-with-subjects!
           test-type 6
           (fn [subject-ids]
             (let [tests       (mapv #(t2/instance model {:id %1 subject-key %2 :inputs []}) (range 1 7) subject-ids)
                   statements  (fn [thunk]
                                 (t2/with-call-count [call-count]
                                   (thunk)
                                   (call-count)))
                   hydration   (fn [k n]
                                 (statements #(doall (t2/hydrate (subvec tests 0 n) k))))
                   subject-k   {:can_run :can_query}
                   own         (fn [k n]
                                 (statements #(doall (t2/hydrate (subjects (vec (take n subject-ids)))
                                                                 (subject-k k k)))))
                   one-subject (fn [k n]
                                 (let [of-one (mapv #(t2/instance model {:id         %
                                                                         subject-key (first subject-ids)
                                                                         :inputs     []})
                                                    (range 1 (inc n)))]
                                   (statements #(doall (t2/hydrate of-one k)))))
                   beyond-own  (fn [k n]
                                 (- (hydration k n) (own k n)))]
               (doseq [user [:crowberto :rasta]]
                 (testing user
                   (mt/with-test-user user
                     (testing "the newest runs of the tests are read at once"
                       (hydration :last_run 1)
                       (is (= (hydration :last_run 2) (hydration :last_run 6))))
                     (doseq [k [:can_read :can_write :can_query :can_run]]
                       (testing (str "the statements of " k ", beyond loading the subjects and their own checks")
                         (beyond-own k 1)
                         (is (= (beyond-own k 2) (beyond-own k 6)))))
                     (testing "the statements of :can_run for three tests of one subject are those for one test"
                       (one-subject :can_run 1)
                       (is (= (one-subject :can_run 1) (one-subject :can_run 3)))))))))))))))

(deftest can-run-subject-loads-do-not-grow-with-the-tests-test
  (mt/with-premium-features #{:transforms-basic :transforms-testing}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (doseq [{:keys [model test-type subject-key]} test-types]
        (testing model
          (do-with-subjects!
           test-type 3
           (fn [subject-ids]
             (let [tests    (mapv #(t2/instance model {:id %1 subject-key %2 :inputs []})
                                  (range 1 7)
                                  (concat subject-ids subject-ids))
                   spec-of  data-testing.models/saved-test-spec
                   loads    (atom 0)
                   loads-of (fn [k n]
                              (reset! loads 0)
                              (mt/with-test-user :crowberto
                                (doall (t2/hydrate (subvec tests 0 n) k)))
                              @loads)]
               (with-redefs [data-testing.models/saved-test-spec
                             (fn [model]
                               (update (spec-of model) :subjects
                                       (fn [subjects]
                                         (fn [ids]
                                           (swap! loads inc)
                                           (subjects ids)))))]
                 (testing "control: :can_query loads the subjects once"
                   (is (= 1 (loads-of :can_query 6))))
                 (testing (str ":can_run loads the subjects twice, for six tests as for one: once in the model's own "
                               ":can_query, and once to read whether they are archived")
                   (is (= 2 (loads-of :can_run 1)))
                   (is (= 2 (loads-of :can_run 6)))))))))))))

(deftest can-run-is-false-for-a-row-loaded-without-its-inputs-column-test
  (mt/test-driver :postgres
    (do-with-each-test-type!
     (fn [{:keys [model test-id]}]
       (let [saved-test (t2/select-one model :id test-id)
             can-run    (fn [saved-test]
                          (mt/with-test-user :crowberto
                            (:can_run (t2/hydrate saved-test :can_run))))]
         (testing "control: the whole row"
           (is (true? (can-run saved-test))))
         (testing "the row without its `:inputs` column"
           (is (false? (can-run (dissoc saved-test :inputs))))))))))

(deftest can-run-ignores-a-can-query-already-on-the-row-test
  (mt/test-driver :postgres
    (do-with-each-test-type!
     (fn [{:keys [model test-id]}]
       (let [saved-test (t2/select-one model :id test-id)
             can-run    (fn [user preset]
                          (mt/with-test-user user
                            (:can_run (t2/hydrate (assoc saved-test :can_query preset) :can_run))))]
         (testing "a user who may run the test, whatever the row says"
           (is (true? (can-run :crowberto true)))
           (is (true? (can-run :crowberto false))))
         (testing "a user who may not, whatever the row says"
           (is (false? (can-run :rasta true)))
           (is (false? (can-run :rasta false)))))))))

(defn- other-inputs
  "Inputs that differ from those of a test made with no inputs."
  []
  (lib/normalize ::data-testing.schema/inputs
                 [{:table {:schema "PUBLIC" :name "PEOPLE"} :format "sql" :sql "SELECT 1 AS ID"}]))

(defn- answers-for
  "What the current user may do with `saved-test` of `model`, a test of the subject that `subject-key` names: read
  it, write it, create another test of its subject, rename it, change its inputs, and run it."
  [model subject-key saved-test]
  (let [writable (t2/hydrate saved-test :can_write)]
    {:read          (boolean (mi/can-read? (t2/hydrate saved-test :can_read)))
     :write         (boolean (mi/can-write? writable))
     :create        (boolean (mi/can-create? model (select-keys saved-test [subject-key])))
     :update-name   (boolean (mi/can-update? writable {:name "renamed"}))
     :update-inputs (boolean (mi/can-update? writable {:inputs (other-inputs)}))
     :run           (boolean (mi/can-query? (t2/hydrate saved-test :can_query)))}))

(defn- only
  "The answers of [[answers-for]] with those under `ks` true and the others false."
  [& ks]
  (merge (zipmap [:read :write :create :update-name :update-inputs :run] (repeat false))
         (zipmap ks (repeat true))))

(deftest transform-test-create-update-and-run-matrix-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Transform     {transform-id :id} (data-testing.test-util/id-transform :people)
                   :model/TransformTest transform-test     {:transform_id transform-id :inputs [] :expectations []}]
      (let [answers (fn [user transforms create-queries]
                      (mt/with-db-perms-for-group! (perms/all-users-group) (mt/id) {:perms/transforms     transforms
                                                                                    :perms/create-queries create-queries}
                        (mt/with-current-user (mt/user->id user)
                          (answers-for :model/TransformTest :transform_id transform-test))))]
        (testing "superuser: everything"
          (is (= (only :read :write :create :update-name :update-inputs :run)
                 (answers :crowberto :no :no))))
        (testing "a user who is no data analyst reads no transform: nothing"
          (is (= (only) (answers :rasta :no :query-builder-and-native))))
        (mt/with-data-analyst-role! (mt/user->id :lucky)
          (testing "a data analyst with native queries and no transforms permission: read, create and run"
            (is (= (only :read :create :run) (answers :lucky :no :query-builder-and-native))))
          (testing "a data analyst with neither: read only"
            (is (= (only :read) (answers :lucky :no :query-builder))))
          (testing "a data analyst with both: everything"
            (is (= (only :read :write :create :update-name :update-inputs :run)
                   (answers :lucky :yes :query-builder-and-native)))))))))

(deftest action-test-create-update-and-run-matrix-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-non-admin-groups-no-root-collection-perms
      (perms.tu/with-no-data-perms-for-all-users!
        (mt/with-temp [:model/Collection {coll-id :id} {}]
          (mt/with-actions [_                   {:type          :model
                                                 :dataset_query (data-testing.test-util/table-query :categories)
                                                 :collection_id coll-id}
                            {:keys [action-id]} {}]
            (mt/with-temp [:model/ActionTest action-test {:action_id    action-id
                                                          :parameters   {"id" 1 "name" "Wood"}
                                                          :inputs       []
                                                          :expectations []}]
              (let [answers (fn [user collection? create-queries]
                              (mt/with-db-perms-for-group! (perms/all-users-group) (mt/id) {:perms/view-data      :unrestricted
                                                                                            :perms/create-queries create-queries}
                                (when collection?
                                  (perms/grant-collection-readwrite-permissions! (perms/all-users-group) coll-id))
                                (try
                                  (mt/with-current-user (mt/user->id user)
                                    (answers-for :model/ActionTest :action_id action-test))
                                  (finally
                                    (perms/revoke-collection-permissions! (perms/all-users-group) coll-id)))))]
                (testing "superuser: everything"
                  (is (= (only :read :write :create :update-name :update-inputs :run)
                         (answers :crowberto false :no))))
                (testing "a user who reads the action and has native queries: read and run, since only a superuser edits an action"
                  (is (= (only :read :run) (answers :rasta true :query-builder-and-native))))
                (testing "a user who reads the action, without native queries: read only"
                  (is (= (only :read) (answers :rasta true :query-builder))))
                (testing "native queries without access to the action: nothing"
                  (is (= (only) (answers :rasta false :query-builder-and-native))))))))))))

;;; ------------------------------------------------ Unique names ------------------------------------------------

(defn- names-of
  "The names of the saved tests of `model` with `ids`, in that order."
  [model ids]
  (mapv (t2/select-pk->fn :name model :id [:in ids]) ids))

(deftest a-test-name-is-unique-on-its-subject-test
  (doseq [{:keys [model test-type subject-key]} test-types]
    (testing model
      (do-with-subjects!
       test-type 2
       (fn [[subject-id other-subject-id]]
         (mt/with-model-cleanup [model]
           (let [row      (fn [subject-id test-name]
                            {subject-key   subject-id
                             :creator_id   (mt/user->id :crowberto)
                             :name         test-name
                             :inputs       []
                             :expectations []})
                 create!  (fn [rows] (mapv :id (data-testing.models/create-saved-tests! model rows nil)))
                 update!  (fn [rows] (data-testing.models/update-saved-tests! model rows nil))
                 ;; Compared in Clojure: on MySQL, `name = 'A'` also matches "a" and "A ".
                 named    (fn [test-name]
                            (count (filter #{test-name} (t2/select-fn-vec :name model subject-key subject-id))))
                 [a]      (create! [(row subject-id "A")])
                 code     (str (name test-type) "-test.duplicate-name")
                 taken-by (fn [id]
                            {:status-code 400
                             :error-code  code
                             :message     (format "This %s already has a test named \"A\", with id %d."
                                                  (name test-type) id)})]
             (testing "a second test of the subject named A is refused, naming the test that has the name"
               (is (=? (taken-by a) (refusal #(create! [(row subject-id "A")]) :status-code :error-code)))
               (is (= 1 (named "A"))))
             (testing "a test of another subject may be named A"
               (is (= 1 (count (create! [(row other-subject-id "A")])))))
             (testing "names match exactly: case and spaces make another name"
               (is (= 2 (count (create! [(row subject-id "a") (row subject-id "A ")])))))
             (testing "two tests of the subject named B in one call are refused, and neither is written"
               (is (=? {:status-code 400 :error-code code :message "Two of the tests would be named \"B\"."}
                       (refusal #(create! [(row subject-id "B") (row subject-id "B")]) :status-code :error-code)))
               (is (zero? (named "B"))))
             (let [[b]        (create! [(row subject-id "B")])
                   other-test (t2/select-one-pk model subject-key other-subject-id)]
               (testing "renaming a test to A is refused"
                 (is (=? (taken-by a) (refusal #(update! [{:id b :name "A"}]) :status-code :error-code)))
                 (is (= ["B"] (names-of model [b]))))
               (testing "an update that repeats the test's own name, or changes another column, is not refused"
                 (is (nil? (refusal #(update! [{:id b :name "B" :description "same name"}]))))
                 (is (nil? (refusal #(update! [{:id a :description "no name"}])))))
               (testing "moving a test named A to the subject is refused"
                 (is (=? (taken-by a) (refusal #(update! [{:id other-test subject-key subject-id}])
                                               :status-code :error-code)))
                 (is (= other-subject-id (t2/select-one-fn subject-key model :id other-test))))
               (testing "rows of one test in one call are checked as the update merges them, the last value winning"
                 (is (nil? (refusal #(update! [{:id b :name "A"} {:id b :name "C"}]))))
                 (is (nil? (refusal #(update! [{:id b :name "D"} {:id b :name "D"}]))))
                 (is (= ["D"] (names-of model [b]))))
               (testing "two tests may swap their names in one call"
                 (update! [{:id a :name "B"} {:id b :name "A"}])
                 (is (= ["B" "A"] (names-of model [a b]))))
               (testing "an import is not checked, since the instance it comes from may hold tests that share a name"
                 (let [spec       (serialization.spec/spec model)
                       [imported] (mapv :id ((:insert! spec) [(row subject-id "A")]))]
                   (is (= 2 (named "A")))
                   ((:update! spec) [{:id imported :name "B"}])
                   (is (= 2 (named "B")))
                   (testing "and a user's later edit of such a test that keeps its name is not refused"
                     (is (nil? (refusal #(update! [{:id imported :description "edited"}]))))
                     (is (nil? (refusal #(update! [{:id imported :name "B" :description "the whole body again"}])))))))))))))))

(deftest a-test-name-is-unique-within-its-worktree-test
  (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id}  {:branch "test-branch"}
                 :model/Transform          {transform-id :id} {}]
    (mt/with-model-cleanup [:model/TransformTest]
      (let [row {:transform_id transform-id :creator_id (mt/user->id :crowberto) :name "A" :inputs [] :expectations []}]
        (data-testing.models/create-transform-tests! [row])
        (testing "a worktree reads none of the main app's tests, so its test of the transform may be named A"
          (is (= 1 (count (mdb/with-worktree-scope worktree-id
                            (data-testing.models/create-transform-tests! [row]))))))
        (testing "in the main app, the main app's test still holds the name"
          (is (=? {:status-code 400} (refusal #(data-testing.models/create-transform-tests! [row]) :status-code))))))))

(deftest renaming-tests-checks-names-in-a-fixed-number-of-statements-test
  (mt/with-temp [:model/Transform {from-id :id} {}
                 :model/Transform {to-id :id}   {}]
    (mt/with-model-cleanup [:model/TransformTest]
      (let [move! (fn [n]
                    (let [ids (mapv :id (data-testing.models/create-transform-tests!
                                         (vec (for [_ (range n)]
                                                {:transform_id from-id :creator_id (mt/user->id :crowberto)
                                                 :name (mt/random-name) :inputs [] :expectations []}))))]
                      (events.tu/statement-count!
                       #(data-testing.models/update-transform-tests! (mapv (fn [id] {:id id :transform_id to-id}) ids)))))]
        (move! 1)
        (is (= (move! 2) (move! 6)))))))

(defn- do-with-each-test-type-and-subjects!
  "Call `f`, for each of [[test-types]] in a `testing` naming its model, with its spec and:

  - `:subject-ids`: the ids of `n` new subjects
  - `:row`: a function of a subject id and a name to the row of a new test
  - `:create!` / `:update!`: functions of rows that write tests of the model and return the new ids / nil
  - `:taken-by`: a function of a name and a test id to the refusal of that name, held by that test

  The tests `f` writes are deleted afterwards."
  [n f]
  (doseq [{:keys [model test-type subject-key] :as spec} test-types]
    (testing model
      (do-with-subjects!
       test-type n
       (fn [subject-ids]
         (mt/with-model-cleanup [model]
           (f (assoc spec
                     :subject-ids subject-ids
                     :row         (fn [subject-id test-name]
                                    {subject-key   subject-id
                                     :creator_id   (mt/user->id :crowberto)
                                     :name         test-name
                                     :inputs       []
                                     :expectations []})
                     :create!     (fn [rows] (mapv :id (data-testing.models/create-saved-tests! model rows nil)))
                     :update!     (fn [rows] (data-testing.models/update-saved-tests! model rows nil))
                     :taken-by    (fn [test-name id]
                                    {:status-code 400
                                     :error-code  (str (name test-type) "-test.duplicate-name")
                                     :message     (format "This %s already has a test named \"%s\", with id %d."
                                                          (name test-type) test-name id)})))))))))

(deftest two-tests-may-take-each-others-current-names-in-one-call-test
  (do-with-each-test-type-and-subjects!
   1
   (fn [{:keys [model subject-ids row create! update!]}]
     (let [[a b] (create! [(row (first subject-ids) "A") (row (first subject-ids) "B")])]
       (is (nil? (refusal #(update! [{:id a :name "B"} {:id b :name "A"}]))))
       (is (= ["B" "A"] (names-of model [a b])))))))

(deftest a-rename-and-another-column-in-two-rows-of-one-test-are-checked-together-test
  (do-with-each-test-type-and-subjects!
   1
   (fn [{:keys [model subject-ids row create! update! taken-by]}]
     (let [[a b] (create! [(row (first subject-ids) "A") (row (first subject-ids) "B")])]
       (testing "control: the rename alone is refused"
         (is (=? (taken-by "A" a) (refusal #(update! [{:id b :name "A"}]) :status-code :error-code))))
       (testing "the rename in one row and another column in a later row of the test: refused, nothing written"
         (is (=? (taken-by "A" a) (refusal #(update! [{:id b :name "A"} {:id b :description "x"}])
                                           :status-code :error-code)))
         (is (= ["A" "B"] (names-of model [a b]))))))))

(deftest one-call-may-give-one-name-to-tests-of-two-subjects-test
  (do-with-each-test-type-and-subjects!
   2
   (fn [{:keys [test-type model subject-key subject-ids row create!]}]
     (let [[s1 s2] subject-ids]
       (testing "control: two tests of one subject named X in one call are refused"
         (is (=? {:status-code 400
                  :error-code  (str (name test-type) "-test.duplicate-name")
                  :message     "Two of the tests would be named \"X\"."}
                 (refusal #(create! [(row s1 "X") (row s1 "X")]) :status-code :error-code))))
       (testing "two tests of two subjects named X in one call are both written"
         (is (nil? (refusal #(create! [(row s1 "X") (row s2 "X")]))))
         (is (= [1 1] (for [s [s1 s2]] (t2/count model subject-key s :name "X")))))))))

(deftest a-rename-of-a-test-that-is-no-longer-stored-is-not-refused-test
  (do-with-each-test-type-and-subjects!
   1
   (fn [{:keys [model subject-ids row create! update! taken-by]}]
     (let [[a b gone] (create! [(row (first subject-ids) "A") (row (first subject-ids) "B") (row (first subject-ids) "C")])]
       (t2/delete! model :id gone)
       (testing "control: a stored test renamed to A is refused"
         (is (=? (taken-by "A" a) (refusal #(update! [{:id b :name "A"}]) :status-code :error-code))))
       (is (nil? (refusal #(update! [{:id gone :name "Z"}]))))
       (is (not (t2/exists? model :id gone)))))))

(deftest main-and-a-worktree-do-not-see-each-others-test-names-test
  ;; Only transform tests have a worktree id.
  (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id}  {:branch "test-branch"}
                 :model/Transform          {transform-id :id} {}]
    (mt/with-model-cleanup [:model/TransformTest]
      (let [row          (fn [test-name] {:transform_id transform-id :creator_id (mt/user->id :crowberto)
                                          :name test-name :inputs [] :expectations []})
            create!      #(mapv :id (data-testing.models/create-transform-tests! [(row %)]))
            [main-a]     (create! "A")
            [wt-a wt-w]  (mdb/with-worktree-scope worktree-id
                           [(first (create! "A")) (first (create! "W"))])]
        (testing "premise: the worktree's tests are stored with its worktree id"
          ;; a raw query, since the model's reads leave `worktree_id` out
          (is (= {main-a 1, wt-a worktree-id, wt-w worktree-id}
                 (mdb/with-all-worktrees-scope
                   (into {} (map (juxt :id :worktree_id))
                         (t2/query {:select [:id :worktree_id] :from [:transform_test]
                                    :where  [:in :id [main-a wt-a wt-w]]}))))))
        (testing "main's refusal of A names main's test"
          (is (=? {:status-code 400
                   :error-code  "transform-test.duplicate-name"
                   :message     (format "This transform already has a test named \"A\", with id %d." main-a)}
                  (refusal #(create! "A") :status-code :error-code))))
        (testing "main may use a name that only the worktree's test has"
          (is (nil? (refusal #(create! "W")))))))))

(deftest a-write-of-more-than-one-batch-refuses-a-name-repeated-in-the-call-as-such-test
  (do-with-each-test-type-and-subjects!
   1
   (fn [{:keys [test-type model subject-key subject-ids row create!]}]
     (let [rows-named-dup-at (fn [& positions]
                               (vec (for [i (range 1001)]
                                      (row (first subject-ids) (if (some #{i} positions) "DUP" (str "n" i))))))
           two-named-dup     {:status-code 400
                              :error-code  (str (name test-type) "-test.duplicate-name")
                              :message     "Two of the tests would be named \"DUP\"."}]
       (testing "control: the first and the last row of the first 1000"
         (is (=? two-named-dup (refusal #(create! (rows-named-dup-at 0 999)) :status-code :error-code))))
       (testing "the first and the last row of 1001, in two batches"
         (is (=? two-named-dup (refusal #(create! (rows-named-dup-at 0 1000)) :status-code :error-code))))
       (is (zero? (t2/count model subject-key (first subject-ids))))))))

(deftest a-write-of-more-than-one-batch-merges-the-rows-of-a-test-across-batches-test
  (do-with-each-test-type-and-subjects!
   1
   (fn [{:keys [model subject-ids row create! update!]}]
     (let [[t _taken] (create! [(row (first subject-ids) "T") (row (first subject-ids) "TAKEN")])]
       (testing "control: the taken name, then a free one, in one batch"
         (is (nil? (refusal #(update! [{:id t :name "TAKEN"} {:id t :name "FREE 1"}]))))
         (is (= ["FREE 1"] (names-of model [t]))))
       (testing "the taken name in the first row and a free one in row 1000, in the next batch"
         (is (nil? (refusal #(update! (vec (concat [{:id t :name "TAKEN"}]
                                                   (for [i (range 1 1000)] {:id t :description (str "edit " i)})
                                                   [{:id t :name "FREE 2"}]))))))
         (is (= ["FREE 2"] (names-of model [t]))))))))
