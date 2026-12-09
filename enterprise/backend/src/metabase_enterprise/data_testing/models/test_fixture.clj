(ns metabase-enterprise.data-testing.models.test-fixture
  "`:model/TestFixture`, a saved set of rows that any number of data tests use as the data of an input. An input names
  its fixture by the fixture's entity id, with no foreign key: a test can name a fixture this instance lacks.

  The table holds the rows in `fixture_rows`, since `ROWS` is a reserved word in MySQL; the write functions here take
  and return them under `:rows`."
  (:require
   [clojure.string :as str]
   [malli.error :as me]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.dependencies :as data-testing.dependencies]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.permissions :as data-testing.permissions]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.serialization :as data-testing.serialization]
   [metabase-enterprise.data-testing.util :as data-testing.util]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.core :as audit]
   [metabase.dependencies.core :as dependencies]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.models.interface :as mi]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(methodical/defmethod t2/table-name :model/TestFixture [_model] :test_fixture)

(doto :model/TestFixture
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/entity-id)
  (derive :hook/timestamped?))

(t2/deftransforms :model/TestFixture
  {:format       mi/transform-keyword
   :columns      (data-testing.util/json-column ::data-testing.schema/fixture-columns)
   :fixture_rows (data-testing.util/json-column ::data-testing.schema/fixture-row-list)})

;;; ------------------------------------------------- Permissions --------------------------------------------------

(defmethod mi/can-create? :model/TestFixture
  [_model _fixture]
  (data-testing.permissions/may-change?))

(defmethod mi/can-update? :model/TestFixture
  [fixture _changes]
  (mi/can-write? fixture))

(methodical/defmethod t2/batched-hydrate [:model/TestFixture :can_read]
  "Whether the current user may read each fixture: any fixture, when they may enter Data Studio."
  [_model k fixtures]
  (data-testing.permissions/hydrate-can-read k fixtures))

(methodical/defmethod t2/batched-hydrate [:model/TestFixture :can_write]
  "Whether the current user may change or delete each fixture."
  [_model k fixtures]
  (data-testing.permissions/hydrate-can-write k fixtures))

;;; ---------------------------------------------------- Writes ----------------------------------------------------

(def ^:private topics
  {:create :event/test-fixture-create
   :update :event/test-fixture-update
   :delete :event/test-fixture-delete})

(defn- check-rows-match-columns!
  "Throw a 400 unless the rows of `fixture`, a TestFixture with its rows under `:rows`, carry exactly its declared
  `:columns`. `label`, the fixture's id or name, names it in the message."
  [label fixture]
  (when-let [error (mr/explain ::data-testing.schema/fixture-rows (select-keys fixture [:columns :rows]))]
    (throw (ex-info (tru "Test fixture {0} would have rows that do not carry exactly its columns: {1}"
                         label (str/join "; " (flatten (me/humanize error))))
                    {:status-code 400}))))

