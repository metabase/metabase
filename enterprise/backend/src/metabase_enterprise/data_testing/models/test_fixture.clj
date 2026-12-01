(ns metabase-enterprise.data-testing.models.test-fixture
  "`:model/TestFixture`, a saved set of rows that any number of data tests use as the data of an input. An input names
  its fixture by the fixture's entity id, with no foreign key: a test can name a fixture this instance lacks.

  The table holds the rows in `fixture_rows`, since `ROWS` is a reserved word in MySQL; the write functions here take
  and return them under `:rows`."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [malli.error :as me]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.serialization :as data-testing.serialization]
   [metabase-enterprise.data-testing.util :as data-testing.util]
   [metabase.api.common :as api]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.core :as audit]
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

(def ^:private row->fixture data-testing.fixture/row->fixture)

(defn- fixture->row
  "`fixture`, a TestFixture or the columns to write of one, as a row of the table."
  [fixture]
  (set/rename-keys fixture (set/map-invert data-testing.fixture/column->key)))

;;; ------------------------------------------------- Permissions --------------------------------------------------

(defn- may-change-fixtures?
  "Whether the current user may create, change, or delete test fixtures: they may enter Data Studio, and remote sync,
  which syncs every fixture, does not keep synced content read-only."
  []
  (and (api/entitled-data-analyst?)
       (not (remote-sync/read-only?))))

(defmethod mi/can-create? :model/TestFixture
  [_model _fixture]
  (may-change-fixtures?))

(defmethod mi/can-update? :model/TestFixture
  [fixture _changes]
  (mi/can-write? fixture))

(methodical/defmethod t2/batched-hydrate [:model/TestFixture :can_read]
  "Whether the current user may read each fixture: any fixture, when they may enter Data Studio."
  [_model k fixtures]
  (let [answer (boolean (api/entitled-data-analyst?))]
    (mapv #(vary-meta % assoc k answer) fixtures)))

(methodical/defmethod t2/batched-hydrate [:model/TestFixture :can_write]
  "Whether the current user may change or delete each fixture."
  [_model k fixtures]
  (let [answer (may-change-fixtures?)]
    (mapv #(assoc % k answer) fixtures)))

;;; ---------------------------------------------------- Writes ----------------------------------------------------

(def ^:private topics
  {:create :event/test-fixture-create
   :update :event/test-fixture-update
   :delete :event/test-fixture-delete})

(mu/defn create-test-fixtures! :- [:sequential ::data-testing.schema/test-fixture]
  "Insert the TestFixtures `fixtures` in one transaction, publishing their create event, and return the inserted
  fixtures."
  ([fixtures :- [:sequential ::data-testing.schema/test-fixture.create]]
   (create-test-fixtures! fixtures nil))
  ([fixtures :- [:sequential ::data-testing.schema/test-fixture.create]
    opts     :- :metabase.events.schema/write-opts]
   (mapv row->fixture
         (mdb/create-batched! :model/TestFixture (mapv fixture->row fixtures)
                              {:after-create #(events/publish-event! (:create topics) (events/create-event % opts))}))))

(defn- check-rows-match-columns!
  "Throw a 400 unless each of `updates`, rows of the table, leaves its fixture with rows that carry exactly its
  columns, given `id->stored`, the fixtures as stored."
  [updates id->stored]
  (doseq [{:keys [id] :as update} updates
          :when (some #(contains? update %) [:columns :fixture_rows])
          :let  [after (row->fixture (merge (get id->stored id) update))]]
    (when-let [error (mr/explain ::data-testing.schema/fixture-rows (select-keys after [:columns :rows]))]
      (throw (ex-info (tru "Test fixture {0} would have rows that do not carry exactly its columns: {1}"
                           id (str/join "; " (flatten (me/humanize error))))
                      {:status-code 400}))))
  nil)

(mu/defn update-test-fixtures! :- :nil
  "Apply the changes in each of `updates`, the id of a TestFixture and the columns to change, in one transaction,
  publishing their update event. Throws a 400 when an update leaves a fixture with rows that do not carry exactly its
  columns."
  ([updates :- [:sequential ::data-testing.schema/test-fixture.update]]
   (update-test-fixtures! updates nil))
  ([updates :- [:sequential ::data-testing.schema/test-fixture.update]
    opts    :- :metabase.events.schema/write-opts]
   (mdb/update-batched! :model/TestFixture (mapv fixture->row updates)
                        {:before-update (fn [batch id->stored] (check-rows-match-columns! batch id->stored) batch)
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
  (mapv row->fixture rows))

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
