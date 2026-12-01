(ns metabase-enterprise.sandbox.models.params.field-values
  (:require
   [metabase-enterprise.sandbox.api.table :as table]
   [metabase-enterprise.sandbox.api.util :as sandbox.api.util]
   [metabase-enterprise.sandbox.db :as sandbox.db]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase-enterprise.sandbox.query-processor.middleware.sandboxing :as sandboxing]
   [metabase.api.common :as api]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.warehouse-schema.models.field :as field]
   [toucan2.core :as t2]))

(comment api/keep-me)

(defn field-is-sandboxed?
  "Check if a field is sandboxed."
  [{:keys [table], :as field}]
  ;; slight optimization: for the `field-id->field-values` version we can batched hydrate `:table` to avoid having to
  ;; make a bunch of calls to fetch Table. For `get-or-create-field-values` we don't hydrate `:table` so we can fall
  ;; back to fetching it manually with `field/table`
  (table/only-sandboxed-perms? (or table (field/table field))))

(defn- table-id->sandbox
  "Find the GTAP for current user that apply to table `table-id`. Returns nil when there is no current user (e.g. when
  called from a background sync), since sandboxes are scoped to a user's group memberships."
  [table-id]
  (when api/*current-user-id*
    (let [group-ids (sandbox.db/user-group-ids api/*current-user-id*)
          sandboxes (when (seq group-ids)
                      (sandbox.db/sandboxes-for-groups-and-table group-ids table-id))]
      (when sandboxes
        (sandboxing/assert-one-sandbox-per-table sandboxes)
        ;; there should be only one gtap per table and we only need one table here
        ;; see docs in [[metabase.permissions.models.permissions]] for more info
        (let [sandbox (first sandboxes)]
          (cond-> sandbox
            (sandbox/reads-card? sandbox) (t2/hydrate :card)))))))

(defn- attributes-for-fingerprint
  [native? attribute-remappings]
  (let [login-attributes (api/current-user-attributes)]
    (if native?
      login-attributes
      (into {} (for [k (keys attribute-remappings)]
                 [k (get login-attributes k)])))))

(defn- field->sandbox-attributes-for-current-user
  "The sandbox fingerprint of the current user for `field`'s table: `[sandbox-id content-hash attributes]`, or
  `[card-id card-updated-at attributes]` for a sandbox still read through its card. Nil when the sandbox has no
  content hash.

  The query processor applies *every* attribute remapping when it runs the sandboxed query —
  including remappings whose target is a column of a joined table, or a column referenced by
  name — so every remapped attribute can change which rows the user sees and must be part of
  this fingerprint. Narrowing the map to remappings that target the sandboxed table's own
  columns let two users with different values for a joined-table attribute share one cached
  FieldValues row (SEC-874)."
  [{table-id :table_id, :as _field}]
  (when-let [sandbox (table-id->sandbox table-id)]
    (when-let [[id version native?] (sandbox/fingerprint-basis sandbox)]
      [id version (attributes-for-fingerprint native? (:attribute_remappings sandbox))])))

(defenterprise hash-input-for-sandbox
  "Returns a hash-input for FieldValues if the field is sandboxed.
  The attributes are nil when they can't be resolved, and while the `:sandboxes` feature is unavailable."
  :feature :none
  [field]
  (when (field-is-sandboxed? field)
    {:sandbox-attributes (when (premium-features/has-feature? :sandboxes)
                           (field->sandbox-attributes-for-current-user field))}))

(defn- sandbox-token
  "The sandbox fingerprint of the current user on the Table of `field`, whose sandbox is enforced for them."
  [field]
  (if-let [[id version attributes] (field->sandbox-attributes-for-current-user field)]
    [id (str version) attributes]
    [::indeterminate-sandbox api/*current-user-id*]))

(defenterprise sandbox-tokens-for-tables
  "[[sandbox-token-for-table]] of each of `table-ids`, by id, with whether a sandbox is enforced read for all of them
  together."
  :feature :none
  [table-ids]
  (let [sandboxed (into #{} (map :table_id) (sandbox.api.util/enforced-sandboxes-for-tables (set table-ids)))]
    (into {}
          (map (fn [table-id]
                 [table-id (when (contains? sandboxed table-id)
                             (sandbox-token {:table_id table-id}))]))
          table-ids)))

(defenterprise sandbox-token-for-table
  "The sandbox fingerprint of the current user on `table-id` (see [[field->sandbox-attributes-for-current-user]]),
  its second element, a content hash or a card's `:updated_at`, as a string, which
  [[metabase.permissions.data-access-token]] digests before anything stores it, read from the same enforced sandboxes
  and attributes as the FieldValues cache without reading the Table: nil when no sandbox is enforced for them there,
  and a user-scoped indeterminate token, never nil, when one is enforced but its attributes are not found."
  :feature :none
  [table-id]
  (get (sandbox-tokens-for-tables [table-id]) table-id))