(mu/defn create-test-fixtures! :- [:sequential ::data-testing.schema/test-fixture]
  "Insert the TestFixtures `fixtures` in one transaction, publishing their create event, and return the inserted
  fixtures. Throws a 400 when a fixture's rows do not carry exactly its declared `:columns`."
  ([fixtures :- [:sequential ::data-testing.schema/test-fixture.create]]
   (create-test-fixtures! fixtures nil))
  ([fixtures :- [:sequential ::data-testing.schema/test-fixture.create]
    opts     :- :metabase.events.schema/write-opts]
   ;; An import or a pull reaches this without the API's request schema, and production skips `mu/defn` schemas.
   (doseq [fixture fixtures]
     (check-rows-match-columns! (:name fixture) fixture))
   (mapv data-testing.fixture/row->fixture
         (mdb/create-batched! :model/TestFixture (mapv data-testing.fixture/fixture->row fixtures)
                              {:after-create #(events/publish-event! (:create topics) (events/create-event % opts))}))))

(defn- check-updates!
  "Throw a 400 unless each of `updates`, in the table's form, leaves its fixture with rows that carry exactly the
  fixture's declared `:columns`, given `id->stored`, the fixtures as stored."
  [updates id->stored]
  (doseq [{:keys [id] :as update} updates
          :when (some #(contains? update %) [:columns :fixture_rows])]
    (check-rows-match-columns! id (data-testing.fixture/row->fixture (merge (get id->stored id) update)))))

(mu/defn update-test-fixtures! :- :nil
  "Apply the changes in each of `updates`, the id of a TestFixture and the keys to change, in one transaction,
  publishing their update event. Throws a 400 when an update leaves a fixture with rows that do not carry exactly its
  declared `:columns`."
  ([updates :- [:sequential ::data-testing.schema/test-fixture.update]]
   (update-test-fixtures! updates nil))
  ([updates :- [:sequential ::data-testing.schema/test-fixture.update]
    opts    :- :metabase.events.schema/write-opts]
   (mdb/update-batched! :model/TestFixture (mapv data-testing.fixture/fixture->row updates)
                        {:before-update (fn [batch id->stored] (check-updates! batch id->stored) batch)
                         :reread?      true
                         :after-update (fn [rows id->stored id->updated]
                                         (events/publish-event! (:update topics)
                                                                (events/update-event id->stored rows
                                                                                     (assoc opts :objects id->updated))))})
   nil))

(mu/defn delete-test-fixtures! :- :nil
  "Delete the TestFixtures with `ids` in one transaction, publishing their delete event."
  [ids :- [:sequential ms/PositiveInt]]
  (mdb/delete-batched! :model/TestFixture ids
                       {:before-delete #(events/publish-event! (:delete topics) (events/delete-event %))})
  nil)

;;; ---------------------------------------------------- Specs -----------------------------------------------------

(defmethod app-db-copy/spec :model/TestFixture [_model]
  {:skip? false})

(defmethod audit/spec :model/TestFixture [_model]
  {:track          [:name :format]
   :track-redacted [:creator_id :columns :fixture_rows]
   :skip           [:entity_id]})

(defn- import-rows
  "The TestFixtures that an import writes, `rows` of the table, as the write functions take them."
  [rows]
  (mapv data-testing.fixture/row->fixture rows))

(defmethod serialization/spec :model/TestFixture [_]
  {:schema        ::data-testing.schema/external-test-fixture
   :copy          [:entity_id :name :columns]
   :transform     {:creator_id   serialization/user-transform
                   :format       {:export (fn [_store _rows values _opts] (mapv name values))
                                  :import (fn [_store _entities values _opts] (mapv keyword values))}
                   :fixture_rows {:export (fn [_store _rows values _opts] values)
                                  ;; YAML reads the keys of a row as keywords; a row is keyed by column name, a string.
                                  :import (fn [_store _entities values _opts]
                                            (mapv #(lib/normalize ::data-testing.schema/fixture-row-list %) values))
                                  :as     :rows}}
   :insert!       #(create-test-fixtures! (import-rows %) {:writer :import})
   :update!       #(do (update-test-fixtures! (import-rows %) {:writer :import}) %)
   :delete!       delete-test-fixtures!
   :storage-paths data-testing.serialization/test-fixture-storage-paths})

(defmethod remote-sync/spec :model/TestFixture
  [_model]
  ;; No filter clause: every fixture syncs, and a run refuses a test whose fixture the instance lacks.
  {:synced-items data-testing.db/synced-test-fixture-items})

(mu/defn- dependency-items :- [:maybe :map]
  "The query of the TestFixtures that the dependencies lists hold for `opts`: every TestFixture for a user who may
  enter Data Studio, and none for anyone else."
  [{:keys [is-superuser? is-data-analyst?]} :- :metabase.dependencies.items/items-opts]
  (when (or is-superuser? is-data-analyst?)
    (data-testing.db/dependency-test-fixture-items)))

(defmethod dependencies/spec :model/TestFixture [_model]
  {:type                    :test-fixture
   :used-by-dependent-only? true
   :items                   dependency-items
   :named-by                data-testing.dependencies/saved-tests-naming-fixtures})
