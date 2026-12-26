(ns mage.find-usages
  "Runs the `dev.find-usages` commands, which need a JVM for clj-kondo's analysis but nothing else from the `:dev`
  alias."
  (:require
   [babashka.process :as p]
   [mage.util :as u]))

(defn- run-function [function options]
  (let [args           (mapcat (fn [[k v]] [(pr-str k) (pr-str v)]) options)
        {:keys [exit]} (apply p/shell {:continue true, :dir u/project-root-directory}
                              "clojure" "-X:find-usages" function args)]
    (when-not (zero? exit)
      (u/exit exit))))

(defn write-index!
  "Writes the index that [[print-usages]] reads."
  []
  (run-function "dev.find-usages.index/write!" {}))

(defn print-usages
  "Prints what a change to the names in the `parsed` command line can affect."
  [{:keys [arguments options]}]
  (run-function "dev.find-usages/print-usages" (assoc (select-keys options [:hops]) :names (vec arguments))))

(defn print-changed-names
  "Prints the names that change between the two commits in the `parsed` command line."
  [{[before after] :arguments}]
  (run-function "dev.find-usages.changed/print-names" {:before before, :after after}))
