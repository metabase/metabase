(ns mage.dev-instance.component-keys
  "The keys of a component map. docs/developers-guide/dev-instance-components.md describes each."
  (:require
   [clojure.string :as str]))

(def ^:private function
  [ifn? "a function"])

(def ^:private component-names
  [#(and (sequential? %) (every? string? %)) "a vector of component names"])

(def ^:private table
  "Each key, with a predicate of its value and what the value must be."
  {:name        [#(and (string? %) (seq %)) "a string"]
   :after       component-names
   :before      component-names
   :default?    [boolean? "true or false"]
   :on?         function
   :off-message [string? "a string"]
   :options     [#(and (sequential? %) (every? vector? %)) "a vector of clojure.tools.cli option specs"]
   :ports       function
   :configure   function
   :start       function
   :stop        function
   :status      function
   :ready?      function
   :restart-on  function
   :logs        function})

(defn problem
  "What is wrong with the component map `component`, as a clause that names the component and the key, or nil
  when nothing is: no `:name`, a key that is not a key of a component map, or a value of the wrong type. A key
  whose value is nil counts as absent."
  [component]
  (let [component-name (:name component)
        valid?         (fn [[k value]] ((first (table k)) value))]
    (if-not (valid? [:name component-name])
      "each component map needs a :name that is a string"
      (some (fn [[k value :as entry]]
              (cond
                (not (contains? table k))
                (str (pr-str component-name) " has the key " (pr-str k) ", which is not a key of a component map."
                     " The keys are: " (str/join ", " (sort (keys table))))

                (and (some? value) (not (valid? entry)))
                (str "the " k " of " (pr-str component-name) " must be " (second (table k)))))
            (sort-by (comp str key) component)))))
