(ns metabase.util.recognitum
  "Metabase's use of recognitum types: the write of a sealed value's rows through [[Write]], and the proven models
  that only such a write may insert into or update; HTTP errors from failed checks; helpers for checks and their
  messages; and the rows that a stored value holds as plain maps."
  (:require
   [clojure.string :as str]
   [malli.core :as mc]
   [metabase.util.i18n :refer [tru]]
   [recognitum.core :as rec]))

(set! *warn-on-reflection* true)

;;; ---------------------------------------------- Writes ----------------------------------------------

(defprotocol Write
  "The write of a sealed value's rows. Extend it in a module's `.db.write` namespace, to recognitum types only, and
  call it through [[write!]]."
  (-write! [sealed]
    "Write the rows of `sealed`. Called only by [[write!]]."))

;; a Toucan pipeline method cannot take an argument from the code that writes, so the scope rides on the thread
#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *open-models*
  "The proven models that the current thread may insert into or update: those a value in a running [[write!]] proves,
  and those a [[with-unproven-write]] opens."
  #{})

(defonce ^:private proofs
  ;; class name of a recognitum type -> the proven models its values open; by name, so a redefined type keeps them
  (atom {}))

(defn proven-model!
  "Make `model` a proven model, whose rows only a [[write!]] of a value of one of the recognitum types `types` may
  insert or update."
  [model & types]
  (derive model ::proven-model)
  (doseq [^Class type types]
    (swap! proofs update (.getName type) (fnil conj #{}) model)))

(defn open?
  "Whether the current thread may insert into or update the proven model `model`: a running [[write!]] of a value
  whose type proves it, or a [[with-unproven-write]] that names it, opened it."
  [model]
  (contains? *open-models* model))

(defn proving-types
  "The names of the recognitum types whose values open the proven model `model`."
  [model]
  (sort (keep (fn [[type models]] (when (contains? models model) type)) @proofs)))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *unproven-models*
  "The proven models that a [[with-unproven-write]] opened on the current thread."
  #{})

(defn do-with-unproven-write
  "Call `thunk` with the proven `models` open to inserts and updates. Use [[with-unproven-write]]."
  [models thunk]
  (binding [*open-models*     (into *open-models* models)
            *unproven-models* (into *unproven-models* models)]
    (thunk)))

(defmacro with-unproven-write
  "Run `body` with the proven `models` open to inserts and updates that no sealed value proves: an exception to the
  rule that only [[write!]] writes them. `reason` is a literal string that says why the write needs no proof."
  [models reason & body]
  (when-not (string? reason)
    (throw (ex-info "with-unproven-write takes its reason as a literal string" {:reason reason})))
  `(do-with-unproven-write ~models (fn [] ~@body)))

(defn check-instance!
  "`x` when it is an instance of `cls`; otherwise throws a 500."
  [^Class cls x]
  (if (instance? cls x)
    x
    (throw (ex-info (format "Expected a %s, not %s" (.getName cls)
                            (cond
                              (rec/draft? x) "a draft: seal it with rec/seal"
                              (nil? x)       "nil"
                              :else          (str "a " (.getName (class x)))))
                    {:status-code 500
                     :type        (.getName cls)}))))

(defn- check-proof!
  "Throws a 500 unless every one of `values` is a sealed value of one of the classes `types`."
  [types values]
  (doseq [value values]
    (when-not (and (rec/sealed? value) (some #(instance? % value) types))
      (let [type-names (vec (sort (map #(.getName ^Class %) types)))]
        (throw (ex-info (format "Expected a sealed %s, not %s"
                                (str/join " or " type-names)
                                (cond
                                  (rec/draft? value) "a draft: seal it with rec/seal"
                                  (nil? value)       "nil"
                                  :else              (str "a " (.getName (class value)))))
                        {:status-code 500
                         :types       type-names}))))))

(defn do-with-proven-write
  "Call `thunk` as [[with-proven-write]] runs its body."
  [models type values thunk]
  ;; a named exception that covers every model of the write answers for it, as it does to the guard
  (when-not (every? *unproven-models* models)
    (check-proof! (if (set? type) type #{type}) values))
  (binding [*open-models* (into *open-models* models)]
    (thunk)))

(defmacro with-proven-write
  "Run `body`, the body of a function that inserts into or updates the proven `models`, with those models open.
  `values` are the arguments that prove the write: throws a 500, before `body` runs, unless each is a sealed value of
  `type`, the class of a recognitum type or a set of such classes. Inside a [[with-unproven-write]] that names every
  one of `models`, `values` are not checked."
  [models type values & body]
  `(do-with-proven-write ~models ~type ~values (fn [] ~@body)))

(defn write!
  "Write the rows of `sealed`, a sealed value of a type that [[Write]] is extended to, and return what its method
  returns. While the method runs, the thread may write the proven models that `sealed`'s type proves. Throws a 500
  for a draft, a value of an earlier definition of its type, or anything else that is not sealed."
  [sealed]
  (when-not (rec/sealed? sealed)
    (throw (ex-info (format "write! takes a sealed value, not %s"
                            (cond
                              (rec/draft? sealed) "a draft: seal it with rec/seal"
                              (map? sealed)       (str "an unsealed " (.getName (class sealed)))
                              :else               (pr-str (type sealed))))
                    {:status-code 500})))
  (binding [*open-models* (into *open-models* (get @proofs (.getName (class sealed))))]
    (-write! sealed)))

(rec/defconcern permission
  "Checks of the actor's rights. A failure is a 403.")

(rec/defconcern not-found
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
                (let [checks (rec/checks-of concern x)]
                  (when (some checks failed) [status-code checks])))
              [[::permission 403] [::not-found 404]])
        [400 (constantly true)])))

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
  "An `ex-info` with `:status-code` for `report`, the failure report [[rec/check]] gives for `x`, a draft, a value or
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
  "The sealed value of `draft` when every check passes, else throws `(->error report)` for its failure report."
  [draft ->error]
  (let [report (rec/check draft rec/every)]
    (if (true? report)
      (rec/seal draft)
      (throw (->error report)))))

