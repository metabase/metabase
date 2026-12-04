(ns metabase-enterprise.data-apps.allowed-actions-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.models.data-app :as data-app]
   [metabase-enterprise.data-apps.models.data-app-allowed-action :as allowed-action]
   [metabase-enterprise.data-apps.test-util :as data-apps.tu]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase-enterprise.serialization.core :as ee.serialization]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase.actions.models :as actions.models]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.events.test-util :as events.tu]
   [metabase.models.interface :as mi]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private action-a "allowedActionA0000001")

(def ^:private action-b "allowedActionB0000001")

(def ^:private fixtures-dir
  "The directory of the data apps the e2e tests sync, whose `data_app.yaml` files predate `allowed_actions`."
  "e2e/support/assets/data-apps/data_apps")

(defn- export!
  "Export the data apps with `ids` to `dir`."
  [dir ids]
  (ee.serialization/store! (serialization/export :model/DataApp (ee.serialization/select-rows :model/DataApp {:ids ids}))
                           (ee.serialization/file-writer dir)))

(defn- import! [dir]
  (ee.serialization/load-metabase! (ee.serialization/ingest-yaml dir)))

(defn- write-app!
  "Write `yaml-text`, the `data_app.yaml` of the app with `slug`, under `dump-dir`, with a bundle at its path."
  [dump-dir slug yaml-text]
  (let [app-dir (io/file dump-dir "data_apps" slug)
        bundle  (io/file app-dir ^String (:path (yaml/parse-string yaml-text)))]
    (io/make-parents bundle)
    (spit (io/file app-dir "data_app.yaml") yaml-text)
    (spit bundle "console.log(1)")))

(defn- app-yaml
  "The text of the `data_app.yaml` of `app`, with the `extra` keys."
  [app & {:as extra}]
  (yaml/generate-string
   (merge {:serdes/meta [{:model "DataApp"}]
           :entity_id   (:entity_id app)
           :slug        (:slug app)
           :name        (:name app)
           :path        "dist/index.js"
           :collection  (t2/select-one-fn :entity_id :model/Collection :id (:resource_collection_id app))}
          extra)))

(defn- exported-app
  "The `data_app.yaml` of the app with `slug` that an export wrote to `dir`."
  [dir slug]
  (yaml/from-file (io/file dir "data_apps" slug "data_app.yaml")))

(defn- allowed-action-ids
  "The entity ids of the actions `app` may call, sorted."
  [app]
  (vec (sort (t2/select-fn-vec :action_entity_id :model/DataAppAllowedAction :data_app_id (:id app)))))

(deftest yaml-list-test
  (mt/with-premium-features #{:data-apps}
    (ts/with-random-dump-dir [dump-dir "allowed-actions-import-"]
      (ts/with-random-dump-dir [export-dir "allowed-actions-export-"]
        (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                       :model/DataApp    app           {:slug "orders" :resource_collection_id coll-id}]
          (write-app! dump-dir "orders" (app-yaml app :allowed_actions [action-a action-b]))
          (import! dump-dir)
          (testing "each entity id of the list imports as a row of the app"
            (is (= [action-a action-b] (allowed-action-ids app))))
          (export! export-dir [(:id app)])
          (testing "the app exports the same list"
            (is (= [action-a action-b] (:allowed_actions (exported-app export-dir "orders"))))))))))

(deftest shared-action-reimport-test
  (testing "two apps of one import that allow the same action each keep their own row, also when imported again"
    (mt/with-premium-features #{:data-apps}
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
              (is (= imported (rows))))))))))

