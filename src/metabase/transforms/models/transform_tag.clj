(ns metabase.transforms.models.transform-tag
  (:require
   [malli.util :as mut]
   [metabase.api.common :as api]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.eid-translation.spec :as eid-translation]
   [metabase.events.core :as events]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
   [metabase.transforms.db :as transforms.db]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.transforms.serialization :as transforms.serialization]
   [metabase.util.i18n :as i18n]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

;;; ---------------------------------------------------- Setup -----------------------------------------------------

(methodical/defmethod t2/table-name :model/TransformTag [_model] :transform_tag)

(doto :model/TransformTag
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/entity-id)
  (derive :hook/timestamped?))

;;; ---------------------------------------------------- Hooks -----------------------------------------------------

(mu/defn- translate-name :- [:map {:closed true} [:name [:maybe mu/localized-string-schema]]]
  [tag :- (mut/optional-keys ::transforms.schema/transform-tag [:id])]
  (let [values {"hourly"  (i18n/deferred-trs "hourly")
                "daily"   (i18n/deferred-trs "daily")
                "weekly"  (i18n/deferred-trs "weekly")
                "monthly" (i18n/deferred-trs "monthly")}
        name (get values (:built_in_type tag))]
    {:name name}))

(t2/define-after-select :model/TransformTag [tag]
  (if (nil? (:built_in_type tag))
    tag
    (merge tag (translate-name tag))))

(def ^:private built-in-types
  "The `built_in_type` of the built-in TransformTags."
  ["hourly" "daily" "weekly" "monthly"])

(def ^:private built-in-entity-ids
  "The entity id of each built-in TransformTag, by its `built_in_type`, as the migration that added them created them."
  {"hourly"  "wYLcUPbtF7jVPO0duGGHR"
   "daily"   "dUW7nvQHQBdA0Rx0gJckI"
   "weekly"  "qPGCJu7t97kn-X07_fgSj"
   "monthly" "DeeJHc81qKhD9qWINISO8"})

(defn- built-in-names
  "A map from each `built_in_type` to its translated name, as a string."
  []
  (into {} (map (fn [built-in-type] [built-in-type (str (:name (translate-name {:built_in_type built-in-type})))]))
        built-in-types))

(defn- assoc-built-in-name
  "`changes`, led by an array map of the name and built-in type, so that a statement that evaluates its assignments in
  order still reads the built-in type of the stored row."
  [changes]
  (merge (array-map :name (transforms.db/built-in-value-clause :name (built-in-names)) :built_in_type nil) changes))

(t2/define-before-update :model/TransformTag [tag]
  (let [changes (t2/changes tag)]
    (if (or (empty? (dissoc changes :updated_at))
            (contains? changes :built_in_type))
      tag
      (assoc-built-in-name changes))))

;;; ------------------------------------------------- Permissions --------------------------------------------------

