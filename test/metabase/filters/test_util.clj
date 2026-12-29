(ns metabase.filters.test-util
  "Test helpers for the `filters` module."
  (:require
   [clojure.string :as str]
   [metabase.util.json :as json]))

(defn model-answer
  "A model answer that matches the answer schema: `answer`, which has `:filters`, over the status `ok`, a logic that
  joins all its filters with `and`, and nothing left uncovered."
  [{:keys [filters] :as answer}]
  (merge {:status "ok", :logic (str/join " and " (range (count filters))), :not_covered []} answer))

(defn- prompt-block
  "The maps from the JSON lines of the `tag` block that the model saw in the first request in `sent`, or nil when the
  prompt has no such block."
  [sent tag]
  (let [content (-> @sent first :input first :content)
        pattern (re-pattern (format "(?s)<%s boundary=\"[^\"]+\">\n(.*)\n</%s" tag tag))]
    (some->> (re-find pattern content) second str/split-lines (mapv json/decode+kw))))

(defn prompt-columns
  "The columns that the model saw in the first request in `sent`, each a map from its JSON line."
  [sent]
  (prompt-block sent "columns"))

(defn prompt-glossary
  "The glossary entries that the model saw in the first request in `sent`, or nil when it saw none."
  [sent]
  (prompt-block sent "glossary"))
