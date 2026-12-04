(ns metabase-enterprise.data-testing.models.test-suite
  "`:model/TestSuite`, a named list of saved data tests, and `:model/TestSuiteMember`, one test in a suite. A member
  names its test by test type and entity id, with no foreign key: a suite can name a test this instance lacks."
  (:require
   [malli.util :as mut]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.serialization :as data-testing.serialization]
   [metabase-enterprise.data-testing.suite :as data-testing.suite]
   [metabase.api.common :as api]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.core :as audit]
   [metabase.events.core :as events]
   [metabase.models.interface :as mi]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/TestSuite [_model] :test_suite)

(methodical/defmethod t2/table-name :model/TestSuiteMember [_model] :test_suite_member)

(doto :model/TestSuite
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/entity-id)
  (derive :hook/timestamped?))

(doto :model/TestSuiteMember
  (derive :metabase/model)
  (derive :hook/worktree-id))

(t2/deftransforms :model/TestSuiteMember
  {:test_type mi/transform-keyword})

;;; ------------------------------------------------- Permissions --------------------------------------------------

(defn- may-change-suites?
  "Whether the current user may create, change, or delete test suites: they may enter Data Studio, and remote sync,
  which syncs every suite, does not keep synced content read-only."
  []
  (and (api/entitled-data-analyst?)
       (not (remote-sync/current-worktree-read-only?))))

(defmethod mi/can-create? :model/TestSuite
  [_model _suite]
  (may-change-suites?))

(defmethod mi/can-update? :model/TestSuite
  [suite _changes]
  (mi/can-write? suite))

;;; -------------------------------------------------- Hydration ---------------------------------------------------

