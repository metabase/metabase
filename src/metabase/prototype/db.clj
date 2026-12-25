(ns metabase.prototype.db
  "App DB queries for the prototype module."
  (:require
   [metabase.collections.core :as collections]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.metrics.core :as metrics]
   [metabase.queries.models.card :as queries.card]
   [metabase.util.malli :as mu]
   [metabase.warehouses.schema :as warehouses.schema]
   [toucan2.core :as t2]))

(def database-name
  "Name of the Database that holds the prototype dataset."
  "Prototype Data")

(mu/defn prototype-database
  "The prototype Database, or nil."
  []
  (t2/select-one :model/Database :name database-name :engine :postgres))

(mu/defn prototype-database-id :- [:maybe ::lib.schema.id/database]
  "The id of the prototype Database, or nil."
  []
  (t2/select-one-pk :model/Database :name database-name :engine :postgres))

(mu/defn insert-prototype-database!
  "Insert the prototype Database and return it."
  [details :- ::warehouses.schema/database.details]
  (t2/insert-returning-instance! :model/Database
                                 :name    database-name
                                 :engine  :postgres
                                 :details details))

(mu/defn update-database-details!
  "Set the `details` of the Database with `database-id`."
  [database-id :- ::lib.schema.id/database
   details     :- ::warehouses.schema/database.details]
  (t2/update! :model/Database database-id {:details details}))

(mu/defn table-ids-by-name :- [:map-of :string ::lib.schema.id/table]
  "Map of table name to id for the tables of the Database with `database-id` in `schema`."
  [database-id :- ::lib.schema.id/database
   schema      :- :string]
  (t2/select-fn->pk :name :model/Table :db_id database-id :schema schema :active true))

(mu/defn field-ids-by-name :- [:map-of :string ::lib.schema.id/field]
  "Map of field name to id for the top-level fields of the Table with `table-id`."
  [table-id :- ::lib.schema.id/table]
  (t2/select-fn->pk :name :model/Field :table_id table-id :parent_id nil))

(defn- set-user-values!
  "Write `values` to the row of `model` with `id` and record them as user values in its `settings-model` row, so that
  sync does not change them. `flags` go only to the settings row."
  ([model settings-model settings-pk id values]
   (set-user-values! model settings-model settings-pk id values {}))
  ([model settings-model settings-pk id values flags]
   (let [settings (merge values flags)]
     (t2/with-transaction [_]
       (if (t2/exists? settings-model settings-pk id)
         (t2/update! settings-model settings-pk id settings)
         (t2/insert! settings-model (assoc settings settings-pk id)))
       (t2/update! model id values)))))

(mu/defn set-field-semantic-type!
  "Set the semantic type of the Field with `field-id` as a user value, so that sync does not change it. A nil
  semantic type is a user value too: the Field has no semantic type."
  [field-id      :- ::lib.schema.id/field
   semantic-type :- [:maybe :keyword]]
  ;; The settings row records a nil semantic type as a user value only with its flag.
  (set-user-values! :model/Field :model/FieldUserSettings :field_id field-id
                    {:semantic_type semantic-type} {:semantic_type_set true}))

(mu/defn set-table-display-name!
  "Set the display name of the Table with `table-id` as a user value, the same as an edit in the data model."
  [table-id     :- ::lib.schema.id/table
   display-name :- :string]
  (set-user-values! :model/Table :model/TableUserSettings :table_id table-id {:display_name display-name}))

(mu/defn set-field-description!
  "Set the description of the Field with `field-id` as a user value, the same as an edit in the data model."
  [field-id    :- ::lib.schema.id/field
   description :- :string]
  (set-user-values! :model/Field :model/FieldUserSettings :field_id field-id {:description description}))

(mu/defn first-admin-id :- [:maybe ::lib.schema.id/user]
  "The id of the first active admin, or nil before the setup."
  []
  (t2/select-one-pk :model/User :is_superuser true :is_active true {:order-by [[:id :asc]]}))

(defn upsert-segment!
  "Insert or update the Segment named `segment-name` on the Table `table-id`. Returns its id."
  [table-id segment-name {:keys [description definition creator-id]}]
  (if-let [id (t2/select-one-pk :model/Segment :table_id table-id :name segment-name)]
    (do (t2/update! :model/Segment id {:description description :definition definition :archived false})
        id)
    (t2/insert-returning-pk! :model/Segment {:table_id    table-id
                                             :name        segment-name
                                             :description description
                                             :definition  definition
                                             :creator_id  creator-id})))

