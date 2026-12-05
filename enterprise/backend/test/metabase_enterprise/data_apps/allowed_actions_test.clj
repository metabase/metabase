(ns metabase-enterprise.data-apps.allowed-actions-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.models.data-app :as data-app]
   [metabase-enterprise.data-apps.models.data-app-allowed-action :as allowed-action]
   [metabase-enterprise.data-apps.test-util :as data-apps.tu :refer [exported-app import!]]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase-enterprise.http-actions.test-util :as actions-rest.tu]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase.actions.models :as actions.models]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.events.test-util :as events.tu]
   [metabase.models.interface :as mi]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [t] (mt/with-premium-features #{:data-apps} (t))))

(def ^:private action-a "allowedActionA0000001")

(def ^:private action-b "allowedActionB0000001")

(def ^:private fixtures-dir
  "The directory of the data apps the e2e tests sync, whose `data_app.yaml` files predate `allowed_actions`."
  "e2e/support/assets/data-apps/data_apps")

(defn- export!
  "Export the data apps with `ids` to `dir`."
  [dir ids]
  (data-apps.tu/export! dir :ids ids))

(defn- write-app!
  "Write the `data_app.yaml` with `fields` of the app with `slug` under `dump-dir`, with a bundle at its path."
  [dump-dir slug fields]
  (data-apps.tu/write-app-files! dump-dir slug fields {(:path fields) "console.log(1)"}))

(defn- app-yaml
  "The fields of the `data_app.yaml` of `app`, with the `extra` fields."
  [app & {:as extra}]
  (data-apps.tu/app-yaml (:entity_id app) (:slug app)
                         (merge {:name       (:name app)
                                 :collection (data-apps.tu/resource-collection-entity-id app)}
                                extra)))

(defn- allowed-action-ids
  "The entity ids of the actions `app` may call, sorted."
  [app]
  (vec (sort (t2/select-fn-vec :action_entity_id :model/DataAppAllowedAction :data_app_id (:id app)))))

(defn- import-error!
  "The messages of the exception an import of `dir` throws and of its causes, or nil when it loads."
  [dir]
  (try
    (import! dir)
    nil
    (catch clojure.lang.ExceptionInfo e
      (str/join "\n" (map ex-message (take-while some? (iterate ex-cause e)))))))

(defn- row-ids
  "The ids of the rows of the actions the app with `entity-id` may call, by their entity ids."
  [entity-id]
  (t2/select-fn->fn :action_entity_id :id :model/DataAppAllowedAction
                    :data_app_id (or (t2/select-one-pk :model/DataApp :entity_id entity-id) -1)))

(defn- do-with-import-app!
  "Call `f` with an app holding the allowed actions `stored`, or, when `stored` is `:new`, with the fields of one that
  only the import creates."
  [stored f]
  (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}]
    (if (= :new stored)
      (mt/with-model-cleanup [:model/DataApp]
        (f {:entity_id "newAllowedApp00000001" :slug "fresh" :name "Fresh" :resource_collection_id coll-id}))
      (mt/with-temp [:model/DataApp app {:slug "orders" :resource_collection_id coll-id}]
        (when (seq stored)
          (allowed-action/create-data-app-allowed-actions!
           (for [id stored] {:data_app_id (:id app) :action_entity_id id})))
        (f app)))))