(deftest empty-not-written-test
  (mt/with-premium-features #{:data-apps}
    (ts/with-random-dump-dir [dump-dir "allowed-actions-empty-"]
      (ts/with-random-dump-dir [export-dir "allowed-actions-empty-export-"]
        (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                       :model/DataApp    app           {:slug "orders" :resource_collection_id coll-id}]
          (testing "an app without allowed actions exports without the key"
            (export! export-dir [(:id app)])
            (is (not (contains? (exported-app export-dir "orders") :allowed_actions))))
          (testing "a data_app.yaml without the key leaves its app with no allowed actions"
            (write-app! dump-dir "orders" (app-yaml app :allowed_actions [action-a]))
            (import! dump-dir)
            (is (= [action-a] (allowed-action-ids app)))
            (write-app! dump-dir "orders" (app-yaml app))
            (import! dump-dir)
            (is (= [] (allowed-action-ids app)))))))
    (let [fixtures (sort (filter #(.exists ^java.io.File %)
                                 (map #(io/file % "data_app.yaml") (.listFiles (io/file fixtures-dir)))))]
      (is (seq fixtures))
      (doseq [^java.io.File fixture fixtures
              :let                  [text   (slurp fixture)
                                     entity (yaml/parse-string text)
                                     slug   (:slug entity)]]
        (testing (str "the e2e fixture " fixture " imports and exports as before, without allowed_actions")
          (ts/with-random-dump-dir [dump-dir "allowed-actions-fixture-"]
            (ts/with-random-dump-dir [export-dir "allowed-actions-fixture-export-"]
              (mt/with-temp [:model/Collection _ {:entity_id (:collection entity) :namespace :data-apps}]
                (mt/with-model-cleanup [:model/DataApp]
                  (write-app! dump-dir slug text)
                  (import! dump-dir)
                  (let [app (t2/select-one :model/DataApp :entity_id (:entity_id entity))]
                    (is (= [] (allowed-action-ids app)))
                    (export! export-dir [(:id app)])
                    (is (= (into {} (remove (comp nil? val)) entity)
                           (exported-app export-dir slug)))))))))))))

(deftest unknown-ids-kept-test
  (mt/with-premium-features #{:data-apps}
    (ts/with-random-dump-dir [dump-dir "allowed-actions-unknown-"]
      (ts/with-random-dump-dir [export-dir "allowed-actions-unknown-export-"]
        (mt/with-model-cleanup [:model/Action]
          (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                         :model/DataApp    app           {:slug "orders" :resource_collection_id coll-id}]
            (let [action  (first (serialization/load :model/Action
                                                     [(yaml/parse-string
                                                       (slurp (io/resource "http_actions/request_discount.yaml")))]))
                  allowed (vec (sort [(:entity_id action) action-a]))]
              (is (not (t2/exists? :model/Action :entity_id action-a)))
              (write-app! dump-dir "orders" (app-yaml app :allowed_actions allowed))
              (testing "an entity id that names no action imports as it is"
                (import! dump-dir)
                (is (= allowed (allowed-action-ids app))))
              (testing "deleting an allowed action leaves the list as it is"
                (actions.models/delete-actions! [(:id action)])
                (is (= allowed (allowed-action-ids app))))
              (testing "the export writes the ids unchanged"
                (export! export-dir [(:id app)])
                (is (= allowed (:allowed_actions (exported-app export-dir "orders"))))))))))))

(defn- import-error!
  "The messages of the exception an import of `dir` throws and of its causes, or nil when it loads."
  [dir]
  (try
    (import! dir)
    nil
    (catch clojure.lang.ExceptionInfo e
      (str/join "\n" (map ex-message (take-while some? (iterate ex-cause e)))))))

(deftest invalid-list-refused-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                   :model/DataApp    app           {:slug "orders" :resource_collection_id coll-id}]
      (doseq [[ids expected] [[[action-a action-a] #"Invalid DataApp .*allowed_actions.*more than once"]
                              [["notAnEntityId"] #"Invalid DataApp .*allowed_actions"]]]
        (testing (str "an import refuses the list " (pr-str ids))
          (ts/with-random-dump-dir [dump-dir "allowed-actions-invalid-"]
            (write-app! dump-dir "orders" (app-yaml app :allowed_actions ids))
            (is (re-find expected (str (import-error! dump-dir))))
            (is (= [] (allowed-action-ids app)))))))))

(deftest app-delete-cascades-test
  (mt/with-premium-features #{:data-apps}
    (ts/with-random-dump-dir [dump-dir "allowed-actions-delete-"]
      (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                     :model/DataApp    app           {:slug "orders" :resource_collection_id coll-id}]
        (write-app! dump-dir "orders" (app-yaml app :allowed_actions [action-a action-b]))
        (import! dump-dir)
        (is (= [action-a action-b] (allowed-action-ids app)))
        (data-app/delete-data-apps! [(:id app)])
        (is (not (t2/exists? :model/DataAppAllowedAction :data_app_id (:id app))))))))

(deftest worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-additional-premium-features #{:data-apps}
      (ts/with-random-dump-dir [dump-dir "allowed-actions-worktree-"]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                         :model/DataApp    app           {:slug "orders" :resource_collection_id coll-id}]
            (write-app! dump-dir "orders" (app-yaml app :allowed_actions [action-a]))
            (import! dump-dir)
            (testing "the rows of an app of a worktree are in that worktree"
              (is (= #{worktree-id}
                     (mdb/with-all-worktrees-scope
                       (t2/select-fn-set :worktree_id :data_app_allowed_action :data_app_id (:id app))))))
            (testing "the main app reads none of them"
              (is (not (mdb/with-default-worktree-scope
                         (t2/exists? :model/DataAppAllowedAction :data_app_id (:id app))))))))))))

