(ns metabase-enterprise.sandbox.api.metric
  "Enterprise sandbox filtering for metric dimensions.
   Overrides `metabase.permissions.metric/sandbox-restricted-fields` to restrict
   dimensions from sandboxed tables to only the columns the sandbox's query returns."
  (:require
   [metabase-enterprise.sandbox.api.column-filter :as col-filter]
   [metabase-enterprise.sandbox.db :as sandbox.db]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.util :as u]))

(defn- allowed-field-ids
  "Extract the set of allowed field IDs from the result_metadata of a sandbox or its source card.
   Tries field IDs first; falls back to resolving column names against the table's fields
   (for native queries whose result_metadata lacks :id).
   Returns nil when result_metadata is absent."
  [table-id {:keys [result_metadata]}]
  (when (seq result_metadata)
    (let [by-id (into #{} (keep u/id) result_metadata)]
      (if (seq by-id)
        by-id
        ;; Native query fallback: resolve column names → field IDs via the table
        (let [col-names    (into #{} (keep :name) result_metadata)
              name->fid    (when (seq col-names)
                             (into {}
                                   (map (juxt :name :id))
                                   (sandbox.db/fields-of-table-named table-id col-names)))]
          (not-empty (set (vals name->fid))))))))

(defenterprise sandbox-restricted-fields
  "For sandboxed tables, returns {table-id -> #{allowed-field-ids}} for tables with
   column-level sandbox restrictions. Tables not in the map have no column restriction.
   Returns nil if no sandboxes apply.

   Uses :feature :none so this code runs even when the :sandboxes feature is unavailable.
   When the feature is off but sandboxes are configured, returns empty sets to block all
   dimensions from sandboxed tables (fail closed). When the feature is on, resolves
   allowed fields from the sandbox's result_metadata, or its card's."
  :feature :none
  [table-ids]
  (when-let [sandboxes (seq (filter #(contains? table-ids (:table_id %))
                                    (perms/sandboxes-for-user)))]
    (if-not (premium-features/has-feature? :sandboxes)
      ;; Feature unavailable — block all dimensions from every sandboxed table
      (into {} (map (fn [{:keys [table_id]}] [table_id #{}])) sandboxes)
      (let [source-by-table (col-filter/find-sandbox-column-sources (set (map :table_id sandboxes)))]
        (not-empty
         (into {}
               (keep (fn [{:keys [table_id], :as sandbox}]
                       (when-not (sandbox/attribute-only? sandbox)
                         ;; Block all if unresolvable
                         [table_id (or (allowed-field-ids table_id (get source-by-table table_id))
                                       #{})])))
               sandboxes))))))
