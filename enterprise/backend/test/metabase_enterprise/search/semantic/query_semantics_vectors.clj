(ns metabase-enterprise.search.semantic.query-semantics-vectors
  "Frozen embedding vectors for the shared search semantics corpus.

  The semantic tests read these instead of calling a model. After changing a document or query in
  `search/query_semantics.edn`, regenerate the file from a REPL with a local Ollama serving the model:

    (freeze!)"
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [metabase-enterprise.search.semantic.embedding :as semantic.embedding]
   [metabase.search.ingestion :as search.ingestion])
  (:import
   (java.nio ByteBuffer)
   (java.util Base64)))

(set! *warn-on-reflection* true)

(def ^:private resource-path "search/arctic_embed_l_v2_vectors.edn")

(def metadata
  "The model and encoding behind the frozen vectors."
  {:model           "Snowflake/snowflake-arctic-embed-l-v2.0"
   :ollama-model-id "5de93a84837d"
   :dimensions      1024
   :encoding        :float32-be-base64})

(defn document-text
  "The text production embeds for a fixture document indexed as a card."
  [{:keys [name description]}]
  (#'search.ingestion/embeddable-text {:model "card", :name name, :description description}))

(defn query-text
  "The text production embeds for `query`, with the model's own query prefix.
  Matches production only while `ee-embedding-query-prefix` is unset, as in the semantic tests."
  [query]
  (str (#'semantic.embedding/default-query-prefix (:model metadata)) query))

(defn semantic-queries
  "The scenario query and any query rewritten for the semantic engine."
  [{:keys [query comparisons]}]
  (cons query (keep #(get-in % [:alternatives :semantic :query]) comparisons)))

(defn read-vectors
  "Decode the frozen vectors into a map from embedded text to vector."
  []
  (let [{:keys [dimensions encoding vectors]} (-> resource-path io/resource slurp edn/read-string)]
    (when-not (= encoding :float32-be-base64)
      (throw (ex-info "Unexpected vector encoding" {:encoding encoding})))
    (update-vals vectors
                 (fn [^String encoded]
                   (let [buffer (ByteBuffer/wrap (.decode (Base64/getDecoder) encoded))]
                     (when-not (= (.remaining buffer) (* 4 dimensions))
                       (throw (ex-info "Unexpected vector length" {:bytes (.remaining buffer)})))
                     (vec (repeatedly dimensions #(double (.getFloat buffer)))))))))
