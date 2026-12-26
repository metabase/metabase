(ns metabase.query-processor.util
  "Utility functions used by the global query processor and middleware functions."
  (:refer-clojure :exclude [select-keys some get-in])
  (:require
   [buddy.core.codecs :as codecs]
   [clojure.string :as str]
   [metabase.driver :as driver]
   [metabase.lib-be.core]
   [metabase.lib.core :as lib]
   [metabase.query-processor.schema :as qp.schema]
   [metabase.system.core :as system]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.performance :refer [select-keys some get-in]]
   [potemkin :as p]))

(set! *warn-on-reflection* true)

(comment metabase.lib-be.core/keep-me)

(p/import-vars
 [metabase.lib-be.core
  query-hash])

;; TODO - I think most of the functions in this namespace that we don't remove could be moved
;; to [[metabase.legacy-mbql.util]]

(defn- remark-field
  [field-name value]
  (when-let [value (cond-> value (keyword? value) name)]
    (format " %s: %s" field-name value)))

(mu/defn query->remark-data
  "Returns the data for a query remark as a map. Drivers can format this data as their database requires."
  [{{:keys [executed-by query-hash card-id dashboard-id pulse-id context], :as _info} :info
    database-id :database
    :as query} :- ::qp.schema/any-query]
  {:user-id      executed-by
   ;; a query compiled from MBQL reaches the driver as a native-only query plus `:qp/original-stages`, in the MBQL 5
   ;; shape or the legacy one, see [[metabase.query-processor.execute]]
   :query-type   (if-let [stage (or (last (:qp/original-stages query))
                                    (when (:lib/type query)
                                      (lib/query-stage query -1)))]
                   (case (keyword (:lib/type stage))
                     :mbql.stage/mbql   "MBQL"
                     :mbql.stage/native "native")
                   (case (keyword (:type query))
                     :query  "MBQL"
                     :native "native"))
   :query-hash   (when (bytes? query-hash) (codecs/bytes->hex query-hash))
   :account-id   (system/site-uuid)
   :dashboard-id dashboard-id
   :card-id      card-id
   :pulse-id     pulse-id
   :context      context
   :database-id  database-id})

(mu/defn default-query->remark
  "Generates the default query remark. Exists as a separate function so that overrides of the query->remark multimethod
   can access the default value."
  [query :- ::qp.schema/any-query]
  (let [{:keys [user-id query-type query-hash account-id dashboard-id card-id pulse-id context database-id]}
        (query->remark-data query)]
    (str "Metabase" (when user-id
                      (assert query-hash "If info includes executed-by it should also include query-hash")
                      (format ":: userID: %s queryType: %s queryHash: %s" user-id query-type query-hash))
         (remark-field "accountID" account-id)
         (remark-field "dashboardID" dashboard-id)
         (remark-field "cardID" card-id)
         (remark-field "pulseID" pulse-id)
         (remark-field "context" context)
         (remark-field "databaseID" database-id))))

(defmulti query->remark
  "Generate an appropriate remark `^String` to be prepended to a query to give DBAs additional information about the query
  being executed. See documentation for [[metabase.driver/mbql->native]] and #2386.
  for more information.

  So this turns your average 10, 20, 30 character query into a 110, 120, 130 etc character query.
  One leaky-abstraction part of this is that this will confuse the bejeezus out of
  people who first encounter their passed-through RDBMS error messages.

  'Hey, this is a 20 character query! What's it talking about, error at position 120?'
  This gets fixed, but in a spooky-action-at-a-distance way, in
  `frontend/src/metabase/query_builder/components/VisualizationError.jsx`

  `query` will be MBQL 5 if the driver supports `:mbql-5-native-query-execution`, otherwise `query` will be Legacy MBQL."
  {:arglists '(^String [driver query])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod query->remark :default
  [_driver query]
  (default-query->remark query))

(mu/defn ^:deprecated normalize-token :- :keyword
  "Convert a string or keyword in various cases (`lisp-case`, `snake_case`, or `SCREAMING_SNAKE_CASE`) to a lisp-cased
  keyword.

  DEPRECATED: use [[metabase.lib.core/normalize]] to normalize various things to the appropriate Lib schema."
  [token :- [:or :keyword :string]]
  (-> (name token)
      u/lower-case-en
      (str/replace #"_" "-")
      keyword))

(def ^:private ^{:deprecated "0.57.0"} preserved-keys
  "Keys that can survive merging metadata from the database onto metadata computed from the query. When merging
  metadata, the types returned should be authoritative. But things like semantic_type, display_name, and description
  can be merged on top."
  ;; TODO: ideally we don't preserve :id but some notion of :user-entered-id or :identified-id
  [:id :description :display_name :semantic_type
   :fk_target_field_id :settings :visibility_type])

(defn combine-metadata
  "Blend saved metadata from previous runs into fresh metadata from an actual run of the query.

  Ensure that saved metadata from datasets or source queries can remain in the results metadata. We always recompute
  metadata in general, so need to blend the saved metadata on top of the computed metadata. First argument should be
  the metadata from a run from the query, and `old-metadata` should be the metadata from the database we wish to
  ensure survives.

  An old column with `:overridden_properties` gives only those. If there is one, a new column without an old one
  overrides nothing."
  {:deprecated "0.57.0"}
  [new-metadata old-metadata]
  ;; deprecated fn using its own deprecated helper; both leave together
  #_{:clj-kondo/ignore [:deprecated-var]}
  (let [mark-new-cols? (some :overridden_properties old-metadata)]
    (map (fn [new-col {:keys [overridden_properties] :as old-col}]
           (cond
             (nil? old-col)        (cond-> new-col mark-new-cols? (assoc :overridden_properties []))
             overridden_properties (merge new-col (select-keys old-col (conj overridden_properties :overridden_properties)))
             :else                 (merge new-col (select-keys old-col preserved-keys))))
         new-metadata
         (lib/match-returned-columns old-metadata new-metadata))))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *execute-async?*
  "Whether to save QueryExecutions (and other post-execution side effects) asynchronously via the batch-processing
  queue. Bind (or redef, when the query runs on another thread) to `false` in tests to save synchronously on the
  calling thread."
  true)

(mu/defn userland-query? :- :boolean
  "Returns true if the query is an userland query, else false."
  [query :- ::qp.schema/any-query]
  (boolean (get-in query [:middleware :userland-query?])))

(mu/defn internal-query? :- :boolean
  "Returns `true` if query is an internal query."
  [{query-type :type} :- ::qp.schema/any-query]
  (= :internal (keyword query-type)))
