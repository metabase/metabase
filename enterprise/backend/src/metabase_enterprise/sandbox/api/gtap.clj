(ns metabase-enterprise.sandbox.api.gtap
  "`/api/mt/gtap` endpoints, for CRUD operations and the like on GTAPs (Group Table Access Policies)."
  (:require
   [metabase-enterprise.sandbox.db :as sandbox.db]
   [metabase-enterprise.sandbox.downgrade :as sandbox.downgrade]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase-enterprise.sandbox.questions :as sandbox.questions]
   [metabase-enterprise.sandbox.schema :as sandbox.schema]
   [metabase-enterprise.sandbox.upgrade :as sandbox.upgrade]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.open-api :as open-api]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.permissions.schema :as perms.schema]
   [metabase.premium-features.core :as premium-features]
   [metabase.queries.core :as queries]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/"
  "Fetch a list of all GTAPs currently in use, or a single GTAP if both `group_id` and `table_id` are provided. The
  questions of a single GTAP each have a `state`: null for the top sandbox question, and `current`, `changed`,
  `archived` or `deleted` for each snapshot, with `reread_error` on a snapshot whose source question cannot be copied
  now."
  [_route-params
   {:keys [group_id table_id]} :- [:map {:closed true}
                                   [:group_id {:optional true} [:maybe ms/PositiveInt]]
                                   [:table_id {:optional true} [:maybe ms/PositiveInt]]]]
  (if (and group_id table_id)
    (some-> (sandbox.db/sandbox-for-group-and-table group_id table_id)
            vector
            (sandbox.questions/assoc-questions {:states? true})
            first)
    (sandbox.questions/assoc-questions (sandbox.db/sandboxes))))

(api.macros/defendpoint :get "/downgrade" :- [:sequential ::sandbox.downgrade/blocked-sandbox]
  "The sandboxes that `migrate down` to the version before sandbox questions will remove, blocking their group's access
  to their table, each with the reason."
  []
  (sandbox.downgrade/sandboxes-to-block))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id"
  "Fetch GTAP by `id`, each of its questions with its `state`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (first (sandbox.questions/assoc-questions [(api/check-404 (sandbox.db/sandbox id))] {:states? true})))

(api.macros/defendpoint :get "/:id/failure" :- ::sandbox.schema/upgrade-failure.response
  "Why the sandbox with `id` failed its upgrade. 404 unless it failed."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ::lib.schema.id/sandbox]]]
  (api/check-404 (sandbox.upgrade/upgrade-failure (api/check-404 (sandbox.db/sandbox id)))))

