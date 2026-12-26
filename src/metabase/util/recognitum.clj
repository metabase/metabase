(ns metabase.util.recognitum
  "Metabase's use of recognitum types: the proven models, which only a function that takes a sealed value may insert
  into or update, and [[with-proven-write]], the first line of such a function."
  (:require
   [clojure.string :as str]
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
