(ns metabase.util.recognitum
  "Metabase's use of recognitum types: HTTP errors from failed checks, and the proof a model hook asks of a row.

  A write that persists sealed row values runs inside [[with-proven-rows]]; the model's hooks call
  [[check-row-proven!]], which accepts a row only when a bound sealed value describes it."
  (:require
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

(defn do-with-unproven-write
  "Call `thunk` with the proven `models` open to inserts and updates. Use [[with-unproven-write]]."
  [models thunk]
  (binding [*open-models* (into *open-models* models)]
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
  "Checks of the acting user's rights. A failure is a 403.")

(rec/defconcern not-found
  "Checks that a referenced row exists. A failure is a 404.")

;;; ------------------------------------------- HTTP errors -------------------------------------------

(defn- failed-check-ids
  [report]
  (set (keys (:failed report))))

(defn- report-class
  "The class of the type a failure report names. A report names it by symbol; `defproven` imports the class into its
  namespace under the symbol's name."
  [{type-symbol :type}]
  (ns-resolve (the-ns (symbol (namespace type-symbol))) (symbol (name type-symbol))))

(defn- status-code
  [report]
  (let [type   (report-class report)
        failed (failed-check-ids report)]
    (cond
      (some (rec/checks-of ::permission type) failed) 403
      (some (rec/checks-of ::not-found type) failed)  404
      :else                                           400)))

(defn report->ex-info
  "An `ex-info` with `:status-code` for the failure `report` of one value: 403 when a failed check carries the
  [[permission]] concern, else 404 when one carries [[not-found]], else 400. `messages` maps a check id to a fn of
  that check's failure data returning its translated message; a failed check without one is named by its doc. The
  ex-data's `:failures` maps each failed check to its failure data."
  [report messages]
  (let [failed   (sort (failed-check-ids report))
        message  (some (fn [id] (when-let [f (get messages id)] (f (get-in report [:failed id :data])))) failed)
        fallback (some (fn [id] (get-in report [:failed id :doc])) failed)]
    ;; only `:status-code` reaches an API client; the rest is for callers that translate the failure
    (ex-info (or message fallback (tru "Invalid value."))
             {:status-code (status-code report)
              :failed      (set failed)
              :failures    (into {} (map (fn [[id {:keys [data]}]] [id data])) (:failed report))})))

(defn- rethrow
  [^clojure.lang.ExceptionInfo e messages]
  (let [{:keys [error failures] :as data} (ex-data e)]
    (case error
      :recognitum/check-failed  (throw (report->ex-info data messages))
      ;; one HTTP error per request: the first failed value, by path
      :recognitum/drafts-failed (throw (report->ex-info (val (first (sort-by (comp str key) failures))) messages))
      (throw e))))

(defn seal!
  "[[rec/seal]] of `draft`, throwing an HTTP error (see [[report->ex-info]]) when a check fails."
  [draft messages]
  (try
    (rec/seal draft)
    (catch clojure.lang.ExceptionInfo e
      (rethrow e messages))))

(defn seal-all!
  "[[rec/seal-all]] of `shape`, throwing an HTTP error for the first failed draft when any check fails."
  [shape messages]
  (try
    (rec/seal-all shape)
    (catch clojure.lang.ExceptionInfo e
      (rethrow e messages))))

;;; ------------------------------------------- Proven rows -------------------------------------------

(defmacro row-entries
  "In a check body of a row type: the row as a map from column keyword to value, with the `optional` fields only when
  present. `required` and `optional` are vectors of field names."
  [required optional]
  `(cond-> ~(into {} (map (juxt keyword identity)) required)
     ~@(mapcat (fn [f] [`(rec/extant? ~f) `(assoc ~(keyword f) ~f)]) optional)))

(defn row
  "The row a row type's value describes: its entries with unqualified keys."
  [value]
  (into {} (map (fn [[k v]] [(keyword (name k)) v])) value))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *proven-rows*
  "The sealed values whose rows the current write may persist."
  [])

(defn do-with-proven-rows
  "Call `thunk` with every sealed value in `values` (a seq; nested seqs are flattened) bound as a row the current write
  may persist."
  [values thunk]
  (binding [*proven-rows* (into *proven-rows* (filter rec/sealed?) (flatten (seq values)))]
    (thunk)))

(defmacro with-proven-rows
  "Run `body` with the sealed values in `values` bound as rows the current write may persist."
  [values & body]
  `(do-with-proven-rows ~values (fn [] ~@body)))

(defn- describes?
  [value instance]
  ;; `:id` names the row an update targets; it is not part of what the checks proved
  (every? (fn [[k v]] (= v (get instance k))) (dissoc (row value) :id)))

(defn check-row-proven!
  "Throw unless a bound sealed value of class `type` describes `instance`, a row on its way to the app DB: each entry
  of the value's [[row]] other than `:id` equals the instance's value for that column. For a model's before-insert
  and before-update hooks."
  [^Class type instance]
  (when-not (some #(and (instance? type %) (describes? % instance)) *proven-rows*)
    (throw (ex-info (format "Refusing to write a %s row that no sealed %s value describes."
                            (.getSimpleName type) (.getName type))
                    {:type     (.getName type)
                     :instance instance}))))
