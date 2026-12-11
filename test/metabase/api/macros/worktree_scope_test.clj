(ns metabase.api.macros.worktree-scope-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.api-routes.core]
   [metabase.api.macros :as api.macros]
   [metabase.app-db.core :as mdb]
   [metabase.classloader.core :as classloader]
   [metabase.config.core :as config]
   [metabase.oauth-server.api.oauth]
   [metabase.util.malli.schema :as ms]))

(when config/ee-available?
  (classloader/require 'metabase-enterprise.api-routes.routes
                       'metabase-enterprise.sso.api.routes))

(def ^:private undeclared-endpoints
  "How many endpoints of each namespace change data and have no `:worktree-scope` yet. Do not add to these numbers:
  declare the scope of a new endpoint instead. Lower a number when you declare the scope of an endpoint counted here."
  '{metabase-enterprise.action-v2.api                              3
    metabase-enterprise.advanced-permissions.api.application       1
    metabase-enterprise.audit-app.api.analytics-dev                1
    metabase-enterprise.audit-app.api.user                         1
    metabase-enterprise.cloud-add-ons.api                          2
    metabase-enterprise.cloud-proxy.api                            1
    metabase-enterprise.content-diagnostics.api                    1
    metabase-enterprise.content-translation.routes                 1
    metabase-enterprise.content-verification.api.moderation-review 1
    metabase-enterprise.custom-viz-plugin.api                      7
    metabase-enterprise.data-apps.api                              5
    metabase-enterprise.data-studio.api.table                      2
    metabase-enterprise.data-testing.action-api                    4
    metabase-enterprise.data-testing.api                           4
    metabase-enterprise.data-testing.card-api                      4
    metabase-enterprise.data-testing.fixture-api                   3
    metabase-enterprise.data-testing.measure-api                   4
    metabase-enterprise.data-testing.segment-api                   4
    metabase-enterprise.data-testing.suite-api                     4
    metabase-enterprise.database-replication.api                   3
    metabase-enterprise.email.api                                  2
    metabase-enterprise.gsheets.api                                3
    metabase-enterprise.impersonation.api                          1
    metabase-enterprise.library.api                                1
    metabase-enterprise.lint.api                                   1
    metabase-enterprise.mcp.api.permissions                        3
    metabase-enterprise.metabot.api.permissions                    3
    metabase-enterprise.metabot.api.usage                          3
    metabase-enterprise.mfa.management                             5
    metabase-enterprise.permission-debug.api                       2
    metabase-enterprise.remote-sync.api                            10
    metabase-enterprise.replacement.api                            4
    metabase-enterprise.sandbox.api.gtap                           4
    metabase-enterprise.sandbox.api.user                           1
    metabase-enterprise.scim.api                                   1
    metabase-enterprise.scim.v2.api                                6
    metabase-enterprise.security-center.api                        5
    metabase-enterprise.serialization.api                          2
    metabase-enterprise.session-management.api                     1
    metabase-enterprise.sso.api.oidc                               4
    metabase-enterprise.sso.api.saml                               1
    metabase-enterprise.sso.api.sso                                4
    metabase-enterprise.support-access-grants.api                  2
    metabase-enterprise.tenants.api                                2
    metabase-enterprise.transforms-inspector.api                   1
    metabase-enterprise.transforms-python.api                      2
    metabase-enterprise.upload-management.api                      1
    metabase-enterprise.workspaces.api.workspace-instance          2
    metabase-enterprise.workspaces.api.workspace-manager           6
    metabase.actions-rest.api                                      8
    metabase.activity-feed.api                                     1
    metabase.agent-api.api                                         15
    metabase.analytics.api                                         1
    metabase.analytics.api.metaplow-proxy                          1
    metabase.analytics.api.proxy                                   1
    metabase.api-keys.api                                          4
    metabase.bookmarks.api                                         3
    metabase.cache.api                                             3
    metabase.channel.rest.api.channel                              3
    metabase.channel.rest.api.email                                3
    metabase.channel.rest.api.slack                                2
    metabase.cloud-migration.api                                   2
    metabase.collections-rest.api                                  6
    metabase.comments.api                                          4
    metabase.dashboards-rest.api                                   15
    metabase.documents.api.document                                7
    metabase.dynamic-goals.api                                     1
    metabase.eid-translation.api                                   1
    metabase.embedding-rest.api.theme                              5
    metabase.explorations.api                                      9
    metabase.frontend-errors.api                                   1
    metabase.glossary.api                                          3
    metabase.indexed-entities.api                                  2
    metabase.indexes-rest.api                                      3
    metabase.llm.api                                               1
    metabase.llm.api.provider                                      3
    metabase.logger.rest.api                                       2
    metabase.mcp.callback-api                                      2
    metabase.measures.api                                          2
    metabase.metabot.api                                           3
    metabase.metabot.api.conversations                             2
    metabase.metabot.api.custom-expression                         1
    metabase.metabot.api.document                                  1
    metabase.metabot.api.metabot                                   4
    metabase.metrics.api                                           7
    metabase.native-query-snippets.api                             2
    metabase.notification.api.admin                                1
    metabase.notification.api.notification                         5
    metabase.notification.api.unsubscribe                          2
    metabase.oauth-server.api.oauth                                4
    metabase.osi.ai-context.api                                    3
    metabase.permissions-rest.api                                  8
    metabase.premium-features.rest.api                             1
    metabase.public-sharing-rest.api                               5
    metabase.pulse.api.alert                                       1
    metabase.pulse.api.pulse                                       4
    metabase.pulse.api.unsubscribe                                 2
    metabase.queries-rest.api.card                                 10
    metabase.queries-rest.api.cards                                2
    metabase.query-processor.api                                   8
    metabase.revisions.api                                         1
    metabase.search.api                                            3
    metabase.segments.rest.api                                     3
    metabase.session.api                                           9
    metabase.settings-rest.api                                     2
    metabase.setup-rest.api                                        1
    metabase.slackbot.api                                          3
    metabase.sso.api.google                                        1
    metabase.sso.api.ldap                                          1
    metabase.sync.api.metadata-sync                                3
    metabase.sync.api.notify                                       3
    metabase.testing-api.api                                       18
    metabase.timeline.api.timeline                                 3
    metabase.timeline.api.timeline-event                           3
    metabase.transforms-rest.api.transform                         9
    metabase.transforms-rest.api.transform-dag-run                 1
    metabase.transforms-rest.api.transform-job                     6
    metabase.transforms-rest.api.transform-tag                     3
    metabase.upload.api                                            1
    metabase.user-key-value.api                                    2
    metabase.users-rest.api                                        9})

(defn- undeclared-endpoint-keys
  "The `[method route]` of each endpoint of the namespace `nmspace` that is no GET and has no `:worktree-scope`."
  [nmspace]
  (for [{:keys [form]} (vals (:api/endpoints (meta nmspace)))
        :when (not= :get (:method form))
        :when (not (get-in form [:metadata :worktree-scope]))]
    [(:method form) (get-in form [:route :path])]))

(deftest ^:parallel every-new-endpoint-declares-its-worktree-scope-test
  (let [nmspaces (filter #(and (:api/endpoints (meta %))
                               (re-find #"^metabase" (name (ns-name %)))
                               (not (str/ends-with? (name (ns-name %)) "-test")))
                         (all-ns))]
    (testing "premise: the endpoints of the app are loaded"
      (is (contains? (into #{} (map ns-name) nmspaces) 'metabase.warehouses-rest.api)))
    (testing (str "\nAn endpoint that can change data needs a `:worktree-scope` in its metadata map, after its"
                  " docstring:\n"
                  "  {:worktree-scope :main} when it changes what every remote sync worktree shares, such as Databases,"
                  " synced metadata, users or settings. Only the default worktree can then call it.\n"
                  "  {:worktree-scope :any} when it changes nothing, or only rows of the worktree it is called in.\n"
                  "Each namespace below has more endpoints without one than `undeclared-endpoints` allows. Declare the"
                  " scope of your new endpoint.\n")
      (is (= {}
             (into {}
                   (keep (fn [nmspace]
                           (let [undeclared (undeclared-endpoint-keys nmspace)]
                             (when (> (count undeclared) (get undeclared-endpoints (ns-name nmspace) 0))
                               [(ns-name nmspace) (vec (sort undeclared))]))))
                   nmspaces))))))

(defn- call-endpoint
  "`[:responded response]` or `[:raised exception]`, what the endpoint of this namespace at `route` does with a POST of
  `body`."
  [route body]
  (let [result (promise)]
    ((api.macros/ns-handler 'metabase.api.macros.worktree-scope-test)
     {:request-method :post, :uri route, :path-info route, :body body}
     #(deliver result [:responded %])
     #(deliver result [:raised %]))
    (deref result 10000 [:timeout])))

(api.macros/defendpoint :post "/main" :- :any
  "Only the default worktree can call this."
  {:worktree-scope :main}
  [_route-params
   _query-params
   {:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]]
  {:id id})

(api.macros/defendpoint :post "/any" :- :any
  "Every worktree can call this."
  {:worktree-scope :any}
  []
  {:ok true})

(deftest ^:parallel worktree-scope-test
  (let [outcome  (fn [route & [body]]
                   (let [[kind value] (call-endpoint route (or body {:id 1}))]
                     (if (= :raised kind)
                       [kind (:status-code (ex-data value)) (ex-message value)]
                       [kind])))
        other-id (inc mdb/default-worktree-id)
        refused  [:raised 400 "This can only be done in the default worktree."]]
    (testing "`:main` refuses a request in another worktree, before it reads the parameters"
      (is (= refused
             (mdb/with-worktree-scope other-id (outcome "/main"))
             (mdb/with-worktree-scope other-id (outcome "/main" {:id "no id"})))))
    (testing "`:main` lets through the default worktree, and a request in every worktree at once"
      (is (= [:responded]
             (mdb/with-default-worktree-scope (outcome "/main"))
             (mdb/with-all-worktrees-scope (outcome "/main")))))
    (testing "`:any` lets every worktree through"
      (is (= [:responded]
             (mdb/with-worktree-scope other-id (outcome "/any"))
             (mdb/with-default-worktree-scope (outcome "/any")))))))

(deftest ^:parallel invalid-worktree-scope-test
  (testing "a misspelled scope does not compile"
    (is (thrown? Exception
                 (macroexpand `(api.macros/defendpoint :post "/x" "x" {:worktree-scope :mian} [] nil))))))
