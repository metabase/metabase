(ns metabase-enterprise.data-apps.test-util
  (:require
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase-enterprise.data-apps.db :as data-apps.db]
   [metabase-enterprise.data-apps.group-access :as group-access]
   [metabase-enterprise.data-studio.db :as data-studio.db]
   [metabase-enterprise.http-actions.test-util :as actions-rest.tu]
   [metabase-enterprise.serialization.core :as ee.serialization]
   [metabase.actions.models :as actions.models]
   [metabase.collections.core :as collections]
   [metabase.collections.models.collection :as collection]
   [metabase.events.core :as events]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.yaml :as yaml]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [toucan2.core :as t2])
  (:import
   (java.nio.charset StandardCharsets)
   (java.security MessageDigest)))

(set! *warn-on-reflection* true)

(defn app-url
  "The API URL of the data `app`, followed by `parts`."
  [{slug :slug} & parts]
  (str/join "/" (list* "ee/apps" slug parts)))

(defn app-headers
  "The headers with which the data app with `slug` marks its requests, or an unnamed data app when `slug` is nil."
  [slug]
  (cond-> {"x-metabase-client" "data-app"}
    slug (assoc "x-metabase-client-identifier" slug)))

(defn preview-headers
  "The headers with which the dev preview of the app with `slug` marks its requests."
  [slug]
  (assoc (app-headers slug) "x-metabase-data-app-dev" "true"))

(defn as-app
  "Request options that mark a request as from the data app with `slug`, or from an unnamed data app when `slug` is
  nil."
  [slug]
  {:request-options {:headers (app-headers slug)}})

(defn do-with-listed-action!
  "Call `f` with an HTTP action whose upstream answers [[actions-rest.tu/approved]], the atom of the requests the upstream
  got, and the data apps `:crm`, which lists the action, and `:sales`, which doesn't, both of which Rasta can open and
  Lucky can't."
  [f]
  (actions-rest.tu/do-with-http-action!
   (actions-rest.tu/request-discount) actions-rest.tu/approved
   (fn [action requests]
     (mt/with-temp [:model/Collection                 {crm-coll :id}   {:namespace :data-apps}
                    :model/Collection                 {sales-coll :id} {:namespace :data-apps}
                    :model/DataApp                    crm              {:resource_collection_id crm-coll}
                    :model/DataApp                    sales            {:resource_collection_id sales-coll}
                    :model/DataAppAllowedAction       _                {:data_app_id      (:id crm)
                                                                        :action_entity_id (:entity_id action)}
                    :model/PermissionsGroup           {group-id :id}   {}
                    :model/PermissionsGroupMembership _                {:group_id group-id
                                                                        :user_id  (mt/user->id :rasta)}]
       (group-access/add-groups! crm [group-id])
       (group-access/add-groups! sales [group-id])
       (f action requests {:crm crm :sales sales})))))

(defn collection-entity-id
  "A stable resource collection entity ID for the app in `data_apps/<slug>`."
  [slug]
  (subs (str slug "-" (apply str (repeat 21 "c"))) 0 21))

(defn app-entity-id
  "A stable entity ID for the app in `data_apps/<slug>`."
  [slug]
  (subs (str slug "-" (apply str (repeat 21 "a"))) 0 21))

(defn collection-file
  "The text of the collection file for a data app's collection with `entity-id`, in the data-apps namespace."
  [entity-id collection-name]
  (yaml/generate-string {:name        collection-name
                         :slug        (collections/slugify collection-name)
                         :namespace   "data-apps"
                         :entity_id   entity-id
                         :serdes/meta [{:model "Collection"}]}))

(defn collection-dir
  "The directory under `collections/data_apps/` that holds what the collection named `collection-name` holds, and the
  stem of the collection's own file, as serialization writes them."
  [collection-name]
  (serialization/slugify-name collection-name))

(defn collection-path
  "The repo path of the file of the collection named `collection-name`, as serialization writes it."
  [collection-name]
  (format "collections/data_apps/%s.yaml" (collection-dir collection-name)))