(defn seal!
  "The sealed value of `draft`, or throws the HTTP error of [[report->ex-info]] when a check fails."
  [draft messages]
  (seal-or-throw draft #(report->ex-info draft % messages)))

(defn seal-all!
  "The sealed values of `drafts`, checked in one pass so that drafts that read one source share its calls, or throws
  the HTTP error of [[report->ex-info]] for the first draft, in order, that fails a check."
  [drafts messages]
  (let [reports (rec/check-all drafts rec/every)]
    (if-let [[draft report] (first (remove (comp true? second) (map vector drafts reports)))]
      (throw (report->ex-info draft report messages))
      (mapv rec/seal drafts))))

;;; ---------------------------------------------- Checks ----------------------------------------------

(defn every-or-failing
  "True when `ok?` holds for every element of `xs`, else `{k failing-elements}`: the result of a check over a
  collection."
  [k ok? xs]
  (let [failing (vec (remove ok? xs))]
    (or (empty? failing) {k failing})))

(defn- labelled-explanations
  "The `[label explanation]` pairs of `v`, the explanation under the key `k`. When `v` is a list of maps, each a failing
  element's explanation or nil for one that passes, one pair for each failing element, labelled with `k` and its
  index; else one pair, labelled `k`."
  [k v]
  (if (and (sequential? v) (some map? v) (every? (some-fn nil? map?) v))
    (keep-indexed (fn [i x] (when x [(str (name k) " " i) x])) v)
    [[(name k) v]]))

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
              check (rec/checks-of rec/shape type)]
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

(defn insert-columns
  "The columns of `row`, a stored row, for an insert: without its id and without the keys `nested` of the rows it
  nests."
  [row & nested]
  (apply dissoc row :id nested))
