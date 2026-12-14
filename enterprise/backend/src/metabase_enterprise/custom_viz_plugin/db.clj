(ns ^{:instrument/args true} metabase-enterprise.custom-viz-plugin.db
  "Application database queries for the custom-viz-plugin module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for model definitions and hydration methods."
  (:require
   [metabase-enterprise.custom-viz-plugin.schema :as custom-viz-plugin.schema]
   [metabase.app-db.core :as app-db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(def ^:private non-blob-columns
  "Columns to select for normal plugin reads, excluding the bundle blob."
  [:model/CustomVizPlugin :id :identifier :display_name :icon :status :error_message :enabled
   :manifest :metabase_version :bundle_hash :dev_bundle_url
   :created_at :updated_at])

(mu/defn non-blob-plugin
  "The CustomVizPlugin with `plugin-id` without its bundle, or nil."
  [plugin-id :- ms/PositiveInt]
  (t2/select-one non-blob-columns :id plugin-id))

(mu/defn non-blob-plugins
  "Every CustomVizPlugin without its bundle, ordered by display name."
  []
  (t2/select non-blob-columns {:order-by [[:display_name :asc]]}))

(mu/defn active-enabled-non-blob-plugins
  "The active, enabled CustomVizPlugins without their bundle, ordered by display name."
  []
  (t2/select non-blob-columns :status :active :enabled true {:order-by [[:display_name :asc]]}))

(mu/defn plugin-identifiers-ignoring-case :- [:sequential :string]
  "The identifiers of the plugins whose identifier equals one of `identifiers` ignoring case."
  [identifiers :- [:sequential {:min 1} :string]]
  (app-db/select-batched #(t2/select-fn-vec :identifier :model/CustomVizPlugin {:where [:in [:lower :identifier] %]})
                         (mapv u/lower-case-en identifiers)))

(mu/defn plugin-bundle
  "The bundle bytes of the CustomVizPlugin with `plugin-id`."
  [plugin-id :- ms/PositiveInt]
  (t2/select-one-fn :bundle :model/CustomVizPlugin :id plugin-id))

(mu/defn plugin-bundle-hashes :- [:map-of ms/PositiveInt [:maybe :string]]
  "The bundle hash, nil for a dev-only plugin, of each of the CustomVizPlugins with `plugin-ids`, by id."
  [plugin-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (into {}
        (map (juxt :id :bundle_hash))
        (app-db/select-batched #(t2/select [:model/CustomVizPlugin :id :bundle_hash] :id [:in %]) plugin-ids)))

(mu/defn plugin-dev-bundle-url
  "The dev bundle URL of the CustomVizPlugin with `plugin-id`."
  [plugin-id :- ms/PositiveInt]
  (t2/select-one-fn :dev_bundle_url :model/CustomVizPlugin :id plugin-id))

(mu/defn non-blob-plugins-by-ids :- [:map-of ms/PositiveInt :map]
  "The CustomVizPlugins with `plugin-ids`, without their bundles, by id."
  [plugin-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (into {}
        (map (juxt :id identity))
        (app-db/select-batched #(t2/select non-blob-columns :id [:in %]) plugin-ids)))

(mu/defn update-plugins! :- :nil
  "Apply each of `updates`, the `:id` of a CustomVizPlugin and the columns to change, with one statement for each set of
  columns that rows have in common."
  [updates :- [:sequential :map]]
  (app-db/update-grouped! :model/CustomVizPlugin updates)
  nil)

(mu/defn delete-plugins!
  "Delete the CustomVizPlugins with `plugin-ids`, returning the number deleted."
  [plugin-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (app-db/sum-batched app-db/delete-partition-size #(t2/delete! :model/CustomVizPlugin :id [:in %]) plugin-ids))

(mu/defn plugins-by-identifiers :- [:sequential :map]
  "The plugins whose identifier is one of `identifiers`, with only `columns` unless nil. The app DB's collation
  decides whether the match ignores case."
  [identifiers :- [:sequential {:min 1} :string]
   columns     :- [:maybe [:sequential :keyword]]]
  (app-db/select-batched #(t2/select (if columns (into [:model/CustomVizPlugin] columns) :model/CustomVizPlugin)
                                     :identifier [:in %])
                         identifiers))

(mu/defn synced-custom-viz-plugin-items :- [:sequential ::custom-viz-plugin.schema/custom-viz-plugin]
  "The CustomVizPlugins with `ids`, as remote sync lists them."
  [ids :- [:sequential pos-int?]]
  (app-db/select-batched #(t2/select [:model/CustomVizPlugin :id :identifier :display_name] :id [:in %]) ids))

(mu/defn embedded-card
  "The display and the embedding flags of the Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one [:model/Card :id :display :enable_embedding :archived] :id card-id))

(mu/defn embedded-dashboard
  "The embedding flags of the Dashboard with `dashboard-id`, or nil."
  [dashboard-id :- ::lib.schema.id/dashboard]
  (t2/select-one [:model/Dashboard :id :enable_embedding :archived] :id dashboard-id))

(mu/defn dashboard-card-displays
  "The displays of the non-archived Cards on the Dashboard with `dashboard-id`."
  [dashboard-id :- ::lib.schema.id/dashboard]
  (t2/select-fn-set :display [:model/Card :id :display]
                    {:where [:and
                             [:= :archived false]
                             [:in :id ^:allow-subquery {:select [:card_id]
                                                        :from   [(t2/table-name :model/DashboardCard)]
                                                        :where  [:and
                                                                 [:= :dashboard_id dashboard-id]
                                                                 [:not= :card_id nil]]}]]}))
