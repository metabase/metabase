(ns metabase.search.settings
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.appearance.core :as appearance]
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.util.i18n :as i18n]
   [metabase.util.log :as log]))

(defsetting search-typeahead-enabled
  (i18n/deferred-tru "Enable typeahead search in the {0} navbar?"
                     (setting/application-name-for-setting-descriptions appearance/application-name))
  :type       :boolean
  :default    true
  :visibility :authenticated
  :export?    true
  :audit      :getter)

(defn configured-search-engine
  "The operator's engine override, or nil when unset.
  [[search-engine]] resolves a default when unset; use this to see what was explicitly configured."
  []
  (setting/get-value-of-type :keyword :search-engine))

(defn configured-search-engine-source
  "Where [[configured-search-engine]] comes from: `:env` for `MB_SEARCH_ENGINE`, `:database` for a row stored before the
  setting became read-only, or nil when unset."
  []
  (setting/get-raw-value-source :search-engine))

(defn stored-search-engine
  "The search-engine value stored in the app DB before the setting became read-only, or nil when there is none.
  `MB_SEARCH_ENGINE` hides it from [[configured-search-engine]], so unsetting that variable brings it back."
  []
  (setting/db-stored-value :search-engine))

(defsetting search-engine
  (i18n/deferred-tru "The engine that serves search. Supported values are appdb, semantic, and the deprecated in-place, which will be removed in a future release. When unset, the best supported engine is used.")
  :visibility :authenticated
  :export?    false
  :setter     :none
  ;; Reading resolves the engine that actually serves search; [[configured-search-engine]] is the raw override.
  :getter     (fn []
                (some-> ((requiring-resolve 'metabase.search.engine/default-engine)) name keyword))
  :type       :keyword)

(defsetting additional-search-engines
  "Engines to keep active (indexed and queryable per-request) in addition to the default engine."
  :visibility :internal
  :export?    false
  :encryption :no
  :default    nil
  :type       :csv
  ;; Post-commit + future: the trigger check must observe the final committed settings state (a surrounding
  ;; set-many! may include the setting that makes the engine supported) and stay off the transaction's thread.
  :setter     (fn [new-value]
                (let [before (set ((requiring-resolve 'metabase.search.engine/active-engines)))
                      result (setting/set-value-of-type! :csv :additional-search-engines new-value)]
                  (mdb/do-after-commit
                   #(future
                      (try
                        ((requiring-resolve 'metabase.search.task.search-index/trigger-init-for-newly-active-engines!)
                         before)
                        (catch Throwable t
                          (log/errorf "Failed to trigger search index init for newly active engines: %s" (ex-message t))))))
                  result))
  :doc        false)

(defsetting experimental-search-weight-overrides
  "Used to override weights used for search ranking"
  :visibility :internal
  :encryption :no
  :export?    false
  :default    nil
  :type       :json
  :doc        false)

(defsetting search-language
  "When using the appdb engine against postgresql, override the language used for stemming in to_tsvector.
  Value must be a valid configured language option in your database such as 'english' or 'simple'"
  :visibility :internal
  :export?    false
  :encryption :when-encryption-key-set
  :default    nil
  :type       :string)

(defsetting search-reindex-timeout-minutes
  (i18n/deferred-tru "Minutes a search rebuild may run before cancellation is requested. A stuck worker may require a process restart. Set to 0 to disable the deadline.")
  :default    60
  :export?    false
  :type       :integer
  :visibility :internal)