(mu/defn tag-id->permitted :- [:map-of ms/PositiveInt :boolean]
  "The map from each of `tag-ids` to whether `permission`, `:can_write` or `:can_run`, is true for the current user on
  every Transform it tags, a tag of no Transform being permitted, in a fixed number of queries."
  [tag-ids    :- [:set ms/PositiveInt]
   permission :- [:enum :can_write :can_run]]
  (let [links      (when (seq tag-ids)
                     (transforms.db/transform-tag-links-for-tags tag-ids))
        transforms (when (seq links)
                     (transforms.db/transforms (into #{} (map :transform_id) links)))
        permitted  (into {} (map (juxt :id #(boolean (get % permission)))) (t2/hydrate transforms permission))]
    (reduce (fn [acc {:keys [tag_id transform_id]}]
              (update acc tag_id #(and (not (false? %)) (get permitted transform_id false))))
            (zipmap tag-ids (repeat true))
            links)))

(defmethod mi/can-create? :model/TransformTag
  [_model _instance]
  (and (not (remote-sync/current-worktree-read-only?))
       (api/entitled-data-analyst?)))

(defn current-user-can-create-transform-tags?
  "Whether the current user may create a TransformTag, as `POST /api/transform-tag` checks it."
  []
  (boolean (mi/can-create? :model/TransformTag {})))

(defmethod mi/can-update? :model/TransformTag
  [tag _changes]
  (mi/can-write? tag))

;;; -------------------------------------------------- Hydration ---------------------------------------------------

(methodical/defmethod t2/batched-hydrate [:model/TransformTag :can_read]
  [_model k tags]
  (let [answer (boolean (api/entitled-data-analyst?))]
    (mapv #(vary-meta % assoc k answer) tags)))

(methodical/defmethod t2/batched-hydrate [:model/TransformTag :can_write]
  [_model k tags]
  (let [open?       (and (not (remote-sync/current-worktree-read-only?))
                         (or api/*is-superuser?* (api/entitled-data-analyst?)))
        by-transform (when (and open? (not api/*is-superuser?*) (seq tags))
                       (tag-id->permitted (into #{} (map :id) tags) :can_write))]
    (mapv #(assoc % k (boolean (and open? (or api/*is-superuser?* (get by-transform (:id %) false))))) tags)))

(methodical/defmethod t2/batched-hydrate [:model/TransformTag :can_run]
  "Whether a job may carry each of `tags` for the current user, as the job endpoints check it: always for a superuser,
  and otherwise when they write every Transform the tag holds."
  [_model k tags]
  (if api/*is-superuser?*
    (mi/assoc-each tags k true)
    (let [tag-id->permitted (when (seq tags) (tag-id->permitted (into #{} (map :id) tags) :can_write))]
      (mapv #(assoc % k (get tag-id->permitted (:id %) true)) tags))))

;;; ---------------------------------------------------- Writes ----------------------------------------------------

(defn- check-names-free
  "Throw a 400 naming the first name of `rows` that another of `rows`, or a TransformTag that `rows` do not rename,
  holds."
  [rows]
  (let [renamed (into #{} (comp (filter :name) (keep :id)) rows)]
    (loop [taken (into {} (remove (comp renamed val)) (transforms.db/tag-names-to-ids))
           rows  (map-indexed vector rows)]
      (when-let [[[i {tag-name :name, :keys [id]}] & more] (seq rows)]
        (let [tag-name (some-> tag-name str not-empty)
              own      (or id [::row i])]
          (when (and tag-name (contains? taken tag-name) (not= own (taken tag-name)))
            (throw (ex-info (i18n/tru "A tag with the name ''{0}'' already exists." tag-name) {:status-code 400})))
          (recur (cond-> taken tag-name (assoc tag-name own)) more))))))

(mu/defn create-transform-tags! :- [:sequential ::transforms.schema/transform-tag]
  "Insert the TransformTag `rows` in one transaction, publishing their create event, refusing a name another tag or
  another of `rows` holds, and return the inserted tags."
  ([rows :- [:sequential ::transforms.schema/transform-tag.create]]
   (create-transform-tags! rows nil))
  ([rows :- [:sequential ::transforms.schema/transform-tag.create]
    opts :- :metabase.events.schema/write-opts]
   (mdb/create-batched! :model/TransformTag rows
                        {:before-create check-names-free
                         :after-create #(events/publish-event! :event/transform-tag-create (events/create-event % opts))})))

(defn ensure-built-in-transform-tags!
  "Create each built-in TransformTag the remote sync worktree this thread works in lacks, by entity id, renamed or not,
  as the migration that added them created the main app's, retrying once after a concurrent call created some."
  []
  (mdb/with-conflict-retry
    (t2/with-transaction [_conn]
      (when-let [missing (let [present (transforms.db/tag-entity-ids (vec (vals built-in-entity-ids)))]
                           (seq (remove (comp present built-in-entity-ids) built-in-types)))]
        (create-transform-tags! (mapv (fn [built-in-type]
                                        {:name          built-in-type
                                         :entity_id     (built-in-entity-ids built-in-type)
                                         :built_in_type built-in-type})
                                      missing)))))
  nil)

(defn- without-built-in-names
  "`changes`, the changes of an import, without the name of `stored`, a built-in tag, unless they set its type."
  [stored changes]
  (cond-> changes
    (and (some? (:built_in_type stored)) (not (contains? changes :built_in_type)))
    (dissoc :name)))

(defn- renames-held-name?
  "Whether `row`, which renames a tag of `id->stored`, takes the name of a tag in `pending`, the rows not written yet."
  [id->stored pending row]
  (let [new-name (:name row)]
    (and (some? new-name)
         (not= new-name (:name (id->stored (:id row))))
         (some #(and (not= (:id %) (:id row)) (= new-name (:name (id->stored (:id %))))) pending))))

(defn- free-names!
  "Rename the TransformTags of `rows` to temporary names, so that their new names can be written in any order."
  [rows]
  (mdb/update-grouped! :model/TransformTag (mapv #(hash-map :id (:id %) :name (str "rename " (:id %) " " (random-uuid))) rows)))

(defn- rename-order!
  "`rows` ordered so that each rename follows the rename of the tag that holds its new name, the tags of renames that
  wait on each other, as in a swap, first renamed to temporary names."
  [rows id->stored]
  (loop [pending (vec rows)
         ordered []]
    (if (empty? pending)
      ordered
      (if-let [row (first (remove #(renames-held-name? id->stored pending %) pending))]
        (recur (filterv #(not= (:id %) (:id row)) pending) (conj ordered row))
        (do (free-names! pending)
            (into ordered pending))))))

(mu/defn update-transform-tags! :- :nil
  "Apply the changes in each of `rows`, the id of a TransformTag and the columns to change, in one transaction,
  publishing their update event, where a built-in tag that changes becomes a custom one that keeps its name, an import
  leaves the name of a built-in tag alone, and a name another tag holds after the update is refused."
  ([rows :- [:sequential ::transforms.schema/transform-tag.update]]
   (update-transform-tags! rows nil))
  ([rows :- [:sequential ::transforms.schema/transform-tag.update]
    opts :- :metabase.events.schema/write-opts]
   (mdb/update-batched! :model/TransformTag rows
                        {:before-update (fn [rows id->stored]
                                          (let [rows (cond->> (filterv (comp id->stored :id) rows)
                                                       (= :import (:writer opts))
                                                       (mapv #(without-built-in-names (id->stored (:id %)) %)))]
                                            (check-names-free rows)
                                            (rename-order! rows id->stored)))
                         :reread?    true
                         :after-update (fn [rows id->stored id->updated]
                                         (events/publish-event! :event/transform-tag-update
                                                                (events/update-event id->stored rows (assoc opts :objects id->updated))))})))

(mu/defn delete-transform-tags! :- :nil
  "Delete the TransformTags with `tag-ids`, which removes them from their Transforms and TransformJobs, in one
  transaction, publishing their delete event."
  [tag-ids :- [:sequential ::lib.schema.id/transform-tag]]
  (mdb/delete-batched! :model/TransformTag tag-ids
                       {:before-delete #(events/publish-event! :event/transform-tag-delete (events/delete-event %))}))

;;; ---------------------------------------------------- Specs -----------------------------------------------------

(defmethod app-db-copy/spec :model/TransformTag [_model]
  {:skip? false})

(defmethod serialization/spec :model/TransformTag [_]
  {:schema        ::transforms.schema/external-transform-tag
   :copy          [:entity_id :built_in_type]
   :transform     {:name transforms.serialization/string-transform}
   :insert!       #(create-transform-tags! % {:writer :import})
   :update!       #(do (update-transform-tags! % {:writer :import}) %)
   :delete!       delete-transform-tags!
   :storage-paths transforms.serialization/transform-tag-storage-paths})

(defmethod remote-sync/spec :model/TransformTag
  [_model]
  {:synced-items           transforms.db/synced-transform-tag-items
   :synced-filter-clause   transforms.db/synced-transform-tags-clause
   :built-in-filter-clause transforms.db/built-in-transform-tags-clause
   :ensure-built-ins       ensure-built-in-transform-tags!})

(defmethod eid-translation/spec :model/TransformTag [_model]
  {:names [:transform-tag]})
