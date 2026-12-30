(ns metabase-enterprise.data-testing.dependencies
  "The dependencies specs of the saved-test models. A saved test depends on its subject, on the tables that its inputs
  stand in for, on the test fixtures that its inputs name, and on what the SQL of its `:sql` inputs reads."
  (:require
   [metabase-enterprise.data-testing.analysis :as data-testing.analysis]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase-enterprise.data-testing.util :as data-testing.util]
   [metabase.dependencies.core :as dependencies]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.queries.core :as queries]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(def ^:private test-type->entity-type
  "The entity type of each saved-test model's nodes, by the test type of the model."
  {:transform :transform-test
   :card      :card-test
   :segment   :segment-test
   :measure   :measure-test
   :action    :action-test})

(mr/def ::saved-tests
  [:sequential ::data-testing.schema/saved-test])

(mu/defn- input-table-ids :- [:set ::lib.schema.id/table]
  "The ids of the tables among `tables`, active Tables of one Database whose default schema is `default-schema`, that
  the inputs `inputs` stand in for. An input without a schema stands in for the table of that name in the default
  schema."
  [inputs         :- ::data-testing.schema/inputs
   tables         :- [:sequential ::data-testing.db/active-table]
   default-schema :- [:maybe :string]]
  (let [key->ids (u/group-by #(data-testing.util/table-key nil %) :id conj #{} tables)]
    (into #{}
          (mapcat #(key->ids (data-testing.util/table-key default-schema (:table %))))
          inputs)))

(mu/defn- sql-input-dependencies :- [:maybe :metabase.dependencies.schema/dependencies]
  "The union of the dependencies of the SQL of the `:sql` inputs `inputs`, read through `metadata-provider`."
  [inputs            :- ::data-testing.schema/inputs
   metadata-provider :- ::lib.schema.metadata/metadata-provider]
  (apply dependencies/merge-dependencies
         (for [{input-format :format, sql :sql} inputs
               :when (= :sql input-format)]
           (dependencies/native-query-dependencies (lib/native-query metadata-provider sql)))))

(defn- subjects-by-id
  [{:keys [subject-key subjects]} saved-tests]
  (u/index-by :id (subjects (into [] (comp (keep subject-key) (distinct)) saved-tests))))

(defn- databases-by-id
  [database-ids]
  (u/index-by :id (data-testing.db/database-default-schemas (vec database-ids))))

(defn- metadata-providers-by-database-id
  "A delay of the metadata provider of each of the Databases `database-ids`, so that only the Databases of SQL inputs
  read their metadata."
  [database-ids]
  (into {} (map (fn [id] [id (delay (lib-be/application-database-metadata-provider id))])) database-ids))

(defn- tables-by-database-id
  [database-ids saved-tests]
  (let [folded-names (into []
                           (comp (mapcat :inputs)
                                 (map (comp data-testing.util/fold-identifier :name :table))
                                 (distinct))
                           saved-tests)]
    (if (and (seq database-ids) (seq folded-names))
      (group-by :db_id (data-testing.db/active-tables-named (vec database-ids) folded-names))
      {})))

(defn- fixture-ids-by-entity-id
  [saved-tests]
  (u/index-by :entity_id :id (data-testing.db/test-fixtures-by-entity-ids
                              (into [] (comp (mapcat (comp data-testing.fixture/fixture-ids :inputs)) (distinct))
                                    saved-tests)
                              [:id :entity_id])))

(defn- test-dependencies
  [{:keys [test-type subject-key]}
   {:keys [database metadata-provider tables fixture-ids]}
   {:keys [inputs] :as saved-test}]
  (dependencies/merge-dependencies
   (when-let [subject-id (subject-key saved-test)]
     {test-type #{subject-id}})
   {:test-fixture (into #{} (keep fixture-ids) (data-testing.fixture/fixture-ids inputs))}
   {:table (if database
             (input-table-ids inputs (get tables (:id database) []) (:default_schema database))
             #{})}
   (when (and database (some #(= :sql (:format %)) inputs))
     (sql-input-dependencies inputs @metadata-provider))))

(mu/defn- hydrate :- ::saved-tests
  "The saved tests `saved-tests`, of the model whose saved-test spec is `test-spec`, each carrying its dependencies or
  the exception that computing them threw. A fixture that this instance lacks gives no edge."
  [{:keys [subject-key database-id] :as test-spec} :- :map
   saved-tests                                     :- ::saved-tests]
  (let [id->subject (subjects-by-id test-spec saved-tests)
        test-db-id  #(some-> (id->subject (subject-key %)) database-id)
        id->database (databases-by-id (into #{} (keep test-db-id) saved-tests))
        db-id->mp    (metadata-providers-by-database-id (keys id->database))
        context      {:tables      (tables-by-database-id (keys id->database) saved-tests)
                      :fixture-ids (fixture-ids-by-entity-id saved-tests)}]
    (dependencies/with-row-values saved-tests ::dependencies
      (fn [saved-test]
        (let [db-id (test-db-id saved-test)]
          (test-dependencies test-spec
                             (assoc context :database (id->database db-id) :metadata-provider (db-id->mp db-id))
                             saved-test))))))

(mu/defn- saved-test-dependencies :- :metabase.dependencies.schema/dependencies
  "The dependencies of the hydrated saved test `saved-test`. Throws the exception that computing them threw."
  [saved-test :- ::data-testing.schema/saved-test]
  (dependencies/row-value saved-test ::dependencies))

(mu/defn- items :- [:maybe :map]
  "The query of the saved tests of `model` whose subject the `:items` of the subject's spec selects for `opts`. The
  card-type filter of `opts` does not apply to subjects."
  [model                           :- :keyword
   {:keys [test-type subject-key]} :- :map
   opts                            :- :metabase.dependencies.items/items-opts]
  (when-let [subject-items (when-let [subject-items-fn (:items (dependencies/entity-spec test-type))]
                             (subject-items-fn (dissoc opts :card-types)))]
    (data-testing.db/dependency-saved-test-items model subject-key subject-items)))

(mu/defn test-fixture-items :- [:maybe :map]
  "The query of every TestFixture for an admin or a data analyst, and nil for any other user."
  [{:keys [is-superuser? is-data-analyst?]} :- :metabase.dependencies.items/items-opts]
  (when (or is-superuser? is-data-analyst?)
    (data-testing.db/dependency-test-fixture-items)))

(mu/defn saved-tests-naming-fixtures :- [:map-of :keyword [:set ms/PositiveInt]]
  "Returns, as `{entity-type #{id}}`, every saved test whose inputs name one of the created TestFixtures `fixtures`,
  and possibly other saved tests."
  [fixtures :- [:sequential ::data-testing.schema/stored-test-fixture]]
  (let [entity-ids (into [] (comp (map :entity_id) (distinct)) fixtures)]
    (into {}
          (keep (fn [[test-type entity-type]]
                  (when-let [ids (not-empty (set (data-testing.db/saved-test-ids-with-inputs-containing-any
                                                  (:model (data-testing.test-type/spec test-type))
                                                  entity-ids)))]
                    [entity-type ids])))
          test-type->entity-type)))

(mu/defn- saved-tests-on-databases :- [:map-of :keyword [:set ms/PositiveInt]]
  "Returns the saved tests of `model`, as `{entity-type #{id}}`, whose runs send SQL to one of the Databases with
  `database-ids`."
  [model                                                    :- :keyword
   {:keys [test-type subject-key subject-ids-of-databases]} :- :map
   database-ids                                             :- [:sequential ::lib.schema.id/database]]
  (let [subject-ids (vec (distinct (subject-ids-of-databases database-ids)))
        ids         (when (seq subject-ids)
                      (data-testing.db/saved-test-ids-of-subjects model subject-key subject-ids))]
    (if (seq ids)
      {(test-type->entity-type test-type) (set ids)}
      {})))

(mu/defn card-ids-of-databases :- [:sequential ::lib.schema.id/card]
  "The ids of the Cards whose query is on one of the Databases with `database-ids`."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (into [] (map :id) (queries/card-ids-for-databases-reducible database-ids)))

(def ^:private upstream-analysis-columns
  "The columns of an entity whose update can change whether the tests of any subject downstream of it could run: what
  the subject compiles through it."
  {:card    #{:dataset_query}
   :segment #{:definition}
   :measure #{:definition}})

(def ^:private subject-analysis-columns
  "The columns of a subject, by test type, whose update can change whether its tests could run, beyond what its
  output columns mark. Any update of a subject written with its parts, such as an action, counts."
  {;; what the tests compile, whose change can leave the card's result columns as they were
   :card      #{:dataset_query :archived}
   ;; what the tests compile and name the output by
   :transform #{:source :target}
   :segment   #{:archived}
   :measure   #{:archived}
   :action    #{:archived}})

(mu/defn- card-test-usage-groups :- [:map-of ms/PositiveInt [:enum :question-test :model-test :metric-test]]
  "The group each CardTest with an id in `card-test-ids` counts under among the dependents of what it depends on:
  `:<type>-test`, from the type of its Card, so that a question's, a model's and a metric's tests count apart."
  [card-test-ids :- [:sequential ms/PositiveInt]]
  (update-vals (data-testing.db/card-types-of-card-tests card-test-ids) #(keyword (str (name %) "-test"))))

(mu/defn saved-test-spec :- dependencies/Spec
  "The dependencies spec of the saved-test model `model`, whose saved-test spec is `test-spec`."
  [model     :- :keyword
   {:keys [test-type subject-key database-columns database-columns-via refuses-archived?] :as test-spec} :- :map]
  (cond-> {:type                    (test-type->entity-type test-type)
           :dependent-only?         true
           :counts-as-use-of        #{:test-fixture}
           :subject-hydration-key   test-type
           :items                   #(items model test-spec %)
           :hydrate                 #(hydrate test-spec %)
           :dependencies            saved-test-dependencies
           :analysis-hydrate        #(data-testing.analysis/with-subjects test-spec %)
           :analysis                #(data-testing.analysis/analysis test-spec %)
           :analysis-version        data-testing.analysis/analysis-version
           :analyzed?               data-testing.analysis/analyzed?
           :dependency-columns      #{subject-key :inputs}
           :analysis-columns        (cond-> #{subject-key :inputs :expectations :now}
                                      (= :action test-type) (conj :parameters))
           :dependency-columns-of   {test-type database-columns}
           :analysis-columns-of     {test-type (subject-analysis-columns test-type)}
           :dependency-columns-via  (update-vals (or database-columns-via {})
                                                 (fn [columns] {:via test-type :columns columns}))
           :reads-default-schema-of #(saved-tests-on-databases model test-spec %)
           ;; whether actions are on is a database setting, and an action test needs a writable connection
           :analysis-database-columns (cond-> #{:default_schema}
                                        (= :action test-type) (conj :settings :write_data_details))
           :analysis-columns-upstream upstream-analysis-columns}
    (= :card test-type) (assoc :usage-groups card-test-usage-groups)
    ;; the report leaves out the tests of an archived or internal subject; only the models whose subject can be
    ;; archived refuse edits of such tests, so a transform's tests, whose subject cannot be archived, get no clause
    refuses-archived?   (assoc :reported-clause #(data-testing.db/reported-subject-clause
                                                  (t2/model-for-automagic-hydration model test-type) subject-key %))))
