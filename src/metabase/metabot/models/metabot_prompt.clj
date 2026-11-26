(ns metabase.metabot.models.metabot-prompt
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.schema :as metabot.schema]
   [metabase.models.interface :as mi]
   [metabase.serialization.core :as serialization]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/MetabotPrompt [_model] :metabot_prompt)

(doto :model/MetabotPrompt
  (derive :metabase/model)
  (derive ::mi/write-policy.superuser)
  (derive :hook/entity-id)
  (derive :hook/timestamped?))

(t2/deftransforms :model/MetabotPrompt
  {:model mi/transform-keyword})

;;; ----------------------------------------------------- Hooks ------------------------------------------------------

(t2/define-before-update :model/MetabotPrompt
  [prompt]
  (let [changes (t2/changes prompt)]
    (when (and (contains? changes :model) (not (contains? changes :card_id)))
      (throw (ex-info (tru "The model of a suggested prompt follows the type of its Card; change the Card instead.") {:status-code 400})))
    prompt))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(defn- card-types-of
  "The map from the ID of each Card of `rows` to its type; the foreign key on `card_id` refuses a row without a Card."
  [rows]
  (let [card-ids (into [] (comp (map :card_id) (distinct)) rows)]
    (if (seq card-ids) (metabot.db/card-types card-ids) {})))

(defn- check-prompt-cards
  "Throws a 400 unless every MetabotPrompt of `rows` satisfies these rules:

  - its Card is of the default worktree, since every worktree shares the prompts"
  [rows]
  (when-let [card-ids (seq (keep :card_id rows))]
    (when-not (metabot.db/default-worktree-cards-exist? card-ids)
      (throw (ex-info (tru "A suggested prompt can only use a Card of the default worktree.") {:status-code 400})))))

(defn- add-prompt-models
  "The MetabotPrompt `rows`, each with the type of its Card as its model, after [[check-prompt-cards]]."
  [rows]
  (check-prompt-cards rows)
  (let [card-types (card-types-of rows)]
    (mapv #(assoc % :model (card-types (:card_id %))) rows)))

(mu/defn create-metabot-prompts! :- [:sequential ::metabot.schema/metabot-prompt]
  "Insert the MetabotPrompt `rows`, each with the type of its Card as its model, in one transaction and return the
  inserted prompts, a row without an existing Card failing on the foreign key."
  [rows :- [:sequential ::metabot.schema/metabot-prompt.create]]
  (mdb/create-batched! :model/MetabotPrompt rows {:before-create add-prompt-models}))

(defn- prepare-prompt-updates
  "The `rows` of the prompts of `id->stored`, the id of a MetabotPrompt and the columns to set, the model of a prompt
  whose Card changes set to the type of the new Card.
  A row that repeats its stored `card_id` keeps the stored model."
  [rows id->stored]
  (check-prompt-cards rows)
  (let [rows         (filterv (comp id->stored :id) rows)
        card-change? (fn [{:keys [id] :as row}]
                       (not= (:card_id row) (:card_id (id->stored id))))
        card-types   (card-types-of (filter card-change? (filter :card_id rows)))]
    (mapv (fn [{:keys [id card_id] :as row}]
            (cond-> row
              ;; A SerDes import repeats the stored Card. Deriving the model again for it would change the model
              ;; without the Card once the Card changed type, which the before-update hook refuses. Carrying the stored
              ;; model, rather than none, keeps the last row for a prompt consistent when a batch repeats the prompt.
              card_id (assoc :model (if (card-change? row)
                                      (card-types card_id)
                                      (:model (id->stored id))))))
          rows)))

(mu/defn update-metabot-prompts! :- :nil
  "Apply the changes in each of `rows`, the id of a MetabotPrompt and the columns to set, in one transaction, setting
  the model of a prompt whose Card changes to the type of the new Card, a missing Card failing on the foreign key."
  [rows :- [:sequential ::metabot.schema/metabot-prompt.update]]
  (mdb/update-batched! :model/MetabotPrompt rows {:before-update prepare-prompt-updates}))

(mu/defn delete-metabot-prompts! :- :nil
  "Delete the MetabotPrompts with `prompt-ids` in one transaction."
  [prompt-ids :- [:sequential ms/PositiveInt]]
  (mdb/delete-batched! :model/MetabotPrompt prompt-ids {}))

;;; ------------------------------------------------- Serialization --------------------------------------------------

(defn- import-dependencies
  "The Card each of the MetabotPrompt `entities` depends on."
  [entities]
  (mapv (fn [prompt]
          #{[:model/Card (:card_id prompt)]})
        entities))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/MetabotPrompt [_model]
  {:skip? false})

(defmethod serialization/spec :model/MetabotPrompt [_]
  {:schema              ::metabot.schema/external-metabot-prompt
   :copy                [:entity_id :model :prompt]
   :parent              {:model :model/Metabot :key :metabot_id :order (juxt :prompt :entity_id)}
   :transform           {:metabot_id serialization/import-only-transform
                         :card_id (serialization/fk-transform :model/Card)}
   :insert!             create-metabot-prompts!
   :update!             update-metabot-prompts!
   :delete!             delete-metabot-prompts!
   :import-dependencies import-dependencies})
