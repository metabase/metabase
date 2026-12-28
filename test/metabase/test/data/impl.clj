(ns metabase.test.data.impl
  "Internal implementation of various helper functions in `metabase.test.data`."
  (:require
   [malli.util :as mut]
   [metabase.app-db.core :as mdb]
   [metabase.classloader.core :as classloader]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.events.core :as events]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.secrets.core :as secret]
   [metabase.test.data.impl.get-or-create :as test.data.impl.get-or-create]
   [metabase.test.data.impl.verify :as verify]
   [metabase.test.data.interface :as tx]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.warehouses.models.database :as database]
   [metabase.warehouses.schema :as warehouses.schema]
   [methodical.core :as methodical]
   [potemkin :as p]
   [toucan2.core :as t2]
   [toucan2.pipeline :as t2.pipeline]))

(set! *warn-on-reflection* true)

(comment verify/keep-me)

(p/import-vars
 [verify verify-data-loaded-correctly])

(def ^:dynamic *skip-dataset-prewarm?*
  "Whether [[prewarm-test-data!]] should do nothing.

  Bind this in helpers whose app DB must remain empty. See [[metabase.test.data/with-empty-h2-app-db!]]."
  false)

(defmulti get-or-create-database!
  "Create data warehouse database associated with `database-definition`, create corresponding Metabase Databases/Tables/Fields,
  and sync the Database. `driver` is a keyword name of a driver that implements test extension methods (as defined in
  the [[metabase.test.data.interface]] namespace); `driver` defaults to [[metabase.driver/*driver*]] if bound, or
  `:h2` if not. `database-definition` is anything that implements
  the [[metabase.test.data.interface/get-dataset-definition]] method."
  {:arglists '([driver database-definition])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod get-or-create-database! :default
  [driver dbdef]
  (test.data.impl.get-or-create/default-get-or-create-database! driver dbdef))

(defn- get-or-create-default-dataset!
  "Get or create the Test Data database for `driver`, which defaults to [[metabase.driver/*driver*]], or `:h2` if that
  is unbound."
  ([]       (get-or-create-default-dataset! (tx/driver)))
  ([driver] (get-or-create-database! driver (tx/default-dataset driver))))

(def ^:dynamic ^{:arglists '([])} ^:private *db-fn*
  "Implementation of `db` function that should return the current working test database when called, always with no
  arguments. By default, this is [[get-or-create-default-dataset!]] for the current [[metabase.driver/*driver*]], which
  does exactly what it suggests."
  #'get-or-create-default-dataset!)

(mu/defn db :- ::warehouses.schema/database
  []
  (*db-fn*))

(defn- make-memoized-test-database-id-fn
  "Create a function with the signature

    (f driver) => test-data-database-id

  That is memoized for the current application database."
  []
  (let [cached (mdb/memoize-for-application-db
                (fn [driver]
                  (u/the-id (get-or-create-default-dataset! driver))))]
    (fn [driver]
      ;; A cached ID can outlive the transaction that created its Database. Bypass the cache within a transaction so
      ;; rollback cannot leave a stale ID. Do not create the Database on a dedicated connection: the caller may hold
      ;; cluster-lock rows that would block that connection until timeout.
      ;; TODO (Chris 2026-08-18) -- On a cache miss, concurrent transactions cannot see one another's uncommitted
      ;; Database and may each create and sync a duplicate because `(name, engine)` is not unique. Quartz triggers
      ;; from the after-insert hook can also outlive a rollback. A dedicated connection can deadlock on cluster
      ;; locks held by the caller, while coordination that lasts until commit would be complex for a test-only path.
      ;; Materializing the dataset before opening the transaction avoids both problems.
      ;;
      ;; Inside a transaction, `mt/id` therefore costs a query, so a `t2/with-call-count` window expecting zero
      ;; calls must resolve its ids before opening.
      (if (mdb/in-transaction?)
        (u/the-id (get-or-create-default-dataset! driver))
        (cached driver)))))

(def ^:private memoized-test-data-database-id-fn
  "Atom with a function with the signature

    (f driver) => test-database-database-id"
  (atom nil))

(defn- reset-memoized-test-data-database-id! []
  (reset! memoized-test-data-database-id-fn (make-memoized-test-database-id-fn)))

(reset-memoized-test-data-database-id!)

(defn- test-data-database-id []
  (@memoized-test-data-database-id-fn (tx/driver)))

(def ^:private ^:dynamic ^{:arglists '([])} *db-id-fn*
  #'test-data-database-id)

(mu/defn db-id :- ::lib.schema.id/database
  []
  (*db-id-fn*))

(defonce ^:private prewarm-failures-logged
  (atom #{}))

(defn log-prewarm-failure!
  "Logs a warning that `what` could not be created ahead of a test, once per message of `e`."
  [what e]
  ;; A failed prewarm resurfaces much later as a row that does not exist. Log each message once, since a warehouse that
  ;; is down would otherwise produce a warning for every top-level `with-temp`.
  (let [message (ex-message e)]
    (when-not (contains? (first (swap-vals! prewarm-failures-logged conj message)) message)
      (log/warnf "Could not materialize %s: %s" what message))))

(defn prewarm-test-data!
  "Creates the test-data Database of the current driver if it does not exist yet.
  Call this before opening a scope that removes the rows created in it, such as a transaction that rolls back.
  Does nothing when [[*skip-dataset-prewarm?*]] is true, and only logs a failure."
  []
  ;; Created inside such a scope, the Database and its Tables would be removed while their memoized IDs survive and
  ;; refer to missing rows. A failure to build the dataset must not fail a test that does not use it.
  (when-not *skip-dataset-prewarm?*
    (try
      (db-id)
      (catch Throwable e
        (log-prewarm-failure! "the test dataset" e))))
  nil)

(derive :model/Database ::database.reset-memoized-test-data-database-id-on-delete)

;;; there's no Toucan 2 `define-after-delete` yet, but we can it by adding an after method that runs after transducing
;;; the query.
(methodical/defmethod t2.pipeline/transduce-query :after
  [#_query-type     :toucan.query-type/delete.*
   #_model          ::database.reset-memoized-test-data-database-id-on-delete
   #_resolved-query :default]
  "Clear cached `test-data` Database IDs when Databases are deleted."
  [_rf _query-type _model _parsed-args result]
  (reset-memoized-test-data-database-id!)
  result)

;;; ID lookup maps look like these:
;;;
;;; Table:
;;;
;;;    {"VENUES" 10, "USERS" 11, "CHECKINS" 12, "CATEGORIES" 13}
;;;
;;; Field:
;;;
;;;    [parent-id name] => ID
;;;
;;;    {[nil "PRICE"]       71
;;;     [nil "CATEGORY_ID"] 72
;;;     [nil "DATE"]        79
;;;     [nil "PASSWORD"]    77
;;;     [nil "VENUE_ID"]    82
;;;     [nil "ID"]          81
;;;     [nil "NAME"]        84
;;;     [nil "ID"]          83
;;;     [nil "USER_ID"]     80
;;;     [nil "LAST_LOGIN"]  76
;;;     [nil "ID"]          75
;;;     [nil "LONGITUDE"]   70
;;;     [nil "LATITUDE"]    74
;;;     [nil "NAME"]        73
;;;     [nil "NAME"]        78
;;;     [nil "ID"]          69}

(mu/defn- build-table-lookup-map
  [database-id :- ::lib.schema.id/database]
  (t2/select-fn->pk (juxt (constantly database-id) :name)
                    [:model/Table :id :name]
                    :db_id  database-id
                    :active true))

(mu/defn- build-field-lookup-map
  [table-id :- ::lib.schema.id/table]
  (t2/select-fn->pk (juxt :parent_id :name)
                    [:model/Field :id :name :parent_id]
                    :table_id table-id
                    :active   true))

;; Like the Database ID above, these maps are memoized for the application DB. Bypass the caches within a transaction
;; so a rollback cannot leave IDs for Tables and Fields that no longer exist.
(def ^:private ^{:arglists '([database-id])} cached-table-lookup-map
  (mdb/memoize-for-application-db build-table-lookup-map))

(defn- table-lookup-map [database-id]
  (if (mdb/in-transaction?)
    (build-table-lookup-map database-id)
    (cached-table-lookup-map database-id)))

(def ^:private ^{:arglists '([table-id])} cached-field-lookup-map
  (mdb/memoize-for-application-db build-field-lookup-map))

(defn- field-lookup-map [table-id]
  (if (mdb/in-transaction?)
    (build-field-lookup-map table-id)
    (cached-field-lookup-map table-id)))

(defn- cached-table-id [db-id table-name]
  (get (table-lookup-map db-id) [db-id table-name]))

(defn- cached-field-id [table-id parent-id field-name]
  (get (field-lookup-map table-id) [parent-id field-name]))

(def ^:dynamic ^{:added "0.51.0"} *dbdef-used-to-create-db*
  "The database definition used to create the currently bound test database. For those rare occasions when you need to
  refer back to it."
  nil)

(mu/defn do-with-db
  "Internal impl of [[metabase.test.data/with-db]]."
  [db    :- ::warehouses.schema/database
   thunk :- fn?]
  (binding [*db-fn*                   (constantly db)
            *db-id-fn*                (constantly (u/the-id db))
            *dbdef-used-to-create-db* nil]
    (thunk)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                       id                                                       |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- table-id-from-app-db
  [db-id table-name]
  (t2/select-one-pk [:model/Table :id] :db_id db-id, :name table-name, :active true))

(defn- throw-unfound-table-error [db-id table-name]
  (let [{driver :engine, db-name :name} (t2/select-one [:model/Database :name :engine] :id db-id)]
    (throw
     (Exception. (format "No Table %s found for %s Database %d %s.\nFound: %s"
                         (pr-str table-name) driver db-id (pr-str db-name)
                         (u/pprint-to-str (t2/select-pk->fn :name :model/Table, :db_id db-id, :active true)))))))

(mu/defn database-source-dataset-name :- :string
  "Get the name of the test dataset this Database was created from, e.g. `test-data`."
  [database :- [:or ::lib.schema.metadata/database ::warehouses.schema/database (mut/dissoc ::warehouses.schema/database.update :id)]]
  (get-in database [:settings :database-source-dataset-name]))

(mu/defn the-table-id :- ::lib.schema.id/table
  "Internal impl of `(data/id table)."
  [db-id      :- ::lib.schema.id/database
   table-name :- :string]
  (or (cached-table-id db-id table-name)
      (table-id-from-app-db db-id table-name)
      (let [db-name              (database-source-dataset-name (t2/select-one [:model/Database :settings] :id db-id))
            qualified-table-name (tx/db-qualified-table-name db-name table-name)]
        (cached-table-id db-id qualified-table-name)
        (table-id-from-app-db db-id qualified-table-name))
      (throw-unfound-table-error db-id table-name)))

(defn- field-id-from-app-db [table-id parent-id field-name]
  (t2/select-one-pk :model/Field, :active true, :table_id table-id, :name field-name, :parent_id parent-id))

(defn- qualified-field-name [parent-id field-name]
  (if parent-id
    (str (t2/select-one-fn (fn [field]
                             (qualified-field-name (:parent_id field) (:name field)))
                           [:model/Field :parent_id :name]
                           :id parent-id
                           :active true)
         \.
         field-name)
    field-name))

(defn- all-field-names [table-id]
  (t2/select-fn->fn :id
                    (fn [field]
                      (qualified-field-name (:parent_id field) (:name field)))
                    [:model/Field :id :parent_id :name]
                    :active true, :table_id table-id))

(defn- throw-unfound-field-errror
  [table-id parent-id field-name]
  (let [table-name      (t2/select-one-fn :name [:model/Table :name] :id table-id)
        field-name      (qualified-field-name parent-id field-name)
        all-field-names (all-field-names table-id)]
    (throw
     (ex-info (format "Couldn't find Field %s for Table %s.\nFound:\n%s"
                      (pr-str field-name) (pr-str table-name) (u/pprint-to-str all-field-names))
              {:field-name  field-name
               :table       table-name
               :table-id    table-id
               :all-fields  all-field-names}))))

(defn- the-field-id* [table-id parent-id field-name]
  (or (cached-field-id table-id parent-id field-name)
      (field-id-from-app-db table-id parent-id field-name)
      (throw-unfound-field-errror table-id parent-id field-name)))

(mu/defn the-field-id :- ::lib.schema.id/field
  "Internal impl of `(data/id table field)`."
  [table-id             :- ::lib.schema.id/table
   field-name           :- :string
   & nested-field-names :- [:* :string]]
  (loop [id (the-field-id* table-id nil field-name), [nested-field-name & more] nested-field-names]
    (if-not nested-field-name
      id
      (recur (the-field-id* table-id id nested-field-name) more))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              with-temp-copy-of-db                                              |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- publish-field-updates!
  "Publish the updates of the Fields that a copy makes with plain statements, `[field changes]` pairs with `field` the
  row before them, as one event, as the write functions of Field publish theirs."
  [pairs]
  (when (seq pairs)
    (events/publish-event! :event/field-update
                           (events/update-event (into {} (map (fn [[field _changes]] [(:id field) field])) pairs)
                                                (mapv (fn [[field changes]] (assoc changes :id (:id field))) pairs)))))

(defn- copy-table-fields! [old-table-id new-table-id]
  (let [old-fields (t2/select :model/Field :table_id old-table-id, :active true, {:order-by [[:id :asc]]})]
    (when (seq old-fields)
      (events/publish-event! :event/field-create
                             (events/create-event (vec (t2/insert-returning-instances! :model/Field
                                                                                       (for [field old-fields]
                                                                                         (-> field
                                                                                             (dissoc :id :fk_target_field_id)
                                                                                             (assoc :table_id new-table-id))))))))
    ;; Remap `:parent_id` on copied nested fields. The insert above leaves them pointing to the *old* parent
    ;; field ids; nested fields would otherwise reference fields in the original DB, which breaks anything that
    ;; walks the parent chain (e.g. resolve-fields → bulk-metadata-or-throw).
    ;; (name, nfc_path) uniquely identifies a field within a table, so we match across the old/new copies on that.
    (let [field-key      (juxt :name :nfc_path)
          new-fields     (t2/select :model/Field :table_id new-table-id, :active true)
          new-key->id    (into {} (map (juxt field-key :id)) new-fields)
          old-id->new-id (into {}
                               (keep (fn [{old-id :id, :as old-field}]
                                       (when-let [new-id (get new-key->id (field-key old-field))]
                                         [old-id new-id])))
                               old-fields)]
      (publish-field-updates!
       (vec (for [{new-id :id, old-parent-id :parent_id, :as new-field} new-fields
                  :when                                                 (some? old-parent-id)
                  :let                                                  [new-parent-id (get old-id->new-id old-parent-id)]
                  :when                                                 (and new-parent-id
                                                                             (not= new-parent-id old-parent-id))]
              (do (t2/update! :model/Field :id new-id {:parent_id new-parent-id})
                  [new-field {:parent_id new-parent-id}])))))
    ;; now copy the FieldValues as well. Only the full ones: an advanced FieldValues is looked up by a hash that
    ;; includes the id of the field it was cached for, so a copy of one can never be found again, and only turns
    ;; up in whatever a test counts.
    (let [old-field-id->name (t2/select-pk->fn :name :model/Field :table_id old-table-id :active true)
          new-field-name->id (t2/select-fn->pk :name :model/Field :table_id new-table-id :active true)
          old-field-values   (when-let [field-ids (seq (keys old-field-id->name))]
                               (t2/select :model/FieldValues :field_id [:in (set field-ids)] :type :full))]
      (when (seq old-field-values)
        (events/publish-event!
         :event/field-values-create
         (events/create-event
          (vec (t2/insert-returning-instances!
                :model/FieldValues
                (for [{old-field-id :field_id, :as field-values} old-field-values
                      :let                                       [field-name (get old-field-id->name old-field-id)]]
                  (-> field-values
                      (dissoc :id)
                      (assoc :field_id (get new-field-name->id field-name))
                      ;; Toucan after-select for FieldValues returns NULL human_readable_values as [] for FE-friendliness..
                      ;; preserve NULL in the app DB copy so we don't end up changing things that rely on checking whether its
                      ;; NULL like [[metabase.parameters.chain-filter/search-cached-field-values?]]
                      (update :human_readable_values not-empty)))))))))))

(defn- copy-db-tables! [old-db-id new-db-id]
  (let [old-tables    (t2/select :model/Table :db_id old-db-id, :active true, {:order-by [[:id :asc]]})
        new-tables    (when (seq old-tables)
                        (vec (t2/insert-returning-instances! :model/Table
                                                             (for [table old-tables]
                                                               (-> table
                                                                   (dissoc :id)
                                                                   (assoc :db_id new-db-id))))))
        _             (when (seq new-tables)
                        (events/publish-event! :event/table-create (events/create-event new-tables)))
        new-table-ids (sort (map :id new-tables))]
    (doseq [[old-table-id new-table-id] (zipmap (map :id old-tables) new-table-ids)]
      (copy-table-fields! old-table-id new-table-id))))

(defn- copy-db-fks! [old-db-id new-db-id]
  (let [pairs  (vec (for [{:keys [source-field source-table target-field target-table]}
                          (mdb/query {:select    [[:source-field.name :source-field]
                                                  [:source-table.name :source-table]
                                                  [:target-field.name :target-field]
                                                  [:target-table.name :target-table]]
                                      :from      [[(t2/table-name :model/Field) :source-field]]
                                      :left-join [[(t2/table-name :model/Table) :source-table] [:= :source-field.table_id :source-table.id]
                                                  [:metabase_field :target-field] [:= :source-field.fk_target_field_id :target-field.id]
                                                  [:metabase_table :target-table] [:= :target-field.table_id :target-table.id]]
                                      :where     [:and
                                                  [:= :source-table.db_id old-db-id]
                                                  [:= :target-table.db_id old-db-id]
                                                  :source-field.active
                                                  :target-field.active
                                                  :source-table.active
                                                  :target-table.active
                                                  [:not= :source-field.fk_target_field_id nil]]})]
                      [(the-field-id (the-table-id new-db-id source-table) source-field)
                       (the-field-id (the-table-id new-db-id target-table) target-field)]))
        fields (when (seq pairs)
                 (into {} (map (juxt :id identity)) (t2/select :model/Field :id [:in (set (map first pairs))])))]
    (publish-field-updates!
     (vec (for [[source-id target-id] pairs
                :let [changes {:fk_target_field_id target-id}]]
            (do (t2/update! :model/Field :id source-id changes)
                [(get fields source-id) changes]))))))

(defn- copy-db-tables-and-fields! [old-db-id new-db-id]
  (copy-db-tables! old-db-id new-db-id)
  (copy-db-fks! old-db-id new-db-id))

(defn- get-linked-secrets
  [{:keys [details] :as database}]
  (when-let [conn-props (secret/secret-conn-props-by-name (driver.u/database->driver database))]
    (into {}
          (keep (fn [prop-name]
                  (let [id-prop (keyword (str prop-name "-id"))]
                    (when-let [id (get details id-prop)]
                      [id-prop id]))))
          (keys conn-props))))

(defn- copy-secrets [database]
  (let [prop->old-id (get-linked-secrets database)]
    (if (seq prop->old-id)
      (let [secrets (t2/select [:model/Secret :id :name :kind :source :value] :id [:in (set (vals prop->old-id))])
            new-ids (t2/insert-returning-pks! :model/Secret (map #(dissoc % :id) secrets))
            old-id->new-id (zipmap (map :id secrets) new-ids)]
        (assoc database
               :details
               (reduce (fn [details [id-prop old-id]]
                         (assoc details id-prop (get old-id->new-id old-id)))
                       (:details database)
                       prop->old-id)))
      database)))

(def ^:dynamic *db-is-temp-copy?*
  "Whether the current test database is a temp copy created with the [[metabase.test/with-temp-copy-of-db]] macro."
  false)

(defn do-with-temp-copy-of-db!
  "Run `f` with a temporary Database that copies the details from the standard test database and syncs it, as the
  implementation of [[metabase.test/with-temp-copy-of-db]]."
  [f]
  (let [{old-db-id :id, :as old-db} (*db-fn*)
        original-db (-> old-db copy-secrets (select-keys [:details :engine :name :settings :dbms_version]))
        {new-db-id :id, :as new-db} (first (database/create-databases! [original-db]))]
    (try
      (copy-db-tables-and-fields! old-db-id new-db-id)
      (test.data.impl.get-or-create/set-test-db-permissions! new-db-id)
      (binding [*db-is-temp-copy?* true]
        (do-with-db new-db f))
      (finally
        (database/delete-databases! [new-db-id])))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                    dataset                                                     |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn resolve-dataset-definition
  "Impl for [[metabase.test/dataset]] macro. Resolve a dataset definition (e.g. `test-data` or `sad-toucan-incidents` in
  a namespace."
  [namespace-symb symb]
  @(or (ns-resolve namespace-symb symb)
       (do
         (classloader/require 'metabase.test.data.dataset-definitions)
         (ns-resolve 'metabase.test.data.dataset-definitions symb))
       (throw (Exception. (format "Dataset definition not found: '%s/%s' or 'metabase.test.data.dataset-definitions/%s'"
                                  namespace-symb symb symb)))))

(defn do-with-dataset
  "Impl for [[metabase.test/dataset]] macro."
  [dataset-definition f]
  (let [dbdef             (tx/get-dataset-definition dataset-definition)
        get-db!           (fn [driver]
                            (let [db (get-or-create-database! driver dbdef)]
                              (assert db)
                              (assert (pos-int? (:id db)))
                              db))
        cached            (mdb/memoize-for-application-db get-db!)
        ;; Bypass the cache within a transaction; see [[make-memoized-test-database-id-fn]].
        get-db-for-driver #(if (mdb/in-transaction?) (get-db! %) (cached %))
        db-fn             #(get-db-for-driver (tx/driver))]
    (binding [*db-fn*                   db-fn
              *db-id-fn*                #(u/the-id (db-fn))
              *dbdef-used-to-create-db* dbdef]
      (f))))

(defn- log! [fmt & args]
  ;; drop-dataset! is a clojure -X CLI entry point; stdout is the user interface
  #_{:clj-kondo/ignore [:discouraged-var]}
  (println (apply format fmt args)))

(defn drop-dataset!
  "Drop a test dataset by driver and name. Resolves the dataset name to its definition
   and calls [[metabase.test.data.interface/destroy-db!]].

   Can be called from the REPL or via clojure -X:

     clojure -X:dev:drivers:drivers-dev:test metabase.test.data.impl/drop-dataset! :driver '\"snowflake\"' :dataset-name '\"test-data\"'"
  [{:keys [driver dataset-name]}]
  (let [driver      (keyword driver)
        _           (classloader/require 'metabase.test.data.dataset-definitions)
        dataset-def (resolve-dataset-definition
                     'metabase.test.data.dataset-definitions
                     (symbol dataset-name))
        dbdef       (tx/get-dataset-definition dataset-def)]
    (log! "[%s] Dropping dataset '%s'..." (name driver) dataset-name)
    (tx/destroy-db! driver dbdef)
    (log! "[%s] Done." (name driver))))

;; kept bang-less to preserve this documented CLI entry point; it is only invoked explicitly
#_{:clj-kondo/ignore [:metabase/test-helpers-use-non-thread-safe-functions]}
(defn test-drop-dataset
  "Like [[drop-dataset!]] but checks existence before and after, verifying deletion.
   The historical CLI name is retained for compatibility.

     clojure -X:dev:drivers:drivers-dev:test metabase.test.data.impl/test-drop-dataset :driver '\"snowflake\"' :dataset-name '\"test-data\"'"
  [{:keys [driver dataset-name] :as opts}]
  (let [driver      (keyword driver)
        _           (classloader/require 'metabase.test.data.dataset-definitions)
        dataset-def (resolve-dataset-definition
                     'metabase.test.data.dataset-definitions
                     (symbol dataset-name))
        dbdef       (tx/get-dataset-definition dataset-def)]
    (log! "[%s] Checking if dataset '%s' exists..." (name driver) dataset-name)
    (if-not (tx/dataset-already-loaded? driver dbdef)
      (log! "[%s] Dataset '%s' does not exist, nothing to drop." (name driver) dataset-name)
      (do
        (log! "[%s] Dataset '%s' exists, proceeding with drop." (name driver) dataset-name)
        (drop-dataset! opts)
        (log! "[%s] Verifying dataset '%s' was deleted..." (name driver) dataset-name)
        (if (tx/dataset-already-loaded? driver dbdef)
          (do (log! "[%s] FAIL: dataset '%s' still exists after drop!" (name driver) dataset-name)
              (System/exit 1))
          (log! "[%s] PASS: dataset '%s' has been deleted." (name driver) dataset-name))))))
