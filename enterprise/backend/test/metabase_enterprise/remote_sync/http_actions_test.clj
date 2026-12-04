(ns metabase-enterprise.remote-sync.http-actions-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.group-access :as group-access]
   [metabase-enterprise.data-apps.test-util :as data-apps.tu]
   [metabase-enterprise.http-actions.test-util :as actions-rest.tu]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase.lib.core :as lib]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private fixture-yaml
  "The text of `actions/request_discount.yaml` of the test backend, an HTTP action as git holds it."
  (delay (slurp (io/resource "http_actions/request_discount.yaml"))))

(def ^:private path
  "The path of the file of the HTTP action of [[fixture-yaml]]."
  "actions/requestdiscount.yaml")

(defn- create-action!
  "Creates the HTTP action of [[fixture-yaml]], returning its id."
  []
  (:id (first (serialization/load :model/Action [(yaml/parse-string @fixture-yaml)]))))

(deftest remote-sync-change-list-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Action]
        (let [id (create-action!)]
          (testing "a new HTTP action is a change"
            (is (=? [{:status "create"}]
                    (filter (comp #{[:model/Action "2cfpNUk0Pb5sItOz4jVAg"]} :key)
                            (remote-sync.tu/local-changes! url nil)))))
          (testing "the change list shows it with no model and no collection, so in the actions section"
            (let [items (filter (comp #{["action" id]} (juxt :model :id))
                                (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty")))]
              (is (=? [{:id id :name "requestDiscount" :sync_status "create" :data {:id id :type "http_action"}}]
                      items))
              (is (= [nil nil] ((juxt :model :collection) (:data (first items))))))))))))

(deftest archived-not-synced-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Action]
        (let [id            (create-action!)
              {v1 :version} (remote-sync.tu/push! url nil)]
          (testing "a push writes the HTTP action to its file"
            (is (contains? (remote-sync.tu/files! url "main") path)))
          (mt/with-additional-premium-features #{:data-apps}
            (mt/user-http-request :crowberto :put 200 (str "action/" id) {:archived true}))
          (let [{v2 :version :as result} (remote-sync.tu/push! url v1)]
            (testing "the push after it is archived removes its file"
              (is (=? {:status :success :outcome {:kind "pushed"}} result))
              (is (not (contains? (remote-sync.tu/files! url "main") path))))
            (mt/with-additional-premium-features #{:data-apps}
              (mt/user-http-request :crowberto :put 200 (str "action/" id) {:archived false}))
            (testing "the push after it is restored writes its file back"
              (is (=? {:status :success :outcome {:kind "pushed"}} (remote-sync.tu/push! url v2)))
              (is (contains? (remote-sync.tu/files! url "main") path)))))))))

(deftest removed-file-pull-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Action]
        (let [id            (create-action!)
              {v1 :version} (remote-sync.tu/push! url nil)]
          (remote-sync.tu/commit! url "main" {path nil})
          (testing "a pull of a branch that removed an HTTP action's file deletes the action, as another instance does"
            (is (=? {:status :success :outcome {:kind "pulled" :count 1}} (remote-sync.tu/pull! url v1)))
            (is (not (t2/exists? :model/Action :id id)))))))))

(def ^:private hand-written-files
  "An HTTP action and a template action, both caching their results, as people write their files: in another layout
  than the export's, with the keys in another order, flow collections and double-quoted strings."
  {"actions/linear_teams.yaml"
   (str "name: linearTeams\n"
        "description: The workspace's teams\n"
        "entity_id: linearTeamsActionId00\n"
        "type: http_action\n"
        "http_action:\n"
        "  parameters:\n"
        "  - { slug: first, type: integer, default: 50, min: 1, max: 250 }\n"
        "  secrets: [linear_api_key]\n"
        "  env: [linear_api_url]\n"
        "  request:\n"
        "    method: POST\n"
        "    url: \"{{env.linear_api_url}}/graphql\"\n"
        "    headers:\n"
        "      Authorization: \"{{secrets.linear_api_key}}\"\n"
        "    body:\n"
        "      type: graphql\n"
        "      query: |\n"
        "        query Teams($first: Int!) { teams(first: $first) { nodes { id key } } }\n"
        "      variables:\n"
        "        first: \"{{params.first}}\"\n"
        "  response:\n"
        "    result:\n"
        "      nodes: { path: data.teams.nodes, type: json }\n"
        "    cache: { ttl_seconds: 300 }\n"
        "serdes/meta:\n"
        "- model: Action\n")
   "actions/linear_issues.yaml"
   (str "name: linearIssues\n"
        "description: The workspace's issues, archived ones included\n"
        "entity_id: linearIssuesAction000\n"
        "type: http_action_provider\n"
        "http_action_provider:\n"
        "  template: linear/list_issues\n"
        "  parameters:\n"
        "    include_archived: { hidden: true, default: true }\n"
        "  cache: { ttl_seconds: 300 }\n"
        "serdes/meta:\n"
        "- model: Action\n")})

(defn- linear-response
  "Linear's answer to both actions of [[hand-written-files]]."
  [_request]
  (actions-rest.tu/json-response 200 {:data {:teams  {:nodes [{:id "t1" :key "ENG"}]}
                                             :issues {:pageInfo {:hasNextPage false :endCursor nil} :nodes []}}}))

(defn- import!
  "Pulls `main` through the API, as `mb git-sync import` does, returning the ended task."
  []
  (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/import" {:branch "main"})]
    (remote-sync.tu/wait-for-task! task_id)))

