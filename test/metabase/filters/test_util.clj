(ns metabase.filters.test-util
  "Test helpers for the `filters` module."
  (:require
   [clojure.string :as str]
   [metabase.util.json :as json]))

(defn prompt-columns
  "The columns that the model saw in the first request in `sent`, each a map from its JSON line."
  [sent]
  (let [content (-> @sent first :input first :content)
        block   (second (re-find #"(?s)<columns boundary=\"[^\"]+\">\n(.*)\n</columns" content))]
    (mapv json/decode+kw (str/split-lines block))))
