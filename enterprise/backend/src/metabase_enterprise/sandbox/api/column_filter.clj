(ns metabase-enterprise.sandbox.api.column-filter
  "Centralized helpers for filtering column metadata returned to sandboxed users.

  A sandbox query can select a subset of the columns in the sandboxed table. When that happens, any UI surface that
  lists columns must hide the columns the sandbox doesn't expose. This namespace provides the lookup + filter primitives used by every such endpoint.

  ## Fail-closed semantics

  If the sandbox for a (user, table) has `:result_metadata` `nil` or `[]`, the allowed-column set is empty and
  every field is filtered out. This is intentional.

  *Fail-open* (returning all columns when the allowed set is unknowable) would silently
  degrade a sandbox stuck in failed-metadata-extraction state into no column restriction
  at all — a security regression. *Fail-loud* (throwing 503) would require every FE
  surface to handle a new error state. Fail-closed is the conservative middle.

  Sandboxed users see zero columns until the columns are known, e.g. before a native sandbox query first runs or
  after a sandbox fails conversion."
  (:require
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase-enterprise.sandbox.schema :as sandbox.schema]
   [metabase.lib.core :as lib]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]))

(def ^:private PartialField
  "A Field, as hydrated onto another Field's `:target`/`:name_field` -- only some columns are fetched for these,
  so it's not a full `::warehouse-schema.schema/field`."
  [:merge
   ::warehouse-schema.schema/field.update
   [:map {:closed true}
    [:id {:optional true} ms/PositiveInt]]])

(def ^:private Field
  [:or
   [:merge
    ::warehouse-schema.schema/field
    [:map {:closed true}
     [:target     {:optional true} [:maybe PartialField]]
     [:dimensions {:optional true} [:sequential ::warehouse-schema.schema/dimension]]
     [:name_field {:optional true} [:maybe PartialField]]]]
   [:map {:closed true}
    [:id   {:optional true} ms/PositiveInt]
    [:name {:optional true} :string]]])

(mu/defn find-sandbox-column-sources :- [:map-of ms/PositiveInt ::sandbox.schema/sandbox]
  "`{table-id => sandbox}` for the `table-ids` whose sandbox for the current user restricts columns. `{}` outside a
  request."
  [table-ids :- [:set ms/PositiveInt]]
  (into {}
        (comp (filter (comp table-ids :table_id))
              (remove sandbox/attribute-only?)
              (map (juxt :table_id identity)))
        (perms/sandboxes-for-user)))

(defn- allowed-id-set [{result-metadata :result_metadata}]
  (into #{} (keep u/id) result-metadata))

(defn- allowed-name-set [{result-metadata :result_metadata}]
  (into #{} (map :name) result-metadata))

(mu/defn filter-fields-by-source
  "Filter `fields` to those `source`, a sandbox, exposes: by id for MBQL, by name for native. Unchanged when `source` is
  nil; empty when it has no `:result_metadata` (fail-closed)."
  [source :- [:maybe ::sandbox.schema/sandbox]
   fields :- [:sequential Field]]
  (let [query (:dataset_query source)]
    (cond
      (nil? source) fields
      (and query (lib/native-only-query? query))
      (let [allowed (allowed-name-set source)]
        (filter #(contains? allowed (:name %)) fields))
      :else
      (let [allowed (allowed-id-set source)]
        (filter #(contains? allowed (:id %)) fields)))))

(mu/defn filter-fields-for-table
  "Return the `fields` for `table-id` that are visible to the current user under their sandbox configuration.
  Non-sandboxed tables and superusers receive `fields` unchanged."
  [table-id :- ms/PositiveInt
   fields   :- [:sequential Field]]
  (filter-fields-by-source (get (find-sandbox-column-sources #{table-id}) table-id) fields))

(mu/defn batch-filter-fields-by-table
  "Return the `{table-id => fields}` map with each table's fields filtered to those visible to the current user.
  Filters per the user's sandbox configuration."
  [fields-by-table :- [:map-of ms/PositiveInt [:sequential Field]]]
  (let [source-by-table (find-sandbox-column-sources (set (keys fields-by-table)))]
    (into {}
          (map (fn [[table-id fields]]
                 [table-id (filter-fields-by-source (get source-by-table table-id) fields)]))
          fields-by-table)))

;;; ----------------------------- defenterprise wrappers -----------------------------
;;;
;;; The OSS stubs (no-ops) live in metabase.warehouse-schema.table. Consumers that need
;;; this filter (db-metadata, /fks, /idfields, etc.) call the OSS stubs; loading EE
;;; replaces the implementation with the real filtering.

(defenterprise filter-sandboxed-fields
  "Filter `fields` to those visible to the current user under their column-restricting sandbox on `table-id`.
  No-op for OSS / non-sandboxed users."
  :feature :sandboxes
  [table-id fields]
  (filter-fields-for-table table-id fields))

(defenterprise batch-filter-sandboxed-fields
  "Filter the `{table-id => fields}` map per the current user's sandbox configuration.
  No-op for OSS / non-sandboxed users."
  :feature :sandboxes
  [fields-by-table]
  (batch-filter-fields-by-table fields-by-table))
