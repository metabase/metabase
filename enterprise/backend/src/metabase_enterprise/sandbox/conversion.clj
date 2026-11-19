(ns metabase-enterprise.sandbox.conversion
  "Gives card sandboxes a closed copy of their card's query."
  (:require
   [java-time.api :as t]
   [metabase-enterprise.sandbox.closed-query :as closed-query]
   [metabase-enterprise.sandbox.db :as sandbox.db]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase.lib-be.core :as lib-be]
   [metabase.request.core :as request]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

(defn- convert-sandbox! [{:keys [id table_id card_id]}]
  (when-not (sandbox.db/default-worktree-cards-exist? [card_id])
    (throw (ex-info "The card is not of the default worktree." {:card-id card_id})))
  (let [card            (get (request/as-admin (sandbox.db/cards-by-id #{card_id})) card_id)
        db-id           (get (sandbox.db/table-database-ids [table_id]) table_id)
        _               (when-not (= db-id (:database_id card))
                          (throw (ex-info "The card is on a different database from the table it sandboxes."
                                          {:card-database (:database_id card), :table-database db-id})))
        mp              (lib-be/application-database-metadata-provider db-id)
        {closed :query} (closed-query/close (lib-be/normalize-query mp (:dataset_query card) {:strict? true}))]
    (sandbox/update-sandboxes! [{:id               id
                                 :dataset_query    closed
                                 :result_metadata  (:result_metadata card)
                                 :conversion_state :closed
                                 :query_updated_at (t/offset-date-time)}]
                               {:unconverted-only? true})))

(defn- fail-sandbox! [{:keys [id card_id]} ^Throwable e]
  (log/warnf e "Sandbox %d could not be converted from card %d and now denies access to its table until it is saved again: %s"
             id card_id (or (ex-message e) (.getName (class e))))
  (try
    (sandbox/update-sandboxes! [{:id id, :conversion_state :failed}] {:unconverted-only? true})
    (catch Exception e
      (log/errorf e "Could not record the failed conversion of sandbox %d" id))))

(defn convert-card-sandboxes!
  "Give each card sandbox a closed copy of its card's query, marking failures and continuing."
  []
  (doseq [sandbox (sandbox.db/unconverted-card-sandboxes)]
    (try
      (convert-sandbox! sandbox)
      (catch Exception e
        (fail-sandbox! sandbox e))
      (catch StackOverflowError e
        (fail-sandbox! sandbox e)))))
