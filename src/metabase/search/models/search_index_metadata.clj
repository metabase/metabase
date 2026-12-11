(ns metabase.search.models.search-index-metadata
  (:require
   [java-time.api :as t]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.models.interface :as mi]
   [metabase.search.db :as search.db]
   [metabase.search.schema :as search.schema]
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
  (derive :hook/timestamped?))

(t2/deftransforms :model/SearchIndexMetadata
  {:engine mi/transform-keyword
   :status (mi/transform-validator mi/transform-keyword (partial mi/assert-enum #{:pending :active :retired}))})

(def ^:private pending-table-cut-off
  "Period after which a pending table will be discarded, as it is probably corrupted."
  (t/days 1))

(def ^:private missing-table-cut-off
  "Period after which a pending row whose table does not exist is discarded.
  A node creates the table just after it inserts the row, so a younger row may still get its table.
  The same wait as for a MySQL pending table that lacks indexes, in `metabase.search.appdb.specialization.mysql`."
  (t/minutes 5))

(defn indexes
  "The current 'pending' and 'active' indexes for the given coordinates, where they exist."
  [engine version]
  (let [pending-cut-off (t/minus (t/offset-date-time) pending-table-cut-off)]
    (->> (search.db/index-metadata engine version (i18n/site-locale-string))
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

(mu/defn delete-search-index-metadata-for-index!
  "Delete the SearchIndexMetadata rows named `index-name` using `conn`."
  [conn       :- (ms/InstanceOfClass java.sql.Connection)
   index-name :- :string]
  (search.db/delete-index-metadata-by-name! conn index-name))

(mu/defn create-pending! :- :boolean
  "Create a 'pending' entry, unless one already exists. Return whether it was created."
  [engine     :- :keyword
   version    :- :string
   index-name :- [:or :keyword :string]]
  ;; Clear out any expired records
  (search.db/delete-expired-pending-index-metadata! (i18n/site-locale-string) (t/minus (t/offset-date-time) pending-table-cut-off))
  (boolean
   (when-not (search.db/pending-index-metadata-exists? engine version (i18n/site-locale-string))
     (try
       (create-search-index-metadata! {:engine     engine
                                       :version    version
                                       :lang_code  (i18n/site-locale-string)
                                       :status     :pending
                                       :index_name (name index-name)})
       (log/infof "Inserted new pending table %s" index-name)
       true
       (catch Exception _
         ;; We assume that failure corresponds to a unique index conflict (a pending entry already exists)
         false)))))

(mu/defn delete-non-active-index! :- :int
  "Delete the metadata rows for `index-name` unless it is the active index.
  Returns the number of rows deleted."
  [engine     :- :keyword
   version    :- :string
   index-name :- [:or :keyword :string]]
  (search.db/delete-non-active-index-metadata! engine version (i18n/site-locale-string) (name index-name)))

(mu/defn delete-pending-without-table! :- :int
  "Delete the pending row of `index-name`, whose table does not exist, if it is older than [[missing-table-cut-off]].
  Returns the number of rows deleted."
  [index-name :- [:or :keyword :string]]
  (search.db/delete-pending-index-metadata-created-before! (name index-name)
                                                           (t/minus (t/offset-date-time) missing-table-cut-off)))

(mu/defn active-pending! :- [:maybe :string]
  "If there is 'pending' index, make it 'active'. Return the name of the active index, regardless."
  [engine  :- :keyword
   version :- :string]
  (t2/with-transaction [_conn]
    ;; Lock the pending row before retiring the active one.
    ;; Otherwise a concurrent reset can delete the pending row after this check, leaving no active index.
    (when (search.db/lock-pending-index-metadata! engine version (i18n/site-locale-string))
      (search.db/delete-retired-index-metadata! engine version (i18n/site-locale-string))
      (search.db/retire-active-index-metadata! engine version (i18n/site-locale-string))
      (search.db/activate-pending-index-metadata! engine version (i18n/site-locale-string)))
    (search.db/active-index-name engine version (i18n/site-locale-string))))

(mu/defn delete-obsolete!
  "Remove metadata corresponding to obsolete Metabase versions.
  It is up to the relevant engine to delete the actual indexes themselves."
  [our-version :- [:maybe :string]]
  ;; If there are no recent versions, then there is nothing to delete.
  (when-let [most-recent (seq (map :version (search.db/recent-index-versions 3)))]
    ;; Drop those older than 1 day, unless we are using them, or they are the most recent.
    (search.db/delete-obsolete-index-metadata! most-recent
                                               (filter some? [our-version (first most-recent)])
                                               (t/minus (t/zoned-date-time) pending-table-cut-off))))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/SearchIndexMetadata [_model]
  {:skip? true})
