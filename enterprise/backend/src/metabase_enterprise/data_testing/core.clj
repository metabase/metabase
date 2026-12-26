(ns metabase-enterprise.data-testing.core
  "What other modules read about saved tests."
  (:require
   [malli.core :as mc]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.premium-features.core :as premium-features]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mr/def ::untested-subject
  [:merge
   ::data-testing.db/untested-subject
   [:map {:closed true}
    [:type ::data-testing.schema/test-type]]])

(mu/defn- testable-database-ids :- [:sequential ::lib.schema.id/database]
  []
  (into []
        (comp (filter #(contains? (:features %) :transforms/testing))
              (map :id))
        (data-testing.db/databases)))

(mu/defn untested-subjects :- [:sequential ::untested-subject]
  "Every entity a saved test could run that has none, of each test type, leaving out archived and internal content,
  and with `synced-only?` the entities remote sync doesn't sync. None without the `:transforms-testing` feature."
  [{:keys [synced-only?]} :- [:map [:synced-only? :boolean]]]
  (if-let [database-ids (and (premium-features/has-feature? :transforms-testing)
                             (not-empty (testable-database-ids)))]
    (into []
          (mapcat (fn [test-type]
                    (map #(assoc % :type test-type)
                         ((:untested (data-testing.test-type/spec test-type))
                          {:database-ids database-ids :synced-only? synced-only?}))))
          (mc/children (mr/resolve-schema ::data-testing.schema/test-type)))
    []))

;;; ------------------------------------------------- Coverage --------------------------------------------------

(mr/def ::graph-row
  "What coverage reads of a dependency graph entity: its id, its name and, for a card or an action, its type."
  [:map {:closed true}
   [:id   ms/PositiveInt]
   [:name {:optional true} [:maybe :string]]
   [:type {:optional true} :keyword]])

(mu/defn coverage-subject :- [:maybe ::data-testing.schema/coverage-subject]
  "The subject for the dependency graph's entity of `entity-type` whose id, name and, for a card or an action, type are
  in `row`. Nil for an entity whose type is not a test type, such as a table, and for an implicit action, which no test
  can cover. A Python transform is a subject, though no test of it can be saved."
  [entity-type :- :keyword
   row         :- ::graph-row]
  (let [{:keys [id], entity-name :name, subtype :type} row]
    (when (and (some #{entity-type} (mc/children (mr/resolve-schema ::data-testing.schema/test-type)))
               (not (and (= :action entity-type) (= :implicit subtype))))
      {:type entity-type
       :kind (if (= :card entity-type) subtype entity-type)
       :id   id
       :name entity-name})))

(mr/def ::subject-test
  "A saved test as coverage reads it: its id, its name, and the id, status and start time of its newest run, or nil."
  [:map {:closed true}
   [:id       ms/PositiveInt]
   [:name     :string]
   [:last_run [:maybe [:map {:closed true}
                       [:id         ms/PositiveInt]
                       [:status     ::data-testing.schema/run-status]
                       [:start_time ms/TemporalInstant]]]]])

(mr/def ::subject-tests
  "Saved tests by the test type and id of their subject."
  [:map-of [:tuple ::data-testing.schema/test-type ms/PositiveInt] [:sequential ::subject-test]])

(mr/def ::readable-subject-tests
  "The subjects that the current user can read, and their saved tests."
  [:map {:closed true}
   [:subjects [:sequential ::data-testing.schema/coverage-subject]]
   [:tests    ::subject-tests]])

(mu/defn- subject-test :- ::subject-test
  [saved-test :- :map]
  (-> (select-keys saved-test [:id :name :last_run])
      (update :last_run #(some-> % (select-keys [:id :status :start_time])))))

(mu/defn readable-subject-tests :- ::readable-subject-tests
  "Those of `subjects` that the current user can read, in their order, by the read check that a saved test applies to
  its subject, and the saved tests of those subjects, each with its newest run, by the test type and id of its
  subject. Reads and checks each subject once: a saved test's read check is its subject's. The number of app-DB
  statements does not grow with the number of tests, nor with the number of subjects, except that for a data analyst
  it can grow with the number of distinct source queries among the transforms."
  [subjects :- [:sequential ::data-testing.schema/coverage-subject]]
  (let [checked  (for [[test-type of-type] (group-by :type subjects)]
                   (let [model                                          (:model (data-testing.test-type/spec test-type))
                         {load-subjects :subjects, :keys [subject-key]} (data-testing.models/saved-test-spec model)
                         readable-ids                                   (into []
                                                                              (map :id)
                                                                              (mi/readable
                                                                               (load-subjects (mapv :id of-type))))
                         saved-tests                                    (when (seq readable-ids)
                                                                          (t2/hydrate
                                                                           (data-testing.db/saved-tests-where
                                                                            model subject-key readable-ids)
                                                                           :last_run))]
                     {:readable (into #{} (map (fn [subject-id] [test-type subject-id])) readable-ids)
                      :tests    (update-vals (group-by (fn [saved-test] [test-type (subject-key saved-test)])
                                                       saved-tests)
                                             #(mapv subject-test %))}))
        readable (into #{} (mapcat :readable) checked)]
    {:subjects (filterv (fn [{test-type :type, subject-id :id}] (readable [test-type subject-id])) subjects)
     :tests    (into {} (mapcat :tests) checked)}))

(def ^:private failing-statuses
  "The newest-run statuses that make a subject `failing`."
  #{:failed :error :timeout})

(mu/defn- coverage-test :- ::data-testing.schema/coverage-test
  [{:keys [id], test-name :name, last-run :last_run} :- ::subject-test]
  {:id          id
   :name        test-name
   :status      (if last-run (:status last-run) :never-run)
   :last_run_id (:id last-run)
   :last_run_at (:start_time last-run)})

(mu/defn- coverage-status :- ::data-testing.schema/coverage-status
  "`passing` only when every newest run passed, so that a run status added later reads as `unrun`, not `passing`."
  [tests :- [:sequential ::data-testing.schema/coverage-test]]
  (let [statuses (into #{} (map :status) tests)]
    (cond
      (empty? tests)                   :uncovered
      (some failing-statuses statuses) :failing
      (every? #{:passed} statuses)     :passing
      :else                            :unrun)))

(mu/defn- by-name :- [:tuple :string ms/PositiveInt]
  "A sort key: lower-case name, then id. Not a locale collation: runs of digits compare character by character (\"case
  10\" before \"case 9\"), and punctuation and accented letters by code point (\"a1\" before \"a_b\")."
  [{:keys [id], entity-name :name} :- [:or ::data-testing.schema/coverage-subject ::subject-test]]
  [(u/lower-case-en entity-name) id])

(mu/defn- coverage-entity :- ::data-testing.schema/coverage-entity
  [subject :- ::data-testing.schema/coverage-subject
   tests   :- [:sequential ::subject-test]]
  (let [tests (into [] (map coverage-test) (sort-by by-name tests))]
    (assoc subject
           :status     (coverage-status tests)
           :test_count (count tests)
           :tests      tests)))

(mu/defn- coverage-counts :- ::data-testing.schema/coverage-counts
  [entities :- [:sequential ::data-testing.schema/coverage-entity]]
  {:entities (count entities)
   :covered  (count (filter (comp pos? :test_count) entities))
   :tests    (transduce (map :test_count) + entities)})

(mu/defn- zero-counts :- [:map-of :keyword [:= 0]]
  "A count of 0 for each value of the enum `schema`."
  [schema :- :keyword]
  (zipmap (mc/children (mr/resolve-schema schema)) (repeat 0)))

(mu/defn- coverage-summary :- ::data-testing.schema/coverage-summary
  [entities :- [:sequential ::data-testing.schema/coverage-entity]]
  (let [{:keys [covered tests]} (coverage-counts entities)]
    {:entities (merge (zero-counts ::data-testing.schema/coverage-status)
                      {:total (count entities) :covered covered}
                      (frequencies (map :status entities)))
     :tests    (merge (zero-counts ::data-testing.schema/coverage-test-status)
                      {:total tests}
                      (frequencies (mapcat #(map :status (:tests %)) entities)))
     :by_kind  (update-vals (group-by :kind entities) coverage-counts)}))

(def ^:private kind-positions
  "The place of each kind in a coverage report."
  (into {}
        (map-indexed (fn [position kind] [kind position]))
        (mc/children (mr/resolve-schema ::data-testing.schema/coverage-kind))))

(mu/defn coverage :- ::data-testing.schema/coverage
  "The coverage of `subjects`, given their tests in `tests-by-subject` as [[readable-subject-tests]] returns them.
  Lists the subjects in kind and then name order, each with its status and its tests in name order, and counts over
  every subject. Leaves out a test of a subject outside `subjects`."
  [subjects         :- [:sequential ::data-testing.schema/coverage-subject]
   tests-by-subject :- ::subject-tests]
  (let [entities (into []
                       (map (fn [{test-type :type, subject-id :id, :as subject}]
                              (coverage-entity subject (get tests-by-subject [test-type subject-id] []))))
                       (sort-by (juxt (comp kind-positions :kind) by-name) subjects))]
    {:summary  (coverage-summary entities)
     :entities entities}))
