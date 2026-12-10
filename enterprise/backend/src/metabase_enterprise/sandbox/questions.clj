(ns metabase-enterprise.sandbox.questions
  "The checks of the query a sandbox write saves, and the sandbox questions a sandbox read returns."
  (:require
   [metabase-enterprise.sandbox.db :as sandbox.db]
   [metabase-enterprise.sandbox.schema :as sandbox.schema]
   [metabase.collections.core :as collections]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.queries.core :as queries]
   [metabase.util.i18n :refer [tru]]))

(set! *warn-on-reflection* true)

(defn- refusal
  [reason message data]
  (ex-info message (merge {:status-code 400, :reason reason, :error-code (name reason)} data)))

(defn check-no-card-ids
  "Throws a 400 when one of `writes` gives a `card_id`, which a sandbox write no longer takes. A nil `card_id` is
  ignored, as clients written for the old contract send it for a sandbox with no question."
  [writes]
  (when (some (comp some? :card_id) writes)
    (throw (refusal :card-id-replaced
                    (tru "A sandbox write no longer takes card_id. Send the query of the sandbox in query instead, after copying any saved question it uses with POST /api/mt/gtap/copy.")
                    {}))))

(defn- with-database-metadata-provider
  "`query` on the application database metadata provider of its Database, which the queries of one write share while
  a metadata provider cache is bound."
  [query]
  (lib/query (lib-be/application-database-metadata-provider (:database query)) query))

(defn inline-write-query
  "`write` with the snippets, segments and measures of its `:query`, when it gives one, put in their place."
  [write]
  (cond-> write
    (map? (:query write)) (update :query (comp queries/inline-snippets-segments-and-measures
                                               with-database-metadata-provider))))

(defn- check-reached-question
  [cards missing sandbox-id top-id id]
  (let [card (cards id)]
    (cond
      (contains? missing id)
      (throw (refusal :missing-question
                      (tru "The query of the sandbox uses question {0}, which does not exist." id)
                      {:card-id id}))

      (not (queries/sandbox-question? card))
      (throw (refusal :foreign-reference
                      (tru "The query of the sandbox uses question {0}, which is not a sandbox question. Copy it with POST /api/mt/gtap/copy and use the copy." id)
                      {:card-id id}))

      (not (or (nil? (:sandbox_id card)) (= sandbox-id (:sandbox_id card))))
      (throw (refusal :foreign-reference
                      (tru "The query of the sandbox uses question {0}, which belongs to another sandbox." id)
                      {:card-id id}))

      (= id top-id)
      (throw (refusal :circular-reference
                      (tru "The query of the sandbox uses its own question {0}." id)
                      {:card-id id})))))

(defn- check-one-copy-of-each-original
  [cards ids]
  (when-let [[source copies] (first (filter #(< 1 (count (val %)))
                                            (group-by :source_question_id
                                                      (filter :source_question_id (keep cards (sort ids))))))]
    (throw (refusal :duplicate-snapshot
                    (tru "The query of the sandbox uses questions {0}, which are all copies of question {1}. It can use only one of them. When you copy a question with POST /api/mt/gtap/copy, give the copies that the draft already uses in snapshot_ids, so that they are reused."
                         (pr-str (mapv :id copies)) source)
                    {:card-ids (mapv :id copies), :source-question-id source}))))

(defn check-sandbox-questions-collection
  "Throws a 400 with the `:reason` `:no-sandbox-questions` when one of `writes` gives a query and there is no
  Collection of sandbox questions to save it in."
  [writes]
  (when (and (some (comp map? :query) writes)
             (nil? (collections/sandbox-questions-collection-id)))
    (throw (refusal :no-sandbox-questions
                    (tru "The query of a sandbox can only be saved in the main app, not in a remote sync worktree.")
                    {}))))

