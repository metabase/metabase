(ns metabase.util.recognitum
  "Metabase's use of recognitum types: the proven models, which only a function that takes a sealed value may insert
  into or update, and [[with-proven-write]], the first line of such a function; HTTP errors from failed checks; helpers
  for checks and their messages; and the rows that a stored value holds as plain maps."
  (:require
   [clojure.string :as str]
   [malli.core :as mc]
   [metabase.util.i18n :refer [tru]]
   [recognitum.core :as rek]))

(set! *warn-on-reflection* true)

;;; ---------------------------------------------- Writes ----------------------------------------------

;; a Toucan pipeline method cannot take an argument from the code that writes, so the scope rides on the thread
#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *open-models*
  "A map from each proven model that the current thread may insert into or update, those a running
  [[with-proven-write]] or [[with-unproven-write]] opened, to whether a [[with-unproven-write]] opened it."
  {})

(defn open?
  "Whether the current thread may insert into or update the proven model `model`: a running [[with-proven-write]] or
  [[with-unproven-write]] that names it opened it."
  [model]
  (contains? *open-models* model))

(defn- do-with-unproven-write
  "Call `thunk` with the proven `models` open to inserts and updates. Use [[with-unproven-write]]."
  [models thunk]
  (binding [*open-models* (into *open-models* (map (fn [model] [model true])) models)]
    (thunk)))

(defmacro with-unproven-write
  "Run `body` with the proven `models` open to inserts and updates that no sealed value proves: an exception to the
  rule that only a function that takes a sealed value writes them. `reason` is a literal string that says why the
  write needs no proof."
  [models reason & body]
  (when-not (string? reason)
    (throw (ex-info "with-unproven-write takes its reason as a literal string" {:reason reason})))
  ;; private, so that no caller opens a model without a reason
  `(#'do-with-unproven-write ~models (fn [] ~@body)))

(defn- check-proof!
  "Throws a 500 unless every one of `values` is a sealed value of one of the classes `types`."
  [types values]
  (doseq [value values]
    (when-not (and (rek/sealed? value) (some #(instance? % value) types))
      (let [type-names (vec (sort (map #(.getName ^Class %) types)))]
        (throw (ex-info (format "Expected a sealed %s, not %s"
                                (str/join " or " type-names)
                                (cond
                                  (rek/draft? value) "a draft: seal it with rek/seal"
                                  (nil? value)       "nil"
                                  :else              (str "a " (.getName (class value)))))
                        {:status-code 500
                         :types       type-names}))))))

(defn check-instance!
  "`x` when it is a sealed value of the recognitum type whose class is `cls`; otherwise throws a 500."
  [cls x]
  (check-proof! #{cls} [x])
  x)

(defn check-existing!
  "Throws a 500 unless `existing`, the stored value that a write replaces, is present iff `existing?`. `noun` names the
  value in the message."
  [existing existing? noun]
  (when-not (= existing? (some? existing))
    (throw (ex-info (format (if existing?
                              "Expected a write of an existing %s, not of a new one"
                              "Expected a write of a new %s, not of an existing one")
                            noun)
                    {:status-code 500}))))

(defn do-with-proven-write
  "Call `thunk` as [[with-proven-write]] runs its body."
  [models type values thunk]
  ;; a named exception that covers every model of the write answers for it, as it does to the guard
  (when-not (every? *open-models* models)
    (check-proof! (if (set? type) type #{type}) values))
  (binding [*open-models* (if (seq values)
                            (merge (zipmap models (repeat false)) *open-models*)
                            ;; those that a named exception opened stay open
                            (into {} (remove (fn [[model unproven?]] (and (not unproven?) (some #{model} models))))
                                  *open-models*))]
    (thunk)))

(defmacro with-proven-write
  "Run `body`, the body of a function that inserts into or updates the proven `models`, with those models open.
  `values` are the arguments that prove the write: throws a 500, before `body` runs, unless each is a sealed value of
  `type`, the class of a recognitum type or a set of such classes. No `values` prove no write, so `body` then runs
  with `models` closed, except those that a [[with-unproven-write]] opened. Inside a [[with-unproven-write]] that names
  every one of `models`, `values` are not checked."
  [models type values & body]
  `(do-with-proven-write ~models ~type ~values (fn [] ~@body)))

