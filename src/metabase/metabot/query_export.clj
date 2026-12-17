(ns metabase.metabot.query-export
  "Whether a query Metabot is about to put in front of the model may be shown at all, and in what
  form. Rendering one resolves table and field ids to names through an unfiltered metadata
  provider, so the permission check in [[metabase.metabot.tools.shared.content-store]] runs first
  and this namespace turns its answer into the text the caller renders."
  (:require
   [metabase.agent-lib.native-sql :as native-sql]
   [metabase.metabot.tools.shared.content-store :as shared.content-store]
   [metabase.metabot.tools.shared.llm-shape :as llm-shape]
   [metabase.metabot.util :as metabot.u]))

(set! *warn-on-reflection* true)

(defn- holds-native-marker?
  "Whether `query` holds native SQL along its nesting edges, JSON-encoded ones included, or a native-SQL marker
  anywhere else in it."
  [query]
  ;; Deliberately wider than [[native-sql/native-query?]]: this only decides whether to withhold a query whose
  ;; permissions could not be checked, so a false positive costs a hidden query and a false negative leaks SQL.
  (boolean (or (native-sql/native-query? query)
               (some native-sql/native-marker? (tree-seq coll? seq query)))))

(defn export->text
  "Render what [[shared.content-store/query-for-export]] returned, through `store`.
  Nil when the permission check could not be made and the query is native: a structured query still
  prints then, resolving nothing, but native SQL spells its table and column names out in the text."
  [{:keys [query mp unchecked?]} store]
  (when-not (and unchecked? (holds-native-marker? query))
    (llm-shape/export-gated-query-for-llm query mp store)))

(defn- source-query-text
  "A transform's stored source query as the model should see it, or nil when it must not be shown
  at all. Rendering happens here so it uses the query and provider the permission check already
  produced, rather than normalizing and resolving a second time."
  [query]
  (when-let [{:keys [query mp unchecked?] :as export} (shared.content-store/query-for-export query false)]
    (cond
      ;; A cleared query renders the way it always has: native SQL verbatim, anything else through
      ;; the provider the check already built.
      mp         (or (metabot.u/extract-sql-content query)
                     (llm-shape/export-gated-query-for-llm query mp shared.content-store/default-store))
      unchecked? (export->text export shared.content-store/default-store)
      ;; Nothing to check: no database, or the database is gone and its metadata with it. An
      ;; orphaned transform still shows its source, which is what admins repair it from.
      :else      (llm-shape/transform-query->text query))))

(defn transform-with-exportable-source
  "Render a transform's stored source query for the model, or withhold it.
  The query is withheld when the current user may not run it, or when the permission check could
  not be made and the query is native. The rest of the transform stays readable either way."
  [transform]
  (if-let [text (source-query-text (get-in transform [:source :query]))]
    (assoc-in transform [:source :query] text)
    (update transform :source dissoc :query)))