(defn- check-not-shared
  [cards index->reached]
  (when-let [id (->> (for [[i ids] index->reached, id ids :when (nil? (:sandbox_id (cards id)))] [id i])
                     (group-by first)
                     (filter #(< 1 (count (val %))))
                     (map key)
                     sort
                     first)]
    (throw (refusal :foreign-reference
                    (tru "Two sandboxes use question {0}; each sandbox needs its own copy." id)
                    {:card-id id}))))

(defn reached-question-ids
  "The ids of the Cards that the queries of `writes` read at any depth, following the references of sandbox questions."
  [writes]
  (-> (into #{} (comp (map :query) (filter map?) (mapcat lib/all-source-card-ids)) writes)
      vec
      queries/reached-questions
      :cards
      keys
      vec))

(defn check-question-references
  "Throws a 400 with a `:reason` unless the query of each of `writes` that gives one reads, at any depth:

  - only sandbox questions that its Sandbox owns or that no Sandbox uses
  - not the top sandbox question of its own Sandbox
  - at most one copy of each original
  - no sandbox question that no Sandbox uses and that another of `writes` also reads

  `id->stored` holds the stored Sandboxes of the writes with an `:id`. Returns the ids of the sandbox questions the
  query of each such write reads at any depth, by the index of the write."
  [writes id->stored]
  (let [index->direct  (into (sorted-map)
                             (keep-indexed (fn [i {:keys [query]}]
                                             (when (map? query)
                                               [i (set (lib/all-source-card-ids query))])))
                             writes)
        {:keys [cards refs missing]} (queries/reached-questions (vec (into #{} cat (vals index->direct))))
        index->reached (update-vals index->direct #(queries/reach refs %))]
    (doseq [[i reached] index->reached
            :let  [sandbox-id (:id (nth writes i))
                   top-id     (:card_id (id->stored sandbox-id))]
            id    (sort reached)]
      (check-reached-question cards missing sandbox-id top-id id))
    (doseq [[_ reached] index->reached]
      (check-one-copy-of-each-original cards reached))
    (check-not-shared cards index->reached)
    index->reached))

(defn- remapped-column-missing?
  [query target]
  (when (sequential? target)
    (let [[kind ref opts] target
          stage-number    (or (:stage-number opts) -1)]
      (and (= :dimension kind)
           (sequential? ref)
           (= :field (first ref))
           (nil? (lib/find-column-for-legacy-ref query stage-number ref (lib/filterable-columns query stage-number)))))))

(defn check-remapping-columns
  "Throws a 400 with the `:reason` `:missing-remapping-column` when, for one of `writes` that gives a query or
  attribute remappings, a remapping targets a column that the query of the top sandbox question does not return. The
  query and the remappings are those of the write, or the stored ones where it leaves them out. `id->stored` holds the
  stored Sandboxes of the writes with an `:id`. A native query is not checked."
  [writes id->stored]
  (let [stored  (fn [write] (id->stored (:id write)))
        top-ids (into [] (comp (remove #(contains? % :query)) (keep (comp :card_id stored)) (distinct)) writes)
        id->top (if (seq top-ids) (sandbox.db/card-rows-by-ids top-ids) {})]
    (doseq [write writes
            :when (or (contains? write :query) (contains? write :attribute_remappings))
            :let  [query      (if (contains? write :query)
                                (:query write)
                                (not-empty (:dataset_query (id->top (:card_id (stored write))))))
                   remappings (sandbox.schema/normalize-attribute-remappings
                               (if (contains? write :attribute_remappings)
                                 (:attribute_remappings write)
                                 (:attribute_remappings (stored write))))]
            :when (and (map? query) (seq remappings))
            :let  [query (with-database-metadata-provider query)]
            :when (not (lib/native-only-query? query))
            [attribute target] (sort-by key remappings)
            :when (remapped-column-missing? query target)]
      (throw (refusal :missing-remapping-column
                      (tru "The attribute {0} is remapped to a column that the query of the sandbox does not return."
                           attribute)
                      {:attribute attribute})))))

(defn- question-node
  [card question-ids]
  {:id                 (:id card)
   :name               (:name card)
   :type               (:type card)
   :source_question_id (:source_question_id card)
   :copied_at          (:created_at card)
   :query              (some-> (not-empty (:dataset_query card)) lib/prepare-for-serialization)
   :question_ids       (vec (sort question-ids))})

(defn question-nodes
  "The API form of each of the sandbox questions `cards`, each with the ids of the questions it reads directly."
  [cards]
  (mapv #(question-node % (queries/question-references %)) cards))

(defn- tree-order
  [refs top-id]
  (loop [order [], seen #{}, stack [top-id]]
    (if-let [id (peek stack)]
      (if (contains? seen id)
        (recur order seen (pop stack))
        (recur (conj order id) (conj seen id) (into (pop stack) (reverse (sort (refs id))))))
      order)))

(defn- sandbox-questions
  [top owned]
  (if top
    (let [cards (into {(:id top) top} (map (juxt :id identity)) owned)
          refs  (into {} (map (fn [[id card]] [id (filter cards (queries/question-references card))])) cards)]
      (mapv #(question-node (cards %) (refs %)) (tree-order refs (:id top))))
    []))

(defn assoc-questions
  "`sandboxes` with `:questions`, the API form of the sandbox questions of each: its card, the top sandbox question,
  first, then each sandbox question it reads at any depth, each before the questions it reads, all read together."
  [sandboxes]
  (let [card-ids    (into [] (comp (keep :card_id) (distinct)) sandboxes)
        tops        (if (seq card-ids) (sandbox.db/card-rows-by-ids card-ids) {})
        sandbox-ids (into [] (keep :id) sandboxes)
        owned       (if (seq sandbox-ids)
                      (group-by :sandbox_id (sandbox.db/sandbox-questions-of-sandboxes sandbox-ids))
                      {})]
    (mapv (fn [{:keys [id card_id] :as sandbox}]
            (assoc sandbox :questions (sandbox-questions (tops card_id) (owned id))))
          sandboxes)))