(deftest import-test
  (is (not (t2/exists? :model/Action :entity_id [:in [action-a action-b]])))
  (doseq [[what stored file expected]
          [["each entity id of the list imports as a row of the app, also one that names no action"
            [] [action-a action-b] [action-a action-b]]
           ["an app that the import creates gets the list of its file"
            :new [action-a action-b] [action-a action-b]]
           ["an import that drops one id of the list deletes its row and keeps the others"
            [action-a action-b] [action-a] [action-a]]
           ["a data_app.yaml without the key leaves its app with no allowed actions"
            [action-a] :absent []]
           ["an import refuses a list that names an action twice, and the list stays"
            [action-b] [action-a action-a] #"Invalid DataApp .*allowed_actions.*more than once"]
           ["an import refuses a list with a malformed entity id"
            [] ["notAnEntityId"] #"Invalid DataApp .*allowed_actions"]]]
    (testing what
      (ts/with-random-dump-dir [dump-dir "allowed-actions-import-"]
        (do-with-import-app!
         stored
         (fn [app]
           (let [before (row-ids (:entity_id app))]
             (write-app! dump-dir (:slug app) (cond-> (app-yaml app) (vector? file) (assoc :allowed_actions file)))
             (let [error (import-error! dump-dir)
                   after (row-ids (:entity_id app))]
               (if (vector? expected)
                 (do (is (nil? error))
                     (is (= expected (sort (keys after))))
                     (testing "the ids it held keep their rows"
                       (is (= (select-keys before (keys after)) (select-keys after (keys before))))))
                 (do (is (re-find expected (str error)))
                     (is (= before after))))))))))))

(deftest export-test
  (doseq [[what stored expected] [["an app exports its list in byte order, also an id that names no action"
                                   [action-b action-a] [action-a action-b]]
                                  ["an app without allowed actions exports without the key"
                                   [] :absent]]]
    (testing what
      (ts/with-random-dump-dir [export-dir "allowed-actions-export-"]
        (do-with-import-app!
         stored
         (fn [app]
           (export! export-dir [(:id app)])
           (is (= expected (get (exported-app export-dir "orders") :allowed_actions :absent))))))))
  (let [fixtures (sort (filter #(.exists ^java.io.File %)
                               (map #(io/file % "data_app.yaml") (.listFiles (io/file fixtures-dir)))))]
    (is (seq fixtures))
    (doseq [^java.io.File fixture fixtures
            :let                  [entity (yaml/from-file fixture)
                                   slug   (:slug entity)]]
      (testing (str "the e2e fixture " fixture " imports and exports as before, without allowed_actions")
        (ts/with-random-dump-dir [dump-dir "allowed-actions-fixture-"]
          (ts/with-random-dump-dir [export-dir "allowed-actions-fixture-export-"]
            (mt/with-temp [:model/Collection _ {:entity_id (:collection entity) :namespace :data-apps}]
              (mt/with-model-cleanup [:model/DataApp]
                (write-app! dump-dir slug entity)
                (import! dump-dir)
                (let [app (t2/select-one :model/DataApp :entity_id (:entity_id entity))]
                  (is (= [] (allowed-action-ids app)))
                  (export! export-dir [(:id app)])
                  (is (= (into {} (remove (comp nil? val)) entity)
                         (exported-app export-dir slug))))))))))))

(deftest shared-action-reimport-test
  (testing "two apps of one import that allow the same action each keep their own row, also when imported again"
    (ts/with-random-dump-dir [dump-dir "allowed-actions-shared-"]
      (mt/with-temp [:model/Collection {coll-1 :id} {:namespace :data-apps}
                     :model/Collection {coll-2 :id} {:namespace :data-apps}
                     :model/DataApp    app-1        {:slug "orders" :resource_collection_id coll-1}
                     :model/DataApp    app-2        {:slug "invoices" :resource_collection_id coll-2}]
        (write-app! dump-dir "orders" (app-yaml app-1 :allowed_actions [action-a]))
        (write-app! dump-dir "invoices" (app-yaml app-2 :allowed_actions [action-a]))
        (let [rows #(t2/select-fn-set (juxt :id :data_app_id :action_entity_id) :model/DataAppAllowedAction
                                      :data_app_id [:in [(:id app-1) (:id app-2)]])]
          (import! dump-dir)
          (let [imported (rows)]
            (is (= #{[(:id app-1) action-a] [(:id app-2) action-a]} (into #{} (map rest) imported)))
            (import! dump-dir)
            (is (= imported (rows)))))))))

(deftest app-delete-cascades-test
  (ts/with-random-dump-dir [dump-dir "allowed-actions-delete-"]
    (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                   :model/DataApp    app           {:slug "orders" :resource_collection_id coll-id}]
      (write-app! dump-dir "orders" (app-yaml app :allowed_actions [action-a action-b]))
      (import! dump-dir)
      (is (= [action-a action-b] (allowed-action-ids app)))
      (data-app/delete-data-apps! [(:id app)])
      (is (not (t2/exists? :model/DataAppAllowedAction :data_app_id (:id app)))))))

(deftest worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-additional-premium-features #{:data-apps}
      (ts/with-random-dump-dir [dump-dir "allowed-actions-worktree-"]
        (mt/with-temp [:model/Action {main-http :entity_id} {:type :http_action :name "mainDiscount"}]
          (mdb/with-worktree-scope worktree-id
            (mt/with-temp [:model/Collection {coll-id :id}       {:namespace :data-apps}
                           :model/DataApp    {app-id :id :as app} {:slug "orders" :resource_collection_id coll-id}
                           :model/Action     {http :entity_id}   {:type :http_action :name "requestDiscount"}]
              (let [rows #(mdb/with-all-worktrees-scope
                            (t2/select-fn-set (juxt :worktree_id :action_entity_id) :data_app_allowed_action
                                              :data_app_id app-id))]
                (write-app! dump-dir "orders" (app-yaml app :allowed_actions [action-a]))
                (import! dump-dir)
                (testing "the rows an import gives an app of a worktree are in that worktree"
                  (is (= #{[worktree-id action-a]} (rows))))
                (testing "the main app reads none of them"
                  (is (not (mdb/with-default-worktree-scope
                             (t2/exists? :model/DataAppAllowedAction :data_app_id app-id)))))
                (testing "the list of an app of a worktree is set in that worktree"
                  (data-app/set-allowed-actions! app-id [http])
                  (is (= #{[worktree-id http]} (rows))))
                (testing "an action of another worktree is refused"
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo (re-pattern main-http)
                                        (data-app/set-allowed-actions! app-id [http main-http]))))
                (testing "the app is not found from the main app"
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Not found"
                                        (mdb/with-default-worktree-scope
                                          (data-app/set-allowed-actions! app-id [main-http])))))
                (is (= #{[worktree-id http]} (rows)))))))))))

(deftest statement-counts-do-not-grow-test
  (mt/with-temp [:model/Collection {coll-id :id}       {:namespace :data-apps}
                 :model/DataApp    {app-id :id}        {:slug "orders" :resource_collection_id coll-id}
                 :model/DataApp    a1 {} :model/DataApp a2 {} :model/DataApp a3 {}
                 :model/DataApp    a4 {} :model/DataApp a5 {} :model/DataApp a6 {}
                 :model/Action     {h1 :entity_id}     {:type :http_action :name "countedA1"}
                 :model/Action     {h2 :entity_id}     {:type :http_action :name "countedA2"}
                 :model/Action     {h3 :entity_id}     {:type :http_action :name "countedA3"}
                 :model/Action     {h4 :entity_id}     {:type :http_action :name "countedA4"}
                 :model/Action     {h5 :entity_id}     {:type :http_action :name "countedA5"}
                 :model/Action     {h6 :entity_id}     {:type :http_action_provider :name "countedA6"}]
    (let [apps  [a1 a2 a3 a4 a5 a6]
          http  [h1 h2 h3 h4 h5 h6]
          gone? #{a1 a6}
          rows  (fn [n]
                  (mapv #(hash-map :data_app_id app-id :action_entity_id (format "countedAction%08d" %)) (range n)))]
      (allowed-action/create-data-app-allowed-actions!
       (for [app apps, id (cond-> [h1] (gone? app) (conj action-b action-a))]
         {:data_app_id (:id app) :action_entity_id id}))
      (testing "the hydrations read the lists in byte order, and the ids of them that name no live HTTP action"
        (is (= (for [app apps] (sort (cond-> [h1] (gone? app) (conj action-b action-a))))
               (map :allowed_actions (t2/hydrate apps :allowed_actions))))
        (is (= (for [app apps] (if (gone? app) [action-a action-b] []))
               (map :missing_actions (t2/hydrate apps :missing_actions)))))
      (doseq [[what counted]
              {"the write functions"
               (fn [n]
                 (let [created (atom nil)]
                   [(events.tu/statement-count!
                     #(reset! created (allowed-action/create-data-app-allowed-actions! (rows n))))
                    (events.tu/statement-count!
                     #(allowed-action/delete-data-app-allowed-actions! (mapv :id @created)))]))
               "set-allowed-actions!"
               (fn [n]
                 [(events.tu/statement-count! #(data-app/set-allowed-actions! app-id (vec (take n http))))
                  (events.tu/statement-count! #(data-app/set-allowed-actions! app-id []))])
               "the :allowed_actions hydration"
               (fn [n] (events.tu/statement-count! #(t2/hydrate (vec (take n apps)) :allowed_actions)))
               "the :missing_actions hydration"
               (fn [n] (events.tu/statement-count! #(t2/hydrate (vec (take n apps)) :missing_actions)))}]
        (testing what
          (counted 1)
          (is (= (counted 2) (counted 6))))))))

;;; ------------------------------------------------ Editing the list -------------------------------------------------

(defn- allowed-actions-url [app]
  (data-apps.tu/app-url app "allowed-actions"))

(deftest edit-test
  (ts/with-random-dump-dir [export-dir "allowed-actions-edit-"]
    (mt/with-temp [:model/Collection {coll-id :id}         {:namespace :data-apps}
                   :model/DataApp    app                   {:slug "orders" :resource_collection_id coll-id}
                   :model/Action     {http :entity_id}     {:type :http_action :name "requestDiscount"}
                   :model/Action     {provider :entity_id} {:type :http_action_provider :name "fileBugReport"}]
      (let [ids (vec (sort [http provider]))
            put #(mt/user-http-request :crowberto :put 200 (allowed-actions-url app) {:entity_ids %})]
        (testing "an admin sets the list, which the response holds in byte order"
          (is (=? {:slug "orders" :allowed_actions ids} (put (vec (reverse ids)))))
          (is (= ids (allowed-action-ids app))))
        (testing "the app's metadata holds the list"
          (is (=? {:allowed_actions ids} (mt/user-http-request :crowberto :get 200 (data-apps.tu/app-url app))))
          (is (=? [{:allowed_actions ids}]
                  (filter (comp #{"orders"} :slug) (mt/user-http-request :crowberto :get 200 "ee/apps")))))
        (testing "the YAML export reflects the list"
          (export! export-dir [(:id app)])
          (is (= ids (:allowed_actions (exported-app export-dir "orders")))))
        (testing "removing one id keeps the other"
          (is (=? {:allowed_actions [http]} (put [http])))
          (is (= [http] (allowed-action-ids app))))
        (testing "an empty list clears it"
          (is (=? {:allowed_actions []} (put [])))
          (is (= [] (allowed-action-ids app))))
        (testing "a change of the list publishes one update of the app, and the same list nothing"
          (is (=? [[:event/data-app-update {:changes [{:object {:id (:id app)}}]}]]
                  (events.tu/published-events! #(put [http]))))
          (is (= [] (events.tu/published-topics! #(put [http])))))))))

(defn- do-read-only!
  "Call `f` under read-only remote sync, when `read-only?`."
  [read-only? f]
  (if read-only?
    (mt/with-premium-features #{:data-apps :remote-sync}
      (mt/with-temporary-setting-values [remote-sync-url  "https://github.com/test/repo.git"
                                         remote-sync-type :read-only]
        (f)))
    (f)))

(deftest edit-refused-test
  (mt/with-temp [:model/Collection {coll-id :id}         {:namespace :data-apps}
                 :model/DataApp    app                   {:slug "orders" :resource_collection_id coll-id}
                 :model/Action     {http :entity_id}     {:type :http_action :name "requestDiscount"}
                 :model/Action     {implicit :entity_id} {:type :implicit}
                 :model/Action     {archived :entity_id} {:type :http_action :name "oldDiscount" :archived true}]
    (let [no-perms "You don't have permissions to do that."]
      (doseq [[what user request-options read-only? ids status message]
              [["a non-admin can't edit the list" :rasta nil false [http] 403 no-perms]
               ["a data app can't, even an admin's" :crowberto (data-apps.tu/as-app nil) false [http] 403 nil]
               ["under read-only remote sync the list is git-only" :crowberto nil true [http] 403 no-perms]
               ["the list with an unknown id is refused" :crowberto nil false [http action-a] 400 (re-pattern action-a)]
               ["the list with an implicit action's id is refused" :crowberto nil false [http implicit] 400
                (re-pattern implicit)]
               ["the list with an archived HTTP action's id is refused" :crowberto nil false [http archived] 400
                (re-pattern archived)]
               ["a list that names an action twice is refused" :crowberto nil false [http http] 400 nil]]]
        (testing what
          (let [body (do-read-only! read-only?
                                    #(apply mt/user-http-request user :put status (allowed-actions-url app)
                                            (concat (some-> request-options vector) [{:entity_ids ids}])))]
            (cond
              (string? message) (is (= message body))
              message           (is (re-find message body))))
          (testing "and the list stays as it was"
            (is (= [] (allowed-action-ids app)))))))))

(deftest stored-unknown-id-kept-test
  (testing "an id the list already holds is kept although it names no action, so an admin can remove another one"
    (ts/with-random-dump-dir [dump-dir "allowed-actions-stored-unknown-"]
      (mt/with-temp [:model/Collection {coll-id :id}     {:namespace :data-apps}
                     :model/DataApp    app               {:slug "orders" :resource_collection_id coll-id}
                     :model/Action     {http :entity_id} {:type :http_action :name "requestDiscount"}]
        (write-app! dump-dir "orders" (app-yaml app :allowed_actions (vec (sort [http action-a action-b]))))
        (import! dump-dir)
        (is (=? {:allowed_actions (vec (sort [http action-b]))}
                (mt/user-http-request :crowberto :put 200 (allowed-actions-url app)
                                      {:entity_ids [http action-b]})))))))

(deftest can-update-test
  (mt/with-temp [:model/DataApp {id :id} {}]
    (let [can-update? (fn [superuser? changes]
                        (binding [api/*is-superuser?* superuser?]
                          (mi/can-update? (t2/hydrate (t2/select-one :model/DataApp :id id) :can_write) changes)))]
      (testing "a superuser may change the list, with enabled or alone, and nothing else with it"
        (is (true? (can-update? true {:allowed_actions [action-a]})))
        (is (true? (can-update? true {:enabled false :allowed_actions []})))
        (is (false? (can-update? true {:allowed_actions [] :name "Renamed"}))))
      (testing "a non-superuser may not"
        (is (false? (can-update? false {:allowed_actions []}))))
      (testing "on a read-only remote-sync instance a superuser still enables, but not with the list"
        (mt/with-premium-features #{:data-apps :remote-sync}
          (mt/with-temporary-setting-values [remote-sync-url  "https://github.com/test/repo.git"
                                             remote-sync-type :read-only]
            (is (false? (can-update? true {:enabled false :allowed_actions []})))
            (is (true? (can-update? true {:enabled false})))))))))

(defn- edge?
  "Whether the graph holds an edge from the data app with `app-id` to the action with `action-id`."
  [app-id action-id]
  (t2/exists? :model/Dependency
              :from_entity_type "data-app" :from_entity_id app-id
              :to_entity_type "action" :to_entity_id action-id))

(defn- compute!
  "Run the dependency job over what the writes of `thunk` marked stale."
  [thunk]
  (deps.test/do-with-immediate-hook-writes thunk)
  (deps.test/synchronously-run-dependency-job!))

(deftest dependency-edges-test
  (mt/with-premium-features #{:data-apps :dependencies}
    (ts/with-random-dump-dir [dump-dir "allowed-actions-edges-"]
      (mt/with-model-cleanup [:model/Action]
        (mt/with-temp [:model/Collection {coll-id :id}        {:namespace :data-apps}
                       :model/DataApp    {app-id :id :as app} {:slug "orders" :resource_collection_id coll-id}]
          (let [action       (atom (actions-rest.tu/load-request-discount!))
                http         (:entity_id @action)
                import-list! (fn [& ids]
                               (write-app! dump-dir "orders" (cond-> (app-yaml app)
                                                               (seq ids) (assoc :allowed_actions (vec ids))))
                               (import! dump-dir))
                archive!     #(actions.models/update-actions! [{:id (:id @action) :archived %}] nil)]
            (doseq [[what thunk edge also]
                    [["an app that lists an HTTP action depends on it"
                      #(data-app/set-allowed-actions! app-id [http]) true]
                     ["removing the action from the list drops the edge"
                      #(data-app/set-allowed-actions! app-id []) false]
                     ["adding it back restores the edge"
                      #(data-app/set-allowed-actions! app-id [http]) true]
                     ["archiving the action drops the edge" #(archive! true) false]
                     ["restoring it brings the edge back" #(archive! false) true]
                     ["deleting the action removes the edge, the list keeping its entity id"
                      #(actions.models/delete-actions! [(:id @action)]) false #(= [http] (allowed-action-ids app))]
                     ["importing it again restores the edge to the new row"
                      #(reset! action (actions-rest.tu/load-request-discount!)) true #(= http (:entity_id @action))]
                     ["an import that drops it removes the edge" import-list! false]
                     ["an import that adds the action adds the edge" #(import-list! http) true]]]
              (testing what
                (compute! thunk)
                (is (= edge (edge? app-id (:id @action))))
                (when also
                  (is (also)))))))))))