(deftest write-functions-statement-counts-do-not-grow-test
  (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                 :model/DataApp    {app-id :id}  {:slug "orders" :resource_collection_id coll-id}]
    (let [rows    (fn [n] (mapv #(hash-map :data_app_id app-id :action_entity_id (format "countedAction%08d" %)) (range n)))
          counted (fn [n]
                    (let [created (atom nil)
                          create  (events.tu/statement-count!
                                   #(reset! created (allowed-action/create-data-app-allowed-actions! (rows n))))
                          delete  (events.tu/statement-count!
                                   #(allowed-action/delete-data-app-allowed-actions! (mapv :id @created)))]
                      [create delete]))]
      (counted 1)
      (is (= (counted 2) (counted 6))))))

(deftest first-import-of-new-app-test
  (testing "an app that the import creates gets the list of its file"
    (mt/with-premium-features #{:data-apps}
      (ts/with-random-dump-dir [dump-dir "allowed-actions-new-app-"]
        (mt/with-temp [:model/Collection {coll-entity-id :entity_id} {:namespace :data-apps}]
          (mt/with-model-cleanup [:model/DataApp]
            (let [entity-id "newAllowedApp00000001"]
              (write-app! dump-dir "fresh" (yaml/generate-string {:serdes/meta     [{:model "DataApp"}]
                                                                  :entity_id       entity-id
                                                                  :slug            "fresh"
                                                                  :name            "Fresh"
                                                                  :path            "dist/index.js"
                                                                  :collection      coll-entity-id
                                                                  :allowed_actions [action-a action-b]}))
              (import! dump-dir)
              (is (= [action-a action-b] (allowed-action-ids (t2/select-one :model/DataApp :entity_id entity-id)))))))))))

(deftest import-removes-one-id-test
  (testing "an import that drops one id of the list deletes its row and keeps the others"
    (mt/with-premium-features #{:data-apps}
      (ts/with-random-dump-dir [dump-dir "allowed-actions-remove-one-"]
        (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                       :model/DataApp    app           {:slug "orders" :resource_collection_id coll-id}]
          (let [rows #(t2/select-fn-set (juxt :id :action_entity_id) :model/DataAppAllowedAction :data_app_id (:id app))]
            (write-app! dump-dir "orders" (app-yaml app :allowed_actions [action-a action-b]))
            (import! dump-dir)
            (let [kept (into #{} (filter (comp #{action-a} second)) (rows))]
              (write-app! dump-dir "orders" (app-yaml app :allowed_actions [action-a]))
              (import! dump-dir)
              (is (= kept (rows))))))))))

;;; ------------------------------------------------ Editing the list -------------------------------------------------

(defn- allowed-actions-url [app]
  (data-apps.tu/app-url app "allowed-actions"))

(deftest edit-test
  (mt/with-premium-features #{:data-apps}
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
            (is (= [] (allowed-action-ids app)))))))))

(deftest edit-publishes-app-update-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp [:model/Collection {coll-id :id}     {:namespace :data-apps}
                   :model/DataApp    {app-id :id}      {:slug "orders" :resource_collection_id coll-id}
                   :model/Action     {http :entity_id} {:type :http_action :name "requestDiscount"}]
      (testing "a change of the list publishes one update of the app"
        (is (=? [[:event/data-app-update {:changes [{:object {:id app-id}}]}]]
                (events.tu/published-events! #(data-app/set-allowed-actions! app-id [http])))))
      (testing "the same list publishes nothing"
        (is (= [] (events.tu/published-topics! #(data-app/set-allowed-actions! app-id [http]))))))))

(deftest refuse-unknown-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp [:model/Collection {coll-id :id}        {:namespace :data-apps}
                   :model/DataApp    app                  {:slug "orders" :resource_collection_id coll-id}
                   :model/Action     {http :entity_id}     {:type :http_action :name "requestDiscount"}
                   :model/Action     {implicit :entity_id} {:type :implicit}
                   :model/Action     {archived :entity_id} {:type :http_action :name "oldDiscount" :archived true}]
      (doseq [[what id] [["an unknown id" action-a]
                         ["an implicit action's id" implicit]
                         ["an archived HTTP action's id" archived]]]
        (testing (str "the list with " what " is refused, and stays as it was")
          (is (re-find (re-pattern id)
                       (mt/user-http-request :crowberto :put 400 (allowed-actions-url app) {:entity_ids [http id]})))
          (is (= [] (allowed-action-ids app)))))
      (testing "a list that names an action twice is refused"
        (mt/user-http-request :crowberto :put 400 (allowed-actions-url app) {:entity_ids [http http]})
        (is (= [] (allowed-action-ids app)))))))

(deftest stored-unknown-id-kept-test
  (testing "an id the list already holds is kept although it names no action, so an admin can remove another one"
    (mt/with-premium-features #{:data-apps}
      (ts/with-random-dump-dir [dump-dir "allowed-actions-stored-unknown-"]
        (mt/with-temp [:model/Collection {coll-id :id}     {:namespace :data-apps}
                       :model/DataApp    app               {:slug "orders" :resource_collection_id coll-id}
                       :model/Action     {http :entity_id} {:type :http_action :name "requestDiscount"}]
          (write-app! dump-dir "orders" (app-yaml app :allowed_actions (vec (sort [http action-a action-b]))))
          (import! dump-dir)
          (is (=? {:allowed_actions (vec (sort [http action-b]))}
                  (mt/user-http-request :crowberto :put 200 (allowed-actions-url app)
                                        {:entity_ids [http action-b]}))))))))

(deftest read-only-sync-test
  (mt/with-premium-features #{:data-apps :remote-sync}
    (mt/with-temp [:model/Collection {coll-id :id}     {:namespace :data-apps}
                   :model/DataApp    app               {:slug "orders" :resource_collection_id coll-id}
                   :model/Action     {http :entity_id} {:type :http_action :name "requestDiscount"}]
      (mt/with-temporary-setting-values [remote-sync-url  "https://github.com/test/repo.git"
                                         remote-sync-type :read-only]
        (testing "under read-only remote sync the list is git-only"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :crowberto :put 403 (allowed-actions-url app) {:entity_ids [http]})))
          (is (= [] (allowed-action-ids app))))))))

(deftest non-admin-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp [:model/Collection {coll-id :id}     {:namespace :data-apps}
                   :model/DataApp    app               {:slug "orders" :resource_collection_id coll-id}
                   :model/Action     {http :entity_id} {:type :http_action :name "requestDiscount"}]
      (testing "a non-admin can't edit the list"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :put 403 (allowed-actions-url app) {:entity_ids [http]}))))
      (testing "a data app can't, even an admin's"
        (mt/user-http-request :crowberto :put 403 (allowed-actions-url app)
                              {:request-options {:headers {"x-metabase-client" "data-app"}}}
                              {:entity_ids [http]}))
      (is (= [] (allowed-action-ids app))))))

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
      (testing "on a read-only remote-sync instance nobody may, though a superuser still enables"
        (mt/with-premium-features #{:data-apps :remote-sync}
          (mt/with-temporary-setting-values [remote-sync-url  "https://github.com/test/repo.git"
                                             remote-sync-type :read-only]
            (is (false? (can-update? true {:allowed_actions []})))
            (is (false? (can-update? true {:enabled false :allowed_actions []})))
            (is (true? (can-update? true {:enabled false})))))))))

