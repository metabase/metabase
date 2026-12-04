(ns metabase-enterprise.data-apps.api-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.apps :as data-apps.apps]
   [metabase-enterprise.data-apps.config :as data-app.config]
   [metabase-enterprise.data-apps.generate.schema :as generate.schema]
   [metabase-enterprise.data-apps.generate.schema.source :as schemas.source]
   [metabase-enterprise.data-apps.generate.schema.table :as schemas.table]
   [metabase-enterprise.data-apps.group-access :as group-access]
   [metabase-enterprise.data-apps.test-util :as data-apps.tu]
   [metabase.events.test-util :as events.tu]
   [metabase.lib-metric.dimension.jvm :as lib-metric.dimension.jvm]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.server.middleware.security :as security]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

;;; ---------------------------------------------- Helpers ----------------------------------------------

(def ^:private app-bundle
  "The bundle of the apps these tests serve."
  (.getBytes "BUNDLE" "UTF-8"))

(def ^:private demo-app
  "The attributes of the app the endpoint tests serve."
  {:slug          "demo"
   :name          "Demo app"
   :bundle_path   "dist/index.js"
   :allowed_hosts ["https://api.example.com"]
   :enabled       true
   :bundle        (.getBytes "DEMOBUNDLE" "UTF-8")})

;;; ---------------------------------------------- Permissions ----------------------------------------------

(deftest users-with-access-can-load-bundles-but-cannot-manage-apps-test
  ;; global mode so the `:data-apps` premium feature is visible to the real-HTTP
  ;; `user-real-request` calls below (which run on Jetty threads that don't inherit
  ;; a thread-local `binding`).
  (mt/test-helpers-set-global-values!
    (mt/with-premium-features #{:data-apps}
      (mt/with-temp [:model/Collection       {coll-id :id}  {:namespace :data-apps}
                     :model/DataApp          app            {:bundle app-bundle :resource_collection_id coll-id}
                     :model/PermissionsGroup {group-id :id} {}]
        (testing "a user who cannot read the app's collection cannot open the app"
          (mt/user-http-request :rasta :get 403 (data-apps.tu/app-url app)))
        (testing "a member can open a data app"
          (group-access/add-groups! app [group-id])
          (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group group-id}])
          (is (str/includes? (str (mt/user-real-request :rasta :get 200 (data-apps.tu/app-url app "bundle")))
                             "BUNDLE")))
        (testing "a non-superuser is still forbidden from managing data apps"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 "ee/apps/repo-status")))
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :put 403 (data-apps.tu/app-url app) {:enabled false}))))))))

(deftest superuser-can-manage-and-view-test
  (mt/test-helpers-set-global-values!
    (mt/with-premium-features #{:data-apps}
      (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                     :model/DataApp    app           {:bundle app-bundle :resource_collection_id coll-id}]
        (is (not (some #(= (:resource_collection_id app) (:id %))
                       (mt/user-http-request :rasta :get 200 "collection"))))
        (testing "a superuser can list, read metadata, and serve the bundle"
          (is (=? [{:slug (:slug app)}]
                  (mt/user-http-request :crowberto :get 200 "ee/apps")))
          (is (=? {:slug (:slug app) :resource_collection_id (:resource_collection_id app)}
                  (mt/user-http-request :crowberto :get 200 (data-apps.tu/app-url app))))
          (is (str/includes? (str (mt/user-real-request :crowberto :get 200 (data-apps.tu/app-url app "bundle")))
                             "BUNDLE")))))))

(deftest read-only-remote-sync-allows-enabling-and-disabling-test
  (mt/with-premium-features #{:data-apps :remote-sync}
    (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                   :model/DataApp    app           {:name "Demo app" :resource_collection_id coll-id}]
      (let [url     (data-apps.tu/app-url app)
            enabled #(t2/select-one-fn :enabled :model/DataApp :id (:id app))]
        (mt/with-temporary-setting-values [remote-sync-url  "https://github.com/test/repo.git"
                                           remote-sync-type :read-only]
          (testing "a superuser disables and enables an app on a read-only instance"
            (is (=? {:enabled false} (mt/user-http-request :crowberto :put 200 url {:enabled false})))
            (is (false? (enabled)))
            (is (=? {:enabled true} (mt/user-http-request :crowberto :put 200 url {:enabled true})))
            (is (true? (enabled))))
          (testing "non-superuser cannot disable app on read-only instance"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :put 403 url {:enabled false})))
            (is (true? (enabled)))))))))

(deftest data-app-write-endpoints-require-feature-token-test
  (mt/with-premium-features #{}
    (mt/user-http-request :crowberto :put 402 "ee/apps/demo" {:enabled false})))

