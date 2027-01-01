(ns metabase.secrets.models.secret
  (:require
   [buddy.core.codecs :as codecs]
   [clojure.core.memoize :as memoize]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.models.interface :as mi]
   [metabase.premium-features.core :as premium-features]
   [metabase.secrets.db :as secrets.db]
   [metabase.secrets.schema :as secrets.schema]
   [metabase.system.core :as system]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

;;; ----------------------------------------------- Entity & Lifecycle -----------------------------------------------

(methodical/defmethod t2/table-name :model/Secret [_model] :secret)

(doto :model/Secret
  (derive :metabase/model)
  (derive :hook/timestamped?)
  (derive ::mi/read-policy.superuser)
  (derive ::mi/write-policy.superuser))

(def ^:private value-transform
  (mi/transform-secret-value "secret.value"))

(t2/deftransforms :model/Secret
  {:value  value-transform
   :kind   mi/transform-keyword
   :source mi/transform-keyword})

(methodical/defmethod mi/to-json :model/Secret
  "Never include the secret value in JSON."
  [secret json-generator]
  (next-method
   (dissoc secret :value)
   json-generator))

(defn latest-for-id
  "Returns the latest Secret instance for the given `id` (meaning the one with the highest `version`)."
  {:added "0.42.0"}
  [id]
  (secrets.db/latest-secret id))

;;; ---------------------------------------------- Hydration / Util Fns ----------------------------------------------

(defn- ->possible-secret-property-names
  "Return a map of secret subproperties for the property `connection-property-name`."
  [connection-property-name]
  ;; created-at :creator-id :source :kind are legacy keys
  (let [sub-prop-types [:path :value :options :created-at :creator-id :source :kind]
        sub-prop #(keyword (str connection-property-name "-" (name %)))]
    (zipmap sub-prop-types (map sub-prop sub-prop-types))))

(defn- ->id-kw [conn-prop-nm]
  (keyword (str conn-prop-nm "-id")))

(def uploaded-base-64-prefix-pattern
  "Regex for parsing base64 encoded file uploads."
  #"^data:application/([^;]*);base64,")

(def ^:const protected-password
  "The string to replace passwords with when serializing Databases."
  "**MetabasePass**")

(defn secret-conn-props-by-name
  "For the driver return a map of all `:type` `:secret` properties, keyed by property name.
  Handles both top-level and grouped (nested) connection properties."
  [driver]
  (let [conn-props-fn (get-method driver/connection-properties driver)]
    (when (fn? conn-props-fn)
      (->> (conn-props-fn driver)
           driver.u/collect-all-props-by-name
           (filter (fn [[_name prop]] (= :secret (keyword (:type prop)))))
           (into {})
           not-empty))))

(defn- reduce-over-details-secret-values
  "Reduces over the given `db-details` (a Database details map), for any secret type connection properties under the
  given `driver`, using the given `reduce-fn`, and returns the accumulated result.

  `reduce-fn` is the reduction fn (i.e. the first arg to [[clojure.core/reduce-kv]]), and is therefore expected to have
  a 3-arity.  Its first param is the accumulated `db-details`, its 2nd param (a String) is the connection property
  name, and the 3rd param (a map) is the connection property map itself (containing the `:name`, `:type`, etc.).  This
  function will only be invoked with connection properties that are of the secret type.

  In essence, this is a utility function to provide a generic mechanism for transforming db-details containing secret
  values."
  {:added "0.42.0"}
  [driver db-details reduce-fn]
  (if (map? db-details)
    (reduce-kv reduce-fn db-details (secret-conn-props-by-name driver))
    db-details))

(defn- bytes-without-uri-encoding
  [value conn-prop]
  (let [is-bytes? (bytes? value)
        is-string? (string? value)
        treatment (get conn-prop :treatment "base64")
        str-value (cond
                    is-bytes? (u/bytes-to-string value)
                    is-string? value)]
    (cond
      (and str-value
           (= "base64" treatment)
           (re-find uploaded-base-64-prefix-pattern str-value))
      (-> str-value
          (str/replace-first uploaded-base-64-prefix-pattern "")
          u/decode-base64-to-bytes)

      is-string?
      (u/string-to-bytes value)

      :else
      value)))

(defn- secret-map-from-details
  "Returns a canonical secret-map containing `:source` and `:value` based solely on `:details`
   When `:details` comes from the client, it may contain updated values for a secret.
   If these properties are not present, return nil.

   This is the case:
   - before database insert and update
   - during connection testing.

   The `-value` property may be base64 encoded and should be decoded.
   `:value` is type `bytes` or nil

   The `-options` property may, or may not be present. If not `-value` should be used."
  [details conn-prop]
  (let [kws (->possible-secret-property-names (:name conn-prop))
        value (when-let [^String value (get details (:value kws))]
                (bytes-without-uri-encoding value conn-prop))
        has-value? (contains? details (:value kws))
        has-path? (contains? details (:path kws))
        options (get details (:options kws))
        path (get details (:path kws))
        path-map (when has-path?
                   {:source :file-path :value path})
        value-map (when has-value?
                    {:source :uploaded :value value})
        secret-map (case (keyword options)
                     :local
                     path-map

                     :uploaded
                     value-map

                     ;; fallback
                     (cond
                       has-value? value-map
                       has-path? path-map))]
    (when (and path (premium-features/is-hosted?))
      (throw (ex-info
              (tru "{0} (a local file path) cannot be used in Metabase hosted environment" (:path kws))
              {:invalid-db-details-entry (select-keys details [(:path kws)])})))
    (when (and secret-map
               ;; If the client sent us back protected-password then it should be ignored and value loaded from Secret.
               (not= (seq (:value secret-map))
                     (seq (codecs/to-bytes protected-password))))
      (update secret-map :value #(some-> % codecs/to-bytes)))))

(defn- supplied-password? [value]
  (and (string? value) (not (str/blank? value)) (not= protected-password value)))

(mu/defn- uploaded-password? :- :boolean
  [incoming :- [:maybe :map]
   prop     :- :map]
  ;; Use the driver's upload decoder, but never resolve an id or read a file to prove re-entry.
  (and (string? (get incoming (:value (->possible-secret-property-names (:name prop)))))
       (let [{:keys [source value]} (secret-map-from-details incoming prop)]
         (and (= :uploaded source) (supplied-password? (some-> value u/bytes-to-string))))))

(def ^:private login-keys
  "The connection properties of the keys and certificates that a driver uses to log in to a warehouse."
  #{"private-key" "ad-client-certificate" "ad-client-key"})

(mu/defn missing-password? :- :boolean
  "Whether any password or login key saved in `stored` lacks a replacement in the unmerged `incoming` details."
  [driver   :- :keyword
   stored   :- [:maybe :map]
   incoming :- [:maybe :map]]
  (let [props  (when-let [properties (get-method driver/connection-properties driver)]
                 (driver.u/collect-all-props-by-name (properties driver)))
        fields (into #{:password :pass :tunnel-pass :tunnel-private-key-passphrase :service-account-json}
                     (keep (fn [[k prop]] (when (= :password (keyword (:type prop))) (keyword k))))
                     props)]
    (boolean
     (or (some (fn [k]
                 (let [old (get stored k)]
                   (and (some? old) (not= "" old) (not (supplied-password? (get incoming k))))))
               fields)
         (some (fn [[k prop]]
                 (and (or (= :password (keyword (:secret-kind prop))) (login-keys k))
                      (some? (get stored (->id-kw k)))
                      (not (uploaded-password? incoming prop))))
               props)))))

(defn- resolve-secret-map
  "Returns a canonical map containing `:value` and `:source` for the given `secret-property`.
   May also include `:id` if the value is coming from a persisted Secret.

   If `:details` contains expanded secrets from the client (i.e. during connection testing) it will be preferred.
   If a `-id` property exists, that will be used to lookup the Secret.
   Otherwise return nil."
  [driver details secret-property]
  (let [conn-prop (get (secret-conn-props-by-name driver) secret-property)
        detail-map (secret-map-from-details details conn-prop)
        secret-id (get details (->id-kw secret-property))
        result (cond
                 detail-map detail-map
                 secret-id (latest-for-id secret-id))
        result-source (:source result)]
    (when (:value result)
      (cond-> result
        ;; Fix legacy double encoding stored in secret
        secret-id (update :value bytes-without-uri-encoding conn-prop)
        ;; Normalizes legacy
        (not result-source) (assoc :source :uploaded)))))

(defn- unresolved-value-string
  "Reads the secret-value, which is probably bytes into a string.

   Private because getting the file-path is an implementation detail of Secret."
  [secret-value]
  (cond (string? secret-value)
        secret-value
        (bytes? secret-value)
        (u/bytes-to-string secret-value)))

(defn saved-secret?
  "Whether `details` hold the same path or uploaded value for `conn-prop` as the saved Secret `id`."
  [details conn-prop id]
  (let [sent  (secret-map-from-details details conn-prop)
        saved (latest-for-id id)]
    (boolean (and (:value sent)
                  (:value saved)
                  (= (:source sent) (keyword (or (:source saved) :uploaded)))
                  (= (seq (:value sent)) (seq (codecs/to-bytes (bytes-without-uri-encoding (:value saved) conn-prop))))))))

(defn- secret-value->string
  "The `secret-value` as a string, or for the source `:file-path` the content of the file that it names."
  [source secret-value]
  (let [s (unresolved-value-string secret-value)]
    (if (= :file-path (keyword source))
      (slurp (system/ensure-readable-path! s))
      s)))

;;; ---------------------------------------------- Fetching secrets ----------------------------------------------

(defn value-as-string
  "Retrieves a secret as a string.
   If the secret source is `:file-path` then read the file and return the contents.
   Otherwise return the secret value."
  [driver details secret-property]
  (when-let [{source :source secret-value :value} (resolve-secret-map driver details secret-property)]
    (secret-value->string source secret-value)))

(defn- value-as-file*
  [driver secret-property secret-id source secret-bytes ext]
  (let [secret-value (byte-array secret-bytes)]
    (if (= :file-path source)
      (let [secret-value (system/ensure-readable-path! (unresolved-value-string secret-value))
            ^File existing-file (File. ^String secret-value)]
        (if (.exists existing-file)
          existing-file
          (let [file-path (if secret-id protected-password secret-value)
                error-source (let [secret-props (secret-conn-props-by-name driver)]
                               (tru "File path for {0}" (-> (get secret-props secret-property)
                                                            :display-name)))]
            (throw (ex-info (tru "{0} points to non-existent file: {1}" error-source file-path)
                            {:file-path file-path
                             :secret secret-id})))))
      (let [^File tmp-file (doto (File/createTempFile "metabase-secret_" ext)
                             ;; make the file only readable by owner
                             (.setReadable false false)
                             (.setReadable true true)
                             (.deleteOnExit))]
        (log/tracef "Creating temp file for secret %s value at %s" (or secret-id "") (.getAbsolutePath tmp-file))
        (with-open [out (io/output-stream tmp-file)]
          (let [^bytes v (codecs/to-bytes secret-value)]
            (.write out v)))
        tmp-file))))

(def ^:private memoized-value-as-file
  (memoize/memo value-as-file*))

(defn value-as-file!
  "Returns the value of the given `secret` instance in the form of a file. If the given instance has a `:file-path` as
  its source, a `File` referring to that is returned. Otherwise, the `:value` is written to a temporary file, which is
  then returned.

  `ext?` is an optional argument that sets the file extension used for the temporary file, if one needs to be created."
  ^File [driver details secret-property & [ext]]
  (when-let [{source :source secret-value :value secret-id :id} (resolve-secret-map driver details secret-property)]
    (memoized-value-as-file driver secret-property secret-id source (vec (codecs/to-bytes secret-value)) ext)))

;;; ---------------------------------------------- Database Details ----------------------------------------------

(defn- hydrate-redacted-secret
  [db-details conn-prop-nm _conn-prop]
  (let [kws (->possible-secret-property-names conn-prop-nm)
        secret-id (get db-details (->id-kw conn-prop-nm))]
    ;; If db-details contains secret properties, we must be in a PUT and we want to return to client as is.
    ;; This is true because otherwise [[handle-incoming-client-secrets!]] and
    ;; [[clean-secret-properties-from-database]] would have removed them.
    (cond
      (not-empty (select-keys db-details (vals kws)))
      db-details

      ;; Otherwise we want to return options and path from the Secret but redacted value
      secret-id
      (let [{:keys [source] :as secret} (latest-for-id secret-id)]
        (cond-> db-details
          (= source :file-path)
          (->
           (assoc (:path kws) (unresolved-value-string (:value secret))
                  (:options kws) "local"))

          (not= source :file-path)
          (->
           (assoc (:value kws) protected-password
                  (:options kws) "uploaded"))))

      :else
      db-details)))

(defn to-json-hydrate-redacted-secrets
  "To satisfy clients we need to return the keys they send us in details.
   This is a transformation on `:model/Database` `to-json`

   Fetches the stored secret and fills in `-path` `-options` `-value` for each secret property.
   Operates on `:details`, `:write_data_details`, and `:admin_details`."
  [database]
  (let [driver  (if-let [engine (:engine database)]
                  (keyword engine)
                  (driver.u/database->driver (:id database)))
        hydrate (fn [details]
                  (reduce-over-details-secret-values driver details hydrate-redacted-secret))]
    ;; Very low-level operation here, so not using driver.conn/* utils:
    (-> database
        (m/update-existing :details hydrate)
        (m/update-existing :write_data_details hydrate)
        (m/update-existing :admin_details hydrate))))

(defn clean-secret-properties-from-details
  "Ensures that all possible secret property values are removed from `:details`.

   This can be used to cleanup `details` in connection properties which should always use
   secret getters above."
  [details driver]
  (reduce-over-details-secret-values
   driver
   details
   (fn [db-details conn-prop-nm _conn-prop]
     (apply dissoc db-details (vals (->possible-secret-property-names conn-prop-nm))))))

(defn clean-secret-properties-from-database
  "Ensures that all possible secret property values are removed from `:details`, `:write_data_details`, and
   `:admin_details`. This is a transformation on `:model/Database` `results-transform`."
  [database]
  (let [clean #(clean-secret-properties-from-details % (keyword (:engine database)))]
    ;; Very low-level operation here, so not using driver.conn/* utils:
    (-> database
        (m/update-existing :details clean)
        (m/update-existing :write_data_details clean)
        (m/update-existing :admin_details clean))))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn upsert-secret-value! :- ::secrets.schema/secret
  "Insert the value `value` as a new Secret, or as the next version of the Secret with `existing-id` when it has one,
  and return the stored version."
  [existing-id :- [:maybe ms/PositiveInt]
   nm          :- [:maybe :string]
   kind        :- [:maybe [:or :keyword :string]]
   src         :- [:maybe [:or :keyword :string]]
   value       :- [:maybe [:or bytes? :string]]]
  (let [insert-new     (fn [id v]
                         (let [inserted (secrets.db/insert-secret! (cond-> {:version    v
                                                                            :name       nm
                                                                            :kind       kind
                                                                            :source     src
                                                                            :value      value
                                                                            :creator_id api/*current-user-id*}
                                                                     id
                                                                     (assoc :id id)))]
                           ;; Toucan doesn't support composite primary keys, so adding a new record with incremented
                           ;; version for an existing ID won't return a result from t2/insert!, hence we may need to
                           ;; manually select it here
                           (secrets.db/secret-version (or id (u/the-id inserted)) v)))
        latest-version (when existing-id (latest-for-id existing-id))]
    (if latest-version
      (insert-new (u/the-id latest-version) (inc (:version latest-version)))
      (insert-new nil 1))))

(mu/defn delete-secrets! :- ms/IntGreaterThanOrEqualToZero
  "Delete every version of the Secrets with `ids`, returning the number deleted; an empty `ids` deletes nothing."
  [ids :- [:sequential ms/PositiveInt]]
  (if (seq ids)
    (secrets.db/delete-secrets! ids)
    0))

(defn delete-secrets-for-databases!
  "Delete the Secrets that `databases` own, in one statement, as they are deleted or lose their connection details:
  every Secret whose id appears in their `:details`, `:write_data_details` or `:admin_details`, since each Secret
  belongs to a single Database."
  [databases]
  (let [secret-ids (into #{}
                         (mapcat (fn [{:keys [details write_data_details admin_details] :as database}]
                                   (for [prop-name (keys (secret-conn-props-by-name (driver.u/database->driver database)))
                                         :let      [id-kw (->id-kw prop-name)]
                                         details   [details write_data_details admin_details]
                                         :let      [secret-id (get details id-kw)]
                                         :when     secret-id]
                                     secret-id)))
                         databases)]
    (when (seq secret-ids)
      (log/infof "Deleting secret IDs %s from app DB because their owning databases no longer use them" (sort secret-ids))
      (secrets.db/delete-secrets! (vec secret-ids)))))

(defn without-secret-ids
  "`details`, as a client sent them, without the ids of Secrets."
  [details driver]
  ;; not [[secret-conn-props-by-name]], which misses a Secret in a list inside a group, as for the SSH tunnel
  (let [fields (keys (driver.u/collect-all-props-by-name
                      (driver.u/connection-props-server->client driver (driver/connection-properties driver))))]
    (apply dissoc details (keep #(some-> (re-find #"(.*)-value$" %) second ->id-kw) fields))))

(defn- handle-secrets-for-details-key
  "Process secret-type connection properties in `details-key` of `database`, converting raw secret
  values into Secret records and storing only the secret ID. Returns the updated database."
  [database original details-key]
  (if-let [details (get database details-key)]
    (let [original-details (get original details-key)
          updated-details  (reduce-over-details-secret-values
                            (keyword (:engine database))
                            details
                            (fn [db-details conn-prop-nm conn-prop]
                              (let [kws             (->possible-secret-property-names conn-prop-nm)
                                    id-kw           (keyword (str conn-prop-nm "-id"))
                                    secret-id       (get original-details id-kw)
                                    secret          (secret-map-from-details db-details conn-prop)
                                    no-secret?      (nil? (get db-details id-kw ::absent))
                                    cleared-details (apply dissoc db-details id-kw (vals kws))]
                                (if (or secret no-secret?)
                                  (if (:value secret)
                                    (let [{:keys [id]} (upsert-secret-value!
                                                        secret-id
                                                        (format "%s for %s" (:display-name conn-prop) (:name database))
                                                        (:secret-kind conn-prop)
                                                        (:source secret)
                                                        (:value secret))]
                                      (assoc cleared-details id-kw id))
                                    (do
                                      (when secret-id
                                        (delete-secrets! [secret-id]))
                                      ;; without the null, a writable or admin connection would use the main password
                                      (cond-> cleared-details
                                        (and (or no-secret? (and secret-id (= :password (keyword (:secret-kind conn-prop)))))
                                             (not= details-key :details)) (assoc id-kw nil))))
                                  ;; Don't throw out a secret even if the client didn't send it back
                                  (m/assoc-some cleared-details id-kw secret-id)))))]
      (assoc database details-key updated-details))
    database))

(defn handle-incoming-client-secrets!
  "Converts incoming secret values in `:details`, `:write_data_details`, and `:admin_details` into Secrets.
   `original` is the stored Database it updates, or nil for a new one; the Database write functions call this.

   Only the Secret id should be stored in the details maps. All other secret props should be cleared.

   A secret prop like `{:type :secret, :secret-kind :pem-cert :name :private-key}` can get expanded by
   [[driver.u/connection-props-server->client]] into these connection properties:

   ```
   [:private-key-value ;; IMPORTANT if `is-hosted?` this is the only prop that will be present.
    :private-key-options
    :private-key-path]
   ```

   In this case, we want to look for a `:private-key-id` in the `original-details` which would indicate
   that we have stored a Secret before. We upsert the secret-value (which could be `-path` or `-value`).
   We clear out all the possible secret-keys `-value`, `-options`, `-path` and store the `-id`."
  [database original]
  (-> database
      (handle-secrets-for-details-key original :details)
      (handle-secrets-for-details-key original :write_data_details)
      (handle-secrets-for-details-key original :admin_details)))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/Secret [_model]
  {:skip? false})

(mu/defn password-values :- [:vector :string]
  "The password of each version of each Secret of kind `password`, as text, in one query. For a Secret with the source
  `file-path`, it is the content of the file, as [[value-as-string]] reads it. A password that an older version stored
  as a base64 data URI is decoded, as the driver gets it. A row whose value cannot be read, for example because it does
  not decrypt or its file is not readable, is left out, so one bad row does not stop the read of the others. It does
  not check the current user."
  []
  (into []
        (keep (fn [{:keys [id source value]}]
                (try
                  (secret-value->string source (bytes-without-uri-encoding ((:out value-transform) value) {}))
                  (catch Throwable e
                    ;; debug: the doctor reads each row on each tool call, and a warning would show again in each
                    ;; `read_logs` output
                    (log/debugf e "Cannot read the value of Secret %d" id)
                    nil))))
        (secrets.db/password-secret-rows)))
