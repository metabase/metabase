(ns metabase-enterprise.data-testing.fixture-api
  "`/api/ee/test-fixture`: saved sets of rows that any data test uses as the data of an input, by naming the fixture's
  entity id. Every endpoint needs Data Studio access, and on an instance where remote sync keeps synced content
  read-only, no fixture can be created, changed, or deleted."
  (:require
   [clojure.string :as str]
   [malli.core :as mc]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.models.test-fixture :as data-testing.models.test-fixture]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.models.interface :as mi]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru trun]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(mu/defn- fixture-response :- ::data-testing.schema/test-fixture
  "The TestFixture `row`, a row of the table, as the API returns it."
  [row :- :map]
  (-> (data-testing.fixture/row->fixture row)
      (select-keys [:id :entity_id :name :format :columns :rows :creator_id :created_at :updated_at])))

(defn- check-name-free
  "Throw a 400 when a TestFixture other than the one with `id` has the name `fixture-name`."
  [fixture-name id]
  (when (some #(not= id %) (data-testing.db/test-fixture-ids-named fixture-name))
    (throw (ex-info (tru "A test fixture named {0} already exists." (pr-str fixture-name))
                    {:status-code 400}))))

(api.macros/defendpoint :get "/" :- [:sequential ::data-testing.schema/test-fixture]
  "List the test fixtures, in name order."
  []
  (api/check-data-studio-access)
  (mapv fixture-response (mi/readable (data-testing.db/test-fixtures))))

(api.macros/defendpoint :get "/:id" :- ::data-testing.schema/test-fixture
  "Get a test fixture."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (fixture-response (api/read-check (data-testing.db/test-fixture id))))

(api.macros/defendpoint :post "/" :- ::data-testing.schema/test-fixture
  "Create a test fixture: rows for one table, with the columns they carry and the type each column's cells are cast
  to. The fixture names no table: a test's input names the table and the fixture, as `{\"table\": {...}, \"format\":
  \"fixture\", \"fixture_id\": \"<the fixture's entity_id>\"}`, and a run reads the fixture's rows as the same rows
  written in the input. Refused with a 400 when a row does not carry exactly the declared columns, or when another
  fixture has the name."
  [_route-params
   _query-params
   body :- ::data-testing.schema/test-fixture.request]
  (api/create-check :model/TestFixture body)
  (check-name-free (:name body) nil)
  (let [[{:keys [id]}] (data-testing.models.test-fixture/create-test-fixtures!
                        [(assoc body :creator_id api/*current-user-id*)])]
    (fixture-response (data-testing.db/test-fixture id))))

(api.macros/defendpoint :put "/:id" :- ::data-testing.schema/test-fixture
  "Update a test fixture. Omitted fields are left unchanged. Refused with a 400 when the fixture's rows would not carry
  exactly its declared columns after the update, or when another fixture has the new name. The tests that use the
  fixture are not checked against the new rows; a test that no longer fits them is refused when it runs."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   body :- ::data-testing.schema/test-fixture.update-request]
  (api/update-check (api/read-check (data-testing.db/test-fixture id)) body)
  (when (contains? body :name)
    (check-name-free (:name body) id))
  (when (seq body)
    (data-testing.models.test-fixture/update-test-fixtures! [(assoc body :id id)]))
  (fixture-response (data-testing.db/test-fixture id)))

(def ^:private test-types
  "Every type of saved test. An input of a test of any type can name a fixture."
  (mc/children (mr/resolve-schema ::data-testing.schema/test-type)))

(defn- saved-test-spec
  [test-type]
  (data-testing.models/saved-test-spec (:model (data-testing.test-type/spec test-type))))

(def ^:private subject-details
  {:card    (fn [card] {:card_type (:type card)})
   :segment (fn [segment] {:table_id (:table_id segment)})
   :measure (fn [measure] {:table_id (:table_id measure)})})

(defn- saved-tests-naming
  [test-type entity-id]
  (let [model      (:model (data-testing.test-type/spec test-type))
        candidates (data-testing.db/saved-tests-with-inputs-containing model entity-id)]
    (t2/hydrate (filterv #(some #{entity-id} (data-testing.fixture/fixture-ids (:inputs %))) candidates)
                :can_read)))

(defn- subjects-by-id
  [test-type saved-tests]
  (let [{:keys [subject-key subjects]} (saved-test-spec test-type)]
    (u/index-by :id (subjects (into [] (comp (map subject-key) (distinct)) saved-tests)))))

(defn- tests-of-type-naming
  [test-type entity-id]
  (let [saved-tests (saved-tests-naming test-type entity-id)
        subject-key (:subject-key (saved-test-spec test-type))
        details     (subject-details test-type)
        id->subject (if details (subjects-by-id test-type saved-tests) {})]
    (for [saved-test saved-tests]
      (merge {:test_type  test-type
              :id         (:id saved-test)
              :name       (:name saved-test)
              :subject_id (subject-key saved-test)
              :can_read   (boolean (mi/can-read? saved-test))}
             (when details (details (id->subject (subject-key saved-test))))))))

(defn- with-table
  [id->table test]
  (if (contains? test :table_id)
    (-> test (dissoc :table_id) (assoc :table (id->table (:table_id test))))
    test))

(defn- with-tables
  [tests]
  (let [id->table (u/index-by :id (data-testing.db/table-locations (into [] (keep :table_id) tests)))]
    (map #(with-table id->table %) tests)))

(mu/defn- tests-naming :- [:sequential [:merge
                                        ::data-testing.schema/test-fixture.using-test
                                        [:map {:closed true}
                                         [:can_read :boolean]]]]
  "The saved tests, of every type, with an input that names the fixture with `entity-id`, by type and then by name,
  each with the id of the thing it tests, the type of the card of a card test, the table of the segment or measure of
  a segment or measure test, and whether the current user can read it."
  [entity-id :- :string]
  (->> test-types
       (mapcat #(tests-of-type-naming % entity-id))
       with-tables
       (sort-by (juxt :test_type (comp u/lower-case-en :name) :id))))

(defn- tests-using
  [fixture]
  (let [tests (tests-naming (:entity_id fixture))]
    {:tests                 (into [] (comp (filter :can_read) (map #(dissoc % :can_read))) tests)
     :unreadable_test_count (count (remove :can_read tests))}))

(api.macros/defendpoint :get "/:id/tests" :- ::data-testing.schema/test-fixture.usage
  "List the saved tests that name the test fixture in an input, by type and then by name. Only the tests that the
  caller can read are listed; `unreadable_test_count` gives the number of the others."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (tests-using (api/read-check (data-testing.db/test-fixture id))))

(defn- readable-tests-message
  [fixture-name readable]
  (if (seq readable)
    (tru "Test fixture {0} is used by these tests: {1}. Change their inputs, or delete them, before deleting it."
         fixture-name (str/join ", " (map (comp pr-str :name) readable)))
    (tru "Test fixture {0} is used by tests, and cannot be deleted while they use it." fixture-name)))

(defn- in-use-message
  [fixture-name readable unreadable-count]
  (cond-> (readable-tests-message fixture-name readable)
    (pos? unreadable-count) (str " " (trun "{0} test that you cannot read uses it."
                                           "{0} tests that you cannot read use it."
                                           unreadable-count))))

(defn- check-unused
  "Throw a 400 when saved tests name `fixture` in their inputs. The response lists, under `tests`, those the current
  user can read, and gives the number of the others under `unreadable_test_count`."
  [fixture]
  (let [{:keys [tests unreadable_test_count] :as usage} (tests-using fixture)]
    (when (or (seq tests) (pos? unreadable_test_count))
      (throw (ex-info (in-use-message (pr-str (:name fixture)) tests unreadable_test_count)
                      (assoc usage
                             :status-code   400
                             :error-code    "test-fixture.in-use"
                             :response/keys #{:tests :unreadable_test_count}))))))

(api.macros/defendpoint :delete "/:id" :- :nil
  "Delete a test fixture. Refused with a 400 while any saved test has an input that names the fixture: the response
  lists the tests that the caller can read, and gives the number of the others. A remote-sync pull that removes the
  fixture's file deletes it all the same, and a run of such a test is then refused for the missing fixture."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (let [fixture (api/write-check (data-testing.db/test-fixture id))]
    (check-unused fixture))
  (data-testing.models.test-fixture/delete-test-fixtures! [id])
  nil)

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/test-fixture` routes."
  (api.macros/ns-handler *ns* +auth))
