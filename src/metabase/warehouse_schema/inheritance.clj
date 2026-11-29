(ns metabase.warehouse-schema.inheritance
  "What a Member Field of a Conformance Group reads from its Canonical Field. Sync fingerprints only the Canonical
  Table of a group, so a Member Field has no fingerprint of its own; see [[metabase.sync.sync-metadata.conformance]]."
  (:require
   [metabase.warehouse-schema.db :as warehouse-schema.db]))

(defn with-inherited-fingerprints
  "`fields` with, for each Field that has no `:fingerprint` and a `:canonical_field_id`, the fingerprint of its
  Canonical Field. Reads the Canonical Fields of all `fields` with one query."
  [fields]
  (let [inherits?       (fn [field] (and (nil? (:fingerprint field)) (:canonical_field_id field)))
        id->fingerprint (some->> (not-empty (into #{} (comp (filter inherits?) (map :canonical_field_id)) fields))
                                 warehouse-schema.db/fingerprints-by-field)]
    (cond->> fields
      (seq id->fingerprint) (map (fn [field]
                                   (cond-> field
                                     (inherits? field) (assoc :fingerprint (id->fingerprint (:canonical_field_id field)))))))))
