(ns metabase.metabot.models.metabot
  (:require
   [malli.util :as mut]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.models.metabot-prompt :as metabot-prompt]
   [metabase.metabot.schema :as metabot.schema]
   [metabase.models.interface :as mi]
   [metabase.serialization.core :as serialization]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

;;; --------------------------------------------------- Lifecycle ----------------------------------------------------

(methodical/defmethod t2/table-name :model/Metabot [_model] :metabot)

(doto :model/Metabot
  (derive :metabase/model)
  (derive ::mi/read-policy.superuser)
  (derive ::mi/write-policy.superuser)
  (derive :hook/entity-id)
  (derive :hook/timestamped?))

;; NOTE: the `use_verified_content` column now means "use only verified OR curated content" — when on,
;; Metabot search is restricted via the precomputed `curated` flag (see metabase.collections.curation),
;; which covers verified items, official collections, and library/published content, not just verified
;; cards. The column keeps its original name on purpose: renaming it would need an appdb migration and
;; would break the serdes `:copy`/`:defaults` contract and the API/FE field, for no behavioural gain.
;; The user-facing label ("Verified or curated content") carries the broadened meaning instead.

;;; --------------------------------------------------- Hydration ----------------------------------------------------

(methodical/defmethod t2/batched-hydrate [:model/Metabot :prompts]
  "Hydrate the list of prompts for a collection of metabots."
  [_model k metabots]
  (mi/instances-with-hydrated-data
   metabots k
   #(group-by :metabot_id
              (metabot.db/prompts-for-metabots (map :id metabots)))
   :id
   {:default []}))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(defn- check-metabot-collections
  "Throws a 400 unless every Metabot change of `rows` satisfies these rules:

  - its Collection is of the default worktree, since every worktree shares the Metabots"
  [rows]
  (when-let [collection-ids (seq (keep :collection_id rows))]
    (when-not (metabot.db/default-worktree-collections-exist? collection-ids)
      (throw (ex-info (tru "A Metabot can only use a Collection of the default worktree.") {:status-code 400})))))

(def ^:private PromptPart
  "A MetabotPrompt of a Metabot as its write functions take it: a stored prompt by its `:id`, or a new one."
  (mut/optional-keys (mut/dissoc ::metabot.schema/metabot-prompt.update :metabot_id) [:id]))

(def ^:private MetabotParts
  "The parts of a Metabot that its write functions take: its prompts."
  [:map {:closed true}
   [:prompts {:optional true} [:sequential PromptPart]]])

(defn- replace-prompts!
  "Make the MetabotPrompts of the Metabots of `rows`, each the `:id` of a Metabot with the `:prompts` it has afterwards
  when it holds them, that list."
  [rows]
  (mdb/replace-children! :model/MetabotPrompt :metabot_id
                         (into {} (keep #(when (contains? % :prompts) [(:id %) (:prompts %)])) rows)
                         {:create! metabot-prompt/create-metabot-prompts!
                          :update! metabot-prompt/update-metabot-prompts!
                          :delete! metabot-prompt/delete-metabot-prompts!})
  nil)

(mu/defn create-metabots! :- [:sequential :map]
  "Insert the Metabot `rows` with the `:prompts` each holds in one transaction and return the inserted instances, in
  the order of `rows`."
  [rows :- [:sequential [:merge ::metabot.schema/metabot.create MetabotParts]]]
  (t2/with-transaction [_conn]
    (let [created (mdb/create-batched! :model/Metabot (mapv #(dissoc % :prompts) rows)
                                       {:before-create check-metabot-collections})]
      (replace-prompts! (mapv (fn [metabot row] (assoc (select-keys row [:prompts]) :id (:id metabot))) created rows))
      created)))

(mu/defn update-metabots! :- :nil
  "Apply the changes in each of `rows`, the id of a Metabot, the columns to change and the `:prompts` it has afterwards
  when it holds them, in one transaction."
  [rows :- [:sequential [:merge ::metabot.schema/metabot.update MetabotParts]]]
  (t2/with-transaction [_conn]
    (replace-prompts! rows)
    (mdb/update-batched! :model/Metabot (mapv #(dissoc % :prompts) rows)
                         {:before-update (fn [rows _id->stored] (check-metabot-collections rows))})))

(mu/defn delete-metabots! :- :nil
  "Delete the Metabots with `ids` in one transaction."
  [ids :- [:sequential pos-int?]]
  (mdb/delete-batched! :model/Metabot ids {}))

;;; ------------------------------------------------- Serialization -------------------------------------------------

(defn- storage-paths
  "The storage path of each of the Metabot `entities`, under `metabots/` by name."
  [entities _ctx]
  (mapv (fn [metabot]
          [{:label "metabots"} {:label (:name metabot) :key (:entity_id metabot)}])
        entities))

(defn- import-dependencies
  "The Collection each of the Metabot `entities` depends on, if any."
  [entities]
  (mapv (fn [{:keys [collection_id]}]
          (when collection_id
            #{[:model/Collection collection_id]}))
        entities))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/Metabot [_model]
  {:skip? false})

(defmethod serialization/spec :model/Metabot [_]
  {:schema              ::metabot.schema/external-metabot
   :copy                [:name :description :entity_id :use_verified_content]
   :transform           {:collection_id (serialization/fk-transform :model/Collection)}
   :children            {:prompts :model/MetabotPrompt}
   :defaults            {:use_verified_content false}
   :storage-paths       storage-paths
   :import-dependencies import-dependencies
   :insert!             create-metabots!
   :update!             #(do (update-metabots! %) %)
   :delete!             delete-metabots!})
