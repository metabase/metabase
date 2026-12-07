(ns metabase.driver.connection.operator-supplied
  "When connection details are supplied by a Metabase operator there is no reason to run certain checks on them.
  An operator can already bypass any app-level checks.

  This namespace is meant to allow the places in the app that load connection details from operator supplied sources
  (like configuration files and environment variables) to mark those details such that we skip disallowed parameter
  checks and similar safeguards that will apply only to admin users.

  Details are recognized by their content, not by who is asking: sync, health checks and connection pools all read a
  saved Database's details long after the config file was loaded, and they still count as the operator's for as long
  as they are exactly what the operator wrote.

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
  loaded, before they are saved and marked (see [[mark-operator-supplied-database!]])."
  false)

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

(defn- unqualified
  "`details` without the namespaced keys Metabase adds itself, such as the pool type
  [[metabase.driver.connection/effective-details]] tags them with."
  [details]
  (into {} (remove (comp qualified-keyword? key)) details))

(defn- details-hash
  "Canonicalized hash of connection details."
  ^String [details]
  (-> (unqualified details)
      (lib.schema.util/sorted-maps lib.schema.common/unfussy-sorted-map)
      json/encode
      buddy-hash/sha256
      codecs/bytes->hex))

(defn mark-operator-supplied-database!
  "Mark `details` as what an operator supplied source just wrote to the Database with `database-id`, replacing whatever
  it wrote there before."
  [database-id details]
  (swap! operator-supplied-details-hashes assoc database-id (details-hash details)))

(defn unmark-operator-supplied-databases!
  "Undo [[mark-operator-supplied-database!]] for `database-ids`."
  [database-ids]
  (swap! operator-supplied-details-hashes #(apply dissoc % database-ids)))

(defn operator-supplied-details?
  "Whether `details` come from an operator supplied source, so [[metabase.driver/disallowed-connection-parameters]]
  need not be checked on them: either they are being loaded from one right now (see
  [[with-operator-supplied-details]]), or they are exactly the details one wrote to a Database (see
  [[mark-operator-supplied-database!]]). Any change at all -- an admin's edit, a write/admin overlay, a workspace swap --
  makes them someone else's."
  [details]
  (or *operator-supplied-details*
      (let [hashes @operator-supplied-details-hashes]
        (and (seq hashes)
             (map? details)
             (contains? (set (vals hashes)) (details-hash details))))))

(defn user-supplied-details
  "The part of `details` that did not come from an operator supplied source, given they were resolved from the saved
  `base` details by merging something over them (a write/admin overlay, a workspace swap, an SSH tunnel or auth
  provider). When `base` is operator supplied, that is the entries of `details` that differ from it, which are all
  that still need checking; otherwise it is all of `details`."
  [base details]
  (if (operator-supplied-details? base)
    (into {}
          (remove (fn [[k v]] (= v (get base k ::missing))))
          (unqualified details))
    details))
