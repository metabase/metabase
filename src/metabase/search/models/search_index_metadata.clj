(ns metabase.search.models.search-index-metadata
  (:require
   [java-time.api :as t]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.models.interface :as mi]
   [metabase.search.db :as search.db]
   [metabase.search.schema :as search.schema]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/SearchIndexMetadata [_model] :search_index_metadata)

(doto :model/SearchIndexMetadata
  (derive :metabase/model)
  (derive :hook/timestamped?)
  (derive :hook/worktree-id))

(t2/deftransforms :model/SearchIndexMetadata
  {:engine mi/transform-keyword
   :status (mi/transform-validator mi/transform-keyword (partial mi/assert-enum #{:pending :active :retired}))})

(def ^:private pending-table-cut-off
  "Period after which a pending table will be discarded, as it is probably corrupted."
  (t/days 1))

(defn indexes
  "The current 'pending' and 'active' indexes for the given coordinates, where they exist.
  Reads on `conn`, or on the current connection when it is nil."
  [conn engine version]
  (let [pending-cut-off (t/minus (t/offset-date-time) pending-table-cut-off)]
    (->> (search.db/index-metadata conn engine version (i18n/site-locale-string))
         (filter (fn [{:keys [status created_at]}]
                   (or (not= status :pending)
                       (t/before? pending-cut-off created_at))))
         (u/index-by :status :index_name))))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn create-search-index-metadata!
  "Insert the SearchIndexMetadata `row`."
  [row :- ::search.schema/search-index-metadata.create]
  (search.db/insert-index-metadata! row))

(mu/defn delete-search-index-metadata-for-version!
  "Delete the SearchIndexMetadata rows of `version`."
  [version :- :string]
  (search.db/delete-index-metadata-by-version! version))

(mu/defn delete-search-index-metadata-for-locale!
  "Delete the SearchIndexMetadata rows of `engine` and `lang-code`, of every version and in every worktree."
  [engine    :- :keyword
   lang-code :- :string]
  (search.db/delete-index-metadata-by-locale! engine lang-code))

(mu/defn delete-search-index-metadata-for-index!
  "Delete the SearchIndexMetadata rows named `index-name` using `conn`."
  [conn       :- (ms/InstanceOfClass java.sql.Connection)
   index-name :- :string]
  (search.db/delete-index-metadata-by-name! conn index-name))

(mu/defn create-pending! :- :boolean
  "Create a 'pending' entry, unless one already exists.
  Return whether it was created.
  Writes on `conn` when given, so index structure can outlive a caller's transaction."
  ([engine     :- :keyword
    version    :- :string
    index-name :- [:or :string :keyword]]
   (create-pending! nil engine version index-name))
  ([conn       :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
    engine     :- :keyword
    version    :- :string
    index-name :- [:or :string :keyword]]
   ;; Clear out any expired records
   (search.db/delete-expired-pending-index-metadata! conn
                                                     {:engine engine, :lang-code (i18n/site-locale-string), :version version}
                                                     (t/minus (t/offset-date-time) pending-table-cut-off))
   (boolean
    (when-not (search.db/pending-index-metadata-exists? conn engine version (i18n/site-locale-string))
      (try
        (search.db/insert-index-metadata! conn {:engine     engine
                                                :version    version
                                                :lang_code  (i18n/site-locale-string)
                                                :status     :pending
                                                :index_name (name index-name)})
        (log/infof "Inserted new pending table %s" index-name)
        true
        (catch Exception _
          ;; We assume that failure corresponds to a unique index conflict (a pending entry already exists)
          false))))))

(mu/defn delete-non-active-index! :- :int
  "Delete the metadata rows for `index-name` unless it is the active index.
  Returns the number of rows deleted, using `conn` when provided."
  ([engine     :- :keyword
    version    :- :string
    index-name :- [:or :string :keyword]]
   (delete-non-active-index! nil engine version index-name))
  ([conn       :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
    engine     :- :keyword
    version    :- :string
    index-name :- [:or :string :keyword]]
   (search.db/delete-non-active-index-metadata! conn engine version (i18n/site-locale-string) (name index-name))))

(mu/defn replace-pending! :- :boolean
  "Replace any pending metadata for this coordinate with `index-name`, writing on `conn`."
  [conn       :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   engine     :- :keyword
   version    :- :string
   index-name :- [:or :string :keyword]]
  (let [lang-code (i18n/site-locale-string)]
    (search.db/delete-pending-index-metadata! conn engine version lang-code)
    (search.db/insert-index-metadata! conn {:engine     engine
                                            :version    version
                                            :lang_code  lang-code
                                            :status     :pending
                                            :index_name (name index-name)})
    true))

(mu/defn activate-named-pending! :- [:maybe :string]
  "Make `index-name` the active index on `conn` and return the active index name.
  When its pending row is gone, the existing active name comes back unchanged.
  Compare the result with the name you expected to promote."
  [conn       :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   engine     :- :keyword
   version    :- :string
   index-name :- [:or :string :keyword]]
  ;; Naming the index is what stops an old worker promoting a replacement owner's pending table.
  (let [lang-code  (i18n/site-locale-string)
        index-name (name index-name)]
    (when (search.db/lock-named-pending-index-metadata! conn engine version lang-code index-name)
      (search.db/delete-retired-index-metadata! conn engine version lang-code)
      (search.db/retire-active-index-metadata! conn engine version lang-code)
      (search.db/activate-named-pending-index-metadata! conn engine version lang-code index-name))
    (search.db/active-index-name conn engine version lang-code)))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/SearchIndexMetadata [_model]
  {:skip? true})

(defmethod serialization.spec/spec :model/SearchIndexMetadata [_model]
  nil)