(defn app-files
  "Repo files for one data app, as serialization writes them: its `data_app.yaml` under `data_apps/<dir>/` (slug and
  entity ID from `dir` unless given), a bundle at `path` with `bundle` content, and its `resources`, repo paths to
  file text (see [[build-resources]]), which default to the file of its collection under `collections/data_apps/`;
  `:resources nil` makes an app whose collection has no file."
  [dir {:keys [name path bundle description version allowed_hosts slug entity_id collection resources]
        :or   {slug dir}
        :as   options}]
  (let [entity-id       (or entity_id (app-entity-id dir))
        collection      (if (contains? options :collection) collection (collection-entity-id dir))
        collection-name (data-apps.db/resource-collection-name slug)
        resources       (if (contains? options :resources)
                          resources
                          (when collection {(collection-path collection-name) (collection-file collection collection-name)}))]
    (merge
     {(format "data_apps/%s/data_app.yaml" dir)
      (yaml/generate-string
       (cond-> {:serdes/meta [{:model "DataApp"}]
                :entity_id   entity-id
                :slug        slug
                :name        name
                :path        path}
         collection          (assoc :collection collection)
         description         (assoc :description description)
         version             (assoc :version version)
         true                (assoc :allowed_hosts (or allowed_hosts []))))
      (format "data_apps/%s/%s" dir path) bundle}
     resources)))

(defn export!
  "Export the data apps with `ids`, or every data app without, to `dir`, with the collection each owns (what its export
  contains) when `with-collections?`."
  [dir & {:keys [ids with-collections?]}]
  (ee.serialization/store! (if with-collections?
                             (ee.serialization/extract {:targets       (ee.serialization/make-targets-of-type
                                                                        :model/DataApp
                                                                        (or ids (t2/select-pks-vec :model/DataApp)))
                                                        :no-settings   true
                                                        :no-data-model true})
                             (serialization/export :model/DataApp
                                                   (ee.serialization/select-rows :model/DataApp
                                                                                 (cond-> {} ids (assoc :ids ids)))))
                           (ee.serialization/file-writer dir)))

(defn import!
  "Import the dump in `dir` without the search reindex an import starts by default, which runs in the background beside
  this test's open transaction and on Postgres aborts or blocks it."
  [dir]
  (ee.serialization/load-metabase! (ee.serialization/ingest-yaml dir) :reindex? false))

(defn write-app-files!
  "Write a serialized data app with `yaml` fields and the `files` next to it under `data_apps/<dir>/`."
  [dump-dir dir yaml-fields files]
  (let [app-dir (io/file dump-dir "data_apps" dir)]
    (.mkdirs app-dir)
    (spit (io/file app-dir "data_app.yaml") (yaml/generate-string yaml-fields))
    (doseq [[path content] files
            :let [f (io/file app-dir ^String path)]]
      (io/make-parents f)
      (spit f content))))

(defn resource-collection-entity-id
  "The entity id of the resource collection of `app`, which an import never changes."
  [app]
  (t2/select-one-fn :entity_id :model/Collection :id (:resource_collection_id app)))

(defn app-yaml
  "The fields of the `data_app.yaml` of an app named Sales with `entity-id` and `slug`, and the `extra` fields."
  [entity-id slug & {:as extra}]
  (merge {:serdes/meta [{:model "DataApp"}]
          :entity_id   entity-id
          :slug        slug
          :name        "Sales"
          :path        "dist/index.js"}
         extra))

(defn exported-app
  "The `data_app.yaml` of the app with `slug` that an export wrote to `dir`."
  [dir slug]
  (yaml/from-file (io/file dir "data_apps" slug "data_app.yaml")))

(defn copy-entity-id
  "A stable entity ID for the copy of the `kind` entity `source-entity-id` in the app whose collection is
  `collection-entity-id`."
  [kind collection-entity-id source-entity-id]
  (let [^bytes digest (.digest (MessageDigest/getInstance "SHA-256")
                               (.getBytes (str/join "\u0000" [kind collection-entity-id source-entity-id])
                                          StandardCharsets/UTF_8))]
    (apply str (for [i (range 21)]
                 (.charAt "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-" (bit-and (aget digest i) 63))))))

