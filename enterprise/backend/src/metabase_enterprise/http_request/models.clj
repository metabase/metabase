(ns metabase-enterprise.http-request.models
  "The HttpService model, a service that HTTP actions call, with the setup they share; the HttpRequestSecret model, a
  named secret of a service that HTTP requests send only to its allowed hosts, whose value only
  [[metabase-enterprise.http-request.core/secret-values]] reads; and the HttpRequestVariable model, a named value of a
  service that HTTP requests can use anywhere, such as its base URL, readable and bound to no host."
  (:require
   [metabase-enterprise.http-request.builtin-services :as builtin-services]
   [metabase-enterprise.http-request.db :as http-request.db]
   [metabase-enterprise.http-request.problems :as problems]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase-enterprise.http-request.service :as http-request.service]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.dependencies.core :as dependencies]
   [metabase.events.core :as events]
   [metabase.models.interface :as mi]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]
   [toucan2.tools.default-fields :as t2.default-fields]))

(set! *warn-on-reflection* true)

;;; --------------------------------------------------- Definition ---------------------------------------------------

(methodical/defmethod t2/table-name :model/HttpService [_model] :http_service)

(doto :model/HttpService
  (derive :metabase/model)
  (derive :hook/timestamped?)
  (derive :hook/entity-id)
  (derive :hook/worktree-id)
  (derive ::mi/read-policy.superuser))

(t2/deftransforms :model/HttpService
  {:secrets   mi/transform-json
   :variables mi/transform-json
   :request   mi/transform-json
   :response  mi/transform-json})

(methodical/defmethod t2/table-name :model/HttpRequestSecret [_model] :http_request_secret)

(methodical/defmethod t2/table-name :model/HttpRequestVariable [_model] :http_request_variable)

(doseq [model [:model/HttpRequestSecret :model/HttpRequestVariable]]
  (doto model
    (derive :metabase/model)
    (derive :hook/timestamped?)
    (derive ::mi/read-policy.superuser)
    (derive ::mi/write-policy.superuser)))

(events/derive! ::event :metabase/event)
(doseq [topic [:event/http-service-create :event/http-service-update :event/http-service-delete
               :event/http-request-secret-create :event/http-request-secret-update :event/http-request-secret-delete
               :event/http-request-variable-create :event/http-request-variable-update :event/http-request-variable-delete]]
  (events/derive! topic ::event))

(defn- normalize-origins
  "`origins` lower-cased, each once, in order."
  [origins]
  (into [] (comp (map u/lower-case-en) (distinct)) origins))

(t2/deftransforms :model/HttpRequestSecret
  {:value         (mi/transform-encrypted-text "http_request_secret.value")
   :allowed_hosts {:in  (comp mi/json-in normalize-origins)
                   :out mi/json-out-without-keywordization}})

