(ns metabase-enterprise.data-testing.dependencies
  "The dependencies specs of the saved-test models. A saved test depends on its subject, on the tables its inputs stand
  in for, on the test fixtures they name, and on what the SQL of its `:sql` inputs reads. Its expectations add nothing: their SQL may read only the
  inputs and the subject's output."
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.util :as data-testing.util]
   [metabase.dependencies.core :as dependencies]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.util :as u]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(def ^:private test-type->entity-type
  "The entity type of each saved-test model's nodes, by the test type of the model."
  {:transform :transform-test
   :card      :card-test
   :segment   :segment-test
   :measure   :measure-test
   :action    :action-test})

(defn- input-table-ids
  "The ids of the tables among `tables`, active Tables of one Database whose default schema is `default-schema`, that
  the inputs `inputs` stand in for. An input without a schema stands in for a table of the default schema, as the run
  replaces it."
  [inputs tables default-schema]
  (let [table-key (fn [schema table-name] [(data-testing.util/fold-identifier schema)
                                           (data-testing.util/fold-identifier table-name)])
        key->ids  (u/group-by #(table-key (:schema %) (:name %)) :id conj #{} tables)]
    (into #{}
          (mapcat (fn [{{:keys [schema name]} :table}]
                    (key->ids (table-key (or schema default-schema) name))))
          inputs)))

(defn- sql-input-dependencies
  "The union of the dependencies of the SQL of the `:sql` inputs `inputs`, read through `metadata-provider`."
  [inputs metadata-provider]
  (apply dependencies/merge-dependencies
         (for [{:keys [format sql]} inputs
               :when (= :sql format)]
           (dependencies/native-query-dependencies (lib/native-query metadata-provider sql)))))

(mu/defn- hydrate :- [:sequential :map]
  "The saved tests `saved-tests` of the model whose saved-test spec is `test-spec` with their dependencies, or the
  exception that computing them threw, in their metadata, which [[saved-test-dependencies]] reads: their subjects,
  the Databases of those, and the tables and fixtures their inputs name are each loaded once. A fixture this instance
  lacks gives no edge."
  [{:keys [test-type subject-key subjects database-id]} :- :map
   saved-tests                                          :- [:sequential :map]]
  (let [id->subject (u/index-by :id (subjects (into [] (comp (keep subject-key) (distinct)) saved-tests)))
        test-db-id  #(some-> (id->subject (subject-key %)) database-id)
        db-id->mp   (into {}
                          (map (juxt identity lib-be/application-database-metadata-provider))
                          (into #{} (keep test-db-id) saved-tests))
        db-id->tables (group-by :db_id
                                (data-testing.db/active-tables-named
                                 (vec (keys db-id->mp))
                                 (into []
                                       (comp (mapcat :inputs)
                                             (map (comp data-testing.util/fold-identifier :name :table))
                                             (distinct))
                                       saved-tests)))
        eid->fixture-id (into {}
                              (map (juxt :entity_id :id))
                              (data-testing.db/test-fixtures-by-entity-ids
                               (into [] (comp (mapcat (comp data-testing.fixture/fixture-ids :inputs)) (distinct))
                                     saved-tests)
                               [:id :entity_id]))]
    (mapv (fn [{:keys [inputs] :as saved-test}]
            (vary-meta saved-test assoc ::dependencies
                       (try
                         (let [db-id (test-db-id saved-test)
                               mp    (db-id->mp db-id)]
                           (dependencies/merge-dependencies
                            (when-let [subject-id (subject-key saved-test)]
                              {test-type #{subject-id}})
                            {:test-fixture (into #{}
                                                 (keep eid->fixture-id)
                                                 (data-testing.fixture/fixture-ids inputs))}
                            (when mp
                              {:table (input-table-ids inputs
                                                       (db-id->tables db-id)
                                                       (:default-schema (lib.metadata/database mp)))})
                            (when mp
                              (sql-input-dependencies inputs mp))))
                         (catch Exception e
                           e))))
          saved-tests)))

(mu/defn- saved-test-dependencies :- :metabase.dependencies.schema/dependencies
  "The dependencies of the saved test `saved-test`, which [[hydrate]] put in its metadata. Throws the exception that
  computing them threw."
  [saved-test :- :map]
  (let [deps (::dependencies (meta saved-test))]
    (cond
      (nil? deps)                (throw (ex-info "The dependencies of the saved test were not hydrated"
                                                 {:id (:id saved-test)}))
      (instance? Throwable deps) (throw deps)
      :else                      deps)))

(mu/defn- items :- [:maybe :map]
  "The query of the saved tests of `model`, whose saved-test spec is `test-spec`, that the dependencies lists hold for
  `opts`: those whose subject they hold."
  [model                           :- :keyword
   {:keys [test-type subject-key]} :- :map
   opts                            :- :metabase.dependencies.items/items-opts]
  (let [subject-items (:items (dependencies/entity-spec test-type))]
    (data-testing.db/dependency-saved-test-items model subject-key
                                                 (when subject-items
                                                   (subject-items (dissoc opts :card-types))))))

(mu/defn saved-test-spec :- dependencies/Spec
  "The dependencies spec of the saved-test model `model`, whose saved-test spec is `test-spec`."
  [model                                         :- :keyword
   {:keys [test-type subject-key] :as test-spec} :- :map]
  {:type               (test-type->entity-type test-type)
   :dependent-only?    true
   :items              #(items model test-spec %)
   :hydrate            #(hydrate test-spec %)
   :dependencies       saved-test-dependencies
   :dependency-columns #{subject-key :inputs}})
