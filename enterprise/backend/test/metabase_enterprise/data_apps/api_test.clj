(ns metabase-enterprise.data-apps.api-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.apps :as data-apps.apps]
   [metabase-enterprise.data-apps.config :as data-app.config]
   [metabase-enterprise.data-apps.group-access :as group-access]
   [metabase-enterprise.data-apps.test-util :as data-apps.tu]
   [metabase-enterprise.http-actions.test-util :as http-actions.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.server.middleware.security :as security]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.util.json :as json]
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
        (mt/with-temporary-setting-values [git-sync-url  "https://github.com/test/repo.git"
                                           git-sync-type :read-only]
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

(deftest generate-queries-test
  (mt/with-premium-features #{:data-apps}
    (let [mp       (mt/metadata-provider)
          query    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                       (lib/aggregate (lib/count))
                       (lib/breakout (lib.metadata/field mp (mt/id :venues :name))))
          question {:name "venuesByName", :entity_id "VenuesByName123456789", :query query}
          generate (fn [user status questions]
                     (mt/user-http-request user :post status "ee/apps/generate/queries" {:queries questions}))]
      (testing "a question is declared under its name, with its entity ID and typed result columns"
        (is (= (str "// Generated from the app's question files by `mb data-app generate-queries <slug>`. "
                    "Do not edit: change those files and run the command again.\n"
                    "import { defineQuery } from \"@metabase/embedding-sdk-react/data-app\";\n"
                    "\n"
                    "export const venuesByName = defineQuery({\n"
                    "  entityId: \"VenuesByName123456789\",\n"
                    "  columns: {\n"
                    "    \"NAME\": { type: \"column\", name: \"NAME\", displayName: \"Name\", jsType: \"string\" },\n"
                    "    \"count\": { type: \"column\", name: \"count\", displayName: \"Count\", jsType: \"number\" },\n"
                    "  },\n"
                    "});\n")
               (generate :crowberto 200 [question]))))
      (testing "a column name is written as a string literal"
        (let [named (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                   (lib/with-expression-name (lib/count) "a \"naïve\"\nname"))]
          (is (= (str "    \"a \\\"naïve\\\"\\nname\": { type: \"column\", name: \"a \\\"naïve\\\"\\nname\","
                      " displayName: \"a \\\"naïve\\\"\\nname\", jsType: \"number\" },")
                 (nth (str/split-lines (generate :crowberto 200 [(assoc question :query named)])) 6)))))
      (testing "a name that is not a JavaScript identifier is refused"
        (doseq [export-name ["x = 1; evil" "venuesByName\n"]]
          (is (=? {:specific-errors {:queries [{:name [(str "must be a JavaScript identifier, received: "
                                                            (pr-str export-name))]}]}}
                  (generate :crowberto 400 [(assoc question :name export-name)])))))
      (testing "a reserved word and the name of the function the file imports are refused"
        (doseq [export-name ["default" "defineQuery"]]
          (is (=? {:specific-errors {:queries [{:name [(str "must not be a reserved name, received: " (pr-str export-name))]}]}}
                  (generate :crowberto 400 [(assoc question :name export-name)])))))
      (testing "two result columns with one name are declared under the names the results give them"
        (let [counts (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                         (lib/aggregate (lib/count))
                         (lib/aggregate (lib/count)))]
          (is (= ["    \"count\": { type: \"column\", name: \"count\", displayName: \"Count\", jsType: \"number\" },"
                  "    \"count_2\": { type: \"column\", name: \"count_2\", displayName: \"Count\", jsType: \"number\" },"]
                 (subvec (str/split-lines (generate :crowberto 200 [(assoc question :query counts)])) 6 8)))))
      (testing "a name that two questions share is refused"
        (is (=? {:specific-errors {:queries [#"(?s)must have distinct names, received: .*"]}}
                (generate :crowberto 400 [question question]))))
      (testing "a breakout by a part of a date, such as the day of the week, is a number, unlike one by a period"
        (let [db-name (:name (mt/db))
              js-type (fn [unit]
                        ;; the query as a question file writes it, whose reference names no type, which the CLI sends
                        ;; in the form the instance gives it
                        (let [external {:lib/type "mbql/query"
                                        :database db-name
                                        :stages   [{:lib/type     "mbql.stage/mbql"
                                                    :source-table [db-name "PUBLIC" "USERS"]
                                                    :aggregation  [["count" {}]]
                                                    :breakout     [["field" {:temporal-unit unit}
                                                                    [db-name "PUBLIC" "USERS" "LAST_LOGIN"]]]}]}
                              instance (:query (mt/user-http-request :crowberto :post 200 "dataset/instance"
                                                                     {:query external}))]
                          (second (re-find #"\"LAST_LOGIN\": \{[^}]*jsType: \"(\w+)\""
                                           (generate :crowberto 200 [(assoc question :query instance)])))))]
          (is (= {:day-of-week "number", :hour-of-day "number", :month "Date"}
                 (into {} (map (juxt identity js-type)) [:day-of-week :hour-of-day :month])))))
      (testing "the response's body is the file, as plain text"
        (is (=? {:status  200
                 :headers {"Content-Type" #"text/plain.*"}}
                (mt/user-http-request-full-response :crowberto :post "ee/apps/generate/queries" {:queries [question]}))))
      (testing "only superusers can generate files"
        (generate :rasta 403 [question])))))

(deftest generate-actions-test
  (mt/with-premium-features #{:data-apps}
    (let [action   (fn [export-name kind]
                     {:name      export-name
                      :entity_id (subs (str export-name "Action000000000000000") 0 21)
                      :kind      kind
                      :table_id  (mt/id :categories)})
          generate (fn [user status actions]
                     (mt/user-http-request user :post status "ee/apps/generate/actions" {:actions actions}))]
      (testing "an action is declared under its name, with its entity ID, its kind and typed parameters"
        (is (= (str "// Generated from the app's action files by `mb data-app generate-actions <slug>`. "
                    "Do not edit: change those files and run the command again.\n"
                    "import { defineAction } from \"@metabase/embedding-sdk-react/data-app\";\n"
                    "\n"
                    "export const updateCategory = defineAction({\n"
                    "  entityId: \"updateCategoryAction0\",\n"
                    "  kind: \"row/update\",\n"
                    "  parameters: {\n"
                    "    \"id\": { jsType: \"number\", required: true },\n"
                    "    \"name\": { jsType: \"string\", required: false },\n"
                    "  },\n"
                    "});\n"
                    "\n"
                    "export const createCategory = defineAction({\n"
                    "  entityId: \"createCategoryAction0\",\n"
                    "  kind: \"row/create\",\n"
                    "  parameters: {\n"
                    "    \"name\": { jsType: \"string\", required: true },\n"
                    "  },\n"
                    "});\n"
                    "\n"
                    "export const deleteCategory = defineAction({\n"
                    "  entityId: \"deleteCategoryAction0\",\n"
                    "  kind: \"row/delete\",\n"
                    "  parameters: {\n"
                    "    \"id\": { jsType: \"number\", required: true },\n"
                    "  },\n"
                    "});\n")
               (generate :crowberto 200 [(action "updateCategory" "row/update")
                                         (action "createCategory" "row/create")
                                         (action "deleteCategory" "row/delete")]))))
      (testing "an action's form settings shape its parameters as they shape its runs"
        (testing "a hidden field is no parameter, since a run refuses a value for it"
          (is (str/includes?
               (generate :crowberto 200 [(assoc (action "updateCategory" "row/update")
                                                :visualization_settings
                                                {:fields {:name {:id "name" :hidden true}}})])
               (str "  parameters: {\n"
                    "    \"id\": { jsType: \"number\", required: true },\n"
                    "  },\n"))))
        (testing "a field with a default is optional, since a run writes the default when it is left out"
          (is (str/includes?
               (generate :crowberto 200 [(assoc (action "createCategory" "row/create")
                                                :visualization_settings
                                                {:fields {:name {:id "name" :defaultValue "Unnamed"}}})])
               "    \"name\": { jsType: \"string\", required: false },\n")))
        (testing "on an update, a field with a default is required, since a run without it writes the default over the column"
          (is (str/includes?
               (generate :crowberto 200 [(assoc (action "updateCategory" "row/update")
                                                :visualization_settings
                                                {:fields {:name {:id "name" :defaultValue "Unnamed"}}})])
               "    \"name\": { jsType: \"string\", required: true },\n"))))
      (testing "an unknown kind is refused"
        (is (=? {:errors {:actions {:kind "Unsupported implicit action kind"}}}
                (generate :crowberto 400 [(action "upsertCategory" "row/upsert")]))))
      (mt/with-temp [:model/Table {two-pks-id :id} {:db_id (mt/id) :name "TWO_PKS"}
                     :model/Field _                 {:table_id two-pks-id :name "a" :base_type :type/Integer
                                                     :semantic_type :type/PK}
                     :model/Field _                 {:table_id two-pks-id :name "b" :base_type :type/Integer
                                                     :semantic_type :type/PK}
                     :model/Table {clash-id :id}    {:db_id (mt/id) :name "CLASH"}
                     :model/Field _                 {:table_id clash-id :name "id" :base_type :type/Integer
                                                     :semantic_type :type/PK}
                     :model/Field _                 {:table_id clash-id :name "Name" :base_type :type/Text}
                     :model/Field _                 {:table_id clash-id :name "name" :base_type :type/Text}]
        (testing "an action on a table without exactly one primary key is refused"
          (doseq [table-id [two-pks-id Integer/MAX_VALUE]]
            (is (= "The action updateCategory needs a table with exactly one primary key."
                   (generate :crowberto 400 [(assoc (action "updateCategory" "row/update") :table_id table-id)])))))
        (testing "an action on a table whose column names clash once slugified is refused"
          (is (= (str "The action updateCategory has no parameters: its table has no column it can write, or two "
                      "columns whose names differ only in case or punctuation.")
                 (generate :crowberto 400 [(assoc (action "updateCategory" "row/update") :table_id clash-id)])))))
      (testing "only superusers can generate files"
        (generate :rasta 403 [(action "updateCategory" "row/update")])))))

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

(deftest generate-http-service-result-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp [:model/HttpService _ (assoc http-actions.tu/crm-service
                                               :name      "CRM with results"
                                               :entity_id "resultservicehttpact1"
                                               :response  {:result {:deal_id "string"}})]
      (let [contents (fn [http-action]
                       (mt/user-http-request :crowberto :post 200 "ee/apps/generate/actions"
                                             {:actions [{:name        "getDeal"
                                                         :entity_id   "getDealAction00000001"
                                                         :type        "http_action"
                                                         :http_action (merge {:service "resultservicehttpact1"
                                                                              :request {:method "GET"
                                                                                        :path   "/deals"}}
                                                                             http-action)}]}))]
        (testing "an action without a result of its own is declared with its service's, which it returns"
          (is (str/includes? (contents {}) "  result: { \"deal_id\": \"string\" },\n")))
        (testing "an action's own result replaces its service's"
          (let [declared (contents {:response {:result {:stage "string"}}})]
            (is (str/includes? declared "\"stage\": \"string\""))
            (is (not (str/includes? declared "deal_id")))))))))

(deftest generate-http-actions-test
  (mt/with-premium-features #{:data-apps}
    (let [header      (str "// Generated from the app's action files by `mb data-app generate-actions <slug>`. "
                           "Do not edit: change those files and run the command again.\n")
          http-action {:name        "requestDiscount"
                       :entity_id   "2cfpNUk0Pb5sItOz4jVAg"
                       :type        "http_action"
                       :http_action {:service    "crmservicehttpaction1"
                                     :parameters [{:slug "deal_id" :type "integer" :required true}
                                                  {:slug "priority" :type "enum" :values ["low" "high"]
                                                   :default "low" :required true}
                                                  {:slug "source" :type "string" :hidden true :default "metabase"}
                                                  {:slug "due" :type "date"}]
                                     :request    {:method "POST" :path "/deals/{{params.deal_id}}"}
                                     :response   {:result {:request_id "string"
                                                           :state      {:type "enum" :values ["approved" "pending"]
                                                                        :path "status"}}}}}
          generate    (fn [status actions]
                        (mt/user-http-request :crowberto :post status "ee/apps/generate/actions" {:actions actions}))]
      (testing "an HTTP action is declared with its entity ID and the types of its parameters and result, but its hidden
               parameters, and nothing of its request"
        (is (= (str header
                    "import { defineHttpAction } from \"@metabase/embedding-sdk-react/data-app\";\n"
                    "\n"
                    "export const requestDiscount = defineHttpAction({\n"
                    "  entityId: \"2cfpNUk0Pb5sItOz4jVAg\",\n"
                    "  parameters: {\n"
                    "    \"deal_id\": { type: \"integer\", required: true },\n"
                    "    \"priority\": { type: \"enum\", values: [\"low\",\"high\"] },\n"
                    "    \"due\": { type: \"date\" },\n"
                    "  },\n"
                    "  result: {\n"
                    "    \"request_id\": \"string\",\n"
                    "    \"state\": { type: \"enum\", values: [\"approved\",\"pending\"] },\n"
                    "  },\n"
                    "});\n")
               (generate 200 [http-action]))))
      (testing "next to an implicit action, the file imports both definitions, in the order of the actions"
        (let [contents (generate 200 [http-action {:name      "createCategory"
                                                   :entity_id "createCategoryAction0"
                                                   :kind      "row/create"
                                                   :table_id  (mt/id :categories)}])]
          (is (str/includes? contents "import { defineAction, defineHttpAction } from"))
          (is (< (str/index-of contents "export const requestDiscount")
                 (str/index-of contents "export const createCategory")))))
      (testing "an HTTP action without its definition is refused"
        (generate 400 [(dissoc http-action :http_action)]))
      (testing "an HTTP action whose definition the schema of an HTTP action refuses is refused, naming the wrong part"
        (is (=? {:errors {(keyword "parameters[0].type") string?}}
                (generate 400 [(assoc-in http-action [:http_action :parameters 0 :type] "text")])))))))

(deftest app-allowed-actions-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp [:model/Collection    {coll-id :id}   {:namespace :data-apps}
                   :model/DataApp       app             {:resource_collection_id coll-id}
                   :model/Collection    {folder-id :id} {:namespace "data-actions" :name "Shop actions"}
                   :model/Action        {zeta-id :id}   {:type :http_action :name "zeta" :collection_id folder-id}
                   :model/Action        {alpha-id :id
                                         alpha-eid :entity_id} {:type :implicit :name "alpha"}
                   :model/Action        {old-id :id}    {:type :implicit :name "old" :archived true}
                   :model/Action        _               {:type :implicit :name "unlisted"}
                   :model/DataAppAction _               {:data_app_id (:id app) :action_id zeta-id}
                   :model/DataAppAction _               {:data_app_id (:id app) :action_id alpha-id}
                   :model/DataAppAction _               {:data_app_id (:id app) :action_id old-id}]
      (testing "an admin reads the unarchived actions the app lists in allowed_actions, by collection and name"
        (is (=? [{:id alpha-id :entity_id alpha-eid :name "alpha" :type "implicit" :collection_id nil}
                 {:id zeta-id :name "zeta" :type "http_action" :collection_id folder-id}]
                (:allowed_actions (mt/user-http-request :crowberto :get 200 (data-apps.tu/app-url app))))))
      (testing "a viewer reads only the app's navigational fields"
        (group-access/add-groups! app [(:id (perms/all-users-group))])
        (is (not (contains? (mt/user-http-request :rasta :get 200 (data-apps.tu/app-url app)) :allowed_actions)))))))

(deftest generate-http-list-parameters-test
  (mt/with-premium-features #{:data-apps}
    (testing "a list parameter is declared with the type of its items, and an enum's values, but not their limits"
      (is (str/includes?
           (mt/user-http-request :crowberto :post 200 "ee/apps/generate/actions"
                                 {:actions [{:name        "tagDeals"
                                             :entity_id   "tagDeals0000000000001"
                                             :type        "http_action"
                                             :http_action {:service    "crmservicehttpaction1"
                                                           :parameters [{:slug "ids" :type "list" :required true
                                                                         :items {:type "integer" :min 1}}
                                                                        {:slug "kinds" :type "list"
                                                                         :items {:type "enum" :values ["bug" "task"]}}]
                                                           :request    {:method "POST" :path "/tags"}}}]})
           (str "  parameters: {\n"
                "    \"ids\": {\n"
                "      type: \"list\",\n"
                "      required: true,\n"
                "      items: { type: \"integer\" },\n"
                "    },\n"
                "    \"kinds\": {\n"
                "      type: \"list\",\n"
                "      items: { type: \"enum\", values: [\"bug\",\"task\"] },\n"
                "    },\n"
                "  },\n"))))))
