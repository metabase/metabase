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
  errors of those it could not set, which it skips.
  It never sets `workspaces-enabled`, and skips a setting this version retired, which an export from an older one
  can still hold.
  It logs a warning for each setting it skips."
  [settings continue-on-error]
  (into []
        (keep (fn [{:keys [key value]}]
                (try
                  (let [setting-name (u/->kebab-case-en (keyword key))]
                    (cond
                      (= setting-name :workspaces-enabled)
                      (log/warnf "Skipping Setting %s: an import does not set it" key)

                      ;; An admin who turned this on was still using the Agent API, so tell them what replaces it.
                      (and (= setting-name :deprecated-agent-api-enabled?) (= "true" (some-> value str)))
                      (log/warnf "Skipping Setting %s: this version removed the Agent API. Use the MCP server instead."
                                 key)

                      ;; The key as written too: normalizing drops the leading `-` of the retired `-site-url`, which
                      ;; would otherwise load into the live `site-url`.
                      (or (setting/retired? key) (setting/retired? setting-name))
                      (log/warnf "Skipping Setting %s: this version of Metabase removed it" key)

                      :else
                      (setting/set-string! (keyword key) (some-> value str))))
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
                                 (into (serialization/load-all entities
                                                               #(serdes.ingest/ingest-many ingestion %)
                                                               :continue-on-error      continue-on-error
                                                               :skip-schema-validation (serialization.settings/serialization-skip-schema-validation))
                                       (load-settings! (into [] (keep second) (serdes.ingest/ingested ingestion settings))
                                                       continue-on-error))
                                 (catch Exception e
                                   (when (some serialization/schema-error?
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
