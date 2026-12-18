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
   [:data_authority          {:optional true} [:maybe :keyword]]])

(mr/def ::scan-data-sensitivity-options
  "The options of a data sensitivity scan: `:force?` rescans `:PUBLIC` Fields and `:reset?` clears the classifier's
  labels first."
  [:maybe [:map {:closed true}
           [:force? {:optional true} [:maybe :boolean]]
           [:reset? {:optional true} [:maybe :boolean]]]])

(mr/def ::reason
  "Why a sync or a value-list scan runs. Its entry point sets it once, and each step reads it:

  - `:routine`: a Quartz job runs it on its schedule, and nobody said the data changed.
  - `:changed`: the caller knows, or was told, that the data changed: the notify API, a CSV upload, a transform run,
    the sync-now and table-sync endpoints, a new Database, the config file, the sample and audit Databases. This is
    the reason of a sync whose caller gives none.
  - `:rescan`: a user asked for a rescan of the value lists.
  - `:on-demand`: a new filter or parameter uses a Field of a Database whose value lists are read on demand."
  [:enum :routine :changed :rescan :on-demand])

(mr/def ::sync-options
  "The options of a sync of a Table: why it runs, `:changed` when not given."
  [:maybe [:map {:closed true}
           [:reason {:optional true} ::reason]]])

(mr/def ::sync-database-options
  "The options of a Database sync: a `:full` sync by default, or a `:schema` sync that skips analysis; and why it
  runs, `:changed` when not given."
  [:maybe [:map {:closed true}
           [:scan   {:optional true} [:maybe [:enum :schema :full]]]
           [:reason {:optional true} ::reason]]])

(mr/def ::database-metadata-table
  "Schema for the expected output of `describe-database` for a Table."
  [:map {:closed true}
   [:name                                     ::lib.schema.common/non-blank-string]
   [:schema                                   [:maybe ::lib.schema.common/non-blank-string]]
   ;; true if the current connection can make insert, update and delete operations. Only works for drivers that support
   ;; :table-privileges feature
   [:is_writable             {:optional true} [:maybe :boolean]]
   ;; the table's row count estimate, for databases that store one in system tables (e.g. postgres). nil clears the
   ;; stored estimate. Without the key, sync keeps the stored estimate for a driver that supports
   ;; `:metadata/table-row-count-estimates` (give no key when the estimates cannot be read), and clears it otherwise.
   [:estimated_row_count     {:optional true} [:maybe :int]]
   ;; for databases that support forcing query to include a filter (e.g: partitioned table on bigquery)
   [:database_require_filter {:optional true} [:maybe :boolean]]
   ;; `:description` in this case should be a column/remark on the Table, if there is one.
   [:description             {:optional true} [:maybe :string]]])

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
