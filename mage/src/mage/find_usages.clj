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

(defn index!
  "Writes the index that [[find!]] reads."
  [_parsed]
  (run!* "dev.find-usages.index/write!" {}))

(defn find!
  "Finds what a change to the names in the `parsed` command line can affect."
  [{:keys [arguments options]}]
  (run!* "dev.find-usages/find!" (assoc (select-keys options [:hops]) :names (vec arguments))))

(defn changed!
  "Prints the names that change between the two commits in the `parsed` command line."
  [{[before after] :arguments}]
  (run!* "dev.find-usages.changed/names!" {:before before, :after after}))
