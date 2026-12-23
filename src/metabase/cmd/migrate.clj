(ns metabase.cmd.migrate
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.plugins.core :as plugins]))

(defn migrate!
  "Migrate the Metabase application DB."
  [direction]
  ;; Migrations ask whether this is MariaDB while Liquibase holds a connection. Asking first spares them a second
  ;; checkout.
  (mdb/mariadb?)
  ;; What runs before a rollback can need the driver of a warehouse, and drivers register with the plugins.
  (when (#{:down :down-force} (keyword direction))
    (plugins/load-plugins!))
  (mdb/migrate! (mdb/data-source) (keyword direction)))
