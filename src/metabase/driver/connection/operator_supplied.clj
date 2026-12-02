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

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *operator-supplied-details*
  "When bound to true, the connection details being validated come from an operator supplied source -- the config file,
  including values its `{{env ...}}` templates read from environment variables -- so
  [[metabase.driver/disallowed-connection-parameters]] do not apply to them. Needed only while those details are first
  loaded: a new Database has no id yet, and its details are validated deep inside each driver's `can-connect?` and the
  Database model's hooks. A connection to a saved Database asks [[operator-supplied-database-details?]] instead."
  false)

(defn operator-supplied-details?
  "Whether the connection details being validated right now come from an operator supplied source (see
  [[with-operator-supplied-details]])."
  []
  *operator-supplied-details*)

(defn do-with-operator-supplied-details
  "Impl for [[with-operator-supplied-details]]."
  [thunk]
  (binding [*operator-supplied-details* true]
    (thunk)))

(defmacro with-operator-supplied-details
  "Run `body` treating every set of connection details it validates as supplied by whoever runs the Metabase process
  (the config file or an environment variable it reads), so [[metabase.driver/disallowed-connection-parameters]] are not
  enforced on them."
  [& body]
  `(do-with-operator-supplied-details (^:once fn* [] ~@body)))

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
