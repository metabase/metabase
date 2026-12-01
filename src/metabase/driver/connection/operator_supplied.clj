(ns metabase.driver.connection.operator-supplied
  "When connection details are supplied by a Metabase operator there is no reason to run certain checks on them.
  An operator can already bypass any app-level checks.

  This namespace is meant to allow the places in the app that load connection details from operator supplied sources
  (like configuration files and environment variables) to mark those details such that we skip disallowed parameter
  checks and similar safeguards that will apply only to admin users.

  Community drivers should not rely on this namespace directly."
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.core.hash :as buddy-hash]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.util :as lib.schema.util]
   [metabase.util.json :as json]))

(defonce ^{:private true
           :doc "Database id -> [[details-hash]] of the details this process last wrote to it from an operator supplied source."}
  operator-supplied-details-hashes
  (atom {}))

(defn- details-hash
  "Canonicalized hash of connection details."
  ^String [details]
  (-> (into {} (remove (comp qualified-keyword? key)) details)
      (lib.schema.util/sorted-maps lib.schema.common/unfussy-sorted-map)
      json/encode
      buddy-hash/sha256
      codecs/bytes->hex))

(defn mark-operator-supplied-database!
  "Mark that the given database id was configured from an operator supplied source"
  [database-id details]
  (swap! operator-supplied-details-hashes assoc database-id (details-hash details)))

(defn unmark-operator-supplied-databases!
  "Undo [[mark-operator-supplied-database!]] for `database-ids`."
  [database-ids]
  (swap! operator-supplied-details-hashes #(apply dissoc % database-ids)))

(defn operator-supplied-database-details?
  "Whether `details` are exactly the details an operator supplied source last wrote to `database` (see
  [[mark-operator-supplied-database!]]), so [[metabase.driver/disallowed-connection-parameters]] need not be checked on
  them. Anything else -- the same Database edited since, another Database, a workspace swap or a write/admin overlay --
  is not."
  [database details]
  (boolean
   (when-let [expected (get @operator-supplied-details-hashes (:id database))]
     (= expected (details-hash details)))))