;; TODO - not sure what other endpoints we might need, e.g. for fetching the list above but for a given group or Table

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/"
  "Create a new GTAP. `query` is the query of its top sandbox question; leave it out, or send null, for a sandbox that
  only remaps attributes. `source_question_id` records the saved question the query was copied from. A `card_id` that is
  not null is refused: copy a saved question with `POST /api/mt/gtap/copy` and send the copy's query."
  [_route-params
   _query-params
   body :- [:map {:closed true}
            [:table_id             ms/PositiveInt]
            [:card_id              {:optional true} [:maybe ms/PositiveInt]]
            [:group_id             ms/PositiveInt]
            [:attribute_remappings {:optional true} ::sandbox.schema/attribute-remappings]
            [:query                {:optional true} ::sandbox.schema/write-query]
            [:source_question_id   {:optional true} [:maybe ::lib.schema.id/card]]]]
  (first (sandbox.questions/assoc-questions (sandbox/save-sandboxes! [body] {:creator-id api/*current-user-id*}))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/:id"
  "Update a GTAP entry: its attribute remappings, or `query`, the query of its top sandbox question. A key left out
  keeps its value; `query` null makes the sandbox attribute-only and deletes its sandbox questions.
  `source_question_id` records the saved question the query was copied from. A `card_id` that is not null is refused.
  Changing `table_id` or `group_id` would effectively be deleting this entry and creating a new one. If that's what
  you want to do, do so explicitly with appropriate calls to the `DELETE` and `POST` endpoints."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   body :- [:map {:closed true}
            [:card_id              {:optional true} [:maybe ms/PositiveInt]]
            [:attribute_remappings {:optional true} ::sandbox.schema/attribute-remappings]
            [:query                {:optional true} ::sandbox.schema/write-query]
            [:source_question_id   {:optional true} [:maybe ::lib.schema.id/card]]]]
  (api/check-404 (sandbox.db/sandbox id))
  (first (sandbox.questions/assoc-questions (sandbox/save-sandboxes! [(assoc body :id id)] {:creator-id api/*current-user-id*}))))

(api.macros/defendpoint :post "/copy" :- ::sandbox.schema/copy.response
  "Copy the saved questions with `card_ids`, and every question they read at any depth, into new sandbox questions
  that no sandbox uses until a sandbox write reaches them. Returns `questions`, the copies, those of `card_ids` first,
  and `copy_ids`, the id of the copy of each original by the original's id.

  The snapshots of the draft, the sandbox questions that `query` reads at any depth and those of `snapshot_ids` and
  what they read, are reused: an original one of them was copied from is not copied again, and a copy that reads it
  reads that snapshot. Such an original is in `copy_ids`, with the snapshot's id, and not in `questions`.

  With `query`, the draft query of a top sandbox question, each sandbox question that `query` reads and whose
  original was copied now is replaced by that copy. Each sandbox question above a replaced one is replaced by a new
  copy that reads the replacements; these copies are added to `questions`. The response then also has:

  - `replacements`: the id of each replaced question's replacement, by the replaced question's id;
  - `query`: the draft query, reading the replacements and the copy of each saved question it read directly;
  - `added`: the ids of the sandbox questions `query` reads that are copies of questions the draft read through no
    sandbox question;
  - `dropped`: the ids of the sandbox questions the draft read whose original `query` no longer reads.

  `reread_ids`, which needs `query`, re-reads the snapshots with those ids, sandbox questions that `query` reads: it
  copies their source questions again, with what each reads, and replaces those snapshots and the snapshots they read
  at any depth. A snapshot whose source question is deleted or archived is refused."
  [_route-params
   _query-params
   {:keys [card_ids reread_ids query snapshot_ids]}
   :- [:map {:closed true}
       [:card_ids     {:optional true} [:sequential ::lib.schema.id/card]]
       [:reread_ids   {:optional true} [:sequential ::lib.schema.id/card]]
       [:query        {:optional true} [:maybe ::lib-be.schema/maybe-legacy-query]]
       [:snapshot_ids {:optional true} [:sequential ::lib.schema.id/card]]]]
  (when (and (seq reread_ids) (nil? query))
    (throw (ex-info (tru "A re-read needs the draft query of the sandbox in query.")
                    {:status-code 400, :error-code "reread-needs-query"})))
  (let [reread  (when (seq reread_ids)
                  (sandbox.questions/reread-source-ids query reread_ids))
        to-copy (vec (distinct (concat card_ids reread)))
        _       (when (empty? to-copy)
                  (throw (ex-info (tru "Give the questions to copy in card_ids or the snapshots to re-read in reread_ids.")
                                  {:status-code 400, :error-code "nothing-to-copy"})))
        {:keys [copies copy-ids] :as result}
        (queries/copy-questions! to-copy (cond-> {:creator-id api/*current-user-id*}
                                           query              (assoc :draft-query query)
                                           (seq snapshot_ids) (assoc :snapshot-ids snapshot_ids)
                                           (seq reread)       (assoc :reread-ids reread)))]
    (cond-> {:questions (sandbox.questions/question-nodes copies)
             :copy_ids  copy-ids}
      query (merge (select-keys result [:replacements :added :dropped])
                   {:query (lib/prepare-for-serialization (:query result))}))))

(api.macros/defendpoint :post "/translate" :- ::sandbox.schema/translate.response
  "`query`, the draft query of a top sandbox question, with its card ids translated between `snapshot_ids`, the
  sandbox questions of the draft, and the questions they were copied from.

  - `to` `originals`, for what the editor shows: each snapshot whose source question exists, archived or not, is
    replaced by it; one whose source question was deleted keeps its own id. The response also has `cards`, the
    metadata of each replaced snapshot, with the snapshot's columns, under the id and name of its source question.
  - `to` `snapshots`, for what runs and is saved: each source question of one of `snapshot_ids` is replaced by that
    snapshot. A query that then reads a sandbox question that is not one of `snapshot_ids` is refused with a 400.

  Other ids are left alone. Writes nothing."
  [_route-params
   _query-params
   {:keys [query snapshot_ids to]} :- [:map {:closed true}
                                       [:query        ::lib-be.schema/maybe-legacy-query]
                                       [:snapshot_ids [:sequential ::lib.schema.id/card]]
                                       [:to           [:enum "originals" "snapshots"]]]]
  (-> (lib-be/with-metadata-provider-cache
        (sandbox.questions/translate-query-ids query snapshot_ids (keyword to)))
      (update :query lib/prepare-for-serialization)))

(api.macros/defendpoint :post "/validate" :- ::api/generic-204-no-content
  "Check one sandbox write, in the shape of an element of `sandboxes` in a permissions graph save: the `id` of an
  existing sandbox, or the `group_id` and `table_id` of a new one, with `attribute_remappings`, `query` and
  `source_question_id`. Runs the checks the save runs before it writes, and writes nothing. Returns 204, or the 400,
  with its message and any `error-code`, that the save would return for the write. `card_id` is refused, as by the save."
  [_route-params
   _query-params
   body :- [:and
            [:map {:closed true}
             [:id                   {:optional true} ::lib.schema.id/sandbox]
             [:group_id             {:optional true} ms/PositiveInt]
             [:table_id             {:optional true} ms/PositiveInt]
             [:card_id              {:optional true} [:maybe ms/PositiveInt]]
             [:attribute_remappings {:optional true} ::sandbox.schema/attribute-remappings]
             [:query                {:optional true} ::sandbox.schema/write-query]
             [:source_question_id   {:optional true} [:maybe ::lib.schema.id/card]]
             [:permission_id        {:optional true} [:maybe ms/PositiveInt]]]
            ::perms.schema/sandbox-write-target]]
  (when-let [id (:id body)]
    (api/check-404 (sandbox.db/sandbox id)))
  (sandbox/check-sandbox-write (dissoc body :permission_id))
  api/generic-204-no-content)

(api.macros/defendpoint :delete "/:id" :- ::api/generic-204-no-content
  "Delete a GTAP entry."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/check-404 (sandbox.db/sandbox id))
  (sandbox/delete-sandboxes! [id])
  api/generic-204-no-content)

(defn- +check-sandboxes-enabled
  "Wrap the Ring handler to make sure sandboxes are enabled before allowing access to the API endpoints."
  [handler]
  (open-api/handler-with-open-api-spec
   (fn [request respond raise]
     (if-not (premium-features/enable-sandboxes?)
       (raise (ex-info (str (tru "Error: sandboxing is not enabled for this instance.")
                            " "
                            (tru "Please check you have set a valid Enterprise token and try again."))
                       {:status-code 403}))
       (handler request respond raise)))
   (fn [prefix]
     (open-api/open-api-spec handler prefix))))

;; All endpoints in this namespace require superuser perms to view
;;
;; TODO - does it make sense to have this middleware
;; here? Or should we just wrap `routes` in the `metabase-enterprise.sandbox.api.routes/routes` table like we do for everything else?
;;
;; TODO - defining the `check-superuser` check *here* means the API documentation function won't pick up on the "this
;; requires a superuser" stuff since it parses the `defendpoint` body to look for a call to `check-superuser`. I
;; suppose this doesn't matter (much) body since this is an enterprise endpoint and won't go in the dox anyway.
(def ^{:arglists '([request respond raise])} routes
  "`/api/mt/gtap` routes."
  (api.macros/ns-handler *ns* api/+check-superuser +check-sandboxes-enabled))