(def ^:private instance-fields
  {:collection_id nil :collection_position nil :dashboard_id nil :document_id nil :archived false
   :archived_directly false :public_uuid nil :made_public_by_id nil :enable_embedding false
   :embedding_params nil :embedding_type nil :creator_id nil :created_at nil})

(defn- question [{:keys [entity_id name]} query]
  (merge instance-fields
         {:entity_id entity_id :name name :type :question :display :table :description nil
          :creator_id (mt/user->id :crowberto)
          :card_schema nil :database_id (:database query)
          :dataset_query (lib/prepare-for-serialization query) :visualization_settings {}
          :parameters [] :parameter_mappings [] :result_metadata nil :dimensions nil :dimension_mappings nil}))

(defn- action-copy [action entity-id]
  (merge action
         (select-keys instance-fields [:archived :public_uuid :made_public_by_id :created_at])
         {:creator_id (mt/user->id :crowberto) :entity_id entity-id :model_id nil :collection_id nil}))

(defn- collection [entity-id collection-name]
  {:entity_id entity-id :name collection-name :slug nil :description nil :location "/" :namespace :data-apps :type nil
   :authority_level nil :archived false :archived_directly false :archive_operation_id nil
   :is_remote_synced false :is_sample false :personal_owner_id nil :created_at nil})

(defn- file-path
  "The repo path of an entity of the collection named `collection-name`: the collection's own file, or a file in the
  collection's directory named after the entity, with its entity ID so a test can find it."
  [collection-name {:keys [entity_id] entity-name :name :as entity}]
  (if (= :model/Collection (serialization/model-of entity))
    (collection-path collection-name)
    (format "collections/data_apps/%s/%s_%s.yaml" (collection-dir collection-name) (serialization/slugify-name entity-name) entity_id)))

(defn build-resources
  "The files an author commits for the collection named `collection-name` with `collection-entity-id`, keyed by their
  repo path under `collections/data_apps/`: the collection, a saved question per `{:entity_id :name :query}` in
  `queries`, which names the Library metrics it uses by their own entity IDs, and copies of the actions with
  `action-ids`, which belong to no model. Copies get [[copy-entity-id]]s."
  [collection-name collection-entity-id queries action-ids]
  (let [resolved  (for [{:keys [query] :as spec} queries
                        :let [table-id (get-in query [:stages 0 :source :id])
                              mp       (lib-be/application-database-metadata-provider
                                        (t2/select-one-fn :db_id :model/Table :id table-id))]]
                    {:spec spec :query (lib/test-query mp query)})
        actions   (map #(t2/select-one :model/Action :id %) action-ids)
        copy-id   (fn [action] (copy-entity-id "action" collection-entity-id (:entity_id action)))
        export    (fn [model instances]
                    (for [exported (serialization/export-batch model instances)]
                      (if (instance? Exception exported)
                        (throw exported)
                        (cond-> exported
                          (not= :model/Collection model) (assoc :collection_id collection-entity-id)))))
        entities  (concat
                   (export :model/Collection [(collection collection-entity-id collection-name)])
                   (export :model/Card (for [{:keys [spec query]} resolved] (question spec query)))
                   (export :model/Action (for [action actions] (action-copy action (copy-id action)))))]
    (into (sorted-map) (map (juxt (partial file-path collection-name) serialization/entity-yaml)) entities)))

(defn do-with-app-collection
  "Call `f` with the id of the resource collection of a data app named `birds`, with the data-apps feature on; deleting
  its collection afterwards deletes what it holds."
  [f]
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp [:model/Collection {own-id :id} {:name "Data App: birds" :namespace :data-apps}
                   :model/DataApp {collection-id :resource_collection_id} {:slug "birds" :resource_collection_id own-id}]
      (f collection-id))))

