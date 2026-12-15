(ns metabase.measures.models.measure
  "A Measure is a saved MBQL 'macro', expanding to an `:aggregation` clause. It is tied to a table and contains
   exactly one aggregation expression."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.audit-app.core :as audit]
   [metabase.collections.models.collection :as collection]
   [metabase.dependencies.core :as dependencies]
   [metabase.eid-translation.spec :as eid-translation]
   [metabase.events.core :as events]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.measures.db :as measures.db]
   [metabase.measures.dependencies :as measures.dependencies]
   [metabase.measures.replacement :as measures.replacement]
   [metabase.measures.schema :as measures.schema]
   [metabase.measures.serialization :as measures.serialization]
   [metabase.metrics.core :as metrics]
   [metabase.models.interface :as mi]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.query-permissions.core :as query-perms]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.replacement.spec :as replacement]
   [metabase.revisions.core :as revisions]
   [metabase.search.core :as search]
   [metabase.serialization.core :as serialization]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouses.models.database :as database]
   [methodical.core :as methodical]
   [toucan2.core :as t2]
   [toucan2.tools.hydrate :as t2.hydrate]))

(set! *warn-on-reflection* true)

(methodical/defmethod t2/table-name :model/Measure [_model] :measure)
(methodical/defmethod t2/model-for-automagic-hydration [:default :measure] [_original-model _k] :model/Measure)

(t2/deftransforms :model/Measure
  {:definition         lib-be/transform-query
   :dimensions         metrics/transform-dimensions
   :dimension_mappings metrics/transform-dimension-mappings})

(doto :model/Measure
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/timestamped?)
  (derive :hook/entity-id))

(defn- definition-table-id
  "The id of the Table `definition`, a full query, is built on, read without the app DB."
  [definition]
  (:source-table (lib-be/query-first-stage definition)))

;;; ----------------------------------------------------- Hooks ------------------------------------------------------

(t2/define-before-insert :model/Measure
  [{:keys [definition] :as measure}]
  (assoc measure :table_id (definition-table-id definition)))

(t2/define-before-update :model/Measure
  [{:keys [definition] :as measure}]
  (let [changes (t2/changes measure)]
    (when (contains? changes :creator_id)
      (throw (ex-info (tru "You cannot change the creator of a Measure.") {:status-code 400})))
    (when (and (contains? changes :table_id) (not (contains? changes :definition)))
      (throw (ex-info (tru "The table of a Measure follows its definition; change the definition instead.") {:status-code 400})))
    (cond-> measure
      (contains? changes :definition) (assoc :table_id (definition-table-id definition)))))

;;; -------------------------------------------------- Permissions ---------------------------------------------------

(methodical/defmethod t2/batched-hydrate [:model/Measure :can_read]
  "Whether the current user can read each of `measures`, which they can when they read its Table, the Tables answered
  together."
  [_model _k measures]
  (collection/hydrate-table-content-can-read measures))

(methodical/defmethod t2/batched-hydrate [:model/Measure :can_query]
  "Whether the current user may run the definition of each of `measures`: they read it, and the query permission check
  allows its `definition`."
  [_model k measures]
  (query-perms/assoc-can-query measures k :definition))

(methodical/defmethod t2/batched-hydrate [:model/Measure :can_write]
  "Whether the current user can write each of `measures`, which they can when they write Measures of its Table."
  [_model _k measures]
  (collection/hydrate-table-content-can-write measures))

(defn- definition-writable?
  "Whether the current user can write Measures of the Table `definition` is built on."
  [definition]
  (let [table (some-> definition not-empty definition-table-id measures.db/table)]
    (boolean (and table (seq (collection/writable-table-ids [table]))))))

(defmethod mi/can-create? :model/Measure
  [_model {:keys [definition]}]
  (definition-writable? definition))

(defenterprise sandboxes-allow-measure-update?
  "Whether sandboxing lets the current user apply `changes` to `measure`, which OSS always does."
  metabase-enterprise.sandbox.models.sandbox
  [_measure _changes]
  true)

(defmethod mi/can-update? :model/Measure
  [measure changes]
  (and (mi/can-write? measure)
       (or (not (contains? changes :definition))
           (definition-writable? (:definition changes)))
       (sandboxes-allow-measure-update? measure changes)))

;;; --------------------------------------------------- Hydration ----------------------------------------------------

(mu/defn- definition-description :- [:maybe ::lib.schema.common/non-blank-string]
  "Calculate a nice description of a Measure's definition."
  [{:keys [definition], :as _measure} :- (ms/InstanceOf :model/Measure)]
  (when (some? definition)
    (try
      (lib/describe-top-level-key definition :aggregation)
      (catch Throwable e
        (log/errorf "Error calculating Measure description: %s" (ex-message e))
        nil))))

(methodical/defmethod t2/batched-hydrate [:model/Measure :table]
  "The whole Table of each of `measures`."
  [_model k measures]
  (mi/instances-with-hydrated-data
   measures k
   #(measures.db/tables-by-ids (distinct (keep :table_id measures)))
   :table_id))

