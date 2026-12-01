(ns metabase-enterprise.data-testing.fixture
  "Test fixtures as a run reads them: [[resolve-inputs]] replaces each input that names a fixture with the same rows
  written in the test, [[tests-naming]] finds the saved tests whose inputs name a fixture, and [[row->fixture]] reads a row of the `test_fixture` table, whose rows are in `fixture_rows`."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(def column->key
  "The columns of the `test_fixture` table whose key outside the table differs: `ROWS` is a reserved word in MySQL."
  {:fixture_rows :rows})

(defn row->fixture
  "The TestFixture `row`, a row of the table, with its rows under `:rows`, or nil."
  [row]
  (some-> row (set/rename-keys column->key)))

(mu/defn resolve-inputs :- ::data-testing.schema/inputs
  "`inputs` with each input that names a fixture replaced by a `:rows` input for the same table, with the fixture's
  columns and rows. Throws `::data-testing.errors/missing-fixture`, naming them, when this instance has no fixture with
  one of the entity ids that the inputs name."
  [inputs :- ::data-testing.schema/inputs]
  (let [fixture-ids (into [] (comp (filter #(= :fixture (:format %))) (map :fixture_id) (distinct)) inputs)]
    (if (empty? fixture-ids)
      inputs
      (let [by-id   (into {}
                          (map (juxt :entity_id row->fixture))
                          (data-testing.db/test-fixtures-by-entity-ids fixture-ids))
            missing (remove by-id fixture-ids)]
        (when (seq missing)
          (throw (data-testing.errors/ex
                  ::data-testing.errors/missing-fixture
                  (tru "There is no test fixture with the entity id: {0}" (str/join ", " missing))
                  {:fixture_ids   (vec missing)
                   :response/keys #{:fixture_ids}})))
        (mapv (fn [{:keys [format fixture_id table] :as input}]
                (if (= :fixture format)
                  (let [{:keys [columns rows]} (by-id fixture_id)]
                    {:table table :format :rows :columns columns :rows rows})
                  input))
              inputs)))))

(def ^:private test-types
  "The types of saved test, each of whose inputs can name a fixture."
  [:card :segment :transform])

(mu/defn tests-naming :- [:sequential [:map
                                       [:test_type ::data-testing.schema/test-type]
                                       [:id pos-int?]
                                       [:name :string]]]
  "The saved tests, of every type, with an input that names the fixture with `entity-id`, by type and then by name."
  [entity-id :- :string]
  (->> test-types
       (mapcat (fn [test-type]
                 (for [{:keys [id name inputs]} (data-testing.db/saved-tests-with-inputs-containing
                                                 (:model (data-testing.test-type/spec test-type)) entity-id)
                       :when (some #(and (= :fixture (:format %)) (= entity-id (:fixture_id %))) inputs)]
                   {:test_type test-type :id id :name name})))
       (sort-by (juxt :test_type :name :id))))
