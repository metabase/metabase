(ns metabase.metabot.util
  (:require
   [clojure.string :as str]
   [metabase.appearance.core :as appearance]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(defn apply-application-name
  "`text` that Metabase ships to the model, with each Metabase that starts a word, inflected forms included, replaced
  by `application-name`, by default the instance's."
  ([text]
   (apply-application-name text (appearance/application-name)))
  ([text application-name]
   (str/replace text #"\bMetabase" (str/re-quote-replacement application-name))))

(defn- safe-case-updater
  [f]
  #(cond-> % (or (string? %) (keyword? %)) f))

(def safe->kebab-case-en
  "Convert strings or keywords to kebab-case."
  (safe-case-updater u/->kebab-case-en))

(def safe->snake_case_en
  "Convert strings or keywords to snake_case"
  (safe-case-updater u/->snake_case_en))

;;; MBQL utils (needed until we erradicate legacy from Metabot module)

(defn extract-sql-content
  "Extract SQL content from a dataset_query map.
  Handles both legacy format and lib/query format."
  [query]
  (or
   ;; Following should be ideally handled by lib functions. However we have test in place that checks this piece
   ;; is able to handle not-normalized mbql5 with e.g. string value for type. Lib functions throw on such input.
   ;;
   ;; Try lib/query format (with stages); stage 0 of a multi-stage query would be partial SQL, so fall through
   (when (= 1 (count (:stages query)))
     (get-in query [:stages 0 :native]))
   ;; Try legacy format
   (get-in query [:native :query])
   ;; orphaned sources skip normalization and keep their JSON string keys
   (when (= 1 (count (get query "stages")))
     (get-in query ["stages" 0 "native"]))
   (get-in query ["native" "query"])))
