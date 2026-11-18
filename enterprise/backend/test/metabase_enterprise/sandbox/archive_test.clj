(ns metabase-enterprise.sandbox.archive-test
  (:require
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.query-processor :as qp]
   [metabase.request.core :as request]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn- venues-query
  "A query on VENUES."
  []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :venues)))))

(defn- id-above
  "A query on VENUES of the rows whose ID is above `n`."
  [n]
  (let [mp (mt/metadata-provider)]
    (lib/filter (venues-query) (lib/> (lib.metadata/field mp (mt/id :venues :id)) n))))

(defn- snippet-query
  "A native query on VENUES filtered by `{{snippet: <snippet-name>}}`."
  [snippet-name]
  (lib/native-query (mt/metadata-provider) (format "SELECT * FROM VENUES WHERE {{snippet: %s}}" snippet-name)))

(defn- sandboxed-rows
  "The rows of VENUES each of the users with `user-ids` sees."
  [user-ids]
  (mapv (fn [user-id]
          (request/with-current-user user-id
            (frequencies (mt/rows (qp/process-query (venues-query))))))
        user-ids))

(defn- copy-into-sandboxes!
  "Gives each of `groups` a sandbox on VENUES whose query is copied from the matching one of `source-questions`."
  [groups source-questions]
  (doseq [[group question] (map vector groups source-questions)]
    (perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
    (perms/set-table-permission! group (mt/id :venues) :perms/create-queries :query-builder)
    (mt/user-http-request :crowberto :post 200 "mt/gtap" {:group_id           (:id group)
                                                          :table_id           (mt/id :venues)
                                                          :source_question_id (:id question)})))

(defn- with-sandboxed-content!
  "Calls `f` with a map of the entities four sandboxes on VENUES were copied from, each living in a Collection every
  user may curate: a Card (`:coll`), a snippet (`:snippet-coll`), a Dashboard question (`:dashboard`) and a Card in a
  Document (`:document`), and with a thunk returning each sandboxed user's rows."
  [f]
  (mt/with-premium-features #{:sandboxes}
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-non-admin-groups-no-root-collection-for-namespace-perms "snippets"
        (let [snippet-name (mt/random-name)]
          (mt/with-temp [:model/PermissionsGroup   group-1       {}
                         :model/PermissionsGroup   group-2       {}
                         :model/PermissionsGroup   group-3       {}
                         :model/PermissionsGroup   group-4       {}
                         :model/User               user-1        {}
                         :model/User               user-2        {}
                         :model/User               user-3        {}
                         :model/User               user-4        {}
                         :model/PermissionsGroupMembership _ {:user_id (:id user-1) :group_id (:id group-1)}
                         :model/PermissionsGroupMembership _ {:user_id (:id user-2) :group_id (:id group-2)}
                         :model/PermissionsGroupMembership _ {:user_id (:id user-3) :group_id (:id group-3)}
                         :model/PermissionsGroupMembership _ {:user_id (:id user-4) :group_id (:id group-4)}
                         :model/Collection         coll          {}
                         :model/Collection         snippet-coll  {:namespace "snippets"}
                         :model/Collection         dashboard-coll {}
                         :model/Collection         document-coll {}
                         :model/Card               source        {:collection_id (:id coll)
                                                                  :dataset_query (id-above 95)}
                         :model/NativeQuerySnippet snippet       {:collection_id (:id snippet-coll)
                                                                  :name          snippet-name
                                                                  :content       "ID > 90"}
                         :model/Card               snippet-card  {:collection_id (:id coll)
                                                                  :dataset_query (snippet-query snippet-name)}
                         :model/Dashboard          dashboard     {:collection_id (:id dashboard-coll)}
                         :model/Card               dashboard-question {:collection_id (:id dashboard-coll)
                                                                       :dashboard_id  (:id dashboard)
                                                                       :dataset_query (id-above 80)}
                         :model/Document           document      {:collection_id (:id document-coll)}
                         :model/Card               document-card {:collection_id (:id document-coll)
                                                                  :document_id   (:id document)
                                                                  :dataset_query (id-above 70)}]
            (copy-into-sandboxes! [group-1 group-2 group-3 group-4]
                                  [source snippet-card dashboard-question document-card])
            (let [user-ids (mapv :id [user-1 user-2 user-3 user-4])]
              (doseq [c [coll snippet-coll dashboard-coll document-coll]]
                (perms/grant-collection-readwrite-permissions! (perms-group/all-users) c))
              (f {:coll           coll
                  :snippet-coll   snippet-coll
                  :dashboard-coll dashboard-coll
                  :document-coll  document-coll
                  :source         source
                  :snippet        snippet
                  :snippet-card   snippet-card
                  :dashboard      dashboard
                  :document       document}
                 #(sandboxed-rows user-ids)))))))))

(defn- state
  "What archiving touches, as a snapshot of the `archived` state of the entities of `content`."
  [{:keys [coll snippet-coll dashboard-coll document-coll source snippet snippet-card dashboard document]}]
  (let [flags (fn [model ids]
                (into (sorted-map) (t2/select-fn->fn :id (juxt :archived :archived_directly) model :id [:in ids])))]
    {:collections (flags :model/Collection (map :id [coll snippet-coll dashboard-coll document-coll]))
     :cards       (flags :model/Card (concat (map :id [source snippet-card])
                                             (t2/select-pks-vec :model/Card :collection_id [:in (map :id [dashboard-coll document-coll])])))
     :snippets    (flags :model/NativeQuerySnippet [(:id snippet)])
     :dashboards  (flags :model/Dashboard [(:id dashboard)])
     :documents   (flags :model/Document [(:id document)])}))

(defn- archive-by-admin!
  "Archives the `colls` Collections as an admin."
  [& colls]
  (doseq [coll colls]
    (mt/user-http-request :crowberto :put 200 (str "collection/" (:id coll)) {:archived true})))

(def ^:private scenarios
  "The archives and restores that take down something a sandbox query was copied from: a name, whether the scenario
  starts from archived content, and a function from the content and the user to the request, which returns its status."
  [["archive a Collection holding a source question"
    false
    (fn [{:keys [coll]} user status] (mt/user-http-request user :put status (str "collection/" (:id coll)) {:archived true}))]
   ["archive a Collection holding a source snippet"
    false
    (fn [{:keys [snippet-coll]} user status] (mt/user-http-request user :put status (str "collection/" (:id snippet-coll)) {:archived true}))]
   ["restore a Collection holding a source question"
    true
    (fn [{:keys [coll]} user status] (mt/user-http-request user :put status (str "collection/" (:id coll)) {:archived false}))]
   ["restore a Collection holding a source snippet"
    true
    (fn [{:keys [snippet-coll]} user status] (mt/user-http-request user :put status (str "collection/" (:id snippet-coll)) {:archived false}))]
   ["archive a Dashboard holding a source question"
    false
    (fn [{:keys [dashboard]} user status] (mt/user-http-request user :put status (str "dashboard/" (:id dashboard)) {:archived true}))]
   ["archive a Document holding a source question"
    false
    (fn [{:keys [document]} user status] (mt/user-http-request user :put status (str "document/" (:id document)) {:archived true}))]
   ["archive a source question"
    false
    (fn [{:keys [source]} user status] (mt/user-http-request user :put status (str "card/" (:id source)) {:archived true}))]
   ["archive a source snippet"
    false
    (fn [{:keys [snippet]} user status] (mt/user-http-request user :put status (str "native-query-snippet/" (:id snippet)) {:archived true}))]])

(deftest non-admin-may-archive-or-restore-sandbox-sources-test
  (doseq [[scenario-name starts-archived? request] scenarios]
    (testing (str scenario-name ": a non-admin with write access may, and every sandbox is unchanged")
      (with-sandboxed-content!
        (fn [content sandboxed-rows]
          (when starts-archived?
            (archive-by-admin! (:coll content) (:snippet-coll content)))
          (let [before (state content)
                rows   (sandboxed-rows)]
            (is (every? seq rows))
            (request content :rasta 200)
            (is (not= before (state content)))
            (is (= rows (sandboxed-rows)))))))))

(deftest non-admin-may-archive-sandbox-summary-cards-test
  (testing "an archive that takes along an Exploration's Summary card a sandbox query was copied from is allowed to a
            non-admin who writes the Collection, and the sandbox is unchanged"
    (mt/with-premium-features #{:sandboxes}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/PermissionsGroup group {}
                       :model/User             user  {}
                       :model/PermissionsGroupMembership _ {:user_id (:id user) :group_id (:id group)}
                       :model/Collection       coll  {}
                       :model/Exploration      expl  {:name "E" :creator_id (mt/user->id :crowberto) :collection_id (:id coll)}
                       :model/Document         doc   {:name           "Summary"
                                                      :collection_id  (:id coll)
                                                      :creator_id     (mt/user->id :crowberto)
                                                      :exploration_id (:id expl)
                                                      :document       {:type "doc" :content []}}
                       :model/Card             card  {:collection_id (:id coll)
                                                      :document_id   (:id doc)
                                                      :dataset_query (id-above 95)}]
          (copy-into-sandboxes! [group] [card])
          (let [user-ids [(:id user)]
                rows     (sandboxed-rows user-ids)]
            (is (every? seq rows))
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll)
            (testing "archive the Collection"
              (mt/user-http-request :rasta :put 200 (str "collection/" (:id coll)) {:archived true})
              (is (true? (t2/select-one-fn :archived :model/Card :id (:id card))))
              (is (= rows (sandboxed-rows user-ids))))
            (testing "archive the Exploration"
              (mt/user-http-request :rasta :put 200 (str "collection/" (:id coll)) {:archived false})
              (mt/user-http-request :rasta :put 200 (str "exploration/" (:id expl)) {:archived true})
              (is (true? (t2/select-one-fn :archived :model/Card :id (:id card))))
              (is (= rows (sandboxed-rows user-ids))))))))))
