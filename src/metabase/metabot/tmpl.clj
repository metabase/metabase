(ns metabase.metabot.tmpl
  "Simple bag of functions for templating markdown-like strings"
  (:require
   [clojure.string :as str]))

(defn lines
  "Just join lines."
  [& elements]
  (->> elements
       flatten
       (remove nil?)
       (str/join "\n")))

(defn code
  "Render XML-escaped source code in a block with a fresh delimiter, or return nil for nil content."
  ([content] (code content nil))
  ([content lang]
   (when content
     (let [tag     (str "code-" (random-uuid))
           content (-> (str content)
                       (str/replace "&" "&amp;")
                       (str/replace "<" "&lt;")
                       (str/replace ">" "&gt;"))]
       (str "<" tag (when lang (str " language=\"" lang "\"")) ">\n"
            content "\n</" tag ">\n")))))

(defn field
  "`{label}: {value}` or `{label}:\n{value}` if multiline value or skip if no value"
  [label value]
  (cond
    (nil? value)               nil
    (str/includes? value "\n") (str label ":\n" value)
    :else                      (str label ": " value "\n")))

(defn link
  "[{label}]({(join link)}); square brackets are stripped from the label — they
  break markdown link parsing (the label can't contain `]`)"
  [label & bits]
  (format "[%s](%s)" (str/replace (str label) #"[\[\]]" "") (apply str bits)))

(defn markdown-table
  "Render a sequence of maps as a markdown table.

  Arguments:
  - rows: A sequence of maps/vectors/a map with the data to render
  - column-mapping: Either a map of {key \"Header Name\"} or a vector of keys
                    If nil, uses all keys from first row with title-cased headers
  - opts: Optional map with:
    - :value-fn - (fn [key value] string) to format cell values.
                  Defaults to stringifying + escaping pipe characters.

  Example:
    (markdown-table
      [{:name \"foo\" :field_id \"c1\" :type \"string\"}
       {:name \"bar\" :field_id \"c2\" :type \"number\"}]
      {:name \"Field Name\" :field_id \"Field ID\" :type \"Type\"})

  Produces:
    | Field Name | Field ID | Type |
    | ---------- | -------- | ---- |
    | foo | c1 | string |
    | bar | c2 | number |"
  ([rows column-mapping]
   (markdown-table rows column-mapping nil))
  ([rows column-mapping {:keys [value-fn]}]
   (when (seq rows)
     (let [columns       (cond
                           (nil? column-mapping)    (keys (first rows))
                           (vector? column-mapping) column-mapping
                           (map? column-mapping)    (keys column-mapping))
           headers       (cond
                           (nil? column-mapping)    (map #(-> % name (str/replace "_" " ") str/capitalize) columns)
                           (vector? column-mapping) (map #(-> % name (str/replace "_" " ") str/capitalize) column-mapping)
                           (map? column-mapping)    (map #(get column-mapping %) columns))
           default-fn    (fn [_k v]
                           (if (nil? v)
                             ""
                             (str/replace (str v) "|" "\\|")))
           fmt           (or value-fn default-fn)
           mkline        #(str "| " (str/join " | " %) " |")
           header-row    (mkline headers)
           separator-row (mkline (map #(apply str (repeat (count %) "-")) headers))
           data-rows     (for [row rows]
                           (if (map? row)
                             (mkline (for [col columns] (fmt col (get row col))))
                             (mkline (map fmt columns row))))]
       (str/join "\n" (concat [header-row separator-row] data-rows))))))