(deftest edit-in-worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-additional-premium-features #{:data-apps}
      (mt/with-temp [:model/Action {main-http :entity_id} {:type :http_action :name "mainDiscount"}]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/Collection {coll-id :id}     {:namespace :data-apps}
                         :model/DataApp    {app-id :id}      {:slug "orders" :resource_collection_id coll-id}
                         :model/Action     {http :entity_id} {:type :http_action :name "requestDiscount"}]
            (testing "the list of an app of a worktree is set in that worktree"
              (data-app/set-allowed-actions! app-id [http])
              (is (= #{[worktree-id http]}
                     (mdb/with-all-worktrees-scope
                       (t2/select-fn-set (juxt :worktree_id :action_entity_id) :data_app_allowed_action
                                         :data_app_id app-id)))))
            (testing "an action of another worktree is refused"
              (is (thrown-with-msg? clojure.lang.ExceptionInfo (re-pattern main-http)
                                    (data-app/set-allowed-actions! app-id [http main-http]))))
            (testing "the app is not found from the main app"
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Not found"
                                    (mdb/with-default-worktree-scope
                                      (data-app/set-allowed-actions! app-id [main-http])))))
            (is (= [http] (mdb/with-all-worktrees-scope
                            (t2/select-fn-vec :action_entity_id :data_app_allowed_action :data_app_id app-id))))))))))