(defn- push!
  "Pushes the synced content to `main` through the API, as `mb git-sync export` does, returning the ended task."
  []
  (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/export"
                                                {:branch "main" :message "Push"})]
    (remote-sync.tu/wait-for-task! task_id)))

(defn- dirty-actions
  "The `[name sync_status]` of each action the change list, `GET /api/ee/remote-sync/dirty`, shows."
  []
  (into #{}
        (comp (filter (comp #{"action"} :model)) (map (juxt :name :sync_status)))
        (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty"))))

(defn- do-with-listing-app!
  "Calls `f` with a data app that lists `actions` and that Rasta can open."
  [actions f]
  (mt/with-temp [:model/Collection                 {coll :id}     {:namespace :data-apps}
                 :model/DataApp                    app            {:resource_collection_id coll}
                 :model/PermissionsGroup           {group-id :id} {}
                 :model/PermissionsGroupMembership _              {:group_id group-id :user_id (mt/user->id :rasta)}]
    (t2/insert! :model/DataAppAllowedAction (for [{:keys [entity_id]} actions]
                                              {:data_app_id (:id app) :action_entity_id entity_id}))
    (group-access/add-groups! app [group-id])
    (f app)))

(defn- read-through-app!
  "Rasta's read of `action` through the data `app`, as a read hook calls it."
  [app action]
  (mt/user-http-request :rasta :post 200 (format "action/%s/execute" (:id action)) (data-apps.tu/as-app (:slug app))
                        {:parameters {} :read true}))

(deftest hand-written-files-not-changed-test
  (actions-rest.tu/do-with-http-setup!
   linear-response {:env-name "linear_api_url" :secret-name "linear_api_key" :secret-value "key-123"}
   (fn [_base-url requests]
     (remote-sync.tu/with-repository [url]
       (remote-sync.tu/with-remote-sync [url :read-write]
         (mt/with-model-cleanup [:model/Action :model/RemoteSyncTask]
           (remote-sync.tu/commit! url "main" hand-written-files)
           (is (=? {:status "successful" :outcome {:kind "pulled" :count 2}} (import!)))
           (testing "importing HTTP action files in another layout than the export's leaves nothing to push"
             (is (= #{} (dirty-actions))))
           (let [actions (t2/select :model/Action :entity_id [:in ["linearTeamsActionId00" "linearIssuesAction000"]])]
             (do-with-listing-app!
              actions
              (fn [app]
                (testing "running them through a data app, which stores their results, changes neither"
                  (is (= [{:nodes [{:id "t1" :key "ENG"}]} {:nodes [] :has_next_page false}]
                         (mapv #(read-through-app! app %) (sort-by :name #(compare %2 %1) actions))))
                  (is (= 2 (count @requests)))
                  (is (= #{} (dirty-actions))))
                (testing "nor do runs answered from the stored results"
                  (run! #(read-through-app! app %) actions)
                  (is (= 2 (count @requests)))
                  (is (= #{} (dirty-actions))))))
             (testing "an edit through the API is a change to push"
               (mt/user-http-request :crowberto :put 200 (str "action/" (:id (first (filter (comp #{"linearTeams"} :name) actions))))
                                     {:description "Edited"})
               (is (= #{["linearTeams" "update"]} (dirty-actions))))
             (testing "a push of it leaves nothing to push"
               (is (=? {:status "successful" :outcome {:kind "pushed"}} (push!)))
               (is (= #{} (dirty-actions)))))))))))

(deftest hand-written-omitted-keys-not-changed-test
  (doseq [line ["archived: false\n" "description: null\n" "creator_id: rasta@metabase.com\n"]]
    (remote-sync.tu/with-repository [url]
      (remote-sync.tu/with-remote-sync [url :read-write]
        (mt/with-model-cleanup [:model/Action :model/RemoteSyncTask]
          (remote-sync.tu/commit! url "main" {path (str line (str/replace @fixture-yaml #"description: .*\n" ""))})
          (is (=? {:status "successful" :outcome {:kind "pulled" :count 1}} (import!)))
          (testing (str "importing an HTTP action file holding `" (str/trim line) "`, which the export leaves out, "
                        "leaves nothing to push")
            (is (= #{} (dirty-actions)))))))))

(defn- move-line-to-top
  "`text` with its `line` moved to the top."
  [text line]
  (str line (str/replace text line "")))

(deftest other-action-files-compared-by-text-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Action :model/RemoteSyncTask]
        (mt/with-temp [:model/Action      {id :id :as action} {:type       :query
                                                               :name       "Rename every category"
                                                               :creator_id (mt/user->id :crowberto)}
                       :model/QueryAction _                   {:action_id     id
                                                               :database_id   (mt/id)
                                                               :dataset_query (lib/native-query (mt/metadata-provider)
                                                                                                "UPDATE categories SET name = 'x'")}]
          (is (=? {:status "successful"} (push!)))
          (is (= #{} (dirty-actions)))
          (let [file (remote-sync.tu/entity-path! url "main" action)]
            (remote-sync.tu/commit! url "main" {file (move-line-to-top (remote-sync.tu/read-file! url "main" file)
                                                                       "name: Rename every category\n")})
            (is (=? {:status "successful" :outcome {:kind "pulled"}} (import!)))
            (testing "a query action's file in another layout than the export's is still a change after its import"
              (is (= #{["Rename every category" "update"]} (dirty-actions))))))))))