(deftest group-with-access-reaches-only-copied-actions-test
  (testing "an action is reachable exactly when it lives in the data app collection"
    (mt/with-premium-features #{:data-apps}
      (data-apps.tu/with-published-tables! [(mt/id :venues)]
        (mt/with-non-admin-groups-no-root-collection-perms
          (mt/with-temp [:model/Collection       {coll-id :id}                                       {:namespace :data-apps}
                         :model/DataApp          {app-collection-id :resource_collection_id :as app} {:resource_collection_id coll-id}
                         :model/PermissionsGroup {group-id :id}                                      {}
                         :model/Collection       {source-collection-id :id}                          {:namespace :data-actions}
                         :model/Action           {source-id :id}                                     {:type          :implicit
                                                                                                      :collection_id source-collection-id}
                         :model/ImplicitAction   _                                                   {:action_id source-id
                                                                                                      :kind      "row/update"
                                                                                                      :table_id  (mt/id :venues)}
                         :model/Action           {copied-id :id}                                     {:type          :implicit
                                                                                                      :collection_id app-collection-id}
                         :model/ImplicitAction   _                                                   {:action_id copied-id
                                                                                                      :kind      "row/update"
                                                                                                      :table_id  (mt/id :venues)}]
            (group-access/add-groups! app [group-id])
            (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group group-id}])
            (testing "the group with access reads the action copied into the app collection"
              (is (=? {:id copied-id}
                      (mt/user-http-request :rasta :get 200 (str "action/" copied-id)))))
            (testing "the same group cannot read the source action it was copied from"
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :get 403 (str "action/" source-id)))))
            (testing "a superuser still reads both"
              (is (=? {:id source-id}
                      (mt/user-http-request :crowberto :get 200 (str "action/" source-id)))))))))))

(deftest outdated-apps-are-hidden-from-users-and-badged-for-admins-test
  (mt/test-helpers-set-global-values!
    (mt/with-premium-features #{:data-apps}
      (mt/with-temp [:model/Collection       {old-coll-id :id}     {:namespace :data-apps}
                     :model/Collection       {current-coll-id :id} {:namespace :data-apps}
                     :model/DataApp          old            {:version 1 :resource_collection_id old-coll-id}
                     :model/DataApp          current        {:bundle app-bundle :version 2 :resource_collection_id current-coll-id}
                     :model/PermissionsGroup {group-id :id} {}]
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group group-id}])
        (doseq [app [old current]]
          (group-access/add-groups! app [group-id]))
        (with-redefs [data-app.config/supported-app-version 2]
          (testing "a regular user is never told about the outdated app in a list"
            (is (= [{:id (:id current) :slug (:slug current) :name (:name current) :enabled true :outdated false}]
                   (mt/user-http-request :rasta :get 200 "ee/apps"))))
          (testing "for a regular user, opening an outdated app is a 409 that says what to do"
            (doseq [url [(data-apps.tu/app-url old) (data-apps.tu/app-url old "bundle")]]
              (is (=? {:error-code "data-app-outdated"
                       :message    #"This app was built for version 1 of data apps.*"}
                      (mt/user-http-request :rasta :get 409 url)))))
          (testing "the current app still opens"
            (is (= {:id (:id current) :slug (:slug current) :name (:name current) :enabled true :outdated false}
                   (mt/user-http-request :rasta :get 200 (data-apps.tu/app-url current))))
            (is (str/includes? (str (mt/user-real-request :crowberto :get 200 (data-apps.tu/app-url current "bundle")))
                               "BUNDLE")))
          (testing "an admin sees the outdated app flagged, and can still read it to manage its groups"
            (is (=? #{{:slug (:slug current) :version 2 :outdated false}
                      {:slug (:slug old) :version 1 :outdated true}}
                    (set (map #(select-keys % [:slug :version :outdated])
                              (mt/user-http-request :crowberto :get 200 "ee/apps")))))
            (is (=? {:slug (:slug old) :version 1 :outdated true}
                    (mt/user-http-request :crowberto :get 200 (data-apps.tu/app-url old)))))
          (testing "nobody gets an outdated bundle"
            (is (=? {:error-code "data-app-outdated"}
                    (mt/user-http-request :crowberto :get 409 (data-apps.tu/app-url old "bundle")))))
          (testing "a management response carries the flag too"
            (is (=? {:slug (:slug old) :outdated true}
                    (mt/user-http-request :crowberto :put 200 (data-apps.tu/app-url old) {:enabled false})))))))))

(deftest bundle-includes-allowed-hosts-header-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp [:model/DataApp app {:bundle app-bundle :allowed_hosts ["https://api.example.com"]}]
      (testing "the bundle response includes only the app's configured allowed hosts"
        (let [resp (mt/user-http-request-full-response :crowberto :get 200 (data-apps.tu/app-url app "bundle"))]
          (is (= (json/encode ["https://api.example.com"])
                 (get-in resp [:headers "X-Metabase-Data-App-Allowed-Hosts"]))))))))

(deftest list-includes-allowed-hosts-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp [:model/Collection {with-coll-id :id}    {:namespace :data-apps}
                   :model/Collection {without-coll-id :id} {:namespace :data-apps}
                   :model/DataApp    with-hosts            {:allowed_hosts          ["https://api.example.com"]
                                                            :resource_collection_id with-coll-id}
                   :model/DataApp    without-hosts         {:resource_collection_id without-coll-id}]
      (testing "the list endpoint returns allowed_hosts, always a list, also for an app stored with NULL (→ [])"
        (let [by-name (->> (mt/user-http-request :crowberto :get 200 "ee/apps")
                           (into {} (map (juxt :slug identity))))]
          (is (= ["https://api.example.com"] (get-in by-name [(:slug with-hosts) :allowed_hosts])))
          (is (= [] (get-in by-name [(:slug without-hosts) :allowed_hosts]))))))))

;;; ---------------------------------------------------- Update ----------------------------------------------------

