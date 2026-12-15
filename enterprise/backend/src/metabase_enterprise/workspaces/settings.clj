(ns metabase-enterprise.workspaces.settings
  (:require
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.util.i18n :refer [deferred-tru tru]]))

(def keep-me
  "Marker so callers can `(comment ...keep-me)` to retain the require that registers the settings in this ns."
  nil)

(defsetting database-enable-workspaces
  (deferred-tru "Whether to enable Workspaces for a specific Database.")
  :default        false
  :type           :boolean
  :feature        :workspaces
  :driver-feature :workspace
  :visibility     :public
  :export?        false
  :database-local :only)

(defn- env-workspaces-enabled []
  (boolean (setting/string->boolean (setting/env-var-value :workspaces-enabled))))

(defsetting workspaces-enabled
  (deferred-tru "Whether this instance is a workspace. Set only by the `MB_WORKSPACES_ENABLED` env var, which can''t change after the application database is set up: the settings API and `config.yml` can''t change it. A transform on a database that has a `database-workspace-schema` writes to that schema instead of to its production table, and later reads of the production table read the workspace copy. A transform on a database that has no `database-workspace-schema` is refused. Not the per-database switch that a parent uses to offer workspaces (`database-enable-workspaces`).")
  :type       :boolean
  :default    false
  :visibility :admin
  :export?    false
  :setter     :none
  ;; the env var alone; [[lock-workspaces-enabled!]] keeps the stored value equal to it
  :getter     env-workspaces-enabled)

(defn- stored-workspaces-enabled []
  (setting/string->boolean (setting/db-stored-value :workspaces-enabled)))

(defn lock-workspaces-enabled!
  "Startup step. Store the value of `MB_WORKSPACES_ENABLED` (unset is false) as `workspaces-enabled` in an application
  database that has none, and throw when the stored value differs from it: the mode of an instance can't change after
  its application database is set up. When another node stores the value at the same time, this node's write fails
  and the value that node stored is compared."
  []
  (let [env (env-workspaces-enabled)]
    (when (nil? (stored-workspaces-enabled))
      (try
        (setting/set! :workspaces-enabled env :bypass-read-only? true)
        (catch Exception e
          (setting/restore-cache!)
          (when (nil? (stored-workspaces-enabled))
            (throw e)))))
    (let [stored (stored-workspaces-enabled)]
      (when (not= stored env)
        (throw (ex-info (tru "This application database was set up with MB_WORKSPACES_ENABLED={0}, but Metabase was started with MB_WORKSPACES_ENABLED={1}. The mode of an instance can''t change after its application database is set up: start Metabase with MB_WORKSPACES_ENABLED={2}, or on a new application database."
                             (str stored) (str env) (str stored))
                        {:stored stored, :env env}))))
    nil))

(defsetting database-workspace-schema
  (deferred-tru "The schema this database''s transforms write to when `workspaces-enabled` is on. On engines without schemas (MySQL), a database name.")
  :type           :string
  :encryption     :no
  :visibility     :admin
  :export?        false
  :database-local :only)