(methodical/defmethod t2/batched-hydrate [:model/TestSuite :can_read]
  "Whether the current user may read each suite: any suite, when they may enter Data Studio."
  [_model k suites]
  (let [answer (boolean (api/entitled-data-analyst?))]
    (mapv #(vary-meta % assoc k answer) suites)))

(methodical/defmethod t2/batched-hydrate [:model/TestSuite :can_write]
  "Whether the current user may change or delete each suite."
  [_model k suites]
  (let [answer (may-change-suites?)]
    (mapv #(assoc % k answer) suites)))

(methodical/defmethod t2/batched-hydrate [:model/TestSuite :can_query]
  "Whether the current user may run each suite: they may read it and run every one of its members, which an empty suite
  has none of and a member whose test is missing fails, the members of all the suites and their tests answered together."
  [_model k suites]
  (let [suites   (t2/hydrate suites :can_read)
        members  (data-testing.db/suite-members (into [] (comp (remove nil?) (filter mi/can-read?) (map :id)) suites))
        runnable (data-testing.suite/runnable-answers
                  (data-testing.suite/saved-tests-by :entity_id (mapv data-testing.suite/member-ref members)))
        by-suite (group-by :suite_id members)]
    (mapv (fn [suite]
            (when suite
              (assoc suite k (boolean (and (mi/can-read? suite)
                                           (every? #(true? (get runnable (data-testing.suite/member-ref %)))
                                                   (get by-suite (:id suite))))))))
          suites)))

;;; ---------------------------------------------------- Writes ----------------------------------------------------

(defn- member-rows
  "The rows of the members of the suites `rows`, each with its suite and its position in the order of the members."
  [suite-ids-and-members]
  (into []
        (mapcat (fn [[suite-id members]]
                  (map-indexed (fn [i member] (assoc member :suite_id suite-id :position i)) members)))
        suite-ids-and-members))

(defn- replace-suite-members!
  "Replace the members of the suites of `rows`, each a suite `:id` and its `:members`, with the new ones, positioned in
  their order."
  [rows]
  (data-testing.db/delete-members-of-suites! (mapv :id rows))
  (when-let [new-members (not-empty (member-rows (map (juxt :id :members) rows)))]
    (data-testing.db/insert-suite-members! new-members)))

(def ^:private SuiteMember
  "A test in the `:members` of a suite as a write gives it: its test, by type and entity id."
  (mut/select-keys ::data-testing.schema/test-suite-member.create [:test_type :test_entity_id]))

(def ^:private NewTestSuite
  [:merge
   ::data-testing.schema/test-suite.create
   [:map {:closed true}
    [:members {:optional true} [:sequential SuiteMember]]]])

(defn- create-batch!
  "Insert the TestSuite `rows` with their members, positioned in their order, and return the inserted suites."
  [rows]
  (let [suites  (data-testing.db/insert-test-suites! (mapv #(dissoc % :members) rows))
        members (member-rows (map (fn [suite row] [(:id suite) (:members row)]) suites rows))]
    (when (seq members)
      (data-testing.db/insert-suite-members! members))
    suites))

(mu/defn create-test-suites! :- [:sequential ::data-testing.schema/test-suite]
  "Insert the TestSuite `rows` with their members, positioned in their order, in one transaction, publishing their create
  event last, and return the inserted suites."
  ([rows :- [:sequential NewTestSuite]]
   (create-test-suites! rows nil))
  ([rows :- [:sequential NewTestSuite]
    opts :- :metabase.events.schema/write-opts]
   (t2/with-transaction [_conn]
     (let [suites (into [] (mapcat (comp create-batch! vec)) (partition-all mdb/create-partition-size rows))]
       (when (seq suites)
         (events/publish-event! :event/test-suite-create (events/create-event suites opts)))
       suites))))

(def ^:private UpdateTestSuite
  [:merge
   ::data-testing.schema/test-suite.update
   [:map {:closed true}
    [:members {:optional true} [:sequential SuiteMember]]]])

(defn- publish-update!
  "Publish, as the last step of a write, the update event of the suites that the `rows` change, as `fresh` holds them
  after it, and the touch event of the suites of `touched-ids` that the rows leave unchanged, whose members the write
  changed, so that their records are made once; `stored` holds the suites as read before."
  [stored fresh rows touched-ids opts]
  (let [event (events/parts-update-event stored rows touched-ids (assoc opts :objects (select-keys fresh (map :id rows))))]
    (when (seq (:changes event))
      (events/publish-event! :event/test-suite-update event))))

(defn- member-tests
  "The tests of `members`, in order, by type and entity id."
  [members]
  (mapv (juxt (comp keyword :test_type) :test_entity_id) members))

(defn- suites-with-changed-members
  "The ids of the suites of `rows` that hold `:members` whose tests, in order, differ from those of their stored
  members."
  [rows]
  (let [rows   (filterv #(contains? % :members) rows)
        stored (when (seq rows) (group-by :suite_id (data-testing.db/suite-members (mapv :id rows))))]
    (into #{}
          (comp (remove #(= (member-tests (:members %)) (member-tests (get stored (:id %)))))
                (map :id))
          rows)))

(defn- update-suite-batch!
  "Lock the suites of `rows`, one batch of a call, each a suite id, the columns to change and the `:members` it has
  afterwards when it holds them, apply the columns, replace the members that changed, and return the suites by id as
  read and as they are after, and the ids of those whose members changed."
  [rows]
  (let [id->stored (u/index-by :id (data-testing.db/test-suites-for-update (mapv :id rows)))
        rows       (filterv (comp id->stored :id) rows)
        changed    (suites-with-changed-members rows)]
    (data-testing.db/update-test-suites! (mapv #(dissoc % :members) rows))
    (when (seq changed)
      (data-testing.db/touch-test-suites! (vec changed))
      (replace-suite-members! (filterv (comp changed :id) rows)))
    {:id->stored  id->stored
     :id->updated (when (seq id->stored) (u/index-by :id (data-testing.db/test-suites-by-ids (vec (keys id->stored)))))
     :rows        (mapv #(dissoc % :members) rows)
     :touched     changed}))

(mu/defn update-test-suites! :- :nil
  "Apply the changes in each of `rows`, the id of a TestSuite, the columns to change and the `:members` it has
  afterwards when it holds them, replacing members whose tests or order change, in one transaction after locking the
  suite rows, publishing their update event last, one for the columns and the members of each suite."
  ([rows :- [:sequential UpdateTestSuite]]
   (update-test-suites! rows nil))
  ([rows :- [:sequential UpdateTestSuite]
    opts :- :metabase.events.schema/write-opts]
   (t2/with-transaction [_conn]
     (let [batches (mapv (comp update-suite-batch! vec) (partition-all mdb/update-partition-size rows))]
       (publish-update! (into {} (map :id->stored) batches)
                        (into {} (map :id->updated) batches)
                        (into [] (mapcat :rows) batches)
                        (into [] (mapcat :touched) batches)
                        opts)))
   nil))

(mu/defn update-test-suite! :- :nil
  "Apply the `changes`, columns of the TestSuite with `id`, and the `:members` it has afterwards, as
  [[update-test-suites!]] does."
  ([id      :- ms/PositiveInt
    changes :- (mut/dissoc UpdateTestSuite :id)]
   (update-test-suite! id changes nil))
  ([id      :- ms/PositiveInt
    changes :- (mut/dissoc UpdateTestSuite :id)
    opts    :- :metabase.events.schema/write-opts]
   (update-test-suites! [(assoc changes :id id)] opts)))

(mu/defn delete-test-suites!
  "Delete the TestSuites with `ids`, and their members, in one transaction, publishing their delete event."
  [ids :- [:sequential ms/PositiveInt]]
  (mdb/delete-batched! :model/TestSuite ids
                       {:before-delete #(events/publish-event! :event/test-suite-delete (events/delete-event %))}))

(mu/defn delete-test-suite-members-for-tests! :- :nil
  "Delete the members of every TestSuite that name the `test-type` tests with `entity-ids`, publishing the update event
  of their suites as a touch."
  [test-type  :- ::data-testing.schema/test-type
   entity-ids :- [:sequential :string]]
  (t2/with-transaction [_conn]
    (when-let [members (not-empty (data-testing.db/suite-members-of-tests test-type entity-ids))]
      (let [stored (u/index-by :id (data-testing.db/test-suites-by-ids (vec (distinct (map :suite_id members)))))]
        (data-testing.db/delete-suite-members-of-tests! test-type entity-ids)
        (events/publish-event! :event/test-suite-update (events/touch-event (vec (vals stored)))))))
  nil)

;;; ---------------------------------------------------- Specs -----------------------------------------------------

(defmethod app-db-copy/spec :model/TestSuite [_model]
  {:skip? false})

(defmethod app-db-copy/spec :model/TestSuiteMember [_model]
  {:skip? false})

(defmethod audit/spec :model/TestSuite [_model]
  {:track          [:name :description]
   :track-redacted [:creator_id]
   :skip           [:entity_id]})

(defmethod audit/spec :model/TestSuiteMember [_model]
  ;; A change of the members is an update of their suite.
  {:track          []
   :track-redacted [:position :suite_id :test_entity_id :test_type]
   :skip           []
   :parent         {:model :model/TestSuite :key :suite_id}})

(defmethod serialization/spec :model/TestSuite [_]
  {:schema        ::data-testing.schema/external-test-suite
   :copy          [:entity_id :name :description]
   :transform     {:creator_id serialization/user-transform}
   :children      {:members :model/TestSuiteMember}
   :insert!       #(create-test-suites! (mapv data-testing.serialization/suite-with-members %) {:writer :import})
   :update!       #(do (update-test-suites! (mapv data-testing.serialization/suite-with-members %) {:writer :import}) %)
   :delete!       delete-test-suites!
   :storage-paths data-testing.serialization/test-suite-storage-paths})

(defmethod serialization/spec :model/TestSuiteMember [_]
  ;; A member is found by its test, not its position, so that an import that reorders members never puts two rows of
  ;; one suite on the same test, which the unique constraint refuses.
  {:schema    ::data-testing.schema/external-test-suite-member
   :identity  [:suite_id :test_type :test_entity_id]
   :copy      [:test_entity_id :position]
   :parent    {:model :model/TestSuite :key :suite_id :order :position}
   ;; The model reads `test_type` as a keyword, so the import makes it one too: an imported member then matches its row
   ;; on the identity.
   :transform {:suite_id  serialization/import-only-transform
               :test_type {:export (fn [_store _rows values _opts] (mapv name values))
                           :import (fn [_store _entities values _opts] (mapv keyword values))}}})

(defmethod remote-sync/spec :model/TestSuite
  [_model]
  ;; No filter clause: every suite syncs, whatever its members, and a run reports a member the instance lacks as
  ;; missing.
  {:synced-items data-testing.db/synced-test-suite-items})
