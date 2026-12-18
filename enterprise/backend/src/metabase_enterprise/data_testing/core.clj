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

(mu/defn coverage-subject :- [:maybe ::data-testing.schema/coverage-subject]
  "The subject that a saved test could cover for the dependency graph's entity of `entity-type` whose row is `row`,
  with its `:id`, its `:name` and, for a card or an action, its `:type`. Nil for an entity of a type that no test
  covers, and for an implicit action, which no test can cover. A Python transform is a subject, though no test of it
  can be saved."
  [entity-type                                         :- :keyword
   {:keys [id], entity-name :name, subtype :type} :- [:map [:id ms/PositiveInt]]]
  (when (and (some #{entity-type} (mc/children (mr/resolve-schema ::data-testing.schema/test-type)))
             (not (and (= :action entity-type) (= :implicit subtype))))
    {:type entity-type
     :kind (if (= :card entity-type) subtype entity-type)
     :id   id
     :name entity-name}))

(mu/defn readable-subjects :- [:sequential ::data-testing.schema/coverage-subject]
  "Those of `subjects` that the current user can read, as a saved test's read check reads its subject. Per test type
  among `subjects`, one read of the subjects, plus what their read check reads."
  [subjects :- [:sequential ::data-testing.schema/coverage-subject]]
  (let [readable (into #{}
                       (mapcat (fn [[test-type of-type]]
                                 (let [model                   (:model (data-testing.test-type/spec test-type))
                                       {load-subjects :subjects} (data-testing.models/saved-test-spec model)]
                                   (map (fn [subject] [test-type (:id subject)])
                                        (mi/readable (load-subjects (mapv :id of-type)))))))
                       (group-by :type subjects))]
    (filterv (fn [{:keys [type id]}] (readable [type id])) subjects)))

(mr/def ::subject-tests
  "Saved tests, each with its newest run under `:last_run`, by the test type and id of their subject."
  [:map-of [:tuple ::data-testing.schema/test-type ms/PositiveInt] [:sequential :map]])

(mu/defn subject-tests :- ::subject-tests
  "The saved tests of `subjects` that the current user can read, each with its newest run, by the test type and id of
  its subject. Per test type among `subjects`, three reads: the tests, their subjects for the tests' read check, and
  the newest runs. It checks the tests itself, so it is safe on subjects that [[readable-subjects]] did not filter."
  [subjects :- [:sequential ::data-testing.schema/coverage-subject]]
  (into {}
        (mapcat (fn [[test-type of-type]]
                  (let [model                 (:model (data-testing.test-type/spec test-type))
                        {:keys [subject-key]} (data-testing.models/saved-test-spec model)
                        saved-tests           (mi/readable (data-testing.db/saved-tests-where model
                                                                                              subject-key
                                                                                              (mapv :id of-type)))]
                    (group-by (fn [saved-test] [test-type (subject-key saved-test)])
                              (t2/hydrate saved-tests :last_run)))))
        (group-by :type subjects)))

(def ^:private failing-statuses
  "The newest-run statuses that make a subject `failing`."
  #{:failed :error :timeout})

(def ^:private unrun-statuses
  "The newest-run statuses that make a subject `unrun`, when none makes it `failing`."
  #{:never-run :started})

(mu/defn- coverage-test :- ::data-testing.schema/coverage-test
  [{:keys [id last_run], test-name :name} :- :map]
  {:id          id
   :name        test-name
   :status      (if last_run (:status last_run) :never-run)
   :last_run_id (:id last_run)
   :last_run_at (:start_time last_run)})

(mu/defn- coverage-status :- ::data-testing.schema/coverage-status
  [tests :- [:sequential ::data-testing.schema/coverage-test]]
  (let [statuses (into #{} (map :status) tests)]
    (cond
      (empty? tests)                   :uncovered
      (some failing-statuses statuses) :failing
      (some unrun-statuses statuses)   :unrun
      :else                            :passing)))

(defn- by-name
  "A sort key: lower-case name, then id. The CLI's report orders names by an English collation instead, so the two
  orders can differ: on runs of digits (\"case 9\" before \"case 10\" there), on punctuation (\"a_b\" before \"a1\"), on
  accents, and on names that differ only in case."
  [{:keys [id], entity-name :name}]
  [(u/lower-case-en entity-name) id])

(mu/defn- coverage-entity :- ::data-testing.schema/coverage-entity
  [subject :- ::data-testing.schema/coverage-subject
   tests   :- [:sequential :map]]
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

(mu/defn- coverage-summary :- ::data-testing.schema/coverage-summary
  [entities :- [:sequential ::data-testing.schema/coverage-entity]]
  (let [{:keys [covered tests]} (coverage-counts entities)
        by-status               (frequencies (map :status entities))]
    {:entities {:total     (count entities)
                :covered   covered
                :uncovered (by-status :uncovered 0)
                :passing   (by-status :passing 0)
                :failing   (by-status :failing 0)
                :unrun     (by-status :unrun 0)}
     :tests    (merge {:total tests :passed 0 :failed 0 :error 0 :timeout 0 :started 0 :never-run 0}
                      (frequencies (mapcat #(map :status (:tests %)) entities)))
     :by_kind  (update-vals (group-by :kind entities) coverage-counts)}))

(def ^:private kind-positions
  "The place of each kind in a coverage report."
  (into {}
        (map-indexed (fn [position kind] [kind position]))
        (mc/children (mr/resolve-schema ::data-testing.schema/coverage-kind))))

(mu/defn coverage :- ::data-testing.schema/coverage
  "The coverage of `subjects`, each with its tests in `subject-tests`, as [[subject-tests]] returns them: subjects in
  kind and then name order, each with its tests in name order and its status, and the counts over every subject. A
  test of a subject outside `subjects` is left out."
  [subjects      :- [:sequential ::data-testing.schema/coverage-subject]
   subject-tests :- ::subject-tests]
  (let [entities (into []
                       (map (fn [{:keys [type id] :as subject}]
                              (coverage-entity subject (get subject-tests [type id] []))))
                       (sort-by (juxt (comp kind-positions :kind) by-name) subjects))]
    {:summary  (coverage-summary entities)
     :entities entities}))
