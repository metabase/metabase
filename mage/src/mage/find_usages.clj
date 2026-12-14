(ns mage.find-usages
  "Runs the `dev.find-usages` commands, which need a JVM for clj-kondo's analysis but nothing else from the `:dev`
  alias."
  (:require
   [babashka.process :as p]
   [mage.util :as u]))

(set! *warn-on-reflection* true)

(defn- run!* [function options]
  (let [args           (mapcat (fn [[k v]] [(pr-str k) (pr-str v)]) options)
        {:keys [exit]} (apply p/shell {:continue true, :dir u/project-root-directory}
                              "clojure" "-X:find-usages" function args)]
    (when-not (zero? exit)
      (u/exit exit))))

(defn find!
  "Finds what uses the names of `type` in the `parsed` command line."
  [type {:keys [arguments options]}]
  (run!* (str "dev.find-usages/" (name type) "!") (assoc (select-keys options [:hops]) :names (vec arguments))))

(defn changed!
  "Prints the names of `type` that change between the two commits in the `parsed` command line."
  [type {[before after] :arguments}]
  (run!* (str "dev.find-usages.changed/" (name type) "!") {:before before, :after after}))
