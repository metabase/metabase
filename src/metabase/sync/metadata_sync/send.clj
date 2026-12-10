(ns metabase.sync.metadata-sync.send
  "The sender's side of `POST /api/warehouse/metadata/changes`: finds the Database a request names and answers with
  the next part of what differs between it and the receiver's blocks (see [[metabase.sync.metadata-sync.changes]]).

  Request and response bodies hold warehouse metadata, so nothing here logs them."
  (:require
   [metabase.sync.db :as sync.db]
   [metabase.sync.metadata-sync.changes :as changes]
   [metabase.sync.metadata-sync.wire :as wire]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(defn- served-database
  "The Database named `database-name` with the engine `engine`, ready to send. Throws an API error with its own code
  when there is no such Database, when there are several, or when its first sync is not complete. The name is
  compared again here: the app DB's collation can ignore case and trailing spaces."
  [database-name engine]
  (let [[database & others] (filter #(and (= database-name (:name %))
                                          (= engine (u/qualified-name (:engine %))))
                                    (sync.db/databases-named database-name))]
    (cond
      (nil? database)
      (throw (ex-info (tru "This Metabase has no {0} Database named {1}." engine (pr-str database-name))
                      {:status-code 404 :error-code wire/database-not-found}))

      (seq others)
      (throw (ex-info (tru "This Metabase has {0} {1} Databases named {2}."
                           (inc (count others)) engine (pr-str database-name))
                      {:status-code 409 :error-code wire/database-ambiguous}))

      (not= "complete" (:initial_sync_status database))
      (throw (ex-info (tru "The first sync of the Database named {0} is not complete." (pr-str database-name))
                      {:status-code 422 :error-code wire/database-not-ready}))

      :else
      database)))

(defn- check-format-versions
  "Throw an API error when `format-versions`, the versions the receiver reads, does not hold the one this sender
  writes."
  [format-versions]
  (when-not (some #{wire/format-version} format-versions)
    (throw (ex-info (tru "The receiver reads format versions {0}, and this Metabase writes version {1}."
                         (pr-str (vec format-versions)) (str wire/format-version))
                    {:status-code 400 :error-code wire/format-version-not-read}))))

(defn- database-batch
  "The database batch of `database`, with its hash, or none when the receiver's hash `known-hash` is the same."
  [database known-hash]
  (let [values     (wire/database-values database)
        value-hash (wire/database-hash values)]
    (when (not= known-hash value-hash)
      [(merge {:type "database" :hash value-hash} values)])))

(mu/defn changes-response! :- ::wire/response
  "The answer to `request`: what differs between the Database it names and the receiver's blocks in `known`, up to a
  soft limit, and whether there is more. The database values come first, when their hash differs from the
  receiver's. Every answer names the request's Database and engine, and repeats its `receiver_database_id`
  and `receiver_instance_id`."
  [{database-name :database receiver-id :receiver_database_id instance-id :receiver_instance_id
    format-versions :format_versions schema-filter :schema_filters :keys [engine known]} :- ::wire/request]
  (check-format-versions format-versions)
  (when-not (and receiver-id instance-id)
    (throw (ex-info
            (tru "This request does not name its receiver: format version {0} needs {1} and {2}."
                 (str wire/format-version) "`receiver_database_id`" "`receiver_instance_id`")
            {:status-code 400})))
  (let [{database-id :id :as database} (served-database database-name engine)
        {:keys [batches more]}         (changes/changes! database-id
                                                         {:schema-filter schema-filter
                                                          :known         (select-keys known [:tables :links :stats])})]
    {:format_version       wire/format-version
     :database             database-name
     :engine               engine
     :receiver_database_id receiver-id
     :receiver_instance_id instance-id
     :batches              (into (vec (database-batch database (:database known))) batches)
     :more                 more}))
