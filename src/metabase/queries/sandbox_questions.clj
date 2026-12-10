(ns metabase.queries.sandbox-questions
  "Copying saved questions into sandbox questions: a copy of each question and of every question it reads, with each
  reference repointed at the copy, and the snippets, segments and measures they use inlined."
  (:require
   [clojure.set :as set]
   [medley.core :as m]
   [metabase.collections.core :as collections]
   [metabase.graph.core :as graph]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.queries.db :as queries.db]
   [metabase.queries.models.card :as card]
   [metabase.queries.schema :as queries.schema]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn refusal
  "An `ex-info` that the API answers with a 400 carrying `reason`, a keyword, also as its `:error-code`. `data` is
  merged into its data; `cause` is optional."
  ([reason message data]
   (refusal reason message data nil))
  ([reason message data cause]
   (ex-info message (merge {:status-code 400, :reason reason, :error-code (name reason)} data) cause)))

;;; ------------------------------------------------ Snippets ------------------------------------------------------

;; A template is a vector of SQL strings, `{:tag name}` and `{:optional template}`, with no two strings adjacent.

(defn- parse-sql [sql]
  (try
    (lib/parse-parameters sql)
    (catch ExceptionInfo e
      (throw (refusal :malformed-template (ex-message e) {} e)))))

(defn- join-strings [template]
  (reduce (fn [joined token]
            (cond
              (not (string? token))   (conj joined token)
              (= "" token)            joined
              (string? (peek joined)) (conj (pop joined) (str (peek joined) token))
              :else                   (conj joined token)))
          []
          template))

(declare expanded-template)

(defn- snippet-template [query {:keys [expanding expansions] :as ctx} tag-name->tag tag-name snippet-id]
  (when (contains? expanding snippet-id)
    (throw (refusal :circular-snippet
                    (tru "Snippet {0} refers to itself." (str "{{" tag-name "}}"))
                    {:tag-name tag-name, :snippet-id snippet-id})))
  (when (> (vswap! expansions inc) lib/max-snippet-expansions)
    (throw (refusal :snippet-limit (tru "This query uses too many snippets.") {})))
  (let [snippet (or (lib.metadata/native-query-snippet query snippet-id)
                    (throw (refusal :missing-snippet
                                    (tru "The snippet of {0} does not exist." (str "{{" tag-name "}}"))
                                    {:tag-name tag-name, :snippet-id snippet-id})))]
    (expanded-template query (update ctx :expanding conj snippet-id) tag-name->tag (parse-sql (:content snippet)))))

