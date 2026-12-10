(ns metabase.parameters.field-values
  "Code related to fetching FieldValues for Fields to populate parameter widgets. Always used by the field
  values (`GET /api/field/:id/values`) endpoint; used by the chain filter endpoints under certain circumstances."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.classloader.core :as classloader]
   [metabase.parameters.db :as parameters.db]
   [metabase.util :as u]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [metabase.workspaces.table-remapping :as ws.table-remapping]
   [toucan2.core :as t2]))

(declare get-or-create-field-values! get-or-create-field-values-with-hash-input!)

(defn get-or-create-field-values-for-current-user!*
  "Fetch cached FieldValues for a `field`, creating them if needed if the Field should have FieldValues."
  [field]
  (get-or-create-field-values! field))

(defn- postprocess-field-values
  "Format a FieldValues to use by params functions.
  ;; (postprocess-field-values (t2/select-one FieldValues :id 1) (Field 1))
  ;; => {:values          [[1] [2] [3] [4]]
         :field_id        1
         :has_more_values boolean}"
  [field-values field]
  (if field-values
    (-> field-values
        (assoc :values (field-values/field-values->pairs field-values))
        (select-keys [:values :field_id :has_more_values]))
    {:values [], :field_id (u/the-id field), :has_more_values false}))

(defn default-field-id->field-values-for-current-user
  "OSS implementation; used as a fallback for the EE implementation for any fields that aren't subject to sandboxing."
  [field-ids]
  (when (seq field-ids)
    (let [field-ids (->> (parameters.db/fields (set field-ids))
                         field/readable-fields-only
                         (map :id))]
      (when (seq field-ids)
        (update-vals (field-values/batched-get-latest-full-field-values field-ids)
                     #(select-keys % [:field_id :human_readable_values :values]))))))

(defn- database-hash-input
  "The part of the [[hash-input-for-field-values]] of a Field of the Database with `database-id` that depends only on
  the Database: its impersonation and routing context for the current user."
  [database-id]
  (merge (field-values/hash-input-for-impersonation database-id)
         (field-values/hash-input-for-database-routing database-id)))

(defn- worktree-copies-hash-input
  "The part of the [[hash-input-for-field-values]] of `field`, in the Database with `database-id`, that names the copies
  that the query for its values can read in the remote sync worktree this thread works in. The query reads the Table of
  `field`, and with `constraints` also the Tables of those and the ones that join them."
  [{:keys [table_id] :as _field} database-id constraints]
  (if (and table_id (empty? constraints))
    (get (field-values/hash-inputs-for-worktree-copies database-id [table_id]) table_id)
    (ws.table-remapping/hash-input-for-worktree-copies-in-database database-id)))

(defn- hash-input-in-database
  "The [[hash-input-for-field-values]] of `field`, `database-input` being the [[database-hash-input]] of its Database
  and `copies-input` its [[worktree-copies-hash-input]]."
  [field database-input copies-input constraints extra]
  (let [hash-input (merge
                    {:field-id (u/the-id field)}
                    (field-values/hash-input-for-sandbox field)
                    database-input
                    copies-input
                    (field-values/hash-input-for-linked-filters field constraints)
                    (when (seq extra) {:extra extra}))]
    (when (every? some? (vals hash-input))
      hash-input)))

(defn hash-input-for-field-values
  "Generate a hash input map for a given field, used to determine cache keys for FieldValues.

  The returned map combines various pieces of information that affect whether cached FieldValues
  can be reused across different requests. This includes:

    - the field's unique ID.
    - sandboxing context.
    - impersonation context.
    - linked-filter constraints (optionally provided).
    - database routing context.
    - the remote sync worktree and its copy of the field's table, when it has one. With constraints, the worktree and
      all its copies in the database, when the worktree has a workspace of its own for the database.
    - `extra`, if any — a caller-supplied map whose entries affect query shape but aren't part of
      constraints (e.g. chain-filter's `:via-path`/`:fk-pairs` hints from the card's joins).

  This ensures that any difference in these elements results in a distinct cache key.

  Returns a map suitable for hashing into a cache key, or nil when a restriction applies to the current user but can't
  be keyed, because its premium feature is unavailable or it can't be resolved. No cached FieldValues may be served to
  or created for such a user."
  [field & [constraints extra]]
  (let [database-id (field/field-id->database-id (u/the-id field))]
    (hash-input-in-database field
                            (database-hash-input database-id)
                            (worktree-copies-hash-input field database-id constraints)
                            constraints
                            extra)))

(defn- hash-inputs-by-table
  "A function from each of `fields` to its [[hash-input-for-field-values]], computed once per Table and its Database
  part once per Database, the Database of a Field coming from its hydrated `:table` or else read for all the remaining
  Tables together."
  [fields]
  {:pre [(every? :table_id fields)]}
  (let [table-id->fields      (group-by :table_id fields)
        hydrated              (into {} (keep (fn [{:keys [table_id table]}]
                                               (when-let [db-id (:db_id table)] [table_id db-id])))
                                    fields)
        missing               (into #{} (remove hydrated) (keys table-id->fields))
        table-id->database-id (merge hydrated (parameters.db/table-database-ids missing))
        database-id->input    (into {} (map (juxt identity database-hash-input))
                                    (set (vals table-id->database-id)))
        table-id->copies      (into {}
                                    (mapcat (fn [[database-id table-ids]]
                                              (field-values/hash-inputs-for-worktree-copies database-id table-ids)))
                                    (u/group-by val key table-id->database-id))
        table-id->hash-input  (into {}
                                    (map (fn [[table-id table-fields]]
                                           [table-id (hash-input-in-database
                                                      (first table-fields)
                                                      (database-id->input (table-id->database-id table-id))
                                                      (table-id->copies table-id)
                                                      nil
                                                      nil)]))
                                    table-id->fields)]
    (fn [{:keys [id table_id]}]
      (some-> (table-id->hash-input table_id) (assoc :field-id id)))))

(defn hash-input->key
  "The `:hash_key` of the advanced FieldValues stored under `hash-input`, a [[hash-input-for-field-values]]."
  [hash-input]
  (str (hash hash-input)))

(defn- stored-advanced-field-values
  "A function of a Field id and a hash key that returns the stored advanced FieldValues of that pair, for the pairs of
  `fields` that `hash-input` keys as advanced, read at once."
  [fields hash-input]
  (let [keyed   (for [field fields
                      :let [input (hash-input field)]
                      :when (and input
                                 (not= input {:field-id (:id field)})
                                 (field-values/field-should-have-field-values? field))]
                  [(:id field) (hash-input->key input)])
        by-pair (when (seq keyed)
                  (into {} (map (juxt (juxt :field_id :hash_key) identity))
                        (parameters.db/advanced-field-values-of-fields (vec (distinct (map first keyed)))
                                                                       (vec (distinct (map second keyed))))))]
    (fn [field-id hash-key]
      (get by-pair [field-id hash-key]))))

(defn field-id->field-values-for-current-user
  "Fetch *existing* FieldValues for a sequence of `field-ids` for the current User. Values are returned as a map of
    {field-id FieldValues-instance}
  Returns `nil` if `field-ids` is empty or no matching FieldValues exist. A restricted field that shouldn't have
  FieldValues, or whose restrictions can't be keyed for the current User, maps to an empty map."
  [field-ids]
  (let [fields                 (when (seq field-ids)
                                 (t2/hydrate (parameters.db/fields (set field-ids)) :table))
        hash-input             (hash-inputs-by-table fields)
        {normal-fields   false
         advanced-fields true} (group-by #(not= (hash-input %) {:field-id (:id %)}) fields)]
    (merge
     ;; use the normal OSS batched implementation for any Fields that aren't subject to sandboxing.
     (when (seq normal-fields)
       (default-field-id->field-values-for-current-user
        (map u/the-id normal-fields)))
     ;; for sandboxed (or otherwise advanced) fields, fetch the sandboxed values individually.
     (let [stored (stored-advanced-field-values advanced-fields hash-input)]
       (into {} (for [{field-id :id, :as field} advanced-fields]
                  [field-id (select-keys (get-or-create-field-values-with-hash-input! field nil (hash-input field) nil stored)
                                         [:values :human_readable_values :field_id])]))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             Advanced FieldValues                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- scan-distinct-values
  "The rows of `field-values/distinct-values` of `field`. When `hash-input`, the [[hash-input-for-field-values]] they
  are stored under, names the remote sync worktree this thread works in, that worktree's connection scans them.
  Otherwise every worktree reads the stored values, so the default worktree's connection scans them: a worktree's own
  login may read other rows than the Database's."
  [field hash-input]
  (:values (if (or (:worktree-id hash-input) (not (mdb/non-default-worktree?)))
             (field-values/distinct-values field)
             (mdb/with-default-worktree-scope
               (field-values/distinct-values field)))))

(defn- fetch-advanced-field-values
  [field hash-input constraints extra]
  (let [{:keys [values has_more_values]}
        (if (seq constraints)
          (do
            (classloader/require 'metabase.parameters.chain-filter)
            ((resolve 'metabase.parameters.chain-filter/unremapped-chain-filter)
             (:id field) constraints (or extra {})))
          ;; No constraints: pull the raw distinct values. `distinct-values` row-caps at
          ;; `*distinct-limit*`; we treat hitting that as `has_more_values`.
          (let [rows (scan-distinct-values field hash-input)]
            {:values          rows
             :has_more_values (= (count rows) field-values/*distinct-limit*)}))
        ;; Apply the char-length cap and update `has_more_values` if it fires.
        limited-values (field-values/take-by-length field-values/*total-max-length* values)]
    {:values          limited-values
     :has_more_values (or (> (count values) (count limited-values))
                          has_more_values)}))

(defn prepare-advanced-field-values
  "Fetch and construct the advanced FieldValues for `field` stored under `hash-input`, its
   [[hash-input-for-field-values]].
   This does not do any insertion.
   The human_readable_values of Advanced FieldValues will be automatically fixed up based on the
   list of values and human_readable_values of the full FieldValues of the same field. `extra`, when
   supplied, is caller-side material (e.g. chain-filter's join hints) forwarded to the fetch."
  ([field hash-input constraints]
   (prepare-advanced-field-values field hash-input constraints nil))
  ([field hash-input constraints extra]
   (let [{wrapped-values :values :keys [has_more_values]}
         (fetch-advanced-field-values field hash-input constraints extra)
         ;; each value in `wrapped-values` is a 1-tuple, so unwrap the raw values for storage
         values                (map first wrapped-values)
         ;; If the full FieldValues of this field have human-readable-values, ensure that we reuse them
         full-field-values     (field-values/get-latest-full-field-values (:id field))
         human-readable-values (field-values/fixup-human-readable-values full-field-values values)]
     {:field_id              (:id field)
      :type                  :advanced
      :hash_key              (hash-input->key hash-input)
      :has_more_values       has_more_values
      :human_readable_values human-readable-values
      :values                values})))

(defn- get-or-create-advanced-field-values!
  [field constraints hash-input extra stored]
  (let [hash-key (hash-input->key hash-input)
        ;; look first on this thread: a hit is one SELECT, and handing that to a background
        ;; thread costs more than it saves. Only a miss is worth detaching, because only a
        ;; miss scans the warehouse.
        fv (or (stored (:id field) hash-key)
               (field-values/detached-fetch!
                [:advanced (:id field) hash-key]
                (fn []
                  (field-values/create-advanced-field-values!
                   (prepare-advanced-field-values field hash-input constraints extra)))))]
    ;; If it's expired, delete then try to re-create it
    (if (some-> fv field-values/advanced-field-values-expired?)
      (do
        ;; It's possible another process has already recalculated this, but spurious recalculations are OK.
        (field-values/delete-field-values! [(:id fv)])
        (recur field constraints hash-input extra parameters.db/advanced-field-values))
      fv)))

(defn- get-or-create-field-values-with-hash-input!
  ([field constraints hash-input]
   (get-or-create-field-values-with-hash-input! field constraints hash-input nil))
  ([field constraints hash-input extra]
   (get-or-create-field-values-with-hash-input! field constraints hash-input extra parameters.db/advanced-field-values))
  ([field constraints hash-input extra stored]
   (when (and hash-input (field-values/field-should-have-field-values? field))
     (if (not= hash-input {:field-id (u/the-id field)})
       (get-or-create-advanced-field-values! field constraints hash-input extra stored)
       (field-values/get-or-create-full-field-values! field)))))

(defn get-or-create-field-values!
  "Gets or creates field values. Returns nil when `field` shouldn't have any, or when [[hash-input-for-field-values]]
  can't key the current user's access."
  ([field] (get-or-create-field-values! field nil nil))
  ([field constraints] (get-or-create-field-values! field constraints nil))
  ([field constraints extra]
   (get-or-create-field-values-with-hash-input! field constraints
                                                (hash-input-for-field-values field constraints extra)
                                                extra)))

(defn get-or-create-field-values-by-field-id!
  "Calls [[get-or-create-field-values!]] for each of `fields`, resolving the current user's restrictions once per table.
  Active FieldValues of unrestricted fields are read together instead, without updating their `last_used_at`.
  Returns a map of field id to FieldValues, with an empty map for a field that gets none. Throws if a field has no
  `:table_id`."
  [fields]
  (let [hash-input (hash-inputs-by-table fields)
        cached     (field-values/batched-get-latest-full-field-values
                    (for [field fields
                          :when (and (= (hash-input field) {:field-id (:id field)})
                                     (field-values/field-should-have-field-values? field))]
                      (:id field)))
        last-used  (field-values/fields-last-used-at (vec (vals cached)))
        stored     (stored-advanced-field-values fields hash-input)]
    (into {} (for [{:keys [id] :as field} fields
                   :let [fv (get cached id)]]
               [id (or (when (and fv (not (field-values/inactive? fv (get last-used id)))) fv)
                       (get-or-create-field-values-with-hash-input! field nil (hash-input field) nil stored)
                       {})]))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                               Public functions                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn get-or-create-field-values-for-current-user!
  "Fetch FieldValues for a `field`, creating them if needed if the Field should have FieldValues. These are
  filtered as appropriate for the current User, depending on MB version (e.g. EE sandboxing will filter these values).
  If the Field has a human-readable values remapping (see documentation at the top of
  [[metabase.parameters.chain-filter]] for an explanation of what this means), values are returned in the format
    {:values           [[original-value human-readable-value]]
     :field_id         field-id
     :has_field_values boolean}
  If the Field does *not* have human-readable values remapping, values are returned in the format
    {:values           [[value]]
     :field_id         field-id
     :has_field_values boolean}"
  [field]
  (-> (get-or-create-field-values-for-current-user!* field)
      (postprocess-field-values field)))

(defn get-or-create-linked-filter-field-values!
  "Fetch linked-filter FieldValues for a `field`, creating them if needed if the Field should have FieldValues. These are
  filtered as appropriate for the current User, depending on MB version (e.g. EE sandboxing will filter these values).
  `extra`, if supplied, is any caller-side material (e.g. chain-filter's join hints) that must participate in the
  cache key but isn't part of the constraints map. If the Field has a human-readable values remapping (see documentation
  at the top of [[metabase.parameters.chain-filter]] for an explanation of what this means), values are returned in the format
    {:values           [[original-value human-readable-value]]
     :field_id         field-id
     :has_field_values boolean}
  If the Field does *not* have human-readable values remapping, values are returned in the format
    {:values           [[value]]
     :field_id         field-id
     :has_field_values boolean}"
  ([field constraints] (get-or-create-linked-filter-field-values! field constraints nil))
  ([field constraints extra]
   (-> (get-or-create-field-values! field constraints extra)
       (postprocess-field-values field))))