(t2.default-fields/define-default-fields :model/HttpRequestSecret
  [:id :service_entity_id :name :allowed_hosts :creator_id :created_at :updated_at])

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(defn- taken-name-ignoring-case
  "The `:name` of the first of `rows`, those a write gives names, that, ignoring case, another of `rows` gives too or one
  of `stored`, stored rows, has with another `:id`; nil when there is none. A row without a `:name`, an update that keeps
  its name, is skipped."
  [rows stored]
  (let [lower  (comp u/lower-case-en :name)
        named  (filter :name rows)
        counts (frequencies (map lower named))
        stored (group-by lower stored)]
    (:name (u/seek (fn [row]
                     (or (< 1 (counts (lower row)))
                         (some #(not= (:id %) (:id row)) (stored (lower row)))))
                   named))))

(defn- check-names
  "Throw a 400 unless, ignoring case, no two of `rows` of one service give the same name and no other stored row of
  `model` of that service has a name one of them gives. A row's service is its own, or that of its stored row in
  `id->stored`."
  [model rows id->stored]
  (let [service-of #(or (:service_entity_id %) (:service_entity_id (id->stored (:id %))))
        lower      (vec (distinct (keep (comp u/lower-case-en :name) rows)))
        stored     (group-by :service_entity_id (http-request.db/service-rows-named-ignoring-case model lower))]
    (when-let [taken (some (fn [[service-eid service-rows]]
                             (taken-name-ignoring-case service-rows (stored service-eid)))
                           (group-by service-of rows))]
      (throw (ex-info (case model
                        :model/HttpRequestSecret   (tru "A secret named {0} already exists." taken)
                        :model/HttpRequestVariable (tru "A variable named {0} already exists." taken))
                      {:status-code 400 :name taken})))))

(defn- check-allowed-hosts-changes
  "Throw a 400 unless each of `updates` that changes the allowed hosts of a secret of `id->stored` gives its value too,
  so that no stored value can be sent to a new host by someone who does not know it."
  [updates id->stored]
  (when (some (fn [{:keys [id allowed_hosts] :as update}]
                (when-let [stored (id->stored id)]
                  (and allowed_hosts
                       (not (contains? update :value))
                       (not= (set (normalize-origins allowed_hosts)) (set (:allowed_hosts stored))))))
              updates)
    (throw (ex-info (tru "Changing the allowed hosts of a secret requires its value.") {:status-code 400}))))

(defn- delete-values!
  "Delete the rows of `model` with `ids`, publishing their delete event, `topic`."
  [model topic ids]
  (app-db/delete-batched! model ids {:before-delete #(events/publish-event! topic (events/delete-event %))}))

(mu/defn delete-http-request-secrets! :- :nil
  "Delete the HttpRequestSecrets with `ids`, publishing their delete event."
  [ids :- [:sequential ms/PositiveInt]]
  (delete-values! :model/HttpRequestSecret :event/http-request-secret-delete ids))

(mu/defn delete-http-request-variables! :- :nil
  "Delete the HttpRequestVariables with `ids`, publishing their delete event."
  [ids :- [:sequential ms/PositiveInt]]
  (delete-values! :model/HttpRequestVariable :event/http-request-variable-delete ids))

(defn- create-values!
  "Insert `rows` of `model`, publishing their create event, `topic`, and return them in the order of `rows`."
  [model rows topic]
  (app-db/create-batched! model rows {:before-create #(check-names model % {})
                                      :after-create  #(events/publish-event! topic (events/create-event %))}))

(defn- update-values!
  "Apply `updates`, each the `:id` of a row of `model` with the columns to change, once `check`, a fn of `updates` and
  the stored rows by id, returns, publishing their update event, `topic`, with the rows as read again when `reread?`."
  [model updates {:keys [topic check reread?]}]
  (app-db/update-batched! model updates
                          {:before-update (fn [updates id->stored]
                                            (check-names model updates id->stored)
                                            (check updates id->stored))
                           :reread?       reread?
                           :after-update  (fn [updates id->stored id->updated]
                                            (events/publish-event! topic
                                                                   (events/update-event id->stored updates
                                                                                        {:objects id->updated})))}))

(mu/defn update-http-request-secrets! :- :nil
  "Apply `updates`, each the `:id` of an HttpRequestSecret with the columns to change, publishing their update event.
  An update that changes the allowed hosts of a secret gives its value too."
  [updates :- [:sequential ::http-request.schema/secret.update]]
  (update-values! :model/HttpRequestSecret updates
                  {:topic   :event/http-request-secret-update
                   :check   check-allowed-hosts-changes
                   ;; the rows as read again, which hold no value, so that the event never carries one
                   :reread? true}))

(mu/defn create-http-request-secrets! :- [:sequential ::http-request.schema/secret]
  "Create the HttpRequestSecret `rows`, publishing their create event, and return them, without their values, in the
  order of `rows`."
  [rows :- [:sequential ::http-request.schema/secret.create]]
  (create-values! :model/HttpRequestSecret rows :event/http-request-secret-create))

(mu/defn update-http-request-variables! :- :nil
  "Apply `updates`, each the `:id` of an HttpRequestVariable with the columns to change, publishing their update
  event."
  [updates :- [:sequential ::http-request.schema/variable.update]]
  (update-values! :model/HttpRequestVariable updates
                  {:topic :event/http-request-variable-update
                   :check (constantly nil)}))

(mu/defn create-http-request-variables! :- [:sequential ::http-request.schema/variable]
  "Create the HttpRequestVariable `rows`, publishing their create event, and return them in the order of `rows`."
  [rows :- [:sequential ::http-request.schema/variable.create]]
  (create-values! :model/HttpRequestVariable rows :event/http-request-variable-create))

(def kinds
  "The secrets and the variables, each by the key of its names in what [[http-request.service/names]] answers: its
  model and its write functions."
  {:secrets   {:model   :model/HttpRequestSecret
               :create! create-http-request-secrets!
               :update! update-http-request-secrets!
               :delete! delete-http-request-secrets!}
   :variables {:model   :model/HttpRequestVariable
               :create! create-http-request-variables!
               :update! update-http-request-variables!
               :delete! delete-http-request-variables!}})

(defn- check-service-definitions
  "Throw a 400 for the first of `services`, each as it would be stored, whose definition has problems."
  [services]
  (when-let [[service problems] (some (fn [service]
                                        (when-let [problems (seq (http-request.service/service-problems service))]
                                          [service problems]))
                                      services)]
    (throw (problems/refusal (tru "The HTTP service {0} is invalid:" (pr-str (:name service)))
                             (problems/problem-errors problems)))))

(defn- check-not-builtin
  "Throw a 400 when one of `services` is a built-in service, or has the entity id of one, which only the sync of the
  built-in services writes: only an import writes services, and a service file can't take that entity id."
  [services]
  (let [builtin-eids (set (map :entity_id (builtin-services/all)))]
    (when-let [{:keys [entity_id]} (u/seek #(or (:builtin %) (builtin-eids (:entity_id %))) services)]
      (let [message (tru "A service file can''t use the entity id {0}, which a built-in service has." entity_id)]
        (throw (ex-info message {:status-code 400 :errors {:entity_id message}}))))))

(defn- create-services!
  "Insert the HttpService `services` once `check`, a fn of each batch, returns, publishing their create event, and
  return them in the order of `services`."
  [services check]
  (app-db/create-batched! :model/HttpService services
                          {:before-create (fn [batch]
                                            (check batch)
                                            (check-service-definitions batch))
                           :after-create  #(events/publish-event! :event/http-service-create
                                                                  (events/create-event %))}))

(mu/defn create-http-services! :- [:sequential ::http-request.schema/service]
  "Insert the HttpService `services`, publishing their create event, and return them in the order of `services`.
  Throws a 400 for a built-in service."
  [services :- [:sequential ::http-request.schema/service.create]]
  (create-services! services check-not-builtin))

(defn- update-services!
  "Apply `updates`, each the `:id` of an HttpService with the columns to change, once `check`, a fn of the stored
  services, returns, publishing their update event."
  [updates check]
  (app-db/update-batched! :model/HttpService updates
                          {:before-update (fn [updates id->stored]
                                            (check (vals id->stored))
                                            (check-service-definitions
                                             (keep #(some-> (id->stored (:id %)) (merge %)) updates)))
                           :after-update  (fn [updates id->stored _id->updated]
                                            (events/publish-event! :event/http-service-update
                                                                   (events/update-event id->stored updates)))}))

(mu/defn update-http-services! :- :nil
  "Apply `updates`, each the `:id` of an HttpService with the columns to change, publishing their update event.
  Throws a 400 for a built-in service."
  [updates :- [:sequential ::http-request.schema/service.update]]
  (update-services! updates #(check-not-builtin (concat % updates))))

(defn- delete-orphan-values!
  "Delete the secrets and variables of each of `entity-ids` that no service of any worktree has."
  [entity-ids]
  (when-let [gone (not-empty (vec (remove (http-request.db/entity-ids-of-any-worktree entity-ids) entity-ids)))]
    (doseq [{:keys [model delete!]} (vals kinds)]
      (delete! (into [] (mapcat val) (http-request.db/value-ids-by-service model gone))))))

(mu/defn delete-http-services! :- :nil
  "Delete the HttpServices with `ids`, publishing their delete event, then the secrets and variables of each service no
  worktree has any more. Throws a 400 for a built-in service. The actions that name one of them read as missing it."
  [ids :- [:sequential ms/PositiveInt]]
  (app-db/delete-batched! :model/HttpService ids
                          {:before-delete (fn [services]
                                            (check-not-builtin services)
                                            (events/publish-event! :event/http-service-delete
                                                                   (events/delete-event services)))
                           :after-delete  #(delete-orphan-values! (vec (distinct (map :entity_id %))))}))

;;; ----------------------------------------------- Built-in services ------------------------------------------------

(def ^:private builtin-columns
  "The columns of a built-in service that its file sets."
  [:entity_id :name :description :secrets :variables :request :response])

(defn- builtin-changes
  "The columns of `stored`, the row of a built-in service, that differ from those of `builtin`, its file, or nil."
  [stored builtin]
  (not-empty (into {}
                   (keep (fn [column]
                           (when (not= (get builtin column) (get stored column))
                             [column (get builtin column)])))
                   builtin-columns)))

(mu/defn sync-builtin-services! :- :nil
  "Make the built-in services of the worktree this thread works in those of `builtins`, by key: insert the missing ones
  and change the columns that differ. A built-in that `builtins` lacks keeps its row, so that a downgrade to a release
  that doesn't ship it keeps the service, its secrets and variables, and its actions. A built-in that matches its row
  writes nothing."
  [builtins :- [:sequential [:map [:builtin ::http-request.schema/service.builtin]]]]
  (let [stored   (into {} (map (juxt :builtin identity)) (http-request.db/builtin-services))
        inserts  (into [] (comp (remove (comp stored :builtin))
                                (map #(select-keys % (conj builtin-columns :builtin))))
                       builtins)
        updates  (into [] (keep (fn [builtin]
                                  (when-let [row (stored (:builtin builtin))]
                                    (some-> (builtin-changes row builtin) (assoc :id (:id row))))))
                       builtins)]
    (when (seq inserts) (create-services! inserts (constantly nil)))
    (when (seq updates) (update-services! updates (constantly nil)))
    nil))

(defn- ensure-builtin-services!
  "Sync the built-in services of the worktree this thread works in with the files Metabase ships, retrying once after a
  concurrent call wrote some."
  []
  (app-db/with-conflict-retry
    (t2/with-transaction [_conn]
      (sync-builtin-services! (builtin-services/all))))
  nil)

(mu/defn sync-builtin-services-of-every-worktree! :- :nil
  "Sync the built-in services of every remote sync worktree with the files Metabase ships, then delete the secrets and
  variables whose service no worktree has, one node at a time."
  []
  (cluster-lock/with-cluster-lock ::sync-builtin-services
    (doseq [{worktree-id :id} (remote-sync/worktrees)]
      (app-db/with-worktree-scope worktree-id
        (sync-builtin-services! (builtin-services/all))))
    (delete-http-request-secrets! (http-request.db/ids-without-service :model/HttpRequestSecret))
    (delete-http-request-variables! (http-request.db/ids-without-service :model/HttpRequestVariable)))
  nil)

;;; ------------------------------------------------- Serialization --------------------------------------------------

(defn- storage-paths
  "The storage path of each of the HttpService `services`, under `services/` by name."
  [services _ctx]
  (mapv (fn [{:keys [name entity_id]}]
          [{:label "services"} {:label name :key entity_id}])
        services))

(defn- definition-transform
  "The serialization transform of a definition column of a service, whose values `schema` describes: exported as it
  is, and imported without the keys the schema doesn't declare."
  [schema]
  {:export serialization/export-unchanged
   :import (fn [_store _entities values _opts]
             (mapv #(some->> % (problems/without-undeclared-keys schema)) values))})

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/HttpService [_model]
  {:skip? false})

(defmethod serialization/spec :model/HttpService [_model]
  {:schema        ::http-request.schema/external-service
   :copy          [:entity_id :name :description]
   :skip          [:builtin]
   :built-in-refs (into #{} (map :entity_id) (builtin-services/all))
   :transform     {:secrets   (definition-transform [:sequential ::http-request.schema/service.secret])
                   :variables (definition-transform [:sequential ::http-request.schema/service.variable])
                   :request   (definition-transform ::http-request.schema/service.request)
                   :response  (definition-transform ::http-request.schema/response)}
   :storage-paths storage-paths
   :insert!       create-http-services!
   :update!       #(do (update-http-services! %) %)
   :delete!       delete-http-services!})

(defmethod remote-sync/spec :model/HttpService [_model]
  {:synced-items           http-request.db/synced-service-items
   :synced-filter-clause   http-request.db/synced-services-clause
   :built-in-filter-clause http-request.db/builtin-services-clause
   :ensure-built-ins       ensure-builtin-services!})

(defmethod app-db-copy/spec :model/HttpRequestSecret [_model]
  {:skip? false})

(defmethod app-db-copy/spec :model/HttpRequestVariable [_model]
  {:skip? false})

(defn- hydrate-service-dependencies
  "`services` with, in their metadata, the ids of every secret and variable stored under each, used or not, read for
  all of them at once."
  [services]
  (let [entity-ids   (mapv :entity_id services)
        secret-ids   (http-request.db/value-ids-by-service :model/HttpRequestSecret entity-ids)
        variable-ids (http-request.db/value-ids-by-service :model/HttpRequestVariable entity-ids)]
    (mapv (fn [{:keys [entity_id] :as service}]
            (vary-meta service assoc ::dependencies
                       {:http-action-secret   (get secret-ids entity_id #{})
                        :http-action-variable (get variable-ids entity_id #{})}))
          services)))

(defn- service-dependencies
  "The dependencies of the hydrated `service`."
  [service]
  (::dependencies (meta service) {}))

(defn- named-by-services
  "The HTTP actions that may name one of `_services`, created services: every one of this worktree, as an action names
  its service by entity id."
  [_services]
  {:action (http-request.db/http-action-ids)})

(defn- named-by-values
  "The services that `values`, created secrets or variables, are stored under, of every worktree, as every worktree
  shares the secrets and variables of a service."
  [values]
  {:http-action-service (http-request.db/service-ids-of-any-worktree (vec (distinct (map :service_entity_id values))))})

(defmethod dependencies/spec :model/HttpService [_model]
  {:type               :http-action-service
   :items              (partial http-request.db/dependency-items :model/HttpService)
   :hydrate            hydrate-service-dependencies
   :dependencies       service-dependencies
   :named-by           named-by-services})

(defmethod dependencies/spec :model/HttpRequestSecret [_model]
  {:type     :http-action-secret
   :items    (partial http-request.db/dependency-items :model/HttpRequestSecret)
   :named-by named-by-values})

(defmethod dependencies/spec :model/HttpRequestVariable [_model]
  {:type     :http-action-variable
   :items    (partial http-request.db/dependency-items :model/HttpRequestVariable)
   :named-by named-by-values})
