(ns metabase.warehouse-schema.settings
  "Settings of the warehouse-schema module."
  (:require
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.startup.core :as startup]
   [metabase.util :as u]
   [metabase.util.humanization :as u.humanization]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.log :as log]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouse-schema.humanization :as humanization]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.table :as table]))

(set! *warn-on-reflection* true)

(defn- re-humanize!
  "Re-humanize with the current strategy every Table and Field display name that `old-strategy` computed."
  [old-strategy]
  (table/update-tables! (into [] cat (humanization/re-humanized-tables old-strategy)))
  (field/update-fields! (into [] cat (humanization/re-humanized-fields old-strategy))))

(defn- set-humanization-strategy!
  "Set `humanization-strategy` to `new-value`, throwing for an unknown strategy, then re-humanize every Table and
  Field display name.

  TODO: Should we do this in a background thread because it is potentially slow?
  https://github.com/metabase/metabase/issues/39406"
  [new-value]
  (let [new-strategy (keyword (or new-value :simple))]
    (when-not (get-method u.humanization/name->human-readable-name new-strategy)
      (throw (IllegalArgumentException.
              (tru "Invalid humanization strategy ''{0}''. Valid strategies are: {1}"
                   new-strategy (keys (methods u.humanization/name->human-readable-name))))))
    (let [old-strategy (setting/get-value-of-type :keyword :humanization-strategy)]
      (setting/set-value-of-type! :keyword :humanization-strategy new-value)
      (log/infof "Changing Table & Field names humanization strategy from '%s' to '%s'"
                 (name old-strategy) (name new-strategy))
      (re-humanize! old-strategy))))

(defsetting ^{:added "0.28.0"} humanization-strategy
  (deferred-tru
   (str "To make table and field names more human-friendly, Metabase will replace dashes and underscores in them "
        "with spaces. We’ll capitalize each word while at it, so ‘last_visited_at’ will become ‘Last Visited At’."))
  :type       :keyword
  :default    :simple
  :visibility :settings-manager
  :export?    true
  :audit      :raw-value
  :getter     (fn []
                (let [strategy (setting/get-value-of-type :keyword :humanization-strategy)
                      valid-values (set (keys (methods u.humanization/name->human-readable-name)))
                      valid-strategy? (contains? valid-values strategy)]
                  (when (not valid-strategy?) (log/warn (u/format-color :yellow "Invalid humanization strategy '%s'. Defaulting to 'simple'" strategy)))
                  (if valid-strategy? strategy :simple)))
  :setter     set-humanization-strategy!)

(defn- stored-humanization-strategy
  "The strategy that the application database stores, or `:simple` when it stores none or an unknown one."
  []
  (let [strategy (some-> (setting/db-stored-value :humanization-strategy) keyword)]
    (if (get-method u.humanization/name->human-readable-name strategy) strategy :simple)))

(defn- apply-humanization-strategy-env-var!
  "When an environment variable sets a strategy other than the stored one, re-humanize the display names that the
  stored one computed and store the environment variable's."
  []
  (let [old-strategy (stored-humanization-strategy)
        new-strategy (humanization-strategy)]
    (when (not= old-strategy new-strategy)
      (log/infof "Changing Table & Field names humanization strategy from '%s' to '%s', the value of %s"
                 (name old-strategy) (name new-strategy) (setting/env-var-name :humanization-strategy))
      (re-humanize! old-strategy)
      (setting/set-value-of-type! :keyword :humanization-strategy new-strategy))))

(defmethod startup/def-startup-logic! ::apply-humanization-strategy-env-var [_]
  (quick-task/submit-task! apply-humanization-strategy-env-var!))
