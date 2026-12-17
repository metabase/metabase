(ns metabase.metabot.toolkit.native-sql
  "Whether a query that an agent or client hands over holds native SQL, read from the payload as it arrived.

  MCP and Metabot both take queries they cannot trust to be MBQL: base64 handles, continuation tokens, stored state,
  and query maps the model wrote.
  Both refuse SQL in them or check it separately, so both need one answer to whether a payload holds any.
  This namespace gives it without normalizing the payload first, so it stays total and fails closed."
  (:require
   [clojure.string :as str]
   [metabase.util :as u]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(defn key-token
  "The name of keyword or string `x` as the query normalizer reads it: namespace kept, lowercased, `_` read as `-`.
  Returns nil for anything else."
  [x]
  ;; The QP normalizer canonicalizes keys case-insensitively and treats `_` and `-` alike: `:SOURCE_QUERY`,
  ;; `:Source-Query` and `:source-query` all reach the query processor as the same edge. Matching them case-exactly
  ;; would let a caller walk past the scan by changing the spelling of a key.
  (when (or (keyword? x) (string? x))
    (-> x u/qualified-name u/lower-case-en (str/replace \_ \-))))

(defn- tokenized-entries
  "`node`'s entries as `[token value]` pairs, without the keys that are neither keyword nor string."
  [node]
  ;; A seq rather than a map, so a node with two spellings of one edge (`:source-query` and `"source_query"`) has both
  ;; scanned instead of one shadowing the other.
  (keep (fn [[k v]] (when-let [t (key-token k)] [t v])) node))

(defn native-marker?
  "True when `node` is a map that marks native SQL.
  The markers are a non-nil `native` query body, a legacy `type: native`, and an MBQL 5 `mbql.stage/native` `lib/type`.
  Keys and values are read through [[key-token]], so keyword and string forms, casing and `_`/`-` spelling all count."
  [node]
  (boolean
   (and (map? node)
        (some (fn [[t v]]
                (case t
                  "native"   (some? v)
                  "type"     (= "native" (key-token v))
                  "lib/type" (= "mbql.stage/native" (key-token v))
                  false))
              (tokenized-entries node)))))

(def ^:private seq-edges
  "Query-nesting edges whose value is a sequence of stage or join maps, as [[key-token]]s."
  #{"joins" "stages"})

(def ^:private map-edges
  "Query-nesting edges whose value is a nested stage or query map, as [[key-token]]s."
  #{"query" "source-query"})

(defn- try-decode-json
  "`s` parsed as JSON, or nil when it does not parse."
  [s]
  (try
    (json/decode s true)
    (catch Exception _ nil)))

(defn- marker-anywhere?
  "True when a native-SQL marker appears in any map within `node`."
  [node]
  (boolean (some native-marker? (tree-seq coll? seq node))))

(defn native-query?
  "True when `query-map`, a decoded query from outside, holds native SQL anywhere along its query-nesting structure.
  That covers a legacy native query, a legacy nested `:source-query` with `:native`, and an MBQL 5 native stage,
  including inside joins and nested joins.
  Never throws: a malformed value on a nesting edge is scanned whole, so a marker buried in junk still counts."
  [query-map]
  ;; Only the nesting edges are followed, not the whole tree: `:expressions` and `:template-tags` are maps keyed by
  ;; names the caller picks, so a whole-tree scan would call a query native for having a column named `native`.
  ;;
  ;; Deliberately not normalized first. `lib-be/normalize-query` swallows its own failures and returns `{}`, and it
  ;; needs the database's metadata, so a normalize-then-inspect check reports "not native" for anything it cannot
  ;; parse or look up. Matching raw markers keeps this total and independent of app DB state.
  (letfn [(scan-map [node]
            (if-not (map? node)
              ;; A non-map where a stage or query map belongs (e.g. `{:stages [1]}`) is junk.
              (marker-anywhere? node)
              (or (native-marker? node)
                  (boolean (some (fn [[t v]]
                                   (cond
                                     (seq-edges t) (scan-edge v sequential? #(some scan-map %))
                                     (map-edges t) (scan-edge v map? scan-map)
                                     :else         false))
                                 (tokenized-entries node))))))
          ;; `:stages` and `:joins` hold a sequence of maps, `:query` and `:source-query` a map. A JSON string is
          ;; decoded first: `POST /api/dataset/:export-format` accepts `query` that way and decodes it in Malli, after
          ;; the route middleware that calls this has already read the raw string. Sequence edges are decoded too, so
          ;; that no edge has a shape the scan cannot see.
          ;;
          ;; Anything of the wrong shape, decoded or not, falls back to [[marker-anywhere?]]. A string that is not
          ;; JSON holds no marker, since `tree-seq` does not enter text.
          (scan-edge [node expected? scan]
            (let [node (cond-> node (string? node) try-decode-json)]
              (cond
                (nil? node)      false
                (expected? node) (boolean (scan node))
                :else            (marker-anywhere? node))))]
    (scan-map query-map)))

(defn native-anywhere?
  "True when a native-SQL marker appears in any map within `query-map`, including inside a JSON string on a
  query-nesting edge.
  Wider than [[native-query?]], which it covers: it also counts an expression or template tag named `native`."
  [query-map]
  ;; For a check that only decides whether to withhold a query, where a false positive hides a query and a false
  ;; negative shows SQL. Keys are walked as well as values, as `tree-seq` does in [[native-query?]]'s fallback.
  (letfn [(walk [node]
            (cond
              (map? node)  (or (native-marker? node)
                               (some (fn [[k v]]
                                       (let [t (key-token k)]
                                         (or (walk k)
                                             (walk (cond-> v
                                                     (and (string? v) (or (seq-edges t) (map-edges t)))
                                                     try-decode-json)))))
                                     node))
              (coll? node) (some walk node)
              :else        false))]
    (boolean (walk query-map))))