(deftest update-endpoint-test
  (mt/test-helpers-set-global-values!
    (mt/with-premium-features #{:data-apps}
      (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                     :model/DataApp    app           {:name "Demo app" :bundle app-bundle :resource_collection_id coll-id}]
        (let [url    (data-apps.tu/app-url app)
              stored #(t2/select-one [:model/DataApp :name :slug :entity_id :bundle_path :enabled :bundle_hash]
                                     :id (:id app))
              before (stored)]
          (testing "non-superuser cannot enable or disable app"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :put 403 url {:enabled false})))
            (is (= before (stored))))
          (testing "superuser disables and enables app"
            (is (=? {:slug (:slug app) :enabled false} (mt/user-http-request :crowberto :put 200 url {:enabled false})))
            (is (false? (:enabled (stored))))
            (is (=? {:slug (:slug app) :enabled true} (mt/user-http-request :crowberto :put 200 url {:enabled true})))
            (is (true? (:enabled (stored)))))
          (testing "body without enabled is refused"
            (doseq [body [{:name "Renamed"}
                          {:bundle_path "other.js"}
                          {:bundle "NEWBUNDLE"}
                          {:slug "renamed" :entity_id "renamedEntityIdXxxxxx"}
                          {:enabled "no"}
                          {}]]
              (testing (pr-str body)
                (mt/user-http-request :crowberto :put 400 url body)
                (is (= before (stored))))))
          (testing "keys other than enabled are dropped, so they change nothing"
            (mt/user-http-request :crowberto :put 200 url {:enabled     false
                                                           :name        "Renamed"
                                                           :bundle_path "other.js"
                                                           :bundle      "NEWBUNDLE"
                                                           :slug        "renamed"})
            (is (= (assoc before :enabled false) (stored)))
            (mt/user-http-request :crowberto :put 200 url {:enabled true})
            (is (= before (stored))))
          (testing "updating unknown app returns 404"
            (mt/user-http-request :crowberto :put 404 "ee/apps/missing" {:enabled false})))))))

(deftest create-delete-and-bundle-replace-endpoints-do-not-exist-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                   :model/DataApp    app           {:bundle app-bundle :resource_collection_id coll-id}]
      (let [before (t2/select-one [:model/DataApp :name :bundle_hash] :id (:id app))]
        (testing "POST ee/apps"
          (mt/user-http-request :crowberto :post 404 "ee/apps" {:slug "other"})
          (is (not (t2/exists? :model/DataApp :slug "other"))))
        (testing "DELETE ee/apps/:slug"
          (mt/user-http-request :crowberto :delete 404 (data-apps.tu/app-url app))
          (is (t2/exists? :model/DataApp :id (:id app))))
        (testing "PUT ee/apps/:slug/bundle"
          (mt/user-http-request :crowberto :put 404 (data-apps.tu/app-url app "bundle") {:bundle "NEW"})
          (is (= before (t2/select-one [:model/DataApp :name :bundle_hash] :id (:id app)))))))))

;;; ----------------------------------------------------- API -----------------------------------------------------

(deftest list-and-bundle-endpoints-test
  (mt/test-helpers-set-global-values!
    (mt/with-premium-features #{:data-apps}
      (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                     :model/DataApp    _             (assoc demo-app :resource_collection_id coll-id)]
        (testing "GET / lists the apps"
          (is (=? [{:slug "demo" :name "Demo app"
                    :bundle_path "dist/index.js" :enabled true}]
                  (mt/user-http-request :crowberto :get 200 "ee/apps"))))
        (testing "GET /:slug/bundle serves the cached bytes"
          (is (str/includes?
               (str (mt/user-real-request :crowberto :get 200 "ee/apps/demo/bundle"))
               "DEMOBUNDLE")))))))

(deftest repo-status-endpoint-test
  (mt/with-premium-features #{:data-apps}
    (testing "reports no repository when none is connected"
      (mt/with-dynamic-fn-redefs [data-apps.apps/repo-url (constantly nil)]
        (is (=? {:configured false :url nil}
                (mt/user-http-request :crowberto :get 200 "ee/apps/repo-status")))))
    (testing "reports the connected repository URL"
      (mt/with-dynamic-fn-redefs [data-apps.apps/repo-url (constantly "https://github.com/metabase/stats-remote-sync")]
        (is (=? {:configured true :url "https://github.com/metabase/stats-remote-sync"}
                (mt/user-http-request :crowberto :get 200 "ee/apps/repo-status")))))))

(deftest enable-disable-endpoint-test
  (mt/test-helpers-set-global-values!
    (mt/with-premium-features #{:data-apps}
      (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                     :model/DataApp    _             (assoc demo-app :resource_collection_id coll-id)]
        (testing "PUT /:slug can disable an app"
          (is (=? {:slug "demo" :enabled false}
                  (mt/user-http-request :crowberto :put 200 "ee/apps/demo" {:enabled false}))))
        (testing "a disabled app is not found by a user without access"
          (mt/user-http-request :rasta :get 404 "ee/apps/demo")
          (mt/user-real-request :rasta :get 404 "ee/apps/demo/bundle"))
        (testing "a disabled app is not found by a user with access"
          (group-access/add-groups! (t2/select-one :model/DataApp :slug "demo") [(:id (perms/all-users-group))])
          (mt/user-http-request :rasta :get 404 "ee/apps/demo")
          (mt/user-real-request :rasta :get 404 "ee/apps/demo/bundle"))
        (testing "a superuser still reads a disabled app's metadata and bundle"
          (is (=? {:slug "demo" :enabled false}
                  (mt/user-http-request :crowberto :get 200 "ee/apps/demo")))
          (mt/user-real-request :crowberto :get 200 "ee/apps/demo/bundle"))
        (testing "re-enabling restores serving"
          (is (=? {:enabled true}
                  (mt/user-http-request :crowberto :put 200 "ee/apps/demo" {:enabled true})))
          (is (=? {:slug "demo"} (mt/user-http-request :crowberto :get 200 "ee/apps/demo"))))))))

