(ns metabase.metabot.agent.described-sections
  "Replaces the item descriptions of a later turn's viewing text that the request already holds with one short line.

  A section is the description of one table, model, question or metric, or the column list of a notebook query. Its
  key is its kind and its ID. A section is replaced when the latest full section with the same key in the replayed
  messages has the same bytes, or when an earlier item of the same viewing text already holds the same bytes. When an
  earlier item of the viewing text holds the key, that text is the latest one, and the replayed messages do not count."
  (:require
   [clojure.string :as str]
   [metabase.metabot.agent.user-context :as user-context]))

(def ^:private tag-kinds
  "The item sections that the viewing context renders from `resources/metabot/prompts/llm_shape.selmer`. A section
  opens on a line that starts with `:open` and closes on a line that is exactly `:close`. A model closes with
  `</model>`, not `</metabase-model>`."
  [{:kind :table    :label "Table"    :open "<table id=\""             :close "</table>"}
   {:kind :model    :label "Model"    :open "<metabase-model id=\""    :close "</model>"}
   {:kind :question :label "Question" :open "<metabase_question id=\"" :close "</metabase_question>"}
   {:kind :metric   :label "Metric"   :open "<metric id=\""            :close "</metric>"}])

(defn- opening-kind
  "The entry of [[tag-kinds]] whose section `line` opens, or nil."
  [line]
  (some #(when (str/starts-with? line (:open %)) %) tag-kinds))

(defn- attribute
  "The value of the attribute `attr-name` in the opening tag `line`, or nil."
  [line attr-name]
  (second (re-find (re-pattern (str "\\s" attr-name "=\"([^\"]*)\"")) line)))

(defn- tag-section-end
  "The index of the line that closes the section that opens at line `start`, and whether the section holds another
  opening of any section tag, as `[end nested?]`. `end` is nil when no line closes the section."
  [lines start {:keys [close] :as kind}]
  (loop [i (inc start), depth 1, nested? false]
    (if (>= i (count lines))
      [nil nested?]
      (let [line   (nth lines i)
            opens  (opening-kind line)
            depth' (cond-> depth
                     (= kind opens)  inc
                     (= close line)  dec)]
        (if (zero? depth')
          [i nested?]
          (recur (inc i) depth' (or nested? (some? opens))))))))

(defn- item-name
  "The name of the item whose section of `kind` is `section-lines`: the `name` attribute of the opening tag, or the
  `<name>` line of a question."
  [kind section-lines]
  (if (= :question (:kind kind))
    (some #(second (re-find #"^<name>(.*)</name>$" %)) section-lines)
    (attribute (first section-lines) "name")))

(defn- column-list-end
  "The index of the last line of the column list that starts at line `start`: the line before the next blank line, or
  the last line of the text."
  [lines start]
  (loop [i (inc start)]
    (if (and (< i (count lines)) (not (str/blank? (nth lines i))))
      (recur (inc i))
      (dec i))))

(defn- scan-at
  "What starts at line `i`: nil when no section opens there, else `{:end <index of its last line>}` with the
  `:section` when it can be read safely. A tag section that no line closes runs to the end of the text, and a section
  that holds another section opening is not read, so that both stay as they are."
  [lines i]
  (let [line (nth lines i)]
    (if (= user-context/columns-header line)
      (let [end (column-list-end lines i)]
        (cond-> {:end end}
          (not-any? opening-kind (subvec lines i (inc end))) (assoc :section {:key [:columns]})))
      (when-let [kind (opening-kind line)]
        (let [[end nested?] (tag-section-end lines i kind)]
          (cond-> {:end (or end (dec (count lines)))}
            (and end (not nested?))
            (assoc :section {:key   [(:kind kind) (attribute line "id")]
                             :label (:label kind)
                             :id    (attribute line "id")
                             :name  (item-name kind (subvec lines i end))})))))))

(defn- segments
  "`text` cut into segments in order: `{:text s}` for plain text, and the section map with its `:text` for a section.
  The `:text` of all segments, joined with newlines, is `text`.

  A code block holds the user's own text, such as SQL or the selected text of the code editor, so nothing in it is a
  section. A code block starts on a line that starts with three or more backticks. It ends on a line of at least as
  many backticks and nothing else, or at the end of the text (the CommonMark rule). Blocks stored before
  `metabase.metabot.tmpl/code` wrote an escaped element still hold the user's SQL in such a code block."
  [text]
  (let [lines (str/split text #"\n" -1)
        join  #(str/join "\n" (subvec lines %1 %2))]
    ;; `fence` is the number of backticks of the open code block, or nil outside a code block.
    (loop [i 0, plain-start 0, fence nil, acc []]
      (let [flush #(cond-> % (< plain-start i) (conj {:text (join plain-start i)}))]
        (if (>= i (count lines))
          (flush acc)
          (let [[_ run tail] (re-find #"(?s)^(`*)(.*)$" (nth lines i))
                backticks    (count run)
                closes?      (and fence (>= backticks fence) (str/blank? tail))]
            (cond
              closes?          (recur (inc i) plain-start nil acc)
              fence            (recur (inc i) plain-start fence acc)
              (>= backticks 3) (recur (inc i) plain-start backticks acc)
              :else
              (let [{:keys [end section]} (scan-at lines i)]
                (cond
                  section (recur (inc end) (inc end) nil (conj (flush acc) (assoc section :text (join i (inc end)))))
                  end     (recur (inc end) plain-start nil acc)
                  :else   (recur (inc i) plain-start nil acc))))))))))

(defn- latest-descriptions
  "A map of each section key to the text of its latest full section in `texts`, which are in message order."
  [texts]
  (reduce (fn [acc text]
            (reduce (fn [acc {:keys [key] :as segment}]
                      (cond-> acc key (assoc key (:text segment))))
                    acc
                    (segments text)))
          {}
          texts))

(defn- short-line
  "The line that replaces `section`. `where` is `:earlier` (in an earlier message) or `:above` (in this text)."
  [{:keys [key label id] :as section} where]
  (if (= [:columns] key)
    (case where
      :earlier "Columns the query can use: the same list as the latest one earlier in this conversation."
      :above   "Columns the query can use: the same list as above in this message.")
    (str label (when-let [entity-name (:name section)] (str " \"" entity-name "\"")) " (ID " id "): "
         (case where
           :earlier "the same description as the latest one earlier in this conversation."
           :above   "described above in this message."))))

(defn shorten-described-sections
  "`viewing-text` with each section replaced by a short line when the request already holds its bytes in the latest
  full section with the same key: the one earlier in `viewing-text` itself, or else the one in `replayed-texts`, the
  message texts that the request replays in order. Every other section and all other text stay as they are."
  [viewing-text replayed-texts]
  (let [latest (latest-descriptions replayed-texts)]
    (loop [[segment & more] (segments viewing-text), printed {}, out []]
      (if-not segment
        (str/join "\n" out)
        (let [{:keys [key text]} segment]
          (cond
            (nil? key)                  (recur more printed (conj out text))
            (= text (get printed key))         (recur more printed (conj out (short-line segment :above)))
            (and (not (contains? printed key))
                 (= text (get latest key)))    (recur more printed (conj out (short-line segment :earlier)))
            :else                              (recur more (assoc printed key text) (conj out text))))))))
