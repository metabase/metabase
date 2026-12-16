(ns metabase.util.recognitum
  "Metabase's use of recognitum types: the write of a sealed value's rows through [[Write]], and the proven models
  that only such a write may insert into or update."
  (:require
   [clojure.string :as str]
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