(defn- tag-template [query ctx tag-name->tag tag-name]
  (let [{tag-type :type, :keys [snippet-id]} (get tag-name->tag tag-name)]
    (cond
      (and (= tag-type :snippet) snippet-id)
      (snippet-template query ctx tag-name->tag tag-name snippet-id)

      (or (= tag-type :snippet) (re-find #"^snippet:" tag-name))
      (throw (refusal :missing-snippet
                      (tru "{0} names no snippet." (str "{{" tag-name "}}"))
                      {:tag-name tag-name}))

      ;; A card tag in a snippet that the query does not define would point at an ordinary question once the tags
      ;; are read from the inlined SQL again.
      (and (nil? tag-type) (re-find #"^#" tag-name))
      (throw (refusal :undefined-card-tag
                      (tru "{0} names a question the query does not define." (str "{{" tag-name "}}"))
                      {:tag-name tag-name}))

      :else
      [{:tag tag-name}])))

(defn- has-tag? [template]
  (some #(or (:tag %) (some-> (:optional %) has-tag?)) template))

;; A snippet always has a value, so an optional clause that holds only snippets is always included.
(defn- optional-template [inner]
  (if (has-tag? inner)
    [{:optional inner}]
    inner))

(defn- expanded-template
  "The template of `parsed` with its snippets expanded. `ctx` holds `:expanding`, the ids of the snippets being
  expanded, and `:expansions`, a volatile count of the snippets expanded so far."
  [query ctx tag-name->tag parsed]
  (join-strings
   (mapcat (fn [token]
             (cond
               (string? token)                    [token]
               (lib/parsed-param? token)          (tag-template query ctx tag-name->tag (:k token))
               (lib/parsed-optional-param? token) (optional-template (expanded-template query ctx tag-name->tag (:args token)))
               :else (throw (refusal :malformed-template
                                     (tru "Unsupported SQL template {0}." (pr-str token))
                                     {}))))
           parsed)))

(defn- template-sql [template]
  (apply str (for [token template]
               (cond
                 (string? token) token
                 (:tag token)    (str "{{" (:tag token) "}}")
                 :else           (str "[[" (template-sql (:optional token)) "]]")))))

(defn- sql-template
  [sql]
  (letfn [(tokens->template [parsed]
            (join-strings (for [token parsed]
                            (cond
                              (string? token)                    token
                              (lib/parsed-param? token)          {:tag (:k token)}
                              (lib/parsed-optional-param? token) {:optional (tokens->template (:args token))}
                              :else                              token))))]
    (try
      (tokens->template (lib/parse-parameters sql))
      (catch ExceptionInfo _
        nil))))

;; Snippet text is spliced in as written, so it can change how the text after it is read: a snippet ending in a
;; comment hides a tag that follows it, and inside an optional clause `]]` or comment text that looks like a tag
;; changes the clause.
(defn- inlined-sql
  [template]
  (let [sql (template-sql template)]
    (when (> (count sql) lib/max-substituted-sql-length)
      (throw (refusal :snippet-limit (tru "This query is too long.") {})))
    (when-not (= template (sql-template sql))
      (throw (refusal :snippet-changes-template
                      (tru "A snippet changes which tags and optional clauses the query has when it is inlined, through a comment or `]]` in its text.")
                      {})))
    sql))

;; `lib/with-native-query` would re-extract the tags from the SQL, so the stage keys are set directly.
(defn- inline-snippets-in-stage [query {tags :template-tags, native :native, :as stage}]
  (let [tag-name->tag (m/index-by #(or (lib/match-and-normalize-tag-name (:name %)) (:name %)) tags)
        parsed        (when (string? native) (parse-sql native))
        snippet-tag?  (fn [tag-name]
                        (or (= :snippet (:type (get tag-name->tag tag-name)))
                            (re-find #"^snippet:" tag-name)))
        other-tags    (into [] (remove #(= :snippet (:type %))) tags)]
    (cond
      (some #(and (lib/parsed-param? %) (snippet-tag? (:k %)))
            (tree-seq #(or (sequential? %) (lib/parsed-optional-param? %))
                      #(if (lib/parsed-optional-param? %) (:args %) %)
                      parsed))
      (assoc stage
             :native        (inlined-sql (expanded-template query {:expanding #{}, :expansions (volatile! 0)} tag-name->tag parsed))
             :template-tags other-tags)

      ;; a snippet tag that the SQL does not use would still count as a snippet that the query reads
      (not= (count other-tags) (count tags))
      (assoc stage :template-tags other-tags)

      :else
      stage)))

(defn- inline-snippets [query]
  (lib/walk-stages query (fn [query _path stage]
                           (when (lib/native-stage? stage)
                             (inline-snippets-in-stage query stage)))))

(defn- inline-segments-and-measures [query]
  (if (lib/native-only-query? query)
    query
    (try
      (qp.preprocess/expand-segments-and-measures query)
      (catch ExceptionInfo e
        (throw (refusal :invalid-segment-or-measure
                        (tru "A segment or measure cannot be inlined: {0}" (ex-message (or (ex-cause e) e)))
                        {}
                        e))))))

(mu/defn inline-snippets-segments-and-measures :- ::lib.schema/query
  "`query` with the content of each snippet, segment and measure it uses put in its place. Cards and metrics stay
  references. Throws a 400 with a `:reason` when one cannot be inlined: `:missing-snippet`, `:circular-snippet`,
  `:malformed-template`, `:snippet-changes-template`, `:undefined-card-tag`, `:snippet-limit` (more snippet expansions or
  a longer SQL than the query processor runs) or `:invalid-segment-or-measure`."
  [query :- ::lib.schema/query]
  (-> query inline-snippets inline-segments-and-measures))

;;; ------------------------------------------------- Copying ------------------------------------------------------

(defn- card-query [{database-id :database_id, query :dataset_query}]
  (lib/query (lib-be/application-database-metadata-provider database-id) query))

(defn- missing-question [id referenced-by]
  (refusal :missing-question
           (if-let [by (get referenced-by id)]
             (tru "Question {0} uses question {1}, which does not exist." by id)
             (tru "Question {0} does not exist." id))
           {:card-id id}))

(defn- read-original [card]
  (try
    (let [query (inline-snippets-segments-and-measures (card-query card))]
      {:card card, :query query, :refs (set (lib/all-source-card-ids query))})
    (catch Exception e
      {:card card, :refs #{}, :error e})
    (catch StackOverflowError e
      {:card card, :refs #{}, :error e})))

(defn- read-originals
  "The originals to copy, by id: `card-ids` and every Card they read at any depth, each as `{:card :query :refs :depth}`,
  its row, its query with snippets, segments and measures inlined, the ids of the Cards that query reads, and how many
  references lead to it from `card-ids`. An original that cannot be copied has an `:error`, the exception, and no
  `:query`: an id no Card has, or a Card whose query cannot be inlined. One read per level.

  The ids in `reused`, originals with a copy to reuse, are neither read nor followed: an original's `:refs` leaves them
  out, and its `:reused-refs` holds those it reads."
  ([card-ids]
   (read-originals card-ids #{}))
  ([card-ids reused]
   (loop [id->original {}, layer (set/difference (set card-ids) reused), referenced-by {}, depth 0]
     (if (empty? layer)
       id->original
       (let [cards        (queries.db/cards-by-ids (vec layer))
             originals    (into {}
                                (map (fn [id]
                                       [id (assoc (if-let [card (cards id)]
                                                    (let [{:keys [refs] :as original} (read-original card)]
                                                      (assoc original
                                                             :refs        (set/difference refs reused)
                                                             :reused-refs (set/intersection refs reused)))
                                                    {:refs #{}, :error (missing-question id referenced-by)})
                                                  :depth depth)]))
                                layer)
             id->original (merge id->original originals)]
         (recur id->original
                (set/difference (into #{} (mapcat :refs) (vals originals)) (set (keys id->original)))
                (into referenced-by (for [[id {:keys [refs]}] originals, ref refs] [ref id]))
                (inc depth)))))))

(defn- reach-layers
  "The ids of `id->original` in layers, each after every id it reads, or `{:cycle ids}` when some read each other in a
  cycle."
  [id->original]
  (loop [layers [], done #{}, left (set (keys id->original))]
    (if (empty? left)
      layers
      (let [layer (into #{} (filter #(set/subset? (get-in id->original [% :refs]) done)) left)]
        (if (empty? layer)
          {:cycle (vec (sort left))}
          (recur (conj layers (vec (sort layer))) (into done layer) (set/difference left layer)))))))

(defn- copy-error
  "The exception that keeps the originals `id->original` from being copied, or nil: the error of the first that has
  one, nearest first and an id no Card has before the others; or that they read each other in a cycle."
  [id->original]
  (or (some->> id->original
               (filter (comp :error val))
               (sort-by (fn [[id {:keys [depth card]}]] [depth (if card 1 0) id]))
               first
               val
               :error)
      (when-let [cycle (:cycle (reach-layers id->original))]
        (refusal :circular-reference
                 (tru "Questions {0} use each other in a cycle." (pr-str cycle))
                 {:card-ids cycle}))))

(defn- copy-layers
  [id->original]
  (when-let [error (copy-error id->original)]
    (throw error))
  (reach-layers id->original))

(defn- copy-parameters
  "The `parameters` of a copy: those of the original, without values taken from a Card."
  [parameters]
  (mapv (fn [parameter]
          (cond-> parameter
            (= "card" (some-> (:values_source_type parameter) name))
            (dissoc :values_source_type :values_source_config)))
        parameters))

(defn- copy-row [{:keys [card query]} copy-ids collection-id creator-id]
  (merge (select-keys card [:name :description :type :display :database_id :table_id :query_type
                            :result_metadata :curated_dimensions])
         {:dataset_query          (lib/replace-card-ids query copy-ids)
          :parameters             (copy-parameters (:parameters card))
          :visualization_settings {}
          :collection_id          collection-id
          :creator_id             (or creator-id (:creator_id card))
          :source_question_id     (:id card)}))

(defn- check-copies
  [copies reused-ids]
  (let [copy-ids (into (set (map :id copies)) reused-ids)]
    (doseq [copy copies]
      (when-let [foreign (first (sort (remove copy-ids (lib/all-source-card-ids (card-query copy)))))]
        (throw (ex-info (tru "Copy {0} still references question {1}." (:id copy) foreign)
                        {:card-id (:id copy), :reference foreign}))))))

(defn- snapshot-copy-row
  [card copy-ids collection-id creator-id]
  (assoc (copy-row {:card card, :query (card-query card)} copy-ids collection-id creator-id)
         :source_question_id (:source_question_id card)))

;;; ------------------------------------------------ Reaching ------------------------------------------------------

(defn question-references
  "The ids of the Cards that the query of `card` reads directly."
  [card]
  (if (seq (:dataset_query card))
    (set (lib/all-source-card-ids (card-query card)))
    #{}))

(mu/defn reached-questions :- [:map
                               [:cards   [:map-of ::lib.schema.id/card ::queries.schema/card]]
                               [:refs    [:map-of ::lib.schema.id/card [:set ::lib.schema.id/card]]]
                               [:missing [:set ::lib.schema.id/card]]]
  "The Cards that the Cards with `card-ids` read at any depth, those Cards included, following the references of
  sandbox questions only: `:cards`, every Card reached, by id; `:refs`, the ids of the Cards that each sandbox
  question reached reads directly, by its id; `:missing`, the ids reached that no Card has. One read per level."
  [card-ids :- [:maybe [:sequential ::lib.schema.id/card]]]
  (loop [cards {}, refs {}, missing #{}, layer (set card-ids)]
    (if (empty? layer)
      {:cards cards, :refs refs, :missing missing}
      (let [found    (queries.db/cards-by-ids (vec layer))
            new-refs (into {}
                           (comp (filter card/sandbox-question?) (map (juxt :id question-references)))
                           (vals found))
            cards    (merge cards found)
            missing  (into missing (remove found) layer)]
        (recur cards
               (merge refs new-refs)
               missing
               (set/difference (into #{} cat (vals new-refs)) (set (keys cards)) missing))))))

(defn reach
  "The ids that `refs`, ids by id as [[reached-questions]] returns them, leads to from `ids`, `ids` included."
  [refs ids]
  (let [ids (set ids)]
    (into ids (graph/transitive (graph/in-memory refs) (vec ids)))))

(defn- replaced-snapshots
  [cards copy-ids]
  (into {}
        (keep (fn [[id card]]
                (when-let [copy-id (and (card/sandbox-question? card)
                                        (get copy-ids (:source_question_id card)))]
                  (when (not= copy-id id)
                    [id copy-id]))))
        cards))

(defn- snapshots-above
  [refs replaced]
  (loop [above #{}]
    (let [above' (into above
                       (keep (fn [[id ids]]
                               (when (and (not (contains? replaced id))
                                          (some #(or (contains? replaced %) (contains? above %)) ids))
                                 id)))
                       refs)]
      (if (= above above')
        above
        (recur above')))))

(defn- create-copies!
  "Creates the Cards of `rows`, copies, and returns them. A copy keeps the result metadata of what it was copied from,
  and has none when that has none and a native query: computing it would run the query."
  [rows]
  (card/create-cards! rows {:writer :cascade}))

(defn- copy-snapshots-above!
  [above cards refs replacements collection-id creator-id]
  (reduce (fn [[copies replacements] layer]
            (let [new (create-copies!
                       (mapv #(snapshot-copy-row (cards %) replacements collection-id creator-id) layer))]
              [(into copies new) (into replacements (map vector layer (map :id new)))]))
          [[] replacements]
          (copy-layers (into {} (map (fn [id] [id {:refs (set/intersection (refs id) above)}])) above))))

(defn- replace-in-draft!
  [draft-query {:keys [cards refs]} copy-ids creator-id]
  (let [replaced              (replaced-snapshots cards copy-ids)
        [copies replacements] (copy-snapshots-above! (snapshots-above refs replaced) cards refs replaced
                                                     (collections/sandbox-questions-collection-id) creator-id)
        query                 (lib/replace-card-ids draft-query (merge copy-ids replacements))
        after                 (:cards (reached-questions (vec (lib/all-source-card-ids query))))
        original              (fn [card] (or (:source_question_id card) [:copy (:id card)]))
        originals             (fn [cards] (into #{} (comp (filter card/sandbox-question?) (map original)) (vals cards)))
        not-in                (fn [cards originals]
                                (into (sorted-set)
                                      (comp (filter card/sandbox-question?) (remove (comp originals original)) (map :id))
                                      (vals cards)))]
    {:copies       copies
     :replacements replacements
     :query        query
     :added        (vec (not-in after (originals cards)))
     :dropped      (vec (not-in cards (originals after)))}))

(defn- reused-snapshots
  "The id of the snapshot to reuse for each original, by the original's id: the sandbox questions among `cards` that
  have a source question. Of two snapshots of one original, which a saved sandbox never holds, the newest."
  [cards]
  (into {}
        (map (juxt :source_question_id :id))
        (sort-by :id (filter #(and (card/sandbox-question? %) (:source_question_id %)) (vals cards)))))

(defn- copy-originals!
  "Copies the Cards with `card-ids` and every Card they read at any depth, apart from the originals in `reused`, the ids
  of the snapshots to reuse by the ids of their originals. Returns `:copies`, those of `card-ids` first in their order,
  and `:copy-ids`, by the original's id, the id of the copy, new or reused, of each of `card-ids` and of each original
  that a new copy reads."
  [card-ids reused creator-id]
  (let [collection-id (or (collections/sandbox-questions-collection-id)
                          (throw (refusal :no-sandbox-questions
                                          (tru "Questions can only be copied into sandbox questions in the main app, not in a remote sync worktree.")
                                          {})))
        id->original  (read-originals (remove reused card-ids) (set (keys reused)))
        layers        (copy-layers id->original)]
    (t2/with-transaction [_conn]
      (let [[copy-ids copies] (reduce (fn [[copy-ids copies] layer]
                                        (let [new (create-copies!
                                                   (mapv #(copy-row (id->original %) copy-ids collection-id creator-id)
                                                         layer))]
                                          [(into copy-ids (map (juxt :source_question_id :id)) new)
                                           (into copies new)]))
                                      [reused []]
                                      layers)
            first-ids         (set (map copy-ids card-ids))]
        (check-copies copies (vals reused))
        {:copies   (-> (into [] (keep (m/index-by :id copies)) (distinct (map copy-ids card-ids)))
                       (into (remove #(first-ids (:id %))) copies))
         :copy-ids (apply dissoc copy-ids (remove (into (set card-ids) (mapcat :reused-refs) (vals id->original))
                                                  (keys reused)))}))))

(mu/defn copy-questions! :- [:map
                             [:copies   [:sequential ::queries.schema/card]]
                             [:copy-ids [:map-of ::lib.schema.id/card ::lib.schema.id/card]]]
  "Copy the Cards with `card-ids`, and every Card they read at any depth through source cards, joins, `{{#card}}` tags
  and metrics, into new sandbox questions that no sandbox uses yet, and return the copies, those of `card-ids` first in
  their order, and `:copy-ids`, the id of the copy of each original by the original's id. Each copy keeps its
  original's name, type and result metadata, records it as its `source_question_id`, references only copies, and has
  the snippets, segments and measures of its original inlined. Nothing runs against a warehouse.

  `opts`:

  - `:creator-id`, the creator of the copies; each copy takes its original's creator by default.
  - `:snapshot-ids`, the snapshots of a draft. They and the snapshots they read at any depth are reused: an original
    that one of them was copied from is not copied again, and a copy that reads it reads that snapshot. Such an
    original, when it is one of `card-ids` or a copy reads it, is in `:copy-ids` with the snapshot's id, and the
    snapshot is not in `:copies`.

  Throws a 400 with a `:reason`, and leaves no copy behind, when a question cannot be copied: `:missing-question`,
  `:circular-reference`, or a reason of [[inline-snippets-segments-and-measures]]; and with `:no-sandbox-questions`
  where there is no Collection of sandbox questions, in a remote sync worktree."
  [card-ids                            :- [:sequential ::lib.schema.id/card]
   {:keys [creator-id snapshot-ids]} :- [:maybe [:map {:closed true}
                                                 [:creator-id   {:optional true} ::lib.schema.id/user]
                                                 [:snapshot-ids {:optional true} [:sequential ::lib.schema.id/card]]]]]
  (copy-originals! card-ids
                   (if (seq snapshot-ids)
                     (reused-snapshots (:cards (reached-questions (vec (distinct snapshot-ids)))))
                     {})
                   creator-id))

(mu/defn reread-originals! :- [:map
                               [:copies       [:sequential ::queries.schema/card]]
                               [:replacements [:map-of ::lib.schema.id/card ::lib.schema.id/card]]
                               [:query        ::lib.schema/query]
                               [:added        [:sequential ::lib.schema.id/card]]
                               [:dropped      [:sequential ::lib.schema.id/card]]]
  "Copy the originals with `original-ids` again, with every Card they read at any depth, as [[copy-questions!]] does, and
  replace their snapshots in `draft-query`, the draft query of a top sandbox question, by the new copies.

  The other snapshots that `draft-query` reaches are reused, apart from those that a snapshot of one of `original-ids`
  reads at any depth. Each sandbox question that `draft-query` reaches and whose original was copied now is replaced by
  that copy. Each sandbox question above a replaced one is replaced by a new copy that reads the replacements. Returns:

  - `:copies`: the new copies, those of `original-ids` first in their order, and those of the sandbox questions above a
    replaced one last;
  - `:replacements`: the id of each replaced question's replacement, by the replaced question's id;
  - `:query`: the draft query, reading the replacements and the copy of each original it read directly;
  - `:added`: the ids of the sandbox questions `:query` reaches that are copies of originals the draft reached through
    no sandbox question;
  - `:dropped`: the ids of the sandbox questions the draft reached whose original `:query` no longer reaches.

  `:creator-id` is the creator of the copies, by default the creator of what each was copied from. Throws, and leaves no
  copy behind, as [[copy-questions!]] does."
  [draft-query          :- ::lib.schema/query
   original-ids         :- [:sequential ::lib.schema.id/card]
   {:keys [creator-id]} :- [:maybe [:map {:closed true}
                                    [:creator-id {:optional true} ::lib.schema.id/user]]]]
  (let [{:keys [cards refs] :as reached} (reached-questions (vec (lib/all-source-card-ids draft-query)))
        original?                        (set original-ids)
        reread                           (reach refs (keep (fn [[id card]]
                                                             (when (and (card/sandbox-question? card)
                                                                        (original? (:source_question_id card)))
                                                               id))
                                                           cards))
        reused                           (reused-snapshots (apply dissoc cards reread))]
    (t2/with-transaction [_conn]
      (let [{:keys [copies copy-ids]} (copy-originals! original-ids reused creator-id)]
        (update (replace-in-draft! draft-query reached (into reused copy-ids) creator-id)
                :copies #(into copies %))))))

;;; ------------------------------------------------ Comparing -----------------------------------------------------

(defn- comparable-query
  "`query` without what differs between two copies of one query: uuids, the metadata provider and template tag ids."
  [query]
  (-> query
      (dissoc :lib/metadata)
      lib/remove-lib-uuids
      (update :stages (partial mapv #(m/update-existing % :template-tags (partial mapv (fn [tag] (dissoc tag :id))))))))

(defn- copy-differs?
  "Whether a copy of `original` taken now would differ in query or type from `stored`, a stored copy of it, each
  reference of the original to a key of `original->stored` being equal to a reference to its value."
  [{:keys [card query]} stored original->stored]
  (or (not= (:type card) (:type stored))
      (not= (comparable-query (lib/replace-card-ids query original->stored))
            (comparable-query (card-query stored)))))

(mu/defn query-of-card? :- :boolean
  "Whether `query`, with its snippets, segments and measures inlined, is the query of `card` with its own inlined,
  apart from uuids and template tag ids. A reference of `card` to a key of `original->copy` is equal to a reference to
  its value. False for a Card whose query cannot be inlined."
  [query          :- ::lib.schema/query
   card           :- ::queries.schema/card
   original->copy :- [:map-of ::lib.schema.id/card ::lib.schema.id/card]]
  (boolean
   (when (seq (:dataset_query card))
     (try
       (= (comparable-query query)
          (comparable-query (lib/replace-card-ids (inline-snippets-segments-and-measures (card-query card))
                                                  original->copy)))
       (catch ExceptionInfo _
         false)))))

(defn- originals-reached
  "The originals among `id->original` that the original with `source-id` reads at any depth, itself included."
  [id->original source-id]
  (select-keys id->original (reach (update-vals id->original :refs) [source-id])))

(def ^:private differences
  [:map {:closed true}
   [:changed [:set ::lib.schema.id/card]]
   [:added   [:set ::lib.schema.id/card]]
   [:dropped [:set ::lib.schema.id/card]]])

(defn- copy-differences
  [copy-id {:keys [cards refs]} id->original]
  (let [id->stored (select-keys cards (reach refs [copy-id]))
        source-id  (:source_question_id (id->stored copy-id))
        _          (when-not source-id
                     (throw (refusal :no-source-question
                                     (tru "Question {0} was not copied from a question." copy-id)
                                     {:card-id copy-id})))
        originals  (originals-reached id->original source-id)
        _          (when-let [error (copy-error originals)]
                     (throw error))
        ;; the top first, so that it keeps its original when another copy claims the same one
        original->stored (into {}
                               (map (juxt :source_question_id :id))
                               (reverse (cons (id->stored copy-id) (vals (dissoc id->stored copy-id)))))]
    {:changed (into #{}
                    (keep (fn [[original-id original]]
                            (when-let [stored (id->stored (original->stored original-id))]
                              (when (copy-differs? original stored original->stored)
                                (:id stored)))))
                    originals)
     :added   (into #{} (remove original->stored) (keys originals))
     :dropped (into #{}
                    (comp (remove (comp originals :source_question_id)) (map :id))
                    (vals id->stored))}))

(mu/defn fresh-copy-differences :- [:map-of
                                    ::lib.schema.id/card
                                    [:or differences [:map {:closed true} [:error (ms/InstanceOfClass Throwable)]]]]
  "How each of the sandbox questions with `copy-ids`, and the Cards it reads at any depth, differ from a copy of its
  source question taken now, by its id. Nothing is copied. Two references are equal when they lead to copies of the
  same original.

  - `:changed`: the ids of the stored copies whose query or type differs from a copy of their source question now
  - `:added`: the ids of the originals the source question reads now and no stored copy was copied from
  - `:dropped`: the ids of the stored copies whose source question the source question no longer reads

  All three are empty when the stored copies equal a copy taken now. A sandbox question that cannot be compared has
  `:error` instead, an exception: a 400 with `:reason` `:no-source-question` when it has no source question, or what
  [[copy-questions!]] would throw for its source question."
  [copy-ids :- [:sequential ::lib.schema.id/card]]
  (let [stored       (reached-questions copy-ids)
        id->original (read-originals (into [] (comp (keep (comp :source_question_id (:cards stored))) (distinct))
                                           copy-ids))]
    (into {}
          (map (fn [copy-id]
                 [copy-id (try
                            (copy-differences copy-id stored id->original)
                            (catch Exception e
                              {:error e})
                            (catch StackOverflowError e
                              {:error e}))]))
          copy-ids)))

(def ^:private snapshot-state
  [:map {:closed true}
   [:state [:enum :current :changed :archived :deleted]]
   [:error {:optional true} [:map {:closed true}
                             [:reason  :keyword]
                             [:message :string]]]])

(defn- live-snapshot-state
  [{source-id :source_question_id, :as snapshot} id->original original->stored]
  (let [error (copy-error (originals-reached id->original source-id))]
    (cond
      error
      {:state :changed, :error {:reason  (:reason (ex-data error) :unexpected-error)
                                :message (or (ex-message error) (str (class error)))}}

      (copy-differs? (id->original source-id) snapshot original->stored)
      {:state :changed}

      :else
      {:state :current})))

(mu/defn snapshot-states :- [:map-of ::lib.schema.id/card snapshot-state]
  "The state of each of `snapshots`, the snapshots of one sandbox, by id. Nothing is copied.

  - `:deleted`: its source question no longer exists, or it has none
  - `:archived`: its source question is archived
  - `:changed`: a copy of its source question taken now would differ in query or type, two references being equal
    when they lead to copies of the same original; or its source question cannot be copied now, the reason
    then given as `:error`, `{:reason :message}`, with `:unexpected-error` for a failure that is not a refusal
  - `:current`: otherwise"
  [snapshots :- [:sequential ::queries.schema/card]]
  (let [id->original     (read-originals (into [] (comp (keep :source_question_id) (distinct)) snapshots))
        original->stored (into {} (map (juxt :source_question_id :id)) snapshots)]
    (into {}
          (map (fn [{id :id, source-id :source_question_id, :as snapshot}]
                 (let [source (:card (get id->original source-id))]
                   [id (cond
                         (nil? source)      {:state :deleted}
                         (:archived source) {:state :archived}
                         :else              (live-snapshot-state snapshot id->original original->stored))])))
          snapshots)))
