(ns metabase.lib-be.raw-query
  "Scans of a query for checks that must not miss anything: whether it holds native SQL, its database, and the ids of
  the entities it names.

  MCP and Metabot both take queries they cannot trust to be MBQL: base64 handles, continuation tokens, stored state,
  and query maps the model wrote.
  The native SQL and database scans read such a payload as it arrived, without normalizing it, so they answer for
  malformed ones too."
  (:refer-clojure :exclude [some])
  (:require
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.util.json :as json]
   [metabase.util.performance :refer [some]]))

(set! *warn-on-reflection* true)

(defn- key-token
  "The name of keyword or string `x` as the query normalizer reads it: namespace kept, lowercased, `_` read as `-`.
  Returns nil for anything else."
  [x]
  ;; The QP normalizer canonicalizes keys case-insensitively and treats `_` and `-` alike: `:SOURCE_QUERY`,
  ;; `:Source-Query` and `:source-query` all reach the query processor as the same edge. Matching them case-exactly
  ;; would let a caller walk past the scan by changing the spelling of a key.
  (when (or (keyword? x) (string? x))
    (lib.schema.common/kebab-key-name x)))

(defn- tokenized-entries
  "`node`'s entries as `[token value]` pairs, without the keys that are neither keyword nor string."
  [node]
  ;; A seq rather than a map, so a node with two spellings of one edge (`:source-query` and `"source_query"`) has both
  ;; scanned instead of one shadowing the other.
  (keep (fn [[k v]] (when-let [t (key-token k)] [t v])) node))

(defn- native-marker?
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

(defn raw-native-query?
  "True when `query-map`, a decoded query from outside, holds native SQL anywhere along its query-nesting structure.
  That covers a legacy native query, a legacy nested `:source-query` with `:native`, and an MBQL 5 native stage,
  including inside joins and nested joins.
  Never throws: a malformed value on a nesting edge is scanned whole, so a marker buried in junk still counts."
  [query-map]
  ;; Only the nesting edges are followed, not the whole tree: `:expressions` and `:template-tags` are maps keyed by
  ;; names the caller picks, so a whole-tree scan would call a query native for having a column named `native`.
  ;;
  ;; Deliberately not normalized first. By default [[metabase.lib-be.models.transforms/normalize-query]] returns `{}`
  ;; for anything it cannot parse, so a normalize-then-inspect check would call such a payload "not native"; strict
  ;; mode throws instead, which still leaves the caller without an answer. Some callers also run before the request
  ;; body is decoded. Once a query has been normalized, ask `lib/any-native-stage?` instead.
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

(defn raw-native-anywhere?
  "True when a native-SQL marker appears in any map within `query-map`, including inside a JSON string on a
  query-nesting edge.
  Wider than [[raw-native-query?]], which it covers: it also counts an expression or template tag named `native`."
  [query-map]
  ;; For a check that only decides whether to withhold a query, where a false positive hides a query and a false
  ;; negative shows SQL. Keys are walked as well as values, as `tree-seq` does in [[raw-native-query?]]'s fallback.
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

(defn raw-database-id
  "The database id of `query-map`, a decoded query from outside, under any key spelling [[raw-native-query?]] reads."
  [query-map]
  (when (map? query-map)
    (some (fn [[t v]] (when (= "database" t) v)) (tokenized-entries query-map))))

(def ^:private table-id-keys [:source-table :source_table])
(def ^:private card-id-keys [:source-card :source_card :card-id :card_id])
(def ^:private field-id-keys [:source-field])

(defn scan-entity-ids
  "Every Table, Card and Field id that appears in `query`, as `{:table #{} :card #{} :field #{}}`, for a check that must
  not miss one. A Metric ref counts as a Card."
  [query]
  ;; Wider on purpose than `lib/all-field-ids` and its siblings, which leave out the `:source-field` of an implicit
  ;; join and the fields that parameters target.
  (let [ids (fn [ks node] (into #{} (comp (map #(get node %)) (filter pos-int?)) ks))]
    (reduce
     (fn [acc node]
       (cond
         (map? node)
         (-> acc
             (update :table into (ids table-id-keys node))
             (update :card  into (ids card-id-keys node))
             (update :field into (ids field-id-keys node)))

         (and (vector? node) (not (map-entry? node)))
         ;; the id comes second in a legacy ref and third in an MBQL 5 one
         (case (keyword (first node))
           (:field :field-id) (update acc :field into (filter pos-int?) [(nth node 1 nil) (nth node 2 nil)])
           :metric            (update acc :card into (filter pos-int?) [(nth node 1 nil) (nth node 2 nil)])
           acc)

         :else acc))
     {:table #{} :card #{} :field #{}}
     (tree-seq coll? seq query))))