(defn upsert-measure!
  "Insert or update the Measure named `measure-name` on the Table `table-id`. Returns its id."
  [table-id measure-name {:keys [description definition creator-id]}]
  (if-let [id (t2/select-one-pk :model/Measure :table_id table-id :name measure-name)]
    (do (t2/update! :model/Measure id {:description description :definition definition :archived false})
        id)
    (t2/insert-returning-pk! :model/Measure {:table_id    table-id
                                             :name        measure-name
                                             :description description
                                             :definition  definition
                                             :creator_id  creator-id})))

(defn library-metrics-collection-id!
  "The id of the Metrics Collection of the Library. Creates the Library when there is none."
  []
  (let [library (or (collections/library-collection) (collections/create-library-collection!))]
    (t2/select-one-pk :model/Collection
                      :type     collections/library-metrics-collection-type
                      :location (str "/" (:id library) "/"))))

(defn upsert-metric!
  "Insert or update the metric named `metric-name` on the Table `table-id` in the Collection `collection-id`.
  `definition` is the query of the metric: the table with one aggregation. Returns its id."
  [collection-id table-id metric-name {:keys [description definition creator-id]}]
  (if-let [id (t2/select-one-pk :model/Card
                                :type          :metric
                                :collection_id collection-id
                                :table_id      table-id
                                :name          metric-name)]
    (do (queries.card/update-cards! [{:id            id
                                      :description   description
                                      :dataset_query definition
                                      :archived      false}])
        id)
    (:id (first (queries.card/create-cards! [{:name                   metric-name
                                              :type                   :metric
                                              :description            description
                                              :dataset_query          definition
                                              :display                :scalar
                                              :visualization_settings {}
                                              :collection_id          collection-id
                                              :creator_id             creator-id}])))))

(defn top-level-collection-id!
  "The id of the top-level Collection named `collection-name`. Creates it when there is none."
  [collection-name]
  (or (t2/select-one-pk :model/Collection
                        :name              collection-name
                        :location          "/"
                        :personal_owner_id nil
                        :archived          false)
      (t2/insert-returning-pk! :model/Collection {:name collection-name})))

(defn upsert-question!
  "Insert or update the saved question named `question-name` in the Collection `collection-id`. `definition` is its
  query, `display` its chart type and `settings` its visualization settings. Returns its id."
  [collection-id question-name {:keys [description definition display settings creator-id]}]
  (if-let [id (t2/select-one-pk :model/Card
                                :type          :question
                                :collection_id collection-id
                                :name          question-name)]
    (do (queries.card/update-cards! [{:id                     id
                                      :description            description
                                      :dataset_query          definition
                                      :display                display
                                      :visualization_settings settings
                                      :archived               false}])
        id)
    (:id (first (queries.card/create-cards! [{:name                   question-name
                                              :type                   :question
                                              :description            description
                                              :dataset_query          definition
                                              :display                display
                                              :visualization_settings settings
                                              :collection_id          collection-id
                                              :creator_id             creator-id}])))))

(defn metric-dimension-id
  "The id of the dimension of the metric `metric-id` on the column `column-name`, or nil."
  [metric-id column-name]
  (some (fn [dimension] (when (= column-name (:name dimension)) (:id dimension)))
        ;; computed on read, not stored on the card
        (-> (metrics/with-dimensions [(t2/select-one :model/Card :id metric-id)]) first :dimensions)))

(defn upsert-glossary-entry!
  "Insert or update the glossary entry for `term`."
  [term definition creator-id]
  (if-let [id (t2/select-one-pk :model/Glossary :term term)]
    (t2/update! :model/Glossary id {:definition definition})
    (t2/insert! :model/Glossary {:term term :definition definition :creator_id creator-id})))

(defn upsert-ai-context!
  "Insert or replace the AI context of the entity with `entity-type` (\"table\", \"segment\", ...) and `entity-id`."
  [entity-type entity-id ai-context]
  (if (t2/exists? :model/OsiAiContext :entity_type entity-type :entity_local_id entity-id)
    (t2/update! :model/OsiAiContext :entity_type entity-type :entity_local_id entity-id {:ai_context ai-context})
    (t2/insert! :model/OsiAiContext {:entity_type     entity-type
                                     :entity_local_id entity-id
                                     :ai_context      ai-context})))
