(ns mage.dev-instance.component-keys
  "The keys of a component map."
  (:require
   [clojure.string :as str]))

(def ^:private a-function
  [#(and (ifn? %) (not (coll? %))) "a function"])

(def ^:private component-names
  [#(and (sequential? %) (every? string? %)) "a vector of component names"])

(def ^:private key-table
  {:name        [#(and (string? %) (seq %)) "a string"]
   :after       component-names
   :before      component-names
   :default?    [boolean? "true or false"]
   :on?         a-function
   :off-message [string? "a string"]
   :options     [#(and (sequential? %) (every? vector? %)) "a vector of clojure.tools.cli option specs"]
   :ports       a-function
   :configure   a-function
   :start       a-function
   :stop        a-function
   :status      a-function
   :ready?      a-function
   :restart-on  a-function
   :logs        a-function})

(defn problem
  "Why `component` is not a valid component map, as a clause for an error message, or nil when it is valid. A
  key whose value is nil counts as absent."
  [component]
  (let [component-name (:name component)
        valid?         (fn [[k value]] ((first (key-table k)) value))]
    (if-not (valid? [:name component-name])
      "each component map needs a :name that is a string"
      (some (fn [[k value :as entry]]
              (cond
                (not (contains? key-table k))
                (str (pr-str component-name) " has the key " (pr-str k) ", which is not a key of a component map."
                     " The keys are: " (str/join ", " (sort (keys key-table))))

                (and (some? value) (not (valid? entry)))
                (str "the " k " of " (pr-str component-name) " must be " (second (key-table k)))))
            (sort-by (comp str key) component)))))
