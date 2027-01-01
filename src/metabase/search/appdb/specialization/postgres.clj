(ns metabase.search.appdb.specialization.postgres
  (:require
   [clojure.string :as str]
   [honey.sql.pg-ops]
   [metabase.search.appdb.specialization.api :as specialization]
   [metabase.search.db :as search.db]
   [metabase.search.util :as search.util]))

(defmethod specialization/table-schema :postgres [base-schema]
  (into [[:id :bigint [:primary-key] :generated-by-default-as-identity]
         [:search_vector :tsvector :not-null]
         [:with_native_query_vector :tsvector :not-null]]
        base-schema))

;; TODO I strongly suspect that there are more indexes that would help performance, we should examine EXPLAIN.
;; Another idea to try, is using a tsvector for all the non-range filter fields.
(defmethod specialization/post-create-statements :postgres [prefix table-name]
  (mapv
   (fn [template] (format template prefix table-name))
   ["CREATE UNIQUE INDEX IF NOT EXISTS %s_identity_idx ON %s (model, model_id)"
    "CREATE INDEX IF NOT EXISTS %s_tsvector_idx ON %s USING gin (search_vector)"
    "CREATE INDEX IF NOT EXISTS %s_native_tsvector_idx ON %s USING gin (with_native_query_vector)"
    ;; Spam all the indexes for now, let's see if they get used on Stats / Ephemeral envs.
    "CREATE INDEX IF NOT EXISTS %s_model_archived_idx ON %s (model, archived)"
    "CREATE INDEX IF NOT EXISTS %s_archived_idx ON %s (archived)"]))

(defmethod specialization/batch-delete! :postgres
  [conn table model ids where]
  (search.db/delete-index-batch! conn table model ids where))

(defmethod specialization/batch-upsert! :postgres
  ([table entries] (specialization/batch-upsert! nil table entries))
  ([conn table entries]
   (search.db/postgres-batch-upsert! conn table entries nil)))

(defmethod specialization/batch-upsert-unless-newer! :postgres
  [conn table entries since]
  (search.db/postgres-batch-upsert! conn table entries since))

(defn- query-source [term]
  (let [language (search.util/tsv-language)
        expr     [:lift (search.util/to-tsquery-expr term)]
        query    [:to_tsquery [:literal language] expr]]
    ;; A language dictionary can discard the entire prefix as a stop word. Only retry a single
    ;; unquoted word, against the unstemmed terms we already index at weight D.
    (if (and (not= language "simple") (re-matches #"[\p{L}\p{N}_]+" (str/trim (or term ""))))
      (let [prefix [:case
                    [:= [:cast query :text] ""] [:to_tsquery [:literal "simple"] expr]
                    :else query]]
        [^:allow-subquery {:select [[prefix :query]]} :parsed])
      [query :query])))

(defmethod specialization/base-query :postgres
  [active-table search-term search-ctx select-items]
  {:select select-items
   :from   [[active-table :search_index]]
   ;; Using a join allows us to share the query expression between our SELECT and WHERE clauses.
   ;; the text-search config name is a `regconfig`, not a value: as a `?` parameter Postgres cannot resolve the
   ;; overload, so it has to be a real SQL literal
   :join   [(query-source search-term) [:= 1 1]]
   :where  (if (str/blank? search-term)
             [:= [:inline 1] [:inline 1]]
             [honey.sql.pg-ops/atat
              (if (:search-native-query search-ctx)
                :with_native_query_vector
                :search_vector)
              :query])})

(defmethod specialization/extra-entry-fields :postgres [entity]
  {:search_vector
   (cond-> [:||
            (search.util/weighted-tsvector "A" (or (:name entity) ""))
            (search.util/weighted-tsvector "B" (or (:searchable_text entity) ""))]
     ;; if stemming is not in a 'simple' mode, let's include non-stemmed words so that when your partially typed word
     ;; is not matching any stem you still have something to match; see tests for #60649
     (not= (search.util/tsv-language) "simple")
     (conj (search.util/weighted-tsvector "D" (or (:searchable_text entity) "") "simple")))

   :with_native_query_vector
   (cond-> [:||
            (search.util/weighted-tsvector "A" (or (:name entity) ""))
            (search.util/weighted-tsvector "B" (str/join " " (keep entity [:searchable_text :native_query])))]
     (not= (search.util/tsv-language) "simple")
     (conj (search.util/weighted-tsvector "D" (or (:searchable_text entity) "") "simple")))})

;; See https://www.postgresql.org/docs/current/textsearch-controls.html#TEXTSEARCH-RANKING
;;  0 (the default) ignores the document length
;;  1 divides the rank by 1 + the logarithm of the document length
;;  2 divides the rank by the document length
;;  4 divides the rank by the mean harmonic distance between extents (this is implemented only by ts_rank_cd)
;;  8 divides the rank by the number of unique words in document
;; 16 divides the rank by 1 + the logarithm of the number of unique words in document
;; 32 divides the rank by itself + 1
(def ^:private ts-rank-normalization 0)

;; The order here is {D, C, B, A} - but see the link to the docs up there ^
;; A is the entity title
;; B is all searchable text
;; D is backup text with 'simple' stemmer, so it's not used in scoring, but mostly for completion
(def ^:private ts-rank-weights "{0, 0.2, 0.4, 1.0}")

(defmethod specialization/text-score :postgres
  [_search-ctx]
  ;; the weights are a `float4[]` literal; a `?` parameter leaves the `ts_rank` overload unresolvable
  [:ts_rank [:literal ts-rank-weights] :search_vector :query [:inline ts-rank-normalization]])

(defmethod specialization/view-count-percentile-query :postgres
  [index-table p-value]
  (let [expr [:percentile-cont :view_count p-value]]
    {:select   [:search_index.model [expr :vcp]]
     :from     [[index-table :search_index]]
     :group-by [:search_index.model]
     :having   [:is-not expr nil]}))

(defmethod specialization/analyze-table! :postgres
  [table-name]
  (search.db/analyze-search-index-table! table-name))

(defmethod specialization/index-size-estimate :postgres
  [table-name]
  ;; Use the planner's row estimate (pg_class.reltuples) instead of a full count(*). reltuples/relpages are
  ;; only populated by ANALYZE/VACUUM, so right after a rebuild the estimate may be stale — return nil in
  ;; that window and let the caller skip the metric rather than doing a full table scan.
  (let [{:keys [reltuples relpages]} (search.db/pg-class-estimate (name table-name))]
    (when (and relpages (pos? relpages) reltuples (nat-int? (long reltuples)))
      (long reltuples))))
