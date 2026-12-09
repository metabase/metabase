(ns metabase-enterprise.http-request.models
  "The HttpService model, a service that HTTP actions call, with the setup they share; the HttpRequestSecret model, a
  named secret of a service that HTTP requests send only to its allowed hosts, whose value only
  [[metabase-enterprise.http-request.core/secret-values]] reads; and the HttpRequestEnv model, a named value of a
  service that HTTP requests can use anywhere, such as its base URL, readable and bound to no host."
  (:require
   [metabase-enterprise.http-request.builtin-services :as builtin-services]
   [metabase-enterprise.http-request.core :as http-request]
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
   [metabase.util.log :as log]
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
  {:secrets  mi/transform-json
   :env      mi/transform-json
   :request  mi/transform-json
   :response mi/transform-json})

(methodical/defmethod t2/batched-hydrate [:model/HttpService :can_write]
  "Whether the current user can write each of `services`: nobody can, as only a remote-sync import and the sync of the
  built-in services write them."
  [_model k services]
  (mapv #(assoc % k false) services))

(defmethod mi/can-create? :model/HttpService
  [_model _service]
  false)

(methodical/defmethod t2/table-name :model/HttpRequestSecret [_model] :http_request_secret)

(methodical/defmethod t2/table-name :model/HttpRequestEnv [_model] :http_request_env)

(doseq [model [:model/HttpRequestSecret :model/HttpRequestEnv]]
  (doto model
    (derive :metabase/model)
    (derive :hook/timestamped?)
    (derive ::mi/read-policy.superuser)
    (derive ::mi/write-policy.superuser)))

(events/derive! ::event :metabase/event)
(doseq [topic [:event/http-service-create :event/http-service-update :event/http-service-delete
               :event/http-request-secret-create :event/http-request-secret-update :event/http-request-secret-delete
               :event/http-request-env-create :event/http-request-env-update :event/http-request-env-delete]]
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

(defn- check-names
  "Throw a 400 unless, ignoring case, no two of `rows` of one service give the same name and no other stored row of
  `model` of that service has a name one of them gives. A row's service is its own, or that of its stored row in
  `id->stored`."
  [model rows id->stored]
  (let [service-of #(or (:service_entity_id %) (:service_entity_id (id->stored (:id %))))
        lower      (vec (distinct (keep (comp u/lower-case-en :name) rows)))
        stored     (group-by :service_entity_id
                             (when (seq lower) (http-request.db/service-rows-named-ignoring-case model lower)))]
    (when-let [taken (some (fn [[service-eid service-rows]]
                             (mi/taken-name-ignoring-case service-rows (constantly (stored service-eid))))
                           (group-by service-of rows))]
      (throw (ex-info (case model
                        :model/HttpRequestSecret (tru "A secret named {0} already exists." taken)
                        :model/HttpRequestEnv    (tru "An env value named {0} already exists." taken))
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

(mu/defn create-http-request-secrets! :- [:sequential ::http-request.schema/secret]
  "Insert the HttpRequestSecret `rows`, publishing their create event, and return them, without their values, in the
  order of `rows`."
  [rows :- [:sequential ::http-request.schema/secret.create]]
  (app-db/create-batched! :model/HttpRequestSecret rows
                          {:before-create #(check-names :model/HttpRequestSecret % {})
                           :after-create  #(events/publish-event! :event/http-request-secret-create
                                                                  (events/create-event %))}))

(mu/defn update-http-request-secrets! :- :nil
  "Apply `updates`, each the `:id` of an HttpRequestSecret with the columns to change, publishing their update event.
  An update that changes the allowed hosts of a secret gives its value too."
  [updates :- [:sequential ::http-request.schema/secret.update]]
  (app-db/update-batched! :model/HttpRequestSecret updates
                          {:before-update (fn [updates id->stored]
                                            (check-names :model/HttpRequestSecret updates id->stored)
                                            (check-allowed-hosts-changes updates id->stored))
                           ;; the rows as read again, which hold no value, so that the event never carries one
                           :reread?       true
                           :after-update  (fn [updates id->stored id->updated]
                                            (events/publish-event! :event/http-request-secret-update
                                                                   (events/update-event id->stored updates
                                                                                        {:objects id->updated})))}))

(mu/defn delete-http-request-secrets! :- :nil
  "Delete the HttpRequestSecrets with `ids`, publishing their delete event."
  [ids :- [:sequential ms/PositiveInt]]
  (app-db/delete-batched! :model/HttpRequestSecret ids
                          {:before-delete #(events/publish-event! :event/http-request-secret-delete
                                                                  (events/delete-event %))}))

(mu/defn create-http-request-envs! :- [:sequential ::http-request.schema/env]
  "Insert the HttpRequestEnv `rows`, publishing their create event, and return them in the order of `rows`."
  [rows :- [:sequential ::http-request.schema/env.create]]
  (app-db/create-batched! :model/HttpRequestEnv rows
                          {:before-create #(check-names :model/HttpRequestEnv % {})
                           :after-create  #(events/publish-event! :event/http-request-env-create
                                                                  (events/create-event %))}))

(mu/defn update-http-request-envs! :- :nil
  "Apply `updates`, each the `:id` of an HttpRequestEnv with the columns to change, publishing their update event."
  [updates :- [:sequential ::http-request.schema/env.update]]
  (app-db/update-batched! :model/HttpRequestEnv updates
                          {:before-update (fn [updates id->stored] (check-names :model/HttpRequestEnv updates id->stored))
                           :after-update  (fn [updates id->stored _id->updated]
                                            (events/publish-event! :event/http-request-env-update
                                                                   (events/update-event id->stored updates)))}))

(mu/defn delete-http-request-envs! :- :nil
  "Delete the HttpRequestEnvs with `ids`, publishing their delete event."
  [ids :- [:sequential ms/PositiveInt]]
  (app-db/delete-batched! :model/HttpRequestEnv ids
                          {:before-delete #(events/publish-event! :event/http-request-env-delete
                                                                  (events/delete-event %))}))

(defn- check-service-names
  "Throw a 400 at the commit unless, ignoring case, no other service of this worktree has a name one of `services` gives."
  [services]
  (mi/check-names-at-commit! ::service-names http-request.db/named-ignoring-case
                             #(tru "A service named {0} already exists." %)
                             services))

(defn- check-service-definitions
  "Throw a 400 for the first of `services`, each as it would be stored, whose definition has problems."
  [services]
  (when-let [[service problems] (some (fn [service]
                                        (when-let [problems (seq (http-request.service/service-problems service))]
                                          [service problems]))
                                      services)]
    (throw (problems/refusal (tru "The HTTP service {0} is invalid:" (pr-str (:name service))) problems))))

(defn- check-not-builtin
  "Throw a 403 when one of `services` is a built-in service, or has the entity id of one, which only the sync of the
  built-in services writes."
  [services]
  (let [builtin-eids (set (map :entity_id (builtin-services/all)))]
    (when-let [service (u/seek #(or (:builtin %) (builtin-eids (:entity_id %))) services)]
      (throw (ex-info (tru "The built-in service {0} can''t be changed." (pr-str (:name service)))
                      {:status-code 403})))))

(defn- create-services!
  "Insert the HttpService `services` once `check`, a fn of each batch, returns, publishing their create event, and
  return them in the order of `services`."
  [services check]
  (app-db/create-batched! :model/HttpService services
                          {:before-create (fn [batch]
                                            (check batch)
                                            (check-service-names batch)
                                            (check-service-definitions batch))
                           :after-create  #(events/publish-event! :event/http-service-create (events/create-event %))}))

(mu/defn create-http-services! :- [:sequential ::http-request.schema/service]
  "Insert the HttpService `services`, publishing their create event, and return them in the order of `services`.
  Throws a 403 for a built-in service."
  [services :- [:sequential ::http-request.schema/service.create]]
  (create-services! services check-not-builtin))

(defn- update-services!
  "Apply `updates`, each the `:id` of an HttpService with the columns to change, once `check`, a fn of the stored
  services, returns, publishing their update event."
  [updates check]
  (app-db/update-batched! :model/HttpService updates
                          {:before-update (fn [updates id->stored]
                                            (check (vals id->stored))
                                            (check-service-names updates)
                                            (check-service-definitions
                                             (keep #(some-> (id->stored (:id %)) (merge %)) updates)))
                           :after-update  (fn [updates id->stored _id->updated]
                                            (events/publish-event! :event/http-service-update
                                                                   (events/update-event id->stored updates)))}))

(mu/defn update-http-services! :- :nil
  "Apply `updates`, each the `:id` of an HttpService with the columns to change, publishing their update event.
  Throws a 403 for a built-in service."
  [updates :- [:sequential ::http-request.schema/service.update]]
  (update-services! updates #(check-not-builtin (concat % updates))))

(defn- delete-orphan-values!
  "Delete the secrets and env values of each of `entity-ids` that no service of any worktree has."
  [entity-ids]
  (when-let [gone (not-empty (vec (remove (http-request.db/entity-ids-of-any-worktree entity-ids) entity-ids)))]
    (delete-http-request-secrets! (http-request.db/ids-of-services :model/HttpRequestSecret gone))
    (delete-http-request-envs! (http-request.db/ids-of-services :model/HttpRequestEnv gone))))

(mu/defn delete-http-services! :- :nil
  "Delete the HttpServices with `ids`, publishing their delete event, then the secrets and env values of each service no
  worktree has any more. Throws a 403 for a built-in service. The actions that name one of them read as missing it."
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
  [:entity_id :name :description :secrets :env :request :response])

(defn- builtin-changes
  "The columns of `stored`, the row of a built-in service, that differ from those of `builtin`, its file, or nil."
  [stored builtin]
  (not-empty (into {}
                   (keep (fn [column]
                           (when (not= (get builtin column) (get stored column))
                             [column (get builtin column)])))
                   builtin-columns)))

(mu/defn sync-builtin-services! :- [:map [:inserted :int] [:updated :int]]
  "Make the built-in services of the worktree this thread works in those of `builtins`, by key: insert the missing ones
  and change the columns that differ. A built-in that `builtins` lacks keeps its row, so that a downgrade to a release
  that doesn't ship it keeps the service, its secrets and env values, and its actions. A built-in that matches its row
  writes nothing. One whose name, ignoring case, a service of the worktree that isn't built in has is left out with a
  warning, so that the custom service keeps its name."
  [builtins :- [:sequential [:map [:builtin ::http-request.schema/service.builtin]]]]
  (let [stored   (into {} (map (juxt :builtin identity)) (http-request.db/builtin-services))
        taken    (http-request.db/custom-service-names-ignoring-case
                  (vec (distinct (map (comp u/lower-case-en :name) builtins))))
        taken?   #(taken (u/lower-case-en (:name %)))
        inserts  (into [] (comp (remove taken?)
                                (remove (comp stored :builtin))
                                (map #(select-keys % (conj builtin-columns :builtin))))
                       builtins)
        updates  (into [] (comp (remove taken?)
                                (keep (fn [builtin]
                                        (when-let [row (stored (:builtin builtin))]
                                          (some-> (builtin-changes row builtin) (assoc :id (:id row)))))))
                       builtins)]
    (doseq [builtin (filter taken? builtins)]
      (log/warnf "The built-in HTTP service %s is left out of this worktree, where a service is named %s."
                 (:builtin builtin) (pr-str (:name builtin))))
    (when (seq inserts) (create-services! inserts (constantly nil)))
    (when (seq updates) (update-services! updates (constantly nil)))
    {:inserted (count inserts) :updated (count updates)}))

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
  env values whose service no worktree has, one node at a time."
  []
  (cluster-lock/with-cluster-lock ::sync-builtin-services
    (doseq [{worktree-id :id} (remote-sync/worktrees)]
      (app-db/with-worktree-scope worktree-id
        (sync-builtin-services! (builtin-services/all))))
    (delete-http-request-secrets! (http-request.db/ids-without-service :model/HttpRequestSecret))
    (delete-http-request-envs! (http-request.db/ids-without-service :model/HttpRequestEnv)))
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
             (mapv #(some->> % (http-request/without-undeclared-keys schema)) values))})

(def ^:private secrets-transform
  (definition-transform [:sequential ::http-request.schema/service.secret]))

(def ^:private env-transform
  (definition-transform [:sequential ::http-request.schema/service.env]))

(def ^:private request-transform
  (definition-transform ::http-request.schema/service.request))

(def ^:private response-transform
  (definition-transform ::http-request.schema/response))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/HttpService [_model]
  {:skip? false})

(defmethod serialization/spec :model/HttpService [_model]
  {:schema        ::http-request.schema/external-service
   :copy          [:entity_id :name :description]
   :skip          [:builtin]
   :transform     {:secrets  secrets-transform
                   :env      env-transform
                   :request  request-transform
                   :response response-transform}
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

(defmethod app-db-copy/spec :model/HttpRequestEnv [_model]
  {:skip? false})

(defn- hydrate-service-dependencies
  "`services` with, in their metadata, the ids of every secret and env value stored under each, used or not, read for
  all of them at once."
  [services]
  (let [entity-ids (mapv :entity_id services)
        secret-ids (http-request.db/value-ids-by-service :model/HttpRequestSecret entity-ids)
        env-ids    (http-request.db/value-ids-by-service :model/HttpRequestEnv entity-ids)]
    (mapv (fn [{:keys [entity_id] :as service}]
            (vary-meta service assoc ::dependencies
                       {:http-action-secret (get secret-ids entity_id #{})
                        :http-action-env    (get env-ids entity_id #{})}))
          services)))

(defn- service-dependencies
  "The dependencies of the hydrated `service`."
  [service]
  (::dependencies (meta service) {}))

(defmethod dependencies/spec :model/HttpService [_model]
  {:type               :http-action-service
   :items              (partial http-request.db/dependency-items :model/HttpService)
   :hydrate            hydrate-service-dependencies
   :dependencies       service-dependencies})

(defmethod dependencies/spec :model/HttpRequestSecret [_model]
  {:type  :http-action-secret
   :items (partial http-request.db/dependency-items :model/HttpRequestSecret)})

(defmethod dependencies/spec :model/HttpRequestEnv [_model]
  {:type  :http-action-env
   :items (partial http-request.db/dependency-items :model/HttpRequestEnv)})
