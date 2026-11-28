(ns metabase.metabot.models.metabot-prompt
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.schema :as metabot.schema]
   [metabase.models.interface :as mi]
   [metabase.serialization.core :as serialization]
   [metabase.util :as u]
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
  "The map from each of `card-ids` that names a Card to that Card's type; a nil or missing Card has no entry."
  [card-ids]
  (let [card-ids (into [] (comp (keep identity) (distinct)) card-ids)]
    (if (seq card-ids) (metabot.db/card-types card-ids) {})))

(defn- check-prompt-cards
  "Throws a 400 unless every MetabotPrompt of `rows` satisfies these rules:

  - it names a Card, when it sets `:card_id`
  - its Card is of the default worktree, since every worktree shares the prompts"
  [rows]
  (when (some #(and (contains? % :card_id) (nil? (:card_id %))) rows)
    (throw (ex-info (tru "A suggested prompt needs a Card.") {:status-code 400})))
  (when-let [card-ids (seq (keep :card_id rows))]
    (when-not (metabot.db/default-worktree-cards-exist? card-ids)
      (throw (ex-info (tru "A suggested prompt can only use a Card of the default worktree.") {:status-code 400})))))

(defn- add-prompt-models
  "The MetabotPrompt `rows`, each with the type of its Card as its model, after [[check-prompt-cards]]."
  [rows]
  (check-prompt-cards rows)
  (let [card-types (card-types-of (map :card_id rows))]
    (mapv #(assoc % :model (card-types (:card_id %))) rows)))

(mu/defn create-metabot-prompts! :- [:sequential ::metabot.schema/metabot-prompt]
  "Insert the MetabotPrompt `rows`, each with the type of its Card as its model, in one transaction and return the
  inserted prompts.
  Throws a 400 when a row has no Card, or its Card does not exist or is not of the default worktree."
  [rows :- [:sequential ::metabot.schema/metabot-prompt.create]]
  (mdb/create-batched! :model/MetabotPrompt rows {:before-create add-prompt-models}))

(defn- prepare-prompt-updates
  "The `rows` of the prompts of `id->stored`, the id of a MetabotPrompt and the columns to set, without any `:model`
  of their own.
  Every row of a prompt the batch gives a Card carries that Card's model.
  That is the stored model when the Card is the stored one, and the Card's type otherwise."
  [rows id->stored]
  (check-prompt-cards rows)
  ;; The write function is the only author of the model, as on create. A SerDes import sends the changed columns only,
  ;; and its exported model can differ from the derived one; the before-update hook refuses a change of model
  ;; without a change of Card.
  (let [rows          (filterv (comp id->stored :id) rows)
        id->last-card (u/for-map [{:keys [id] :as row} rows
                                  :when (contains? row :card_id)]
                        [id (:card_id row)])
        changed       (u/for-map [[id card-id] id->last-card
                                  :when (not= card-id (:card_id (id->stored id)))]
                        [id card-id])
        card-types    (card-types-of (vals changed))
        ;; The rows of one prompt are merged with the last value winning, so each of them carries the model of the
        ;; prompt's last Card. Writing the model even for a repeated Card keeps the two together when another writer
        ;; changed them since `id->stored` was read.
        id->model     (u/for-map [[id card-id] id->last-card]
                        [id (if (contains? changed id) (card-types card-id) (:model (id->stored id)))])]
    ;; A row of a prompt the batch gives no Card carries no model, so it cannot write one read before such a change.
    (mapv (fn [{:keys [id] :as row}]
            (if (contains? id->model id)
              (assoc row :model (id->model id))
              (dissoc row :model)))
          rows)))

(mu/defn update-metabot-prompts! :- :nil
  "Apply the changes in each of `rows`, the id of a MetabotPrompt and the columns to set, in one transaction, setting
  the model of a prompt whose Card changes to the type of the new Card.
  A `:model` in a row is ignored.
  Throws a 400 when a row has no Card, or its Card does not exist or is not of the default worktree."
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
   :update!             #(do (update-metabot-prompts! %) %)
   :delete!             delete-metabot-prompts!
   :import-dependencies import-dependencies})
