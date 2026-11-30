(ns metabase.warehouse-schema.inheritance
  "What a Member Field of a Conformance Group reads from its Canonical Field. Sync fingerprints only the Canonical
  Table of a group, so a Member Field has no fingerprint of its own; see [[metabase.sync.sync-metadata.conformance]]."
  (:require
   [metabase.api.common :as api]
   [metabase.models.interface :as mi]
   [metabase.warehouse-schema.db :as warehouse-schema.db]))

(defn- readable-fingerprints
  "The fingerprint of each of the Fields with `field-ids` that the current user can read, by Field id. A fingerprint
  holds values of its Table (the smallest, the largest, the average), so a user who cannot read the Table of a
  Canonical Field does not get its fingerprint. With no current user (sync, a task), all of them."
  [field-ids]
  (let [fields (warehouse-schema.db/fingerprint-fields field-ids)]
    (into {}
          (map (juxt :id :fingerprint))
          (cond-> fields
            api/*current-user-id* mi/readable))))

(defn with-inherited-fingerprints
  "`fields` with, for each Field that has no `:fingerprint` and a `:canonical_field_id`, the fingerprint of its
  Canonical Field, when the current user can read that Field. Reads the Canonical Fields of all `fields` with one
  query."
  [fields]
  (let [inherits?       (fn [field] (and (nil? (:fingerprint field)) (:canonical_field_id field)))
        id->fingerprint (some->> (not-empty (into #{} (comp (filter inherits?) (map :canonical_field_id)) fields))
                                 readable-fingerprints)]
    (cond->> fields
      (seq id->fingerprint) (map (fn [field]
                                   (cond-> field
                                     (inherits? field) (assoc :fingerprint (id->fingerprint (:canonical_field_id field)))))))))
