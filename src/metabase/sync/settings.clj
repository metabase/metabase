(ns metabase.sync.settings
  (:require
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.sync.db :as sync.db]
   [metabase.util.i18n :refer [deferred-tru]]))

(defn- -show-database-syncing-modal []
  (let [v (setting/get-value-of-type :boolean :show-database-syncing-modal)]
    (if (nil? v)
      (not (sync.db/synced-user-database-exists?))
      ;; frontend should set this value to `true` after the modal has been shown once
      v)))

(defsetting show-database-syncing-modal
  (deferred-tru
   (str "Whether an introductory modal should be shown after the next database connection is added. "
        "Defaults to false if any non-default database has already finished syncing for this instance."))
  :visibility :admin
  :type       :boolean
  :audit      :never
  :getter     #'-show-database-syncing-modal)

(defsetting auto-cruft-columns
  "A list of pattern strings that get converted into additional regexes that match Fields that should automatically be
  marked as visibility-type = `:hidden`. Not to be set directly, this setting lives in the metabase_database.settings json blob."
  :type           :json
  :database-local :only
  :visibility     :internal
  :default        []
  :export?        true
  :encryption     :no)

(defsetting auto-cruft-tables
  "A list of pattern strings that get converted into additional regexes that match Tables that sync should
  automatically hide."
  :type           :json
  :database-local :only
  :visibility     :internal
  :export?        true
  :default        []
  :encryption     :no)

(defsetting scan-max-fields-per-table
  "Maximum number of fields per table to scan for field values. If a table has more active fields than this, the rest
  are skipped when scanning field values -- scanning that many fields would load them all into memory and, on non-SQL
  drivers like MongoDB, issue a warehouse request per field."
  :visibility :internal
  :export?    true
  :type       :integer
  :default    10000)

(defsetting fingerprint-max-fields-per-table
  "Maximum number of fields per table to fingerprint. If a table has more eligible fields than this, the rest are
  skipped during fingerprinting analysis -- loading that many fields into memory at once can exhaust the heap (this has
  OOM'd instances syncing document databases like MongoDB with very large or dynamic schemas)."
  :visibility :internal
  :export?    true
  :type       :integer
  :default    10000)

(defsetting interestingness-max-fields-per-sync
  "Maximum number of fields per database to score for dimension interestingness in one sync. The leftovers pass
  scores every field whose score is still NULL, which after a release that invalidates existing scores is every field
  in the database; this bounds how long one sync spends on that backfill, leaving the rest for the next sync. Unlike
  `scan-max-fields-per-table` and `fingerprint-max-fields-per-table` the skipped fields are not abandoned -- they stay
  NULL and so are picked up by the following sync, which is why this can be set far higher than those two."
  :visibility :internal
  :export?    true
  :type       :integer
  :default    100000)

(defsetting data-sensitivity-scan-enabled
  "When true, the analyze phase of sync labels every unlabeled field with a data_sensitivity category inferred from
  its name, types, and fingerprint, writing PUBLIC when nothing matches. Metadata only: the label does not mask or
  restrict anything. Labels set by a user are never overwritten."
  :type       :boolean
  :default    false
  :setter     :none
  :visibility :internal
  :export?    false
  :doc        "Scans run with the scheduled analyze pass and with Sync database schema now on a database's admin
  page. Fields that already carry a label, including PUBLIC, are not rescanned.")

(defsetting fingerprint-driver-timeout-seconds
  "The time limit, in seconds, of a driver call that sync's fingerprint step can do without, such as the catalog
  statistics of a table or a sample better than its first rows. When the call takes longer, the step goes on without the answer, and does not make that call
  for the tables of that database for the rest of the run."
  :visibility :internal
  :export?    false
  :type       :integer
  :default    60)

(defsetting scan-only-used-field-values
  (deferred-tru
   (str "Whether the scheduled scan of the filter values of a database reads only the lists that someone used since "
        "their last scan."))
  ;; not `:admin`: whoever can edit the Database sets its scan mode, like `is_full_sync` and `is_on_demand`
  :visibility     :authenticated
  :export?        true
  :type           :boolean
  :default        false
  :database-local :only
  :encryption     :no)

(defn scan-only-used-lists?
  "Whether the scheduled scan of FieldValues of `database` reads only the lists used since their last scan."
  [database]
  (true? (get-in database [:settings :scan-only-used-field-values])))
