(ns metabase.sync.schema
  "Schemas of the `sync` module."
  (:require
   [malli.util :as mut]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::table-metadata
  "The table map `create-table!`/`create-or-reactivate-table!`/`cruft-dependent-cols` accept: a
  `::database-metadata-table`-ish shape (`:schema` optional, since callers can build one with just a `:name`), plus
  the extra keys `create-table!` reads off it before insertion."
  [:map {:closed true}
   [:name                                     ::lib.schema.common/non-blank-string]
   [:schema                   {:optional true} [:maybe ::lib.schema.common/non-blank-string]]
   [:is_writable              {:optional true} [:maybe :boolean]]
   [:estimated_row_count      {:optional true} [:maybe :int]]
   [:database_require_filter {:optional true} [:maybe :boolean]]
   [:description             {:optional true} [:maybe :string]]
   [:display_name            {:optional true} [:maybe :string]]
   [:initial_sync_status     {:optional true} [:maybe :string]]
   [:field_order             {:optional true} [:maybe :keyword]]
   [:data_source             {:optional true} [:maybe :keyword]]
   [:data_authority          {:optional true} [:maybe :keyword]]
   [:table_type              {:optional true} [:maybe [:enum "table" "view" "materialized_view" "dynamic_table" "external_table" "foreign_table" "other"]]]
   [:view_definition         {:optional true} [:maybe :string]]
   [:estimated_bytes         {:optional true} [:maybe :int]]
   [:table_last_altered_at   {:optional true} [:maybe ms/TemporalInstant]]
   [:partition_by            {:optional true} [:maybe :string]]
   [:clustering_columns      {:optional true} [:maybe [:sequential :string]]]])

(mr/def ::scan-data-sensitivity-options
  "The options of a data sensitivity scan: `:force?` rescans `:PUBLIC` Fields and `:reset?` clears the classifier's
  labels first."
  [:maybe [:map {:closed true}
           [:force? {:optional true} [:maybe :boolean]]
           [:reset? {:optional true} [:maybe :boolean]]]])

(mr/def ::sync-database-options
  "The options of a Database sync: a `:full` sync by default, or a `:schema` sync that skips analysis."
  [:maybe [:map {:closed true}
           [:scan {:optional true} [:maybe [:enum :schema :full]]]]])

(mr/def ::analyze-database-options
  "Options for a Stage 1B Database analysis: `:scan-rows` defaults to true; when false, runs zero-data-scan Stage 1B
  warehouse catalog internals only without firing row-sampling fingerprint queries."
  [:maybe [:map {:closed true}
           [:scan-rows {:optional true} [:maybe :boolean]]]])

(mr/def ::database-metadata-table
  "Schema for the expected output of `describe-database` for a Table."
  [:map {:closed true}
   [:name                                     ::lib.schema.common/non-blank-string]
   [:schema                                   [:maybe ::lib.schema.common/non-blank-string]]
   ;; true if the current connection can make insert, update and delete operations. Only works for drivers that support
   ;; :table-privileges feature
   [:is_writable             {:optional true} [:maybe :boolean]]
   ;; for databases that store an estimated row count in system tables (e.g: postgres)
   [:estimated_row_count     {:optional true} [:maybe :int]]
   ;; for databases that support forcing query to include a filter (e.g: partitioned table on bigquery)
   [:database_require_filter {:optional true} [:maybe :boolean]]
   ;; `:description` in this case should be a column/remark on the Table, if there is one.
   [:description             {:optional true} [:maybe :string]]
   [:table_type              {:optional true} [:maybe [:enum "table" "view" "materialized_view" "dynamic_table" "external_table" "foreign_table" "other"]]]
   [:view_definition         {:optional true} [:maybe :string]]
   [:estimated_bytes         {:optional true} [:maybe :int]]
   [:table_last_altered_at   {:optional true} [:maybe ms/TemporalInstant]]
   [:partition_by            {:optional true} [:maybe :string]]
   [:clustering_columns      {:optional true} [:maybe [:sequential :string]]]])

(mr/def ::database-metadata
  "Schema for the expected output of `describe-database`."
  [:map {:closed true}
   [:tables [:fn {:error/message "a set, sequential, or reducible collection of tables"}
             (fn [x] (or (set? x) (sequential? x) (instance? clojure.lang.IReduceInit x)))]]
   [:version {:optional true} [:maybe ::lib.schema.common/non-blank-string]]
   [:metabase-metadata-tables {:optional true} (ms/InstanceOfClass clojure.lang.Volatile)]])

(mr/def ::table-metadata-field
  "Schema for a given Field as provided in [[metabase.driver/describe-table]]."
  [:map {:closed true}
   [:name              ::lib.schema.common/non-blank-string]
   [:database-type     [:maybe ::lib.schema.common/non-blank-string]] ; blank if the Field is all NULL & untyped, i.e. in Mongo
   [:base-type         ::lib.schema.common/base-type]
   [:database-position nat-int?]
   [:position                   {:optional true} nat-int?]
   [:semantic-type              {:optional true} [:maybe ::lib.schema.common/semantic-or-relation-type]]
   [:effective-type             {:optional true} [:maybe ::lib.schema.common/base-type]]
   [:coercion-strategy          {:optional true} [:maybe ms/CoercionStrategy]]
   [:field-comment              {:optional true} [:maybe ::lib.schema.common/non-blank-string]]
   [:pk?                        {:optional true} :boolean] ; optional for databases that don't support PKs
   [:nested-fields              {:optional true} [:set [:ref ::table-metadata-field]]]
   [:json-unfolding             {:optional true} :boolean]
   ;; TODO (Cam 8/11/25) -- this should be required to be a sequence of strings but we'll need to go fix some code
   [:nfc-path                   {:optional true} [:maybe [:sequential [:or :keyword :string]]]]
   [:custom                     {:optional true} :map]
   [:database-default           {:optional true} :string]
   [:database-is-auto-increment {:optional true} :boolean]
   [:database-is-generated      {:optional true} :boolean]
   [:database-is-nullable       {:optional true} :boolean]
   ;; nullable for databases that don't support field partition
   [:database-partitioned       {:optional true} [:maybe :boolean]]
   [:database-required          {:optional true} :boolean]
   [:visibility-type            {:optional true} [:maybe :keyword]]
   [:jdbc-type                  {:optional true} [:maybe :int]]
   [:preview-display            {:optional true} :boolean]
   [:table-name                 {:optional true} ::lib.schema.common/non-blank-string]
   [:table-schema               {:optional true} [:maybe ::lib.schema.common/non-blank-string]]])

(mr/def ::table-index-metadata
  "Schema for a given Table as provided in [[metabase.driver/describe-table-indexes]]."
  [:set
   [:and
    [:map
     [:type [:enum :normal-column-index :nested-column-index]]]
    [:multi {:dispatch :type}
     [:normal-column-index [:map [:value ::lib.schema.common/non-blank-string]]]
     [:nested-column-index [:map [:value [:sequential ::lib.schema.common/non-blank-string]]]]]]])

(mr/def ::field-index-metadata
  "Schema for a given result provided by [[metabase.driver/describe-indexes]]."
  [:map
   [:table-schema [:maybe ::lib.schema.common/non-blank-string]]
   [:table-name   ::lib.schema.common/non-blank-string]
   [:field-name   ::lib.schema.common/non-blank-string]])

(mr/def ::field-metadata-entry
  "Schema for an item in the expected output of [[metabase.driver/describe-fields]]."
  (-> (mr/schema ::table-metadata-field)
      (mut/assoc :table-schema [:maybe ::lib.schema.common/non-blank-string])
      (mut/assoc :table-name   ::lib.schema.common/non-blank-string)))

(mr/def ::table-fk-metadata-entry
  "Schema for an individual entry in `FKMetadata`."
  [:map
   [:fk-column-name   ::lib.schema.common/non-blank-string]
   [:dest-table       [:map
                       [:name   ::lib.schema.common/non-blank-string]
                       [:schema [:maybe ::lib.schema.common/non-blank-string]]]]
   [:dest-column-name ::lib.schema.common/non-blank-string]])

(mr/def ::fk-metadata-entry
  "Schema for an entry in the expected output of [[metabase.driver/describe-fks]]."
  [:map {:closed true}
   [:fk-table-name   ::lib.schema.common/non-blank-string]
   [:fk-table-schema [:maybe ::lib.schema.common/non-blank-string]]
   [:fk-column-name  ::lib.schema.common/non-blank-string]
   [:pk-table-name   ::lib.schema.common/non-blank-string]
   [:pk-table-schema [:maybe ::lib.schema.common/non-blank-string]]
   [:pk-column-name  ::lib.schema.common/non-blank-string]])

(mr/def ::table-constraint-entry
  "Schema for an entry in the expected output of [[metabase.driver/describe-table-constraints]]."
  [:map {:closed true}
   [:table-schema    [:maybe ::lib.schema.common/non-blank-string]]
   [:table-name      ::lib.schema.common/non-blank-string]
   [:name            {:optional true} [:maybe :string]]
   [:constraint-type [:enum "primary_key" "unique" "foreign_key" "check"]]
   [:columns         [:sequential :string]]
   [:target-schema   {:optional true} [:maybe :string]]
   [:target-table    {:optional true} [:maybe :string]]
   [:target-columns  {:optional true} [:maybe [:sequential :string]]]
   [:check-clause    {:optional true} [:maybe :string]]
   [:is-enforced     {:optional true} [:maybe :boolean]]
   [:is-rely         {:optional true} [:maybe :boolean]]])

;;; -------------------------------------------- Stage 1B Engine Internals --------------------------------------------

(mr/def ::capability-status
  "Availability record for a single Stage 1B warehouse system-catalog capability."
  [:map {:closed true}
   [:status      [:enum "available" "unavailable" "unsupported"]]
   [:source_view {:optional true} [:maybe :string]]
   [:reason      {:optional true} [:maybe :string]]])

(mr/def ::most-common-value
  "One precomputed `{:value, :frequency}` entry from warehouse optimizer statistics."
  [:map {:closed true}
   [:value     :any]
   [:frequency number?]])

(mr/def ::column-stats-entry
  "Precomputed zero-data-scan column statistics, native enum values, and default expression for one column."
  [:map {:closed true}
   [:table-schema            [:maybe ::lib.schema.common/non-blank-string]]
   [:table-name              ::lib.schema.common/non-blank-string]
   [:column-name             ::lib.schema.common/non-blank-string]
   [:null-fraction           {:optional true} [:maybe number?]]
   [:distinct-count-estimate {:optional true} [:maybe number?]]
   [:most-common-values      {:optional true} [:maybe [:sequential ::most-common-value]]]
   [:min-value               {:optional true} :any]
   [:max-value               {:optional true} :any]
   [:histogram-bounds        {:optional true} [:maybe [:sequential :any]]]
   [:native-enum-values      {:optional true} [:maybe [:sequential :string]]]
   [:default-expression      {:optional true} [:maybe :string]]
   [:compressed-bytes        {:optional true} [:maybe :int]]
   [:uncompressed-bytes      {:optional true} [:maybe :int]]
   [:check-definitions       {:optional true} [:maybe [:sequential :string]]]])

(mr/def ::table-stats-entry
  "Precomputed zero-data-scan physical or optimizer table-level metadata for one table."
  [:map {:closed true}
   [:table-schema [:maybe ::lib.schema.common/non-blank-string]]
   [:table-name   ::lib.schema.common/non-blank-string]
   [:table-stats  :map]])

(mr/def ::describe-column-stats-result
  "Schema for [[metabase.driver/describe-column-stats]]."
  [:maybe
   [:map {:closed true}
    [:capabilities {:optional true} [:map-of [:or :keyword :string] ::capability-status]]
    [:columns      {:optional true} [:sequential ::column-stats-entry]]
    [:tables       {:optional true} [:sequential ::table-stats-entry]]]])

(mr/def ::observed-join-entry
  "One join pair observed in warehouse query history or normalized statement digests."
  [:map {:closed true}
   [:target_schema   {:optional true} [:maybe :string]]
   [:target_table    :string]
   [:local_columns   {:optional true} [:sequential :string]]
   [:target_columns  {:optional true} [:sequential :string]]
   [:query_count_30d {:optional true} [:maybe :int]]])

(mr/def ::table-usage-payload
  "30-day catalog usage and query digest statistics for one table."
  [:map {:closed true}
   [:external_read_count_30d  {:optional true} [:maybe :int]]
   [:distinct_query_users_30d {:optional true} [:maybe :int]]
   [:last_queried_at          {:optional true} [:maybe ms/TemporalInstant]]
   [:last_updated_at          {:optional true} [:maybe ms/TemporalInstant]]
   [:live_tuple_estimate      {:optional true} [:maybe :int]]
   [:last_analyzed_at         {:optional true} [:maybe ms/TemporalInstant]]
   [:observed_joins           {:optional true} [:sequential ::observed-join-entry]]
   [:observed_filter_columns  {:optional true} [:sequential :string]]
   [:observed_read_columns    {:optional true} [:map-of [:or :keyword :string] :int]]])

(mr/def ::table-lineage-payload
  "Upstream and downstream tables observed in native warehouse lineage views."
  [:map {:closed true}
   [:upstream_tables   {:optional true} [:sequential :string]]
   [:downstream_tables {:optional true} [:sequential :string]]])

(mr/def ::table-usage-and-lineage-entry
  "One table's Stage 1B usage and lineage payload."
  [:map {:closed true}
   [:table-schema [:maybe ::lib.schema.common/non-blank-string]]
   [:table-name   ::lib.schema.common/non-blank-string]
   [:usage        {:optional true} [:maybe ::table-usage-payload]]
   [:lineage      {:optional true} [:maybe ::table-lineage-payload]]])

(mr/def ::describe-usage-and-lineage-result
  "Schema for [[metabase.driver/describe-usage-and-lineage]]."
  [:maybe
   [:map {:closed true}
    [:capabilities {:optional true} [:map-of [:or :keyword :string] ::capability-status]]
    [:tables       {:optional true} [:sequential ::table-usage-and-lineage-entry]]]])

(mr/def ::governance-tag
  "One `{:key, :value}` governance tag or label attached to a table or column."
  [:map {:closed true}
   [:key   :string]
   [:value [:maybe :string]]])

(mr/def ::table-governance-payload
  "Governance tags and row-level security policies on a table."
  [:map {:closed true}
   [:tags                  {:optional true} [:sequential ::governance-tag]]
   [:has_row_access_policy {:optional true} [:maybe :boolean]]
   [:policy_names          {:optional true} [:sequential :string]]])

(mr/def ::column-governance-payload
  "Governance tags, policy tags, and dynamic masking policies on a column."
  [:map {:closed true}
   [:tags             {:optional true} [:sequential ::governance-tag]]
   [:is_masked        {:optional true} [:maybe :boolean]]
   [:policy_name      {:optional true} [:maybe :string]]
   [:masking_function {:optional true} [:maybe :string]]
   [:policy_tags      {:optional true} [:sequential :string]]])

(mr/def ::table-governance-entry
  "Table governance entry returned by [[metabase.driver/describe-governance]]."
  [:map {:closed true}
   [:table-schema [:maybe ::lib.schema.common/non-blank-string]]
   [:table-name   ::lib.schema.common/non-blank-string]
   [:governance   ::table-governance-payload]])

(mr/def ::column-governance-entry
  "Column governance entry returned by [[metabase.driver/describe-governance]]."
  [:map {:closed true}
   [:table-schema [:maybe ::lib.schema.common/non-blank-string]]
   [:table-name   ::lib.schema.common/non-blank-string]
   [:column-name  ::lib.schema.common/non-blank-string]
   [:governance   ::column-governance-payload]])

(mr/def ::describe-governance-result
  "Schema for [[metabase.driver/describe-governance]]."
  [:maybe
   [:map {:closed true}
    [:capabilities {:optional true} [:map-of [:or :keyword :string] ::capability-status]]
    [:tables       {:optional true} [:sequential ::table-governance-entry]]
    [:columns      {:optional true} [:sequential ::column-governance-entry]]]])
