(ns metabase-enterprise.remote-sync.table-remapping
  "Table remapping: in a remote sync worktree, a transform run writes to a replacement of its target table, and the
  queries of the worktree read the replacement in place of the original."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.models.remote-sync-table-remapping :as remote-sync-table-remapping]
   [metabase-enterprise.remote-sync.settings :as remote-sync.settings]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.driver.util :as driver.u]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.settings.core :as setting]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

;;; ----------------------------------------------------- Names ------------------------------------------------------

(def ^:private replacement-schema
  "The schema of every new replacement table. Sync leaves it out."
  driver.u/isolation-schema-prefix)

(mu/defn- replacement-name :- :string
  "A new name for a replacement table: a random UUID without its hyphens."
  []
  (str/replace (str (random-uuid)) "-" ""))

(mu/defn- remapping-enabled? :- :boolean
  "Whether `database` has table remapping on."
  [database :- (ms/InstanceOf :model/Database)]
  (setting/with-database database
    (remote-sync.settings/database-table-remapping-enabled)))

;;; --------------------------------------------------- Replacements -------------------------------------------------

(defenterprise ensure-replacement!
  "The schema and name, as `{:schema :name}`, of the table that runs in the current worktree write to in place of the
  table `target`, a map with `:schema` and `:name`, of the Database with `database-id`. The first call records the
  replacement, which the first run that writes to it creates. Throws a 400 when the Database has table remapping off,
  or when the schema of `target` starts with `mb__isolation`, as the schema of a replacement does. Returns nil in the
  default worktree, in the scope of every worktree, and without the remote sync feature."
  :feature :remote-sync
  [database-id {:keys [schema], table-name :name}]
  (when (mdb/non-default-worktree?)
    (when-not (remapping-enabled? (remote-sync.db/database database-id))
      (throw (ex-info (tru (str "Running transforms in worktrees is turned off for this database. "
                                "Only databases with schemas support it."))
                      {:status-code 400})))
    (let [remapping (or (remote-sync.db/table-remapping-of-original
                         {:database_id database-id :schema schema :name table-name})
                        (first (remote-sync-table-remapping/create-remote-sync-table-remappings!
                                [{:database_id     database-id
                                  :from_schema     schema
                                  :from_table_name table-name
                                  :to_schema       replacement-schema
                                  :to_table_name   (replacement-name)
                                  :creator_id      api/*current-user-id*}])))]
      {:schema (:to_schema remapping) :name (:to_table_name remapping)})))
