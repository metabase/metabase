(ns metabase.search.debug
  "Diagnostics for the search debug API: explain why a given entity does *not* appear in a search query's results.
  See [[diagnose]]."
  (:require
   [metabase.search.config :refer [SearchContext]]
   [metabase.search.engine :as search.engine]
   [metabase.search.impl :as search.impl]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(def ^:private DiagnosisResult
  [:map [:type :keyword] [:details :map]])

(defn- not-searchable-result
  "Engine-independent first stage: does the spec say this row should be indexed at all? `nil` means it should."
  [expected-model expected-id]
  (case (search.ingestion/indexable-row? expected-model expected-id)
    :no-spec   {:type :not-searchable :details {:reason :no-spec :search-model expected-model}}
    :not-found {:type :not-searchable :details {:reason :does-not-exist :search-model expected-model}}
    :excluded  {:type :not-searchable :details {:reason :excluded-by-where :search-model expected-model}}
    :indexable nil))

(def ^:private permission-exclusions
  "`:excluded-by` keys that mean an *access-control* denial rather than a query filter the user chose. Engines emit
  these under `:filtered`; we promote them to `:not-permitted` so the debug consumer can tell 'you can't see it'
  apart from 'your query excluded it'."
  #{:collection-permissions :table-permissions :permissions})

(defn- split-not-permitted
  "Promote a permission-denial `:filtered` result to `:not-permitted` (see [[permission-exclusions]])."
  [result]
  (cond-> result
    (and (= :filtered (:type result))
         (contains? permission-exclusions (-> result :details :excluded-by)))
    (assoc :type :not-permitted)))

(defn- contains-result?
  [rows expected-model expected-id]
  (boolean (some (fn [row] (and (= expected-model (:model row)) (= expected-id (:id row)))) rows)))

(defn- terminal-result
  "Check the returned page for a candidate.
  Only an engine `:candidate` gets `:would-be-candidate? true`."
  [search-ctx expected-model expected-id {:keys [type details]}]
  (let [candidate? (= :candidate type)
        details    (cond-> details candidate? (assoc :would-be-candidate? true))]
    (if (contains-result? (:data (search.impl/search search-ctx)) expected-model expected-id)
      {:type :matched, :details details}
      {:type    :ranked-out
       :details (assoc details :note (if candidate?
                                       "passes all stages; ranked below the result/distance limit"
                                       "Absent from the page after vector floor selection and ranking."))})))

(defn- fallback-result
  "Check whether fallback put the row on the requested page or elsewhere in the ranked results."
  [search-ctx expected-model expected-id details]
  (let [ranked (search.impl/ranked-results search-ctx)
        page   (search.impl/paginate-results search-ctx ranked)]
    {:type (cond
             (contains-result? page expected-model expected-id)   :matched
             (contains-result? ranked expected-model expected-id) :ranked-out
             :else                                                :not-matching)
     :details details}))

(mu/defn diagnose :- DiagnosisResult
  "Explain why `expected-model`/`expected-id` does not appear in the results of the search described by `search-ctx`.
  Returns `{:type ..., :details ...}` for the *first* disqualifying stage, in this precedence order:

  - `:not-searchable`     the spec says this row should not be indexed (no spec, or its `:where` excludes it).
  - `:missing-from-index` the spec would index it, but it is absent from the resolved engine's active index.
  - `:not-permitted`      present in the index but excluded by an access-control check (the user can't see it).
  - `:filtered`           present in the index but excluded by a structural filter the query chose
                          (archived, collection scope, created-by, models, …) — everything except the match.
  - `:not-matching`       passes the filters but does not match the fulltext/semantic query.
  - `:matched`            present in the returned page.
  - `:ranked-out`         absent from the page after candidate selection and ranking.

  When the semantic engine reports `:not-matching` and fallback is eligible, check for a fallback match.
  A row absent from the semantic index still reports `:missing-from-index`.

  Permission checks run from `search-ctx`'s `:current-user-id` perspective, so callers can diagnose on behalf of
  another user (see the `for_user_id` parameter of the API). The engine-owned stages (`:missing-from-index`,
  `:filtered`/`:not-permitted`, `:not-matching`, `:candidate`, `:needs-ranked-search`, `:needs-fallback-check`) come
  from [[metabase.search.engine/diagnose]]. This function decides the engine-independent stages. `:details` always
  carries the resolved engine. `:not-searchable` reflects current spec/DB truth, so it wins even if a stale index row
  lingers."
  [search-ctx        :- SearchContext
   expected-model    :- ms/NonBlankString
   expected-id       :- pos-int?]
  (let [engine-details {:resolved-engine (:search-engine search-ctx)
                        :default-engine  (search.engine/default-engine)}
        result         (or (not-searchable-result expected-model expected-id)
                           (let [r (split-not-permitted
                                    (search.engine/diagnose search-ctx expected-model expected-id))]
                             (case (:type r)
                               (:candidate :needs-ranked-search) (terminal-result search-ctx expected-model expected-id r)
                               :needs-fallback-check (fallback-result search-ctx expected-model expected-id (:details r))
                               r)))]
    (update result :details merge engine-details)))
