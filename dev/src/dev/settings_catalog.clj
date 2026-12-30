(ns dev.settings-catalog
  "A machine-readable catalog of every setting, and the changes between two catalogs that can break an instance or
  expose a value.

    clojure -X:dev:ee:ee-dev dev.settings-catalog/write! :file '\"/tmp/new.edn\"'
    clojure -X:dev:ee:ee-dev dev.settings-catalog/compare! :old '\"/tmp/old.edn\"' :new '\"/tmp/new.edn\"'

  Leave out `:ee` and `:ee-dev` for the OSS catalog. To catalog an older version, load this file in a checkout of it."
  (:require
   [clojure.edn :as edn]
   [clojure.pprint :as pprint]
   [clojure.string :as str]
   [metabase.settings.core :as setting]))

(set! *warn-on-reflection* true)

(defn- default-text
  "The default as text, since it can be a value that EDN can't read back, or nil when there is none."
  [{:keys [default]}]
  (when (some? default)
    (pr-str default)))

(defn- entry [{:keys [deprecated-name feature setter can-read-from-env?] :as setting}]
  (merge (select-keys setting [:type :visibility :encryption :export? :sensitive? :user-local :database-local])
         {:env-var         (when can-read-from-env? (setting/env-var-name setting))
          :default         (default-text setting)
          :deprecated-name (some-> deprecated-name keyword)
          :feature         feature
          :read-only?      (= :none setter)}))

(defn catalog
  "The catalog of `settings`, a collection of setting definitions: a sorted map of name to a map of plain data."
  [settings]
  (into (sorted-map) (map (juxt :name entry)) settings))

(def ^:private readers
  "How many people each visibility lets read a setting, from the fewest."
  {:internal                0
   :admin                   1
   :settings-manager        2
   :authenticated           3
   :admin-write-authed-read 3
   :public                  4
   :admin-write-public-read 4})

(defn- entry-changes [old new]
  (let [changed? #(not= (% old) (% new))
        gained?  #(and (not (% old)) (% new))
        lost?    #(and (% old) (not (% new)))]
    (cond-> []
      (changed? :type)            (conj :type)
      (changed? :default)         (conj :default)
      (lost? :env-var)            (conj :env-var-removed)
      (and (:deprecated-name old)
           (changed? :deprecated-name))
      (conj :deprecated-name-removed)
      (gained? :read-only?)       (conj :now-read-only)
      (and (:feature new)
           (changed? :feature))   (conj :needs-feature)
      (or (changed? :user-local)
          (changed? :database-local))
      (conj :scope)
      (> (long (readers (:visibility new) 0)) (long (readers (:visibility old) 0)))
      (conj :more-readers)
      (and (= :when-encryption-key-set (:encryption old))
           (= :no (:encryption new)))
      (conj :no-longer-encrypted)
      (lost? :sensitive?)         (conj :no-longer-sensitive)
      (gained? :export?)          (conj :now-exported)
      (lost? :export?)            (conj :no-longer-exported))))

(defn breaking-changes
  "The changes from the catalog `old` to the catalog `new` that need a decision, as maps of the `:setting`, the
  `:changes` and the entries `:old` and `:new`, sorted by name.
  A setting that `new` has under another name with the old one as its `:deprecated-name` is compared with that one, and
  `:renamed-to` says so. Settings that only `new` has are left out."
  [old new]
  (let [renamed (into {} (keep (fn [[setting-name {:keys [deprecated-name]}]]
                                 (when deprecated-name [deprecated-name setting-name])))
                      new)]
    (vec (for [[setting-name old-entry] (sort-by key old)
               :let [renamed-to (when-not (contains? new setting-name) (renamed setting-name))
                     new-entry  (get new (or renamed-to setting-name))
                     changes    (if new-entry
                                  (entry-changes old-entry new-entry)
                                  [:removed])]
               :when (seq changes)]
           (cond-> {:setting setting-name, :changes changes, :old old-entry, :new new-entry}
             renamed-to (assoc :renamed-to renamed-to))))))

(def ^:private init-namespaces
  "The namespaces that load every namespace that defines a setting. The second is only there in EE."
  '[metabase.core.init
    metabase-enterprise.core.init])

(defn- registered-catalog []
  (doseq [init-namespace init-namespaces]
    (try
      (require init-namespace)
      (catch java.io.FileNotFoundException e
        (when-not (= 'metabase-enterprise.core.init init-namespace)
          (throw e)))))
  (catalog (vals @setting/registered-settings)))

(defn write!
  "Write the catalog of this checkout to `file`."
  [{:keys [file]}]
  (spit file (with-out-str (pprint/pprint (registered-catalog)))))

(def ^:private change->attribute
  {:type                    :type
   :default                 :default
   :env-var-removed         :env-var
   :deprecated-name-removed :deprecated-name
   :needs-feature           :feature
   :more-readers            :visibility})

(defn- change-text [{:keys [old new]} change]
  (if-let [attribute (change->attribute change)]
    (format "%s (%s -> %s)" (name change) (attribute old) (attribute new))
    (name change)))

(defn compare!
  "Print the [[breaking-changes]] between the catalogs in the files `old` and `new`, one setting to a line."
  [{:keys [old new]}]
  (let [found (breaking-changes (edn/read-string (slurp old)) (edn/read-string (slurp new)))]
    (doseq [{:keys [setting changes renamed-to] :as change} found]
      (println (str (name setting)
                    (when renamed-to (str " -> " (name renamed-to)))
                    ": " (str/join ", " (map #(change-text change %) changes)))))
    (println (count found) "settings to check")))
