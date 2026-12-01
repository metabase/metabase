(ns metabase-enterprise.data-testing.fixture-api
  "`/api/ee/test-fixture`: saved sets of rows that any data test uses as the data of an input, by naming the fixture's
  entity id. Every endpoint needs Data Studio access, and on an instance where remote sync keeps synced content
  read-only, no fixture can be created, changed, or deleted."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.models.test-fixture :as data-testing.models.test-fixture]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.models.interface :as mi]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mu/defn- fixture-response :- ::data-testing.schema/test-fixture
  "The TestFixture `row`, a row of the table, as the API returns it."
  [row :- :map]
  (-> (data-testing.fixture/row->fixture row)
      (select-keys [:id :entity_id :name :format :columns :rows :creator_id :created_at :updated_at])))

(defn- check-name-free
  "Throw a 400 when a TestFixture other than the one with `id` has the name `fixture-name`: the name names the
  fixture's file."
  [fixture-name id]
  (when (some #(and (= fixture-name (:name %)) (not= id (:id %))) (data-testing.db/test-fixtures))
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
  to. Every row carries exactly the declared columns. The fixture names no table: a test's input names the table and
  the fixture, as `{\"table\": {...}, \"format\": \"fixture\", \"fixture_id\": \"<the fixture's entity_id>\"}`, and a
  run reads the fixture's rows as the same rows written in the input. The name is unique."
  [_route-params
   _query-params
   body :- ::data-testing.schema/test-fixture.request]
  (api/create-check :model/TestFixture body)
  (check-name-free (:name body) nil)
  (let [[{:keys [id]}] (data-testing.models.test-fixture/create-test-fixtures!
                        [(assoc body :creator_id api/*current-user-id*)])]
    (fixture-response (data-testing.db/test-fixture id))))

(api.macros/defendpoint :put "/:id" :- ::data-testing.schema/test-fixture
  "Update a test fixture. Omitted fields are left unchanged. The rows must carry exactly the columns the fixture has
  after the update. The tests that use the fixture are not checked against the new rows; a test that no longer fits
  them is refused when it runs."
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

(defn- check-unused
  "Throw a 400 that names the saved tests whose inputs name `fixture`, when there are any."
  [fixture]
  (when-let [tests (seq (data-testing.fixture/tests-naming (:entity_id fixture)))]
    (throw (ex-info (tru "Test fixture {0} is used by these tests: {1}. Change their inputs before deleting it."
                         (pr-str (:name fixture)) (str/join ", " (map #(pr-str (:name %)) tests)))
                    {:status-code   400
                     :tests         (vec tests)
                     :response/keys #{:tests}}))))

(api.macros/defendpoint :delete "/:id" :- :nil
  "Delete a test fixture. Refused, naming the tests, while any saved test has an input that names the fixture. A
  remote-sync pull or an import that removes the fixture deletes it all the same, and a run of such a test is then
  refused for the missing fixture."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (let [fixture (api/write-check (data-testing.db/test-fixture id))]
    (check-unused fixture))
  (data-testing.models.test-fixture/delete-test-fixtures! [id])
  nil)

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/test-fixture` routes."
  (api.macros/ns-handler *ns* +auth))