(defn do-with-proven-models-closed
  "Call `thunk` as [[with-proven-models-closed]] runs its body."
  [thunk]
  (binding [*open-models* (into {} (filter val) *open-models*)]
    (thunk)))

(defmacro with-proven-models-closed
  "Run `body` with the models closed that a running [[with-proven-write]] opened: for code that a write function calls
  and that its sealed value does not prove, such as the subscribers of its events. The models that a
  [[with-unproven-write]] opened stay open."
  [& body]
  `(do-with-proven-models-closed (fn [] ~@body)))

(rek/defconcern permission
  "Checks of the actor's rights. A failure is a 403.")

(rek/defconcern not-found
  "Checks that a referenced row exists. A failure is a 404.")

;;; ------------------------------------------- HTTP errors -------------------------------------------

(defn- failed-check-ids
  [report]
  (set (keys (:failed report))))

(defn- status-and-concern
  "The status code of `report`, a failure report of `x`, and a predicate on check ids: the checks that carry its
  concern (every check for a 400)."
  [x report]
  (let [failed (failed-check-ids report)]
    (or (some (fn [[concern status-code]]
                (let [checks (rek/checks-of concern x)]
                  (when (some checks failed) [status-code checks])))
              [[::permission 403] [::not-found 404]])
        [400 (constantly true)])))

(defn permission-failure?
  "Whether `report`, a failure report of `x`, fails a check of the actor's rights."
  [x report]
  (boolean (some (rek/checks-of ::permission x) (failed-check-ids report))))

(defn- concern-message
  "Metabase's standard message for a failure with `status-code`, or nil."
  [status-code]
  (case (long status-code)
    403 (tru "You don''t have permissions to do that.")
    404 (tru "Not found.")
    nil))

(defn- first-message
  "The first non-nil message that `messages` gives for a check of `ids`, from that check's failure data in `report`;
  nil when there is none."
  [report messages ids]
  (some (fn [id]
          (when-let [message-fn (get messages id)]
            (message-fn (get-in report [:failed id :data]))))
        ids))

(defn report->ex-info
  "An `ex-info` with `:status-code` for `report`, the failure report [[rek/check]] gives for `x`, a draft, a value or
  the class of a type: 403 when a failed check carries the [[permission]] concern, else 404 when one carries
  [[not-found]], else 400. `messages` maps a check id to a fn of that check's failure data returning its translated
  message; without one, a 403 or 404 has Metabase's standard message, and a 400 is named by the failed check's doc.
  The ex-data's `:failures` maps each failed check to its failure data."
  [x report messages]
  (let [failed                (sort (failed-check-ids report))
        ;; the checks that carry the status's concern explain it, so their messages come first
        [status-code concern] (status-and-concern x report)
        message               (or (first-message report messages (filter concern failed))
                                  (concern-message status-code)
                                  (first-message report messages (remove concern failed)))
        fallback              (some (fn [id] (get-in report [:failed id :doc])) failed)]
    ;; only `:status-code` reaches an API client; the rest is for callers that translate the failure
    (ex-info (or message fallback (tru "Invalid value."))
             {:status-code status-code
              :failures    (into {} (map (fn [[id {:keys [data]}]] [id data])) (:failed report))})))

(defn seal-or-throw
  "The sealed value of `draft`, else throws `(->error report)` for its failure report when a check fails. A draft that
  only lacks a required field throws recognitum's own error."
  [draft ->error]
  (let [report (rek/check draft rek/every)]
    (if (seq (:failed report))
      (throw (->error report))
      (rek/seal draft))))

(defn seal!
  "The sealed value of `draft`, or throws the HTTP error of [[report->ex-info]] when a check fails."
  [draft messages]
  (seal-or-throw draft #(report->ex-info draft % messages)))

(defn seal-all!
  "The sealed values of `drafts`, checked in one pass so that drafts that read one source share its calls, or throws
  the HTTP error of [[report->ex-info]] for the first draft, in order, that fails a check."
  [drafts messages]
  (let [reports (rek/check-all drafts rek/every)]
    (if-let [[draft report] (first (filter (comp seq :failed second) (map vector drafts reports)))]
      (throw (report->ex-info draft report messages))
      (mapv rek/seal drafts))))

;;; ---------------------------------------------- Checks ----------------------------------------------

(defn every-or-failing
  "True when `ok?` holds for every element of `xs`, else `{k failing-elements}`: the result of a check over a
  collection."
  [k ok? xs]
  (let [failing (vec (remove ok? xs))]
    (or (empty? failing) {k failing})))

(defn- label
  "The key `k` of an explained value as text: a keyword's name, or `k` itself, such as the id of a row."
  [k]
  (if (keyword? k) (name k) (str k)))

(defn- labelled-explanations
  "The `[label explanation]` pairs of `v`, the explanation under the key `k`. When `v` is a list of maps, each a failing
  element's explanation or nil for one that passes, one pair for each failing element, labelled with `k` and its
  index; else one pair, labelled `k`."
  [k v]
  (if (and (sequential? v) (some map? v) (every? (some-fn nil? map?) v))
    (keep-indexed (fn [i x] (when x [(str (label k) " " i) x])) v)
    [[(label k) v]]))

(defn explanation-text
  "`data`, a humanized Malli explanation, as text for a user. Under a key, the explanation of a list of maps names each
  failing element by its index: `handlers 0: active: should be a boolean`."
  [data]
  (cond
    (map? data)
    (str/join "; " (for [[k v]     data
                         [label v] (labelled-explanations k v)]
                     (str label ": " (explanation-text v))))

    (and (sequential? data) (every? string? data))
    (str/join ", " data)

    :else
    (pr-str data)))

(defn shape-messages
  "Translated messages for the shape checks of the types `types`, by check id: each a fn of the check's failure data."
  [types]
  (into {}
        (for [type  types
              check (rek/checks-of rek/shape type)]
          [check (fn [data] (tru "Invalid {0}: {1}" (name check) (explanation-text data)))])))

;;; -------------------------------------------- Stored rows --------------------------------------------

(defn- column-schemas
  "A map from column to schema: the entries of the map schemas in `schema`, which is a map schema, a `:merge` of
  schemas, or a reference to one. A schema of another kind, such as a `:multi`, gives no entries."
  [schema]
  (let [schema (mc/schema schema)]
    (case (mc/type schema)
      :map                      (into {} (map (fn [[k _props entry]] [k entry])) (mc/children schema))
      :merge                    (into {} (map column-schemas) (mc/children schema))
      (:malli.core/schema :ref) (column-schemas (mc/deref schema))
      {})))

(defn stored-row
  "`m`, a row in the API's shape, as a stored value holds it: only the `columns` that `m` holds, a string in a column
  of `keyword-columns` as a keyword. `columns` is `{:required [column ...] :optional [column ...]}`."
  [columns keyword-columns m]
  (into {}
        (map (fn [[k v]] [k (cond-> v (and (contains? keyword-columns k) (string? v)) keyword)]))
        (select-keys m (concat (:required columns) (:optional columns)))))

(defn row-schema
  "The closed map schema of a stored row with `columns` (as [[stored-row]] takes them) and `children`, the map entries
  of the rows it nests. A column fits its entry in the map schemas of `table-schema`, a map schema, a `:merge` of
  schemas, or a reference to one; a column with no entry there fits anything."
  [columns table-schema & children]
  (let [entries (column-schemas table-schema)]
    (into [:map {:closed true}]
          (concat (for [k (:required columns)] [k (get entries k :any)])
                  (for [k (:optional columns)] [k {:optional true} (get entries k :any)])
                  children))))