(defn do-with-library!
  "Call `f` with the IDs of the root data library (`:data-id`) and metrics library (`:metrics-id`) collections, creating the
  library for the call when the instance has none."
  [f]
  (let [existing (collections/library-collection)
        library  (or existing (collections/create-library-collection!))
        children (t2/select :model/Collection :location (str "/" (:id library) "/"))
        id-of    (fn [collection-type] (:id (first (filter #(= collection-type (:type %)) children))))]
    (try
      (f {:data-id    (id-of collections/library-data-collection-type)
          :metrics-id (id-of collections/library-metrics-collection-type)})
      (finally
        (when-not existing
          (collection/delete-collections! (vec (cons (:id library) (map :id children)))))))))

(defn do-with-sources!
  "Call `f` with what a data app uses from outside its collection, a venues metric in the Library and an implicit action
  on venues that belongs to no model, and with what it can't, a venues model and an action on it, as
  `{:metric-id :action-id :model-id :model-action-id}`."
  [f]
  (do-with-library!
   (fn [{:keys [metrics-id]}]
     (let [mp    (mt/metadata-provider)
           query (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
       (mt/with-temp [:model/Card {metric-id :id} {:name          "Venue count"
                                                   :type          :metric
                                                   :collection_id metrics-id
                                                   :database_id   (mt/id)
                                                   :dataset_query (lib/aggregate query (lib/count))}
                      :model/Card {model-id :id} {:name          "Venues model"
                                                  :type          :model
                                                  :database_id   (mt/id)
                                                  :dataset_query query}]
         (f {:metric-id       metric-id
             :action-id       (let [action-id (t2/insert-returning-pk! :model/Action {:name       "Update venue"
                                                                                      :type       :implicit
                                                                                      :creator_id (mt/user->id :crowberto)})]
                                (t2/insert! :model/ImplicitAction {:action_id action-id
                                                                   :kind      "row/update"
                                                                   :table_id  (mt/id :venues)})
                                action-id)
             :model-id        model-id
             :model-action-id (:id (first (actions.models/create-actions! [{:name "Create venue" :type :implicit :kind :row/create
                                                                            :model_id model-id}])))}))))))

(defn venues-query
  "A query of the VENUES table, which a card in a data app's collection may read once it is published."
  []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :venues)))))

(defn do-with-published-tables!
  "Call `f` with the Tables with `table-ids` published to the Library's Data collection, as a card in a data app's
  collection needs the tables it reads, putting back afterwards the published state of only the ones this call
  published, which drops a user settings row left empty, and creating the Library for the call when the instance has
  none."
  [table-ids f]
  (do-with-library!
   (fn [{:keys [data-id]}]
     (let [to-publish (set/difference (set table-ids) (data-studio.db/published-table-ids (set table-ids)))
           previous   (when (seq to-publish)
                        (into {}
                              (map (juxt :table_id #(select-keys % [:collection_id :is_published])))
                              (t2/select [:model/TableUserSettings :table_id :collection_id :is_published]
                                         :table_id [:in to-publish])))]
       (when (seq to-publish)
         (data-studio.db/publish-tables! to-publish data-id))
       (try
         (f)
         (finally
           (let [stored (into {} (map (juxt :table_id identity))
                              (when (seq to-publish)
                                (t2/select :model/TableUserSettings :table_id [:in (set to-publish)])))
                 rows   (vec (for [table-id to-publish
                                   :when (stored table-id)
                                   :let [changes (get previous table-id {:collection_id nil, :is_published nil})]]
                               (do (t2/update! :model/TableUserSettings :table_id table-id changes)
                                   (assoc changes :id (:id (stored table-id))))))
                 empty  (when (seq to-publish)
                          (warehouse-schema.db/empty-table-user-settings (vec to-publish)))]
             (events/publish-event! :event/table-user-settings-update
                                    (events/update-event (u/index-by :id (vals stored)) rows))
             (when (seq to-publish)
               (events/publish-event! :event/table-user-settings-delete (events/delete-event (vec empty)))
               (warehouse-schema.db/delete-empty-table-user-settings! (vec to-publish))))))))))

(defmacro with-published-tables!
  "Run `body` with the Tables with `table-ids` published to the Library."
  [table-ids & body]
  `(do-with-published-tables! ~table-ids (fn [] ~@body)))
