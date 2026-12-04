(ns metabase-enterprise.serialization.v2.load
  "Loading, the last step of an import: the entities an ingestion reads, loaded into the app DB in one transaction by
  [[metabase.serialization.core/load-all]], and its settings."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.serialization.settings :as serialization.settings]
   [metabase-enterprise.serialization.v2.ingest :as serdes.ingest]
   [metabase.search.core :as search]
   [metabase.serialization.core :as serialization]
   [metabase.settings.core :as setting]
   [metabase.util :as u]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

(defn- load-settings!
  "Sets the exported `settings` the way any other write of a setting does, returning with `continue-on-error` the
  errors of those it could not set, which it skips, and never setting `workspaces-enabled`."
  [settings continue-on-error]
  (into []
        (keep (fn [{:keys [key value]}]
                (try
                  (if (= (u/->kebab-case-en (keyword key)) :workspaces-enabled)
                    (log/warnf "Skipping Setting %s: an import does not set it" key)
                    (setting/set-string! (keyword key) (some-> value str)))
                  nil
                  (catch Exception e
                    (if continue-on-error
                      (ex-info (format "Failed to load Setting %s" key) {:key key} e)
                      (throw e))))))
        settings))

(defn- check-ingest-errors!
  "Throws when reading the files of the ingestion failed for any of `ingest-errors`."
  [ingest-errors]
  (when (seq ingest-errors)
    (let [file-names (mapv #(or (:file (ex-data %)) (ex-message %)) ingest-errors)]
      (throw (ex-info (format "Failed to read %d file(s) during ingestion: %s"
                              (count ingest-errors)
                              (str/join ", " file-names))
                      {:ingest-errors ingest-errors
                       :files         file-names}
                      (first ingest-errors))))))

(defn- load-entities!
  "Loads the entities with the keys `ks` of `ingestion` by [[serialization/load-all]], returning the errors it returns
  with `continue-on-error`; these, and the error it throws, name the file of their entity."
  [ingestion ks continue-on-error]
  (let [in-file #(serialization/load-error-in-file % (partial serdes.ingest/ingest-file-path ingestion))]
    (try
      (mapv in-file (serialization/load-all ks
                                            #(serdes.ingest/ingest-many ingestion %)
                                            :continue-on-error      continue-on-error
                                            :skip-schema-validation (serialization.settings/serialization-skip-schema-validation)))
      (catch Exception e
        (throw (in-file e))))))

(defn load-metabase!
  "Loads the entities of `ingestion`, any Ingestable, into the app DB, returning `{:seen keys :errors errors}`: the
  `[model ref]` keys it read, and with `continue-on-error` the errors of the files it could not read and the
  entities it could not load, which it leaves out."
  [ingestion & {:keys [continue-on-error reindex?]
                :or   {continue-on-error false
                       reindex?          true}}]
  (let [ks                     (vec (serdes.ingest/ingest-list ingestion))
        ingest-errors          (serdes.ingest/ingest-errors ingestion)
        _                      (when-not continue-on-error (check-ingest-errors! ingest-errors))
        {settings true
         entities false}       (group-by #(= :model/Setting (first %)) ks)
        _                      (log/infof "Starting deserialization, total %s documents" (count ks))
        errors                 (try
                                 (into (load-entities! ingestion entities continue-on-error)
                                       (load-settings! (into [] (keep second) (serdes.ingest/ingested ingestion settings))
                                                       continue-on-error))
                                 (catch Exception e
                                   (when (some #(= :serialization/query-schema-error (:type (ex-data %)))
                                               (take-while some? (iterate ex-cause e)))
                                     (log/warn (str "Pass continue_on_error to skip the entities whose query this Metabase's query "
                                                    "schema rejects, or set MB_SERIALIZATION_SKIP_SCHEMA_VALIDATION=true to skip "
                                                    "this check for the whole import.")))
                                   (throw e)))]
    (doseq [e errors]
      (log/warn (u/strip-error e "Skipping deserialization error")))
    (when reindex?
      (search/reindex!))
    {:seen   ks
     :errors (into (vec ingest-errors) errors)}))
