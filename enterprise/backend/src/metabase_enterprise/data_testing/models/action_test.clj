(ns metabase-enterprise.data-testing.models.action-test
  "`:model/ActionTest`: a saved test of one action."
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.dependencies :as data-testing.dependencies]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.serialization :as data-testing.serialization]
   [metabase-enterprise.data-testing.subject.action :as data-testing.subject.action]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase-enterprise.data-testing.util :as data-testing.util]
   [metabase.actions.models :as actions.models]
   [metabase.api.common :as api]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.audit-app.core :as audit]
   [metabase.dependencies.core :as dependencies]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.query-permissions.core :as query-perms]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.revisions.core :as revisions]
   [metabase.serialization.core :as serialization]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/ActionTest [_model] :action_test)

(doto :model/ActionTest
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/entity-id)
  (derive :hook/timestamped?)
  (derive ::data-testing.models/saved-test))

(methodical/defmethod t2/model-for-automagic-hydration [:model/ActionTest :action]
  [_original-model _k]
  :model/Action)

(def ^:private parameters-column
  "The transform of the `parameters` column: [[data-testing.util/json-column]] of the parameter values, or nil."
  (let [{:keys [in out]} (data-testing.util/json-column ::data-testing.schema/parameters)]
    {:in  #(some-> % in)
     :out #(some-> % out)}))

(t2/deftransforms :model/ActionTest
  {:parameters   parameters-column
   :inputs       (data-testing.util/json-column ::data-testing.schema/inputs)
   :expectations (data-testing.util/json-column ::data-testing.schema/expectations)})

;;; ------------------------------------------------- Permissions --------------------------------------------------

;; Who may save an action test is not what the shared saved-test methods say, so `:can_write`, `mi/can-create?` and
;; `mi/can-update?` are defined here. `:can_query` adds one condition to the shared one.

(defn- assoc-can-save
  "Each of `rows`, nil ones left nil, with under `k` whether the current user may save or delete a test of the Action
  that its `:action_id` names, all answered at once: they may edit the action, and write the native SQL of a test
  against the Database of its query."
  [rows k]
  (let [actions    (data-testing.db/actions-by-ids (into [] (comp (remove nil?) (keep :action_id) (distinct)) rows))
        superuser? (mi/superuser?)
        native     (if superuser?
                     #{}
                     (query-perms/native-query-database-ids (into [] (comp (keep :database_id) (distinct)) actions)))]
    (vec (data-testing.models/assoc-subject-answers
          rows k
          {:subject-key   :action_id
           :subjects      actions
           :subject-k     :can_write
           :subject-check #(and (mi/can-write? %)
                                (or superuser? (contains? native (:database_id %))))}))))

(mu/defn- can-save-test? :- :boolean
  "Whether the current user may save or delete a test of the Action `action-id`."
  [action-id :- ::lib.schema.id/action]
  (boolean (::can-save (first (assoc-can-save [{:action_id action-id}] ::can-save)))))

(methodical/defmethod t2/batched-hydrate [:model/ActionTest :can_write]
  "Add whether the current user may edit each action test: they may edit its action, and write the native SQL of a
  test against the Database of the action's query, loading the actions at once."
  [_model k action-tests]
  (assoc-can-save action-tests k))

(defn- runnable-filled-query
  "The query of `action` with the test's `parameters`, or nil for a non-query action and for `parameters` that do not
  fit the action: a run refuses both before the query compiles."
  [action parameters]
  (when (= :query (keyword (:type action)))
    (try
      (data-testing.subject.action/filled-query action parameters)
      (catch clojure.lang.ExceptionInfo e
        (when-not (= ::data-testing.errors/invalid-parameters (:error-type (ex-data e)))
          (throw e))))))

(defn- included-card-ids
  "For each of `queries`, in order, the ids of the Cards it includes, all resolved at once. None for a query that
  cannot be preprocessed, such as one missing a required value."
  [queries]
  (mapv (fn [query answer]
          (when (and answer (not (instance? Throwable answer)))
            (:card-ids (query-perms/required-perms-for-query query :resolved-source-ids answer))))
        queries
        (query-perms/resolved-source-ids-answers queries)))

(methodical/defmethod t2/batched-hydrate [:model/ActionTest :can_query]
  "Add whether the current user may run each action test: the answer shared by the saved-test models holds, and they
  read every Card that the action's query includes with the test's parameter values, since a run compiles those
  Cards into the SQL it sends. The actions and the cards are loaded at once."
  [model k action-tests]
  (let [answered   (vec (next-method model k action-tests))
        id->action (u/index-by :id (data-testing.db/actions-by-ids
                                    (into [] (comp (filter k) (map :action_id) (distinct)) answered)))
        i+queries  (into []
                         (keep-indexed (fn [i {:keys [action_id parameters] :as action-test}]
                                         (when-let [query (and (get action-test k)
                                                               (runnable-filled-query (id->action action_id)
                                                                                      parameters))]
                                           [i query])))
                         answered)
        card-ids   (included-card-ids (mapv second i+queries))
        readable   (into #{}
                         (comp (filter mi/can-read?) (map :id))
                         (t2/hydrate (data-testing.db/cards-by-ids (into [] (comp cat (distinct)) card-ids)) :can_read))
        i->allowed (zipmap (map first i+queries) (map #(every? readable %) card-ids))]
    (into []
          (map-indexed (fn [i action-test]
                         (cond-> action-test
                           (contains? i->allowed i) (assoc k (i->allowed i)))))
          answered)))

(methodical/defmethod t2/batched-hydrate [:model/ActionTest :can_run]
  "Add whether the current user passes the checks of a run of each action test that the saved-test models share, and
  its action is a query action."
  [model k action-tests]
  (let [answered   (vec (next-method model k action-tests))
        id->action (u/index-by :id (data-testing.db/actions-by-ids
                                    (into [] (comp (filter k) (map :action_id) (distinct)) answered)))]
    (into []
          (map (fn [action-test]
                 (cond-> action-test
                   (get action-test k)
                   (assoc k (= :query (some-> (id->action (:action_id action-test)) :type keyword))))))
          answered)))

(defmethod mi/can-create? :model/ActionTest
  [_model instance]
  (boolean (some-> (:action_id instance) can-save-test?)))

(defmethod mi/can-update? :model/ActionTest
  [instance changes]
  (boolean (and (mi/can-write? instance)
                (some-> (:action_id changes (:action_id instance)) can-save-test?))))

;;; -------------------------------------------------- Validation --------------------------------------------------

(mu/defn validate-test :- :nil
  "Throws the typed refusal of a test of the Action `action-id` with the inputs, expectations and parameter values of
  `definition` that could not run. 404 when there is no such Action."
  [action-id  :- ::lib.schema.id/action
   definition :- ::data-testing.runner/definition]
  (data-testing.runner/validate-test :action (api/check-404 (data-testing.db/action action-id)) definition))

(defmethod data-testing.test-type/spec :action [_test-type]
  {:model      :model/ActionTest
   :run-topics {:start   :event/action-test-run-start
                :timeout :event/action-test-run-timeout}
   :subject    #(data-testing.db/action (:action_id %))
   ;; Actions have no Revisions, so a run records none.
   :subject-model           :model/Action
   :subject-key             :action_id
   :subject-definition-keys [:type :dataset_query :parameters]
   ;; The lint does not report actions with no test.
   :untested   (constantly [])})

;;; ---------------------------------------------------- Writes ----------------------------------------------------

(mu/defn create-action-tests! :- [:sequential ::data-testing.schema/action-test]
  "Insert the ActionTests `rows`, returning the inserted tests, each row normalized and validated by the column
  transforms of the model."
  ([rows :- [:sequential ::data-testing.schema/action-test.create]]
   (create-action-tests! rows nil))
  ([rows :- [:sequential ::data-testing.schema/action-test.create]
    opts :- :metabase.events.schema/write-opts]
   (data-testing.models/create-saved-tests! :model/ActionTest rows opts)))

(mu/defn update-action-tests! :- :nil
  "Apply the changes in each of `rows`, the id of an ActionTest and the columns to change, which the column transforms
  of the model normalize and validate, publishing one update event for all."
  ([rows :- [:sequential ::data-testing.schema/action-test.update]]
   (update-action-tests! rows nil))
  ([rows :- [:sequential ::data-testing.schema/action-test.update]
    opts :- :metabase.events.schema/write-opts]
   (data-testing.models/update-saved-tests! :model/ActionTest rows opts)))

(mu/defn delete-action-tests! :- :nil
  "Delete the ActionTests with `ids`."
  [ids :- [:sequential ms/PositiveInt]]
  (data-testing.models/delete-saved-tests! :action :model/ActionTest ids))

(defenterprise delete-action-tests-for-actions!
  "Deletes the tests of the actions with `action-ids` whatever the token says, since the rows outlive the feature."
  :feature :none
  [action-ids]
  (delete-action-tests! (data-testing.db/saved-test-ids-of-subjects :model/ActionTest :action_id (vec action-ids))))

;;; -------------------------------------------------- Revisions ---------------------------------------------------

(def ^:private revision-columns
  [:action_id :name :description :parameters :inputs :expectations])

(defn- revert-action-test!
  [id _user-id snapshot]
  (update-action-tests! [(assoc snapshot :id id)] {:writer :revert}))

(defn- action-ids-of-databases
  "The ids of the Actions that run against one of the Databases with `database-ids`."
  [database-ids]
  (vec (into (set (actions.models/action-ids-of-databases database-ids))
             (actions.models/model-implicit-action-ids-of-databases database-ids))))

;;; ---------------------------------------------------- Specs -----------------------------------------------------

(defmethod data-testing.models/saved-test-spec :model/ActionTest [_model]
  {:test-type                :action
   :subject-key              :action_id
   :subject                  data-testing.db/action
   :subjects                 data-testing.db/actions-by-ids
   :database-id              :database_id
   :database-columns         #{}
   :database-columns-via     {:card #{:database_id}}
   :subject-ids-of-databases action-ids-of-databases
   :validate-test            validate-test
   :refuses-archived?        true})

(defmethod app-db-copy/spec :model/ActionTest [_model]
  {:skip? false})

(defmethod serialization/spec :model/ActionTest [_]
  {:schema              ::data-testing.schema/external-action-test
   :insert!             #(create-action-tests! % {:writer :import})
   :update!             #(do (update-action-tests! % {:writer :import}) %)
   :delete!             delete-action-tests!
   :copy                [:entity_id :name :description :parameters :inputs :expectations]
   :transform           {:action_id  (serialization/fk-transform :model/Action)
                         :creator_id serialization/user-transform}
   :storage-paths       data-testing.serialization/action-test-storage-paths
   :import-dependencies data-testing.serialization/action-test-import-dependencies
   :export-dependencies data-testing.serialization/saved-test-export-dependencies})

(defmethod remote-sync/spec :model/ActionTest
  [_model]
  {:synced-items         data-testing.db/synced-action-test-items
   :synced-filter-clause data-testing.db/synced-action-tests-clause})

(defmethod revisions/spec :model/ActionTest [_model]
  {:track         revision-columns
   :skip          [:creator_id :entity_id]
   :schema        ::data-testing.schema/action-test.revision
   :authorize     :snapshot
   :before-revert #(data-testing.models/check-revert :model/ActionTest %1 %2 %3)
   :revert!       revert-action-test!})

(defmethod audit/spec :model/ActionTest [_model]
  {:track          [:action_id :name :description]
   :track-redacted [:creator_id :expectations :inputs :parameters]
   :skip           [:entity_id]})

(defmethod dependencies/spec :model/ActionTest [model]
  (data-testing.dependencies/saved-test-spec model (data-testing.models/saved-test-spec model)))