(deftest admins-write-the-resource-collection-through-the-api-test
  (mt/with-premium-features #{:data-apps}
    (data-apps.tu/with-published-tables! [(mt/id :venues)]
      (mt/with-actions-enabled
        (mt/with-model-cleanup [:model/Card :model/Action]
          (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                         :model/DataApp    {collection-id :resource_collection_id} {:resource_collection_id coll-id}]
            (let [query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues)))]
              (testing "an admin creates a question in the app's collection"
                (is (=? {:collection_id collection-id}
                        (mt/user-http-request :crowberto :post 200 "card" {:name                   "Venues"
                                                                           :collection_id          collection-id
                                                                           :display                "table"
                                                                           :visualization_settings {}
                                                                           :dataset_query          query}))))
              (testing "an admin creates an action in the app's collection"
                (is (=? {:collection_id collection-id}
                        (mt/user-http-request :crowberto :post 200 "action"
                                              {:name          "Rename venues"
                                               :type          "implicit"
                                               :kind          "row/update"
                                               :table_id      (mt/id :venues)
                                               :collection_id collection-id}))))
              (testing "nobody else writes it"
                (mt/user-http-request :rasta :post 403 "card" {:name                   "Mine"
                                                               :collection_id          collection-id
                                                               :display                "table"
                                                               :visualization_settings {}
                                                               :dataset_query          query})))))))))

