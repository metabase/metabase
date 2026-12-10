(ns metabase-enterprise.data-testing.fixture
  "Test fixtures as tests use them: an input names a fixture by entity id, and a run reads the fixture's rows in its
  place."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [malli.core :as mc]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.permissions :as data-testing.permissions]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase.models.interface :as mi]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private column->key
  "The columns of the `test_fixture` table whose key outside the table differs: `ROWS` is a reserved word in MySQL."
  {:fixture_rows :rows})

(defn row->fixture
  "The TestFixture `row`, as selected from the `test_fixture` table, with its rows under `:rows`, or nil."
  [row]
  (some-> row (set/rename-keys column->key)))

(defn fixture->row
  "`fixture`, a TestFixture or the keys to write of one, with its rows under the table's column `:fixture_rows`."
  [fixture]
  (set/rename-keys fixture (set/map-invert column->key)))

(mu/defn fixture-ids :- [:sequential :string]
  "The entity ids of the fixtures that `inputs` name, each once, in the order of the inputs."
  [inputs :- ::data-testing.schema/inputs]
  (into [] (comp (filter #(= :fixture (:format %))) (map :fixture_id) (distinct)) inputs))

(mu/defn readable-inputs? :- :boolean
  "Whether `inputs` name no test fixture, or the current user may read test fixtures."
  [inputs :- ::data-testing.schema/inputs]
  (boolean (or (empty? (fixture-ids inputs))
               (data-testing.permissions/may-read?))))

(defn- missing-fixture-ids
  "The entity ids of the test fixtures that `inputs` name and `fixture-exists?` does not hold."
  [inputs fixture-exists?]
  (into [] (remove fixture-exists?) (fixture-ids inputs)))

(mu/defn runnable-flags :- [:sequential :boolean]
  "For each of `inputs-list`, whether [[resolve-inputs]] accepts those inputs for the current user: they name no test
  fixture, or the user may read test fixtures and every fixture named exists."
  [inputs-list :- [:sequential ::data-testing.schema/inputs]]
  (let [named   (into [] (comp (filter readable-inputs?) (mapcat fixture-ids) (distinct)) inputs-list)
        exists? (if (seq named)
                  (into #{} (map :entity_id) (data-testing.db/test-fixtures-by-entity-ids named [:entity_id]))
                  #{})]
    (mapv #(and (readable-inputs? %) (empty? (missing-fixture-ids % exists?))) inputs-list)))

(mu/defn resolve-inputs :- ::data-testing.schema/inputs
  "`inputs` with each input that names a fixture replaced by a `:rows` input for the same table, with the fixture's
  columns and rows.

  Throws `::data-testing.errors/unreadable-fixture` when the inputs name a fixture and the current user may not read
  fixtures, and otherwise `::data-testing.errors/missing-fixture`, listing the entity ids, when this instance has no
  fixture with one of the entity ids that the inputs name."
  [inputs :- ::data-testing.schema/inputs]
  (let [ids (fixture-ids inputs)]
    (if (empty? ids)
      inputs
      (let [_       (when-not (readable-inputs? inputs)
                      (throw (data-testing.errors/ex
                              ::data-testing.errors/unreadable-fixture
                              (tru "This test names a test fixture, and you do not have permission to read test fixtures.")
                              {})))
            by-id   (into {} (map (juxt :entity_id row->fixture)) (data-testing.db/test-fixtures-by-entity-ids ids))
            missing (missing-fixture-ids inputs by-id)]
        (when (seq missing)
          (throw (data-testing.errors/ex
                  ::data-testing.errors/missing-fixture
                  (tru "There is no test fixture with these entity ids: {0}" (str/join ", " missing))
                  {:fixture_ids   missing
                   :response/keys #{:fixture_ids}})))
        (mapv (fn [{:keys [format fixture_id table] :as input}]
                (if (= :fixture format)
                  (let [{:keys [columns rows]} (by-id fixture_id)]
                    {:table table :format :rows :columns columns :rows rows})
                  input))
              inputs)))))

(def ^:private test-types
  "Every type of saved test. An input of a test of any type can name a fixture."
  (mc/children (mr/resolve-schema ::data-testing.schema/test-type)))

(def ^:private subject-key
  {:transform :transform_id
   :card      :card_id
   :action    :action_id
   :segment   :segment_id
   :measure   :measure_id})

(def ^:private table-items-by-ids
  {:segment data-testing.db/segments-by-ids
   :measure data-testing.db/measures-by-ids})

(defn- subject-table-ids
  [test-type subject-ids]
  (when-let [items-by-ids (table-items-by-ids test-type)]
    (into {}
          (map (juxt :id :table_id))
          (when (seq subject-ids)
            (items-by-ids (into [] (distinct) subject-ids))))))

(mu/defn tests-naming :- [:sequential [:map
                                       [:test_type  ::data-testing.schema/test-type]
                                       [:id         pos-int?]
                                       [:name       :string]
                                       [:subject_id pos-int?]
                                       [:table_id   {:optional true} [:maybe pos-int?]]
                                       [:can_read   :boolean]]]
  "The saved tests, of every type, with an input that names the fixture with `entity-id`, by type and then by name,
  each with the id of the thing it tests, the table of that thing for a segment or measure test, and whether the
  current user can read it."
  [entity-id :- :string]
  (->> test-types
       (mapcat (fn [test-type]
                 (let [model       (:model (data-testing.test-type/spec test-type))
                       candidates  (data-testing.db/saved-tests-with-inputs-containing model entity-id)
                       saved-tests (t2/hydrate (filterv #(some #{entity-id} (fixture-ids (:inputs %))) candidates)
                                               :can_read)
                       subject-id  (subject-key test-type)
                       table-ids   (subject-table-ids test-type (map subject-id saved-tests))]
                   (for [saved-test saved-tests]
                     (cond-> {:test_type  test-type
                              :id         (:id saved-test)
                              :name       (:name saved-test)
                              :subject_id (subject-id saved-test)
                              :can_read   (boolean (mi/can-read? saved-test))}
                       table-ids (assoc :table_id (get table-ids (subject-id saved-test))))))))
       (sort-by (juxt :test_type :name :id))))
