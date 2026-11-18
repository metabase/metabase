(ns metabase-enterprise.sandbox.api.column-filter
  "Centralized helpers for filtering column metadata returned to sandboxed users.

  A sandbox query, or the saved question (Card) a card-backed sandbox reads, can select a subset of the columns in
  the sandboxed table. When that happens, any UI surface that lists columns must hide the columns the sandbox doesn't
  expose. This namespace provides the lookup + filter primitives used by every such endpoint.

  ## Fail-closed semantics

  If the column source for a (user, table) has `:result_metadata` `nil` or `[]`, the allowed-column set is empty and
  every field is filtered out. This is intentional.

  *Fail-open* (returning all columns when the allowed set is unknowable) would silently
  degrade a sandbox stuck in failed-metadata-extraction state into no column restriction
  at all — a security regression. *Fail-loud* (throwing 503) would require every FE
  surface to handle a new error state. Fail-closed is the conservative middle.

  Sandboxed users see zero columns until the columns are known, e.g. while a card's metadata is still computing or
  after a sandbox fails conversion."
  (:require
   [metabase-enterprise.sandbox.db :as sandbox.db]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase-enterprise.sandbox.schema :as sandbox.schema]
   [metabase.lib.core :as lib]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.queries.schema :as queries.schema]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]))

(def ^:private Card
  ::queries.schema/card)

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

(def ^:private ColumnSource
  [:or Card ::sandbox.schema/sandbox])

(mu/defn find-sandbox-column-sources :- [:map-of ms/PositiveInt ColumnSource]
  "Return `{table-id => column-source}` for the `table-ids` whose sandbox for the current user restricts columns. The
  source is the sandbox itself when it stores its own query, else the Card it reads. Tables with no sandbox or an
  attribute-only one are absent. Reads `perms/sandboxes-for-user`, the per-request cache, so returns `{}` outside a
  request (background tasks, REPL) even when sandboxes are configured."
  [table-ids :- [:set ms/PositiveInt]]
  (let [sandboxes   (remove sandbox/attribute-only? (filter (comp table-ids :table_id) (perms/sandboxes-for-user)))
        card-ids    (into #{} (comp (filter sandbox/reads-card?) (keep :card_id)) sandboxes)
        cards-by-id (when (seq card-ids)
                      (sandbox.db/cards-by-id card-ids))]
    (into {}
          (keep (fn [{:keys [table_id card_id], :as sandbox}]
                  (if (sandbox/reads-card? sandbox)
                    (when-let [card (get cards-by-id card_id)]
                      [table_id card])
                    [table_id sandbox])))
          sandboxes)))

(defn- allowed-id-set [{result-metadata :result_metadata}]
  (into #{} (keep u/id) result-metadata))

(defn- allowed-name-set [{result-metadata :result_metadata}]
  (into #{} (map :name) result-metadata))

(mu/defn filter-fields-by-source
  "Filter `fields` to those exposed by `source`, a sandbox or its Card: by field id for MBQL queries and by name for
  native ones. Returns `fields` unchanged when `source` is nil, and an empty seq when its `:result_metadata` is
  nil/empty (fail-closed; see ns docstring)."
  [source :- [:maybe ColumnSource]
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
  Filters per the user's sandbox configuration, using at most one DB query, for the Cards of card-backed sandboxes."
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