(deftest disabled-apps-are-listed-only-to-superusers-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                   :model/DataApp    app           {:slug "demo" :enabled false :resource_collection_id coll-id}]
      (group-access/add-groups! app [(:id (perms/all-users-group))])
      (testing "a user with access doesn't see the disabled app"
        (is (not-any? #(= "demo" (:slug %)) (mt/user-http-request :rasta :get 200 "ee/apps"))))
      (testing "a superuser does"
        (is (some #(= "demo" (:slug %)) (mt/user-http-request :crowberto :get 200 "ee/apps"))))
      (testing "a user with access sees it once it's enabled"
        (mt/user-http-request :crowberto :put 200 "ee/apps/demo" {:enabled true})
        (is (some #(= "demo" (:slug %)) (mt/user-http-request :rasta :get 200 "ee/apps")))))))

(deftest apps-are-listed-only-to-users-who-can-read-their-collection-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                   :model/DataApp    _             {:slug "demo" :resource_collection_id coll-id}]
      (testing "a user without a grant on the app's collection doesn't see the app"
        (is (not-any? #(= "demo" (:slug %)) (mt/user-http-request :rasta :get 200 "ee/apps"))))
      (testing "a user sees it once their group can read the collection"
        (group-access/add-groups! (t2/select-one :model/DataApp :slug "demo") [(:id (perms/all-users-group))])
        (is (some #(= "demo" (:slug %)) (mt/user-http-request :rasta :get 200 "ee/apps")))))))

;;; --------------------------------------------------- Generate ---------------------------------------------------

(def ^:private collection-entity-id "AppCollection12345678")

(deftest generate-schema-test
  (mt/with-premium-features #{:data-apps}
    (data-apps.tu/with-published-tables! [(mt/id :venues) (mt/id :checkins)]
      (testing "a non-superuser cannot generate an app's files"
        (mt/user-http-request :rasta :get 403 "ee/apps/generate/schema"))
      (let [[{:keys [path contents]} :as files] (mt/user-http-request :crowberto :get 200 "ee/apps/generate/schema")]
        (is (= 1 (count files)))
        (is (= "src/metabase.schema.ts" path))
        (testing "the schema holds the published tables with their fields, and a section for the Library's metrics"
          (is (str/includes? contents "export const venues = {"))
          (is (str/includes? contents (str "id: " (mt/id :venues))))
          (is (str/includes? contents (str "fieldId: " (mt/id :venues :name))))
          (is (str/includes? contents "slug: \"category_id\""))
          (is (str/includes? contents "metrics: {")))
        (testing "and `schema`, holding them all, for apps that import it"
          (is (str/includes? contents "export const schema = {"))
          (is (re-find #"\n    venues[,\n]" contents)))
        (testing "and no actions"
          (is (not (str/includes? contents "actions")))))
      (testing "`table-ids` narrows the published tables, and selects no table outside the Library"
        (let [[{:keys [contents]}] (mt/user-http-request :crowberto :get 200 "ee/apps/generate/schema"
                                                         :table-ids (mt/id :checkins)
                                                         :table-ids (mt/id :users))]
          (is (str/includes? contents "export const checkins = {"))
          (is (not (str/includes? contents "export const users = {")))
          (is (not (str/includes? contents "export const venues = {"))))))))

(deftest generate-schema-of-tables-read-together-test
  (testing "the schema file of several tables is the one built from the schema of each table read alone"
    (mt/with-premium-features #{:data-apps}
      (mt/with-temp [:model/Segment _ {:table_id (mt/id :checkins)}
                     :model/Measure _ {:table_id (mt/id :checkins)}]
        (let [table-ids #{(mt/id :venues) (mt/id :checkins) (mt/id :users)}
              file      (fn [tables-fn]
                          (let [source (reify schemas.source/SchemaSource
                                         (library-scope [_] {:data-collection-ids #{} :metric-collection-ids #{}})
                                         (metrics [_ _ _] [])
                                         (tables [_ ids] (tables-fn (schemas.table/select-tables ids)))
                                         (library-tables [_ _ _] (map (fn [id] {:id id}) table-ids))
                                         (http-actions [_ _] []))]
                            (mt/with-current-user (mt/user->id :crowberto)
                              (-> (generate.schema/fetch-items source {})
                                  (generate.schema/create-schema {:generated-at "2026-01-01T00:00:00Z"
                                                                  :instance-url "http://localhost:3000"})
                                  generate.schema/render-typescript))))
              together  (file schemas.table/table-schemas)]
          (is (str/includes? together "export const checkins = {"))
          (is (str/includes? together "Mock Measure"))
          (is (= (file (fn [tables] (mapcat #(schemas.table/table-schemas [%]) tables)))
                 together)))))))

(deftest generate-schema-table-ids-statement-count-test
  (testing "generating the schema of many tables takes as many statements as of few"
    (mt/with-premium-features #{:data-apps}
      (mt/with-model-cleanup [:model/Field :model/Table :model/Database]
        (let [db-id    (t2/insert-returning-pk! :model/Database {:name    "data app schema tables"
                                                                 :engine  :h2
                                                                 :details {:db "mem:data-app-schema-tables"}})
              tables!  (fn [n]
                         (vec (for [i (range n)]
                                (let [table-id (t2/insert-returning-pk! :model/Table {:db_id  db-id
                                                                                      :name   (str "T" n "_" i)
                                                                                      :schema "PUBLIC"
                                                                                      :active true})]
                                  (t2/insert! :model/Field (for [k (range 3)]
                                                             {:table_id      table-id
                                                              :name          (str "F" k)
                                                              :position      k
                                                              :base_type     (if (zero? k) :type/Integer :type/Text)
                                                              :database_type (if (zero? k) "INTEGER" "VARCHAR")}))
                                  table-id))))
              generate (fn [table-ids]
                         (data-apps.tu/with-published-tables! table-ids
                           (t2/with-call-count [call-count]
                             (let [[{:keys [contents]}] (apply mt/user-http-request :crowberto :get 200 "ee/apps/generate/schema"
                                                               (mapcat (fn [id] [:table-ids id]) table-ids))]
                               (is (every? #(str/includes? contents (str "id: " %)) table-ids)))
                             (call-count))))]
          (generate (tables! 1))
          (is (= (generate (tables! 2)) (generate (tables! 6)))))))))

(deftest generate-schema-metric-ids-test
  (mt/with-premium-features #{:data-apps}
    (data-apps.tu/do-with-sources!
     (fn [{venues-metric-id :metric-id}]
       (let [mp            (mt/metadata-provider)
             checkins      (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :checkins))) (lib/count))
             metrics-id    (:collection_id (t2/select-one [:model/Card :collection_id] :id venues-metric-id))
             schema-metric (fn [contents metric-id]
                             (re-find (re-pattern (str "type: \"metric\",\n  id: " metric-id ",\n")) contents))]
         (mt/with-temp [:model/Card {checkins-metric-id :id} {:name          "Checkin count"
                                                              :type          :metric
                                                              :collection_id metrics-id
                                                              :database_id   (mt/id)
                                                              :dataset_query checkins}
                        :model/Card {outside-metric-id :id}  {:name          "Outside checkin count"
                                                              :type          :metric
                                                              :database_id   (mt/id)
                                                              :dataset_query checkins}]
           (testing "without `metric-ids` the schema holds the Library's metrics"
             (let [[{:keys [contents]}] (mt/user-http-request :crowberto :get 200 "ee/apps/generate/schema")]
               (is (schema-metric contents venues-metric-id))
               (is (schema-metric contents checkins-metric-id))
               (is (not (schema-metric contents outside-metric-id)))))
           (testing "`metric-ids` narrows them, with the tables they are backed by, and selects no metric outside the Library"
             (let [[{:keys [contents]}] (mt/user-http-request :crowberto :get 200 "ee/apps/generate/schema"
                                                              :metric-ids checkins-metric-id
                                                              :metric-ids outside-metric-id)]
               (is (schema-metric contents checkins-metric-id))
               (is (not (schema-metric contents venues-metric-id)))
               (is (not (schema-metric contents outside-metric-id)))
               (is (str/includes? contents "export const checkins = {"))))))))))

(deftest generate-schema-metric-ids-statement-count-test
  (testing "generating schema of many new metrics saves their dimensions with one write and reads them in as many statements as of few"
    (mt/with-premium-features #{:data-apps}
      (data-apps.tu/do-with-library!
       (fn [{:keys [metrics-id]}]
         (mt/with-model-cleanup [:model/Card]
           (mt/with-dynamic-fn-redefs [lib-metric.dimension.jvm/enrich-columns-with-has-field-values identity]
             (let [mp       (mt/metadata-provider)
                   query    (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues))) (lib/count))
                   metrics! (fn [n]
                              (vec (t2/insert-returning-pks! :model/Card
                                                             (for [i (range n)]
                                                               (assoc (mt/with-temp-defaults :model/Card)
                                                                      :name          (str "Venue count " n " " i)
                                                                      :type          :metric
                                                                      :collection_id metrics-id
                                                                      :database_id   (mt/id)
                                                                      :dataset_query query)))))
                   generate (fn [metric-ids]
                              (let [[{:keys [contents]}] (apply mt/user-http-request :crowberto :get 200 "ee/apps/generate/schema"
                                                                (mapcat (fn [id] [:metric-ids id]) metric-ids))]
                                (is (every? #(str/includes? contents (str "id: " % ",")) metric-ids))))
                   saved?   (fn [metric-ids]
                              (every? (comp some? :dimensions)
                                      (t2/query {:select [:dimensions]
                                                 :from   [(t2/table-name :model/Card)]
                                                 :where  [:in :id metric-ids]})))]
               (generate (metrics! 1))
               (let [small (metrics! 2)
                     large (metrics! 6)]
                 (testing "the consumers of the dimension writes run once"
                   (is (= (events.tu/delivery-statement-count! #(generate small))
                          (events.tu/delivery-statement-count! #(generate large))))
                   (is (saved? small))
                   (is (saved? large)))
                 (testing "metrics with saved dimensions"
                   (is (= (t2/with-call-count [call-count] (generate small) (call-count))
                          (t2/with-call-count [call-count] (generate large) (call-count))))))))))))))

(def ^:private request-discount
  "The HTTP action of the test backend's `actions/request_discount.yaml`."
  (delay (yaml/parse-string (slurp (io/resource "http_actions/request_discount.yaml")))))

(def ^:private plain-http-action
  "The `http_action` definition of an HTTP action that takes and returns nothing."
  {:request {:method "GET" :url "https://example.com"}})

(defn- schema-with-actions
  "The schema file generated for the HTTP actions with `entity-ids`."
  [& entity-ids]
  (let [[{:keys [contents]}] (apply mt/user-http-request :crowberto :get 200 "ee/apps/generate/schema"
                                    (mapcat (fn [entity-id] [:action-ids entity-id]) entity-ids))]
    contents))

(defn- typed-action-names
  "The names of the HTTP actions that the schema file `contents` types."
  [contents]
  (map second (re-seq #"(?m)^  type: \"http-action\",\n  entityId: \"[^\"]+\",\n  name: \"(\w+)\"" contents)))

(deftest http-actions-entry-test
  (mt/with-premium-features #{:data-apps}
    (let [{:keys [description http_action]} @request-discount]
      (mt/with-temp [:model/Action {:keys [entity_id]} {:type        :http_action
                                                        :name        "requestDiscount"
                                                        :description description
                                                        :http_action http_action}]
        (let [contents (schema-with-actions entity_id)]
          (testing "the schema is of version 4"
            (is (str/includes? contents "\n  schemaVersion: 4,\n")))
          (testing "the action is typed by its entity id, name, parameters and result"
            (is (str/includes? contents (str "export const requestDiscount = {\n"
                                             "  type: \"http-action\",\n"
                                             "  entityId: \"" entity_id "\",\n"
                                             "  name: \"requestDiscount\",\n"
                                             "  parameters: {\n"
                                             "    deal_id: {\n"
                                             "      type: \"integer\",\n"
                                             "      jsType: \"number\",\n"
                                             "      required: true\n"
                                             "    },\n"
                                             "    discount_pct: {\n"
                                             "      type: \"number\",\n"
                                             "      jsType: \"number\",\n"
                                             "      required: true\n"
                                             "    },\n"
                                             "    reason: {\n"
                                             "      type: \"string\",\n"
                                             "      jsType: \"string\"\n"
                                             "    },\n"
                                             "    priority: {\n"
                                             "      type: \"enum\",\n"
                                             "      jsType: \"string\",\n"
                                             "      values: [ \"low\", \"normal\", \"high\" ]\n"
                                             "    }\n"
                                             "  },\n"
                                             "  result: {\n"
                                             "    request_id: {\n"
                                             "      type: \"string\",\n"
                                             "      jsType: \"string\"\n"
                                             "    },\n"
                                             "    status: {\n"
                                             "      type: \"enum\",\n"
                                             "      jsType: \"string\",\n"
                                             "      values: [ \"approved\", \"pending_approval\" ]\n"
                                             "    },\n"
                                             "    approved_by: {\n"
                                             "      type: \"string\",\n"
                                             "      jsType: \"string\"\n"
                                             "    }\n"
                                             "  }\n"
                                             "} as const;\n"))))
          (testing "`schema` holds it under `httpActions`"
            (is (str/includes? contents "\n  httpActions: {\n    requestDiscount\n  }\n} as const;\n")))
          (testing "nothing of the request it sends reaches the app's bundle"
            (doseq [request-detail ["POST" "crm_base_url" "crm_api_token" "Authorization" "/discounts"
                                    "X-Idempotency-Key" "success_status" "error.message" "sign_identity"]]
              (is (not (str/includes? contents request-detail)) request-detail))))))))

(deftest only-requested-ids-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp [:model/Action {requested :entity_id} {:type :http_action :name "requested" :http_action plain-http-action}
                   :model/Action _                      {:type :http_action :name "unrequested" :http_action plain-http-action}
                   :model/Action {archived :entity_id}  {:type        :http_action
                                                         :name        "archived"
                                                         :archived    true
                                                         :http_action plain-http-action}
                   :model/Action {implicit :entity_id}  {:type :implicit :name "implicit"}]
      (testing "only the live HTTP actions among `action-ids` are typed, and an id of another action or of none is skipped"
        (is (= ["requested"] (typed-action-names (schema-with-actions requested archived implicit (u/generate-nano-id))))))
      (testing "without `action-ids` the schema types no HTTP action"
        (let [contents (schema-with-actions)]
          (is (= [] (typed-action-names contents)))
          (is (str/includes? contents "\n  httpActions: { }\n} as const;\n")))))))

(deftest unresolvable-template-action-left-out-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp [:model/Action {template :entity_id} {:type                 :http_action_provider
                                                        :name                 "unknownTemplate"
                                                        :http_action_provider {:template "unknown/template"}}
                   :model/Action {plain :entity_id}    {:type :http_action :name "plain" :http_action plain-http-action}]
      (mt/with-log-messages-for-level [messages [metabase-enterprise.data-apps.generate.schema.http-action :warn]]
        (testing "a template action whose definition can't be resolved is left out of the schema, with a warning"
          (is (= ["plain"] (typed-action-names (schema-with-actions template plain))))
          (is (some #(str/includes? (:message %) template) (messages))))))))

(deftest generate-schema-action-ids-statement-count-test
  (testing "typing many HTTP actions takes as many statements as typing few"
    (mt/with-premium-features #{:data-apps}
      (mt/with-model-cleanup [:model/Action]
        (let [actions! (fn [n]
                         (mapv :entity_id (t2/insert-returning-instances!
                                           :model/Action
                                           (for [i (range n)]
                                             (assoc (mt/with-temp-defaults :model/Action)
                                                    :name        (str "action" n "_" i)
                                                    :type        :http_action
                                                    :http_action plain-http-action)))))
              generate (fn [entity-ids]
                         (t2/with-call-count [call-count]
                           (is (= (count entity-ids) (count (typed-action-names (apply schema-with-actions entity-ids)))))
                           (call-count)))]
          (generate (actions! 1))
          (is (= (generate (actions! 2)) (generate (actions! 6)))))))))

(deftest generate-queries-test
  (mt/with-premium-features #{:data-apps}
    (data-apps.tu/with-published-tables! [(mt/id :venues)]
      (let [definition {:entityId "VenuesByCategory12345"
                        :query    {:stages [{:source       {:type "table" :id (mt/id :venues) :name "Venues"}
                                             :aggregations [{:type "operator" :operator "count" :args []}]
                                             :breakouts    [{:type        "column"
                                                             :name        "CATEGORY_ID"
                                                             :fieldId     (mt/id :venues :category_id)
                                                             :displayName "Category ID"
                                                             :jsType      "number"}]}]}}
            [{:keys [path contents]} :as files]
            (mt/user-http-request :crowberto :post 200 "ee/apps/generate/queries"
                                  {:collection collection-entity-id
                                   :queries    {:venuesByCategory definition}})]
        (is (= 1 (count files)))
        (testing "a question is named after its export and filed in the app's collection by its entity ID"
          (is (= "venuesbycategory.yaml" path))
          (is (str/includes? contents "name: venuesByCategory\n"))
          (is (str/includes? contents "entity_id: VenuesByCategory12345\n"))
          (is (str/includes? contents (str "collection_id: " collection-entity-id "\n"))))
        (testing "its query is the definition's, with portable references"
          (is (str/includes? contents "- count"))
          (is (str/includes? contents "- CATEGORY_ID")))))))

(defn- venues-definition
  "A definition of a question on venues with entity ID `entity-id`, with `stage` merged into its one stage."
  [entity-id stage]
  {:entityId entity-id
   :query    {:stages [(merge {:source {:type "table" :id (mt/id :venues) :name "Venues"}} stage)]}})

(deftest generate-queries-refuses-invalid-definitions-test
  (mt/with-premium-features #{:data-apps}
    (data-apps.tu/with-published-tables! [(mt/id :venues)]
      (testing "a definition that doesn't match its schema"
        (mt/user-http-request :crowberto :post 400 "ee/apps/generate/queries"
                              {:collection collection-entity-id
                               :queries    {:venues (venues-definition "Venues123456789012345" {:limit "five"})
                                            :valid  (venues-definition "Valid1234567890123456" {})}}))
      (testing "export names whose files have the same path"
        (mt/user-http-request :crowberto :post 400 "ee/apps/generate/queries"
                              {:collection collection-entity-id
                               :queries    {:venueList (venues-definition "VenueList123456789012" {})
                                            :VenueList (venues-definition "VenueList223456789012" {})}})))))

(deftest generate-queries-statement-count-test
  (testing "POST /api/ee/apps/generate/queries runs as many statements for 6 definitions on distinct Tables as for 2"
    (mt/with-premium-features #{:data-apps}
      (let [tables [:venues :checkins :users :categories :orders :people]]
        (data-apps.tu/with-published-tables! (mapv mt/id tables)
          (let [statements (fn [table-keys]
                             (let [queries (into {}
                                                 (map-indexed
                                                  (fn [i table]
                                                    [(keyword (str (name table) i))
                                                     {:entityId (format "Table%016d" i)
                                                      :query    {:stages [{:source {:type "table"
                                                                                    :id   (mt/id table)
                                                                                    :name (t2/select-one-fn :display_name :model/Table
                                                                                                            :id (mt/id table))}}]}}]))
                                                 table-keys)]
                               (t2/with-call-count [call-count]
                                 (mt/user-http-request :crowberto :post 200 "ee/apps/generate/queries"
                                                       {:collection collection-entity-id
                                                        :queries    queries})
                                 (call-count))))]
            (statements (take 2 tables))
            (is (= (statements (take 2 tables)) (statements tables)))))))))

(deftest generate-actions-refuses-invalid-definitions-test
  (mt/with-premium-features #{:data-apps}
    (testing "a definition that doesn't match its schema"
      (mt/user-http-request :crowberto :post 400 "ee/apps/generate/actions"
                            {:collection collection-entity-id
                             :actions    {:updateVenue {:entityId "UpdateVenue1234567890"
                                                        :kind     "row/upsert"
                                                        :table    {:id (mt/id :venues)}}
                                          :valid       {:entityId "Valid1234567890123456"
                                                        :kind     "row/update"
                                                        :table    {:id (mt/id :venues)}}}}))
    (testing "export names whose files have the same path"
      (mt/user-http-request :crowberto :post 400 "ee/apps/generate/actions"
                            {:collection collection-entity-id
                             :actions    {:updateVenue {:entityId "UpdateVenue1234567890"
                                                        :kind     "row/update"
                                                        :table    {:id (mt/id :venues)}}
                                          :UpdateVenue {:entityId "UpdateVenue2234567890"
                                                        :kind     "row/update"
                                                        :table    {:id (mt/id :venues)}}}}))))

(deftest generate-actions-test
  (mt/with-premium-features #{:data-apps}
    (let [[{:keys [path contents]} :as files]
          (mt/user-http-request :crowberto :post 200 "ee/apps/generate/actions"
                                {:collection collection-entity-id
                                 :actions    {:updateVenue {:entityId "UpdateVenue1234567890"
                                                            :kind     "row/update"
                                                            :table    {:id (mt/id :venues) :name "Venues"}}}})]
      (is (= 1 (count files)))
      (testing "an implicit action is named after its export and filed in the app's collection by its entity ID"
        (is (= "updatevenue.yaml" path))
        (is (str/includes? contents "name: updateVenue\n"))
        (is (str/includes? contents "entity_id: UpdateVenue1234567890\n"))
        (is (str/includes? contents (str "collection_id: " collection-entity-id "\n")))
        (is (str/includes? contents "type: implicit\n"))
        (is (str/includes? contents "kind: row/update"))
        (is (str/includes? contents "- VENUES"))))))
(deftest bundle-policy-and-revalidation-test
  (mt/test-helpers-set-global-values!
    (mt/with-premium-features #{:data-apps}
      (mt/with-temp [:model/DataApp app demo-app]
        (let [url           (data-apps.tu/app-url app "bundle")
              policy-header "X-Metabase-Data-App-Content-Security-Policy"
              options       {:request-options {:headers {"x-metabase-client" "data-app"}}}]
          (testing "authorized data app requests receive the bundle source and its CSP"
            (let [response (mt/user-http-request-full-response :crowberto :get 200 url options)]
              (is (str/includes? (:body response) "DEMOBUNDLE"))
              (is (= (security/embedded-data-app-content-security-policy ["https://api.example.com"])
                     (get-in response [:headers policy-header])))))
          (testing "changing allowed hosts updates CSP header"
            (t2/update! :model/DataApp :id (:id app) {:allowed_hosts ["https://other.example.com"]})
            (let [response (mt/user-http-request-full-response :crowberto :get 200 url options)]
              (is (= (security/embedded-data-app-content-security-policy ["https://other.example.com"])
                     (get-in response [:headers policy-header])))))
          (testing "a conditional request with the bundle's ETag gets a bodiless 304"
            (let [etag     (get-in (mt/user-http-request-full-response :crowberto :get 200 url options)
                                   [:headers "ETag"])
                  response (mt/user-http-request-full-response
                            :crowberto :get 304 url
                            (assoc-in options [:request-options :headers "if-none-match"] etag))]
              (is (some? etag))
              (is (= etag (get-in response [:headers "ETag"])))
              (is (empty? (:body response)))))
          (testing "authorization failures and missing apps do not return a CSP header"
            (doseq [[user path status] [[:rasta url 403]
                                        [:crowberto "ee/apps/missing/bundle" 404]]]
              (is (nil? (get-in (mt/user-http-request-full-response user :get status path options)
                                [:headers policy-header]))))))))))

(deftest api-key-bundle-access-follows-group-assignments-test
  (mt/test-helpers-set-global-values!
    (mt/with-premium-features #{:data-apps}
      (mt/user->id :crowberto)
      (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                     :model/DataApp app {:slug "birds" :name "Birds" :bundle_path "birds.js"
                                         :bundle (.getBytes "BUNDLE" "UTF-8")
                                         :resource_collection_id coll-id}
                     :model/PermissionsGroup group {}]
        (mt/with-model-cleanup [:model/ApiKey :model/User]
          (let [{api-key :unmasked_key key-id :id}
                (mt/user-http-request :crowberto :post 200 "api-key"
                                      {:group_id (:id group) :name (str (random-uuid))})
                request-options {:request-options {:headers {"x-api-key"         api-key
                                                             "x-metabase-client" "data-app"}}}]
            (client/client :get 403 "ee/apps/birds/bundle" request-options)
            (group-access/add-groups! app [(:id group)])
            (is (= "BUNDLE" (client/client :get 200 "ee/apps/birds/bundle" request-options)))
            (mt/user-http-request :crowberto :delete 204 (str "api-key/" key-id))
            (client/client :get 401 "ee/apps/birds/bundle" request-options)))))))
