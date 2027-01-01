(ns metabase.filters.ask-ai.glossary
  "The glossary entries that Ask AI shows the model."
  (:require
   [inflections.core :as inflections]
   [metabase.filters.ask-ai.columns :as ask-ai.columns]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(mr/def ::entry
  [:map
   [:term       :string]
   [:definition :string]])

(def ^:private max-chars
  "Limit the length of all the entries of one prompt together, in characters."
  20000)

(def ^:private ignored-words
  "Words that many terms and requests share by chance."
  #{"a" "an" "and" "at" "by" "for" "from" "in" "is" "of" "on" "or" "the" "to" "with"})

(defn- words
  "The words of `s` in order, in lower case and in the singular."
  [s]
  (mapv inflections/singular (re-seq #"[\p{L}\p{N}]+" (u/lower-case-en s))))

(defn- fitting-entries
  "The first of `entries` that fit in [[max-chars]] together, each one whole."
  [entries]
  (let [fitting (:fitting (reduce (fn [{:keys [chars] :as acc} {:keys [term definition] :as entry}]
                                    (let [chars (+ chars (count term) (count definition))]
                                      (if (<= chars max-chars)
                                        (-> acc (assoc :chars chars) (update :fitting conj entry))
                                        acc)))
                                  {:chars 0, :fitting []}
                                  entries))]
    (when (< (count fitting) (count entries))
      (log/warnf "Ask AI left out %d of %d matching glossary entries, over the limit of %d characters."
                 (- (count entries) (count fitting)) (count entries) max-chars))
    fitting))

(mu/defn matching-entries :- [:sequential ::entry]
  "The glossary `entries` that may explain a word of the user's `request`: those whose term shares a word with it, the
  ones that share the most words first. Leaves out a term that is the name or a known value of one of `columns`, and
  the entries that don't fit in [[max-chars]]."
  [entries :- [:sequential ::entry]
   request :- :string
   columns :- [:sequential ::ask-ai.columns/prompt-column]]
  (let [request-words (into #{} (remove ignored-words) (words request))
        shared-words  (fn [{:keys [term]}] (count (filter request-words (distinct (words term)))))
        ;; the model takes a definition over a known value: with an entry for "Widget", it rejects "widgets"
        column-words  (into #{}
                            (comp (mapcat (fn [{:keys [column values], column-name :name}]
                                            (list* column-name (:display-name column) values)))
                                  (remove nil?)
                                  (map words))
                            columns)]
    (->> entries
         (remove (comp column-words words :term))
         (filter (comp pos? shared-words))
         (sort-by shared-words >)
         fitting-entries)))