(methodical/defmethod t2.hydrate/batched-hydrate [:model/Measure :definition_description]
  [_model _key measures]
  (for [measure measures]
    (assoc measure :definition_description (definition-description measure))))

;;; ----------------------------------------------------- Writes -----------------------------------------------------

(defn- check-definition
  "Throws a 400 unless `definition` fits a Measure."
  [definition]
  (mu/validate-throw ::measures.schema/measure.definition (lib-be/normalize-query definition)))

(defn- check-definitions-of-new-measures
  "Throws unless the definition of each of the new Measure `rows` fits a Measure and every Measure it refers to exists."
  [rows]
  (run! (fn [{:keys [definition]}]
          (check-definition definition)
          (lib/check-measure-overwrite nil (lib-be/normalize-query definition)))
        rows))

(mu/defn create-measures! :- [:sequential (ms/InstanceOf :model/Measure)]
  "Insert the Measure `rows` and return the inserted instances, in one transaction, publishing their create event, a
  definition that refers to a Measure that does not exist throwing."
  [rows :- [:sequential ::measures.schema/measure.create]]
  (app-db/create-batched! :model/Measure rows
                          {:before-create check-definitions-of-new-measures
                           :after-create  #(events/publish-event! :event/measure-create (events/create-event %))}))

(defn- check-changed-definition
  "Throws when the new definition in `changes` of one of the Measures with `ids`, `stored` as they are, differs from the
  stored one and refers to the Measure itself or to a Measure that makes a cycle."
  [ids changes stored]
  (when (contains? changes :definition)
    (let [definition (lib-be/normalize-query (:definition changes))]
      (doseq [id    ids
              :when (not= definition (some-> (get stored id) :definition lib-be/normalize-query))]
        (lib/check-measure-overwrite id definition)))))

(defn- check-measure-updates
  "Throw a 400 unless every one of `updates`, over the Measures `id->stored`, satisfies these rules:

  - a new definition fits a Measure
  - a new definition does not refer to the Measure itself or make a cycle of Measures"
  [updates id->stored]
  (doseq [{:keys [id] :as row} updates]
    (when (contains? row :definition)
      (check-definition (:definition row)))
    (check-changed-definition [id] (dissoc row :id) id->stored)))

(defn- assoc-measure-tables
  "`updates` of Measures, each with the table its new definition gives, computed once for each distinct definition."
  [updates _id->stored]
  (let [table-ids (into {} (map (fn [definition] [definition (definition-table-id definition)]))
                        (distinct (keep :definition updates)))]
    (mapv #(cond-> % (contains? % :definition) (assoc :table_id (get table-ids (:definition %)))) updates)))

(mu/defn update-measures! :- :nil
  "Apply `updates`, each the `:id` of a Measure with the columns to give it, in one transaction, publishing their update
  event with the `:writer` and `:context` of `opts`."
  ([updates :- [:sequential ::measures.schema/measure.update]]
   (update-measures! updates nil))
  ([updates :- [:sequential ::measures.schema/measure.update]
    opts    :- :metabase.events.schema/write-opts]
   (app-db/update-batched! :model/Measure updates
                           {:before-update (fn [updates id->stored]
                                             (check-measure-updates updates id->stored)
                                             (assoc-measure-tables updates id->stored))
                            :reread?       true
                            :after-update  (fn [updates id->stored id->updated]
                                             (when (seq updates)
                                               (events/publish-event! :event/measure-update
                                                                      (events/update-event id->stored updates
                                                                                           (assoc opts :objects id->updated)))))})))

(mu/defn set-measure-dimensions!
  "Set the dimensions and dimension mappings of the Measure with `id`, publishing its update event."
  [id                 :- ::lib.schema.id/measure
   dimensions         :- [:maybe [:sequential ::measures.schema/measure.dimension]]
   dimension-mappings :- [:maybe [:sequential ::measures.schema/measure.dimension-mapping]]]
  (t2/with-transaction [_conn]
    (when-let [previous (measures.db/measure id)]
      (measures.db/set-measure-dimensions! id dimensions dimension-mappings)
      (events/publish-event! :event/measure-update
                             (events/update-event {id previous}
                                                  [{:id id :dimensions dimensions :dimension_mappings dimension-mappings}])))))

(defenterprise delete-measure-tests-for-measures!
  "Delete the tests of the measures with `measure-ids`. No-op in OSS."
  metabase-enterprise.data-testing.models.measure-test
  [_measure-ids]
  nil)

(defn- delete-tests-and-publish!
  "Delete the tests of the Measures `rows`, where the enterprise code is present, then publish the Measures' delete
  event."
  [rows]
  (delete-measure-tests-for-measures! (mapv :id rows))
  (events/publish-event! :event/measure-delete (events/delete-event rows)))

(mu/defn delete-measures! :- :nil
  "Delete the Measures with `ids` and, where the enterprise code is present, their tests, in one transaction. The
  tests are deleted, and the Measures' delete event published, before the Measures are."
  [ids :- [:sequential ::lib.schema.id/measure]]
  (app-db/delete-batched! :model/Measure ids
                          {:before-delete delete-tests-and-publish!}))

(defmethod table/delete-for-tables! :model/Measure
  [_model tables]
  (delete-measures! (measures.db/measure-ids-of-tables (mapv :id tables))))

(defmethod database/delete-for-databases! :model/Measure
  [_model databases]
  (delete-measures! (measures.db/measure-ids-of-databases (mapv :id databases))))

(def ^:private revision-columns
  "The columns of a Measure that its Revisions track and a revert restores."
  [:name :description :definition :archived :table_id])

(defn- revert-measure!
  "Return the Measure with `id` to the `snapshot` of a Measure that a Revision recorded."
  [id _user-id snapshot]
  (update-measures! [(assoc snapshot :id id)] {:writer :revert}))

;;; --------------------------------------------- Dimension persistence ----------------------------------------------

(defmethod metrics/save-dimensions! :metadata/measure
  [measure dimensions dimension-mappings]
  (when-let [measure-id (:id measure)]
    (set-measure-dimensions! measure-id dimensions dimension-mappings)))

(defmethod metrics/save-all-dimensions! :metadata/measure
  [_metadata-type changes]
  (update-measures! (into []
                          (keep (fn [[measure dimensions dimension-mappings]]
                                  (when-let [measure-id (:id measure)]
                                    {:id                 measure-id
                                     :dimensions         dimensions
                                     :dimension_mappings dimension-mappings
                                     :updated_at         :updated_at})))
                          changes)
                    {:writer :sync}))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/Measure [_model]
  {:skip? false})

(defmethod serialization/spec :model/Measure [_]
  {:schema              ::measures.schema/external-measure
   :copy                [:name :archived :description :entity_id]
   :skip                [:dimensions :dimension_mappings :table_id]
   :transform           {:creator_id serialization/user-transform
                         :definition measures.serialization/definition-transform}
   :defaults            {:archived false}
   :import-dependencies measures.serialization/import-dependencies
   :storage-paths       measures.serialization/storage-paths
   :insert!             create-measures!
   :update!             #(do (update-measures! % {:writer :import}) %)
   :delete!             delete-measures!})

(defmethod remote-sync/spec :model/Measure
  [_model]
  {:synced-items         measures.db/synced-measure-items
   :synced-filter-clause measures.db/synced-measures-clause})

(defmethod revisions/spec :model/Measure [_model]
  {:track        revision-columns
   :skip         [:entity_id :creator_id :dimensions :dimension_mappings]
   :schema       ::measures.schema/measure.revision
   :same?        {:definition revisions/same-definition?}
   :revert!      revert-measure!
   :diff-columns [:name :description :definition]})

(defmethod audit/spec :model/Measure [_model]
  {:track          []
   :track-redacted [:archived :creator_id :definition :description :name :table_id]
   :skip           [:dimension_mappings :dimensions :entity_id]})

(defmethod search/spec :model/Measure
  [_model]
  {"measure"
   {:attrs {:archived true
            :collection-id false
            :creator-id true
            :database-id :table.db_id
            :created-at true
            :updated-at true
            ;; A measure on a Library table inherits the table's library ranking boost and curated status.
            :root-collection-type {:batch-fn collection/table-root-collection-types}}
    :search-terms [:name :description]
    :render-terms {:table-id                  :table_id
                   :table_description         :table.description
                   :table_name                :table.name
                   :table_display_name        :table.display_name
                   :table_schema              :table.schema
                   ;; The parent table's collection, for [[collection/table-root-collection-types]].
                   ;; Listing these terms also reindexes a measure when its table moves into or out of the Library.
                   :table-collection-id       :table_settings.collection_id
                   :table-is-published        :table_settings.is_published
                   :table-collection-location :collection.location
                   :table-collection-type     :collection.type}
    ;; Only published tables count as library content, matching the table spec's own collection join.
    :joins {:table          [:model/Table [:= :table.id :this.table_id]]
            :table_settings [:model/TableUserSettings [:= :table_settings.table_id :this.table_id]]
            :collection     [:model/Collection
                             [:and
                              [:= :table_settings.is_published true]
                              [:= :collection.id :table_settings.collection_id]]]}}})

(defmethod dependencies/spec :model/Measure [_model]
  {:type     :measure
   :inlined? true
   :items    measures.db/dependency-measure-items

   :dependencies measures.dependencies/dependencies

   :dependency-columns #{:definition :table_id}
   :output-columns     #{:definition :table_id}})

(defmethod replacement/spec :model/Measure [_model]
  {:upgrade-field-refs measures.replacement/upgrade-field-refs
   :swap-source        measures.replacement/swap-source
   :update!            #(do (update-measures! % {:writer :replacement}) %)})

(defmethod eid-translation/spec :model/Measure [_model]
  {:names [:measure]})
