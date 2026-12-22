(ns metabase.warehouses.util
  (:require
   [metabase.api.common :as api]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.models.interface :as mi]
   [metabase.secrets.core :as secret]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouses.db :as warehouses.db]
   [metabase.warehouses.schema :as warehouses.schema]))

(mu/defn get-database
  "Retrieve database respecting `include-editable-data-model?`, `exclude-uneditable-details?` and `include-mirror-databases?`"
  ([id :- ms/PositiveInt] (get-database id {}))
  ([id :- ms/PositiveInt
    {:keys [include-editable-data-model?
            exclude-uneditable-details?
            include-destination-databases?]}
    :- [:map {:closed true}
        [:include-editable-data-model? {:optional true :default false} ms/MaybeBooleanValue]
        [:exclude-uneditable-details? {:optional true :default false} ms/MaybeBooleanValue]
        [:include-destination-databases? {:optional true :default false} ms/MaybeBooleanValue]]]
   (let [filter-by-data-access? (not (or include-editable-data-model? exclude-uneditable-details?))
         database               (api/check-404 (if include-destination-databases?
                                                 (warehouses.db/database id)
                                                 (warehouses.db/non-destination-database id)))
         router-db-id           (:router_database_id database)]
     (cond-> database
       filter-by-data-access? api/read-check
       (or exclude-uneditable-details?
           router-db-id)      api/write-check))))

(defn test-database-connection
  "Try out the connection details for a database and useful error message if connection fails, returns `nil` if
   connection succeeds."
  [engine {:keys [host port] :as details}, & {:keys [log-exception]
                                              :or   {log-exception true}}]
  {:pre [(some? engine)]}
  (let [engine  (keyword engine)
        details (assoc details :engine engine)]
    (try
      (cond
        (driver.u/can-connect-with-details? engine details :throw-exceptions)
        nil

        (and host port (u/host-port-up? host port))
        {:message (tru "Connection to ''{0}:{1}'' successful, but could not connect to DB."
                       host port)}

        (and host (u/host-up? host))
        {:message (tru "Connection to host ''{0}'' successful, but port {1} is invalid."
                       host port)
         :errors  {:port (deferred-tru "check your port settings")}}

        host
        {:message (tru "Host ''{0}'' is not reachable" host)
         :errors  {:host (deferred-tru "check your host settings")}}

        :else
        {:message (tru "Unable to connect to database.")})
      (catch Throwable e
        (when (and log-exception (not (some->> e ex-cause ex-data ::driver/can-connect-message?)))
          (log/errorf "Cannot connect to Database: %s" (ex-message e)))
        (if (-> e ex-data :message)
          (ex-data e)
          {:message (ex-message e)})))))

;; TODO - Just make `:ssl` a `feature`
(defn- supports-ssl?
  "Does the given `engine` have an `:ssl` setting?"
  [driver]
  {:pre [(driver/available? driver)]}
  (let [driver-props (driver.u/collect-all-props-by-name (driver/connection-properties driver))]
    (contains? driver-props "ssl")))

(mu/defn test-connection-details :- :map
  "Try a making a connection to database `engine` with `details`.

  If the `details` has SSL explicitly enabled, go with that and do not accept plaintext connections. If it is disabled,
  try twice: once with SSL, and a second time without if the first fails. If either attempt is successful, returns
  the details used to successfully connect. Otherwise returns a map with the connection error message. (This map will
  also contain the key `:valid` = `false`, which you can use to distinguish an error from valid details.)"
  [engine  :- [:or keyword? string?]
   details :- ::warehouses.schema/database.connection-details]
  (let [;; Try SSL first if SSL is supported and not already enabled
        ;; If not successful or not applicable, details-with-ssl will be nil
        details-with-ssl (assoc details :ssl true)
        details-with-ssl (when (and (supports-ssl? (keyword engine))
                                    (not (true? (:ssl details)))
                                    (nil? (test-database-connection engine details-with-ssl :log-exception false)))
                           details-with-ssl)]
    (or
     ;; Opportunistic SSL
     details-with-ssl
     ;; Try with original parameters
     (some-> (test-database-connection engine details)
             (assoc :valid false))
     details)))

(defn- password-secret-names
  "The names of the secret connection properties of `driver` that hold a password, not a file, key or certificate."
  [driver]
  (keep (fn [[prop-name {:keys [secret-kind]}]]
          (when (= "password" (some-> secret-kind name))
            prop-name))
        (secret/secret-conn-props-by-name driver)))

(def ^:private details-decoders
  "The decrypting `:out` of [[mi/transform-encrypted-json]] for each column of a Database that holds a set of
  connection details, as the Database model has it. The model namespace cannot be required here: it loads this
  module's API."
  (into {}
        (map (fn [details-key]
               [details-key (:out (mi/transform-encrypted-json (str "metabase_database." (name details-key))))]))
        [:details :write_data_details :admin_details]))

(defn- details-sensitive-values
  "The sensitive values of the set of details `details-key` of the Database row `db`: the values of the
  `sensitive-fields` of the driver and the value of each of its `password-secret-names` that the details hold
  themselves, not by the id of a Secret. A number shows as text. A secret that cannot be read is left out."
  [{:keys [id engine] :as db} details-key {:keys [sensitive-fields password-secret-names]}]
  (let [driver  (keyword engine)
        details (some-> (get db details-key) ((details-decoders details-key)))]
    (when (map? details)
      (keep #(cond (string? %) % (number? %) (str %))
            (concat (vals (select-keys details sensitive-fields))
                    (for [secret-name password-secret-names]
                      (try
                        ;; without the id, the secret is read from the details, with no query
                        (secret/value-as-string driver (dissoc details (keyword (str secret-name "-id"))) secret-name)
                        (catch Throwable e
                          (log/debugf e "Cannot read the secret %s of Database %d" secret-name id)
                          nil))))))))

(mu/defn sensitive-detail-values :- [:vector :string]
  "The values of the sensitive connection details of every Database, in each set of details (`details`,
  `write_data_details` and `admin_details`), as [[details-sensitive-values]] gives them, and the value of each
  password Secret, which a Database refers to by its id. It reads them in two queries, whatever the number of
  Databases, and reads the connection properties of each driver once. A set of details or a Secret that cannot be
  read, for example because it does not decrypt, is left out, so one bad row does not stop the read of the others.
  Metabase cannot use such a value either, so no output can quote it. It does not check the current user. It reads
  the rows without the Database model, so no driver changes a Database when this reads it."
  []
  (let [driver-fields (memoize (fn [engine]
                                 (let [driver (keyword engine)]
                                   {:sensitive-fields      (driver.u/sensitive-fields driver)
                                    :password-secret-names (password-secret-names driver)})))]
    (into (secret/password-values)
          (mapcat (fn [{:keys [id engine] :as db}]
                    (mapcat (fn [details-key]
                              (try
                                (doall (details-sensitive-values db details-key (driver-fields engine)))
                                (catch Throwable e
                                  ;; debug: the doctor reads each row on each tool call, and a warning would show
                                  ;; again in each `read_logs` output
                                  (log/debugf e "Cannot read the %s of Database %d" (name details-key) id)
                                  nil)))
                            (keys details-decoders))))
          (warehouses.db/databases-with-details))))