(deftest set-allowed-actions-statement-counts-do-not-grow-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp [:model/Collection {coll-id :id}   {:namespace :data-apps}
                   :model/DataApp    {app-id :id}    {:slug "orders" :resource_collection_id coll-id}
                   :model/Action     {a1 :entity_id} {:type :http_action :name "countedA1"}
                   :model/Action     {a2 :entity_id} {:type :http_action :name "countedA2"}
                   :model/Action     {a3 :entity_id} {:type :http_action :name "countedA3"}
                   :model/Action     {a4 :entity_id} {:type :http_action :name "countedA4"}
                   :model/Action     {a5 :entity_id} {:type :http_action :name "countedA5"}
                   :model/Action     {a6 :entity_id} {:type :http_action_provider :name "countedA6"}]
      (let [ids     [a1 a2 a3 a4 a5 a6]
            counted (fn [n]
                      [(events.tu/statement-count! #(data-app/set-allowed-actions! app-id (vec (take n ids))))
                       (events.tu/statement-count! #(data-app/set-allowed-actions! app-id []))])]
        (counted 1)
        (is (= (counted 2) (counted 6)))))))

(deftest allowed-actions-hydration-statement-counts-do-not-grow-test
  (mt/with-temp [:model/DataApp a1 {} :model/DataApp a2 {} :model/DataApp a3 {}
                 :model/DataApp a4 {} :model/DataApp a5 {} :model/DataApp a6 {}]
    (let [apps [a1 a2 a3 a4 a5 a6]]
      (allowed-action/create-data-app-allowed-actions!
       (for [app apps, id [action-b action-a]] {:data_app_id (:id app) :action_entity_id id}))
      (is (= (repeat 6 [action-a action-b]) (map :allowed_actions (t2/hydrate apps :allowed_actions))))
      (let [counted (fn [n] (events.tu/statement-count! #(t2/hydrate (vec (take n apps)) :allowed_actions)))]
        (counted 1)
        (is (= (counted 2) (counted 6)))))))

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

(deftest edges-test
  (mt/with-premium-features #{:data-apps :dependencies}
    (mt/with-temp [:model/Collection {coll-id :id}                       {:namespace :data-apps}
                   :model/DataApp    {app-id :id}                        {:slug "orders" :resource_collection_id coll-id}
                   :model/Action     {action-id :id, http :entity_id}    {:type :http_action :name "requestDiscount"}]
      (compute! #(data-app/set-allowed-actions! app-id [http]))
      (testing "an app that lists an HTTP action depends on it"
        (is (edge? app-id action-id))))))

(deftest recompute-on-list-change-test
  (mt/with-premium-features #{:data-apps :dependencies}
    (mt/with-temp [:model/Collection {coll-id :id}                       {:namespace :data-apps}
                   :model/DataApp    {app-id :id}                        {:slug "orders" :resource_collection_id coll-id}
                   :model/Action     {action-id :id, http :entity_id}    {:type :http_action :name "requestDiscount"}]
      (compute! #(data-app/set-allowed-actions! app-id [http]))
      (is (edge? app-id action-id))
      (testing "removing the action from the list drops the edge"
        (compute! #(data-app/set-allowed-actions! app-id []))
        (is (not (edge? app-id action-id))))
      (testing "adding it back restores the edge"
        (compute! #(data-app/set-allowed-actions! app-id [http]))
        (is (edge? app-id action-id))))))

(deftest action-recreated-test
  (mt/with-premium-features #{:data-apps :dependencies}
    (mt/with-model-cleanup [:model/Action]
      (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                     :model/DataApp    {app-id :id}  {:slug "orders" :resource_collection_id coll-id}]
        (let [yaml-action #(first (serialization/load :model/Action
                                                      [(yaml/parse-string
                                                        (slurp (io/resource "http_actions/request_discount.yaml")))]))
              action      (yaml-action)]
          (compute! #(data-app/set-allowed-actions! app-id [(:entity_id action)]))
          (is (edge? app-id (:id action)))
          (testing "deleting the action removes the edge, the list keeping its entity id"
            (compute! #(actions.models/delete-actions! [(:id action)]))
            (is (not (edge? app-id (:id action))))
            (is (= [(:entity_id action)] (allowed-action-ids {:id app-id}))))
          (testing "importing it again restores the edge to the new row"
            (let [recreated (atom nil)]
              (compute! #(reset! recreated (yaml-action)))
              (is (= (:entity_id action) (:entity_id @recreated)))
              (is (edge? app-id (:id @recreated))))))))))

(deftest archived-action-test
  (mt/with-premium-features #{:data-apps :dependencies}
    (mt/with-temp [:model/Collection {coll-id :id}                    {:namespace :data-apps}
                   :model/DataApp    {app-id :id}                     {:slug "orders" :resource_collection_id coll-id}
                   :model/Action     {action-id :id, http :entity_id} {:type :http_action :name "requestDiscount"}]
      (compute! #(data-app/set-allowed-actions! app-id [http]))
      (is (edge? app-id action-id))
      (testing "archiving the action drops the edge"
        (compute! #(actions.models/update-actions! [{:id action-id :archived true}] nil))
        (is (not (edge? app-id action-id))))
      (testing "restoring it brings the edge back"
        (compute! #(actions.models/update-actions! [{:id action-id :archived false}] nil))
        (is (edge? app-id action-id))))))

(deftest import-recomputes-edges-test
  (mt/with-premium-features #{:data-apps :dependencies}
    (ts/with-random-dump-dir [dump-dir "allowed-actions-edges-"]
      (mt/with-temp [:model/Collection {coll-id :id}                    {:namespace :data-apps}
                     :model/DataApp    {app-id :id :as app}             {:slug "orders" :resource_collection_id coll-id}
                     :model/Action     {action-id :id, http :entity_id} {:type :http_action :name "requestDiscount"}]
        (write-app! dump-dir "orders" (app-yaml app :allowed_actions [http]))
        (compute! #(import! dump-dir))
        (testing "an import that adds the action adds the edge"
          (is (edge? app-id action-id)))
        (write-app! dump-dir "orders" (app-yaml app))
        (compute! #(import! dump-dir))
        (testing "an import that drops it removes the edge"
          (is (not (edge? app-id action-id))))))))
