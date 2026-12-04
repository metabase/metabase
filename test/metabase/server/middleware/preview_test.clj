(ns metabase.server.middleware.preview-test
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.api-routes.core :as api-routes]
   [metabase.api.open-api :as open-api]
   [metabase.config.core :as config]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.server.middleware.preview :as mw.preview]
   [metabase.server.middleware.session :as mw.session]
   [metabase.session.test-util :as session.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users :web-server))

(def ^:private refused-post-routes
  "Every POST route of the API that a preview refuses, written as the `paths` keys of the OpenAPI spec are, with the
  parameter names left out. A route is here because it writes, or because it reads in a way the frame doesn't use. A
  new POST route goes here, or on [[mw.preview/reading-post-routes]] when all it does is read."
  #{"/api/action"
    "/api/action/{}/execute"
    "/api/action/{}/execute/values"
    "/api/action/{}/public_link"
    "/api/action/execute"
    "/api/activity/recents"
    "/api/agent/v1/collection"
    "/api/agent/v1/construct-native-query"
    "/api/agent/v1/dashboard"
    "/api/agent/v1/execute"
    "/api/agent/v1/execute-sql"
    "/api/agent/v1/metric"
    "/api/agent/v1/question"
    "/api/agent/v1/question/{}/query"
    "/api/agent/v1/read-resource"
    "/api/agent/v1/search"
    "/api/agent/v2/construct-query"
    "/api/agent/v2/query"
    "/api/analytics-proxy"
    "/api/analytics/internal"
    "/api/api-key"
    "/api/bookmark/{}/{}"
    "/api/cache/invalidate"
    "/api/card"
    "/api/card/{}/copy"
    "/api/card/{}/public_link"
    "/api/card/collections"
    "/api/cards/dashboards"
    "/api/cards/move"
    "/api/channel"
    "/api/channel/test"
    "/api/cloud-migration"
    "/api/collection"
    "/api/collection/{}/move-dashboard-question-candidates"
    "/api/collection/root/move-dashboard-question-candidates"
    "/api/comment"
    "/api/comment/{}/reaction"
    "/api/dashboard"
    "/api/dashboard/{}/copy"
    "/api/dashboard/{}/dashcard/{}/execute"
    "/api/dashboard/{}/dashcard/{}/execute/values"
    "/api/dashboard/{}/pdf"
    "/api/dashboard/{}/public_link"
    "/api/dashboard/save"
    "/api/dashboard/save/collection/{}"
    "/api/data-studio/table/discard-values"
    "/api/data-studio/table/edit"
    "/api/data-studio/table/rescan-values"
    "/api/data-studio/table/selection"
    "/api/data-studio/table/sync-schema"
    "/api/database"
    "/api/database/{}/discard_values"
    "/api/database/{}/dismiss_spinner"
    "/api/database/{}/rescan_values"
    "/api/database/{}/sync_schema"
    "/api/database/sample_database"
    "/api/database/validate"
    "/api/document"
    "/api/document/{}/card/{}/query/{}"
    "/api/document/{}/copy"
    "/api/document/{}/public-link"
    "/api/dynamic-goal/values"
    "/api/ee/action-v2/execute"
    "/api/ee/action-v2/execute-bulk"
    "/api/ee/action-v2/execute-form"
    "/api/ee/ai-controls/mcp-permissions/advanced"
    "/api/ee/ai-controls/permissions/advanced"
    "/api/ee/apps/{}/groups"
    "/api/ee/apps/generate/actions"
    "/api/ee/apps/generate/queries"
    "/api/ee/audit-app/analytics-dev/export"
    "/api/ee/card-test"
    "/api/ee/card-test/{}/run"
    "/api/ee/cloud-add-ons/{}"
    "/api/ee/cloud-proxy/{}"
    "/api/ee/content-diagnostics/invalidate"
    "/api/ee/content-translation/upload-dictionary"
    "/api/ee/custom-viz-plugin"
    "/api/ee/custom-viz-plugin/{}/refresh"
    "/api/ee/custom-viz-plugin/dev"
    "/api/ee/data-studio/table/publish-tables"
    "/api/ee/data-studio/table/unpublish-tables"
    "/api/ee/database-replication/connection/{}"
    "/api/ee/database-replication/connection/{}/preview"
    "/api/ee/database-routing/destination-database"
    "/api/ee/gsheets/connection"
    "/api/ee/gsheets/connection/sync"
    "/api/ee/library"
    "/api/ee/lint"
    "/api/ee/mfa/admin/remove"
    "/api/ee/mfa/disable"
    "/api/ee/mfa/enroll"
    "/api/ee/mfa/enroll/confirm"
    "/api/ee/mfa/recovery-codes"
    "/api/ee/permission_debug/preview/session"
    "/api/ee/remote-sync/create-branch"
    "/api/ee/remote-sync/current-task/cancel"
    "/api/ee/remote-sync/export"
    "/api/ee/remote-sync/import"
    "/api/ee/remote-sync/stash"
    "/api/ee/remote-sync/test-connection"
    "/api/ee/remote-sync/worktree"
    "/api/ee/replacement/check-replace-source"
    "/api/ee/replacement/replace-model-with-transform"
    "/api/ee/replacement/replace-source"
    "/api/ee/replacement/runs/{}/cancel"
    "/api/ee/scim/api_key"
    "/api/ee/scim/v2/Groups"
    "/api/ee/scim/v2/Users"
    "/api/ee/security-center/advisories/{}/acknowledge"
    "/api/ee/security-center/advisories/acknowledge"
    "/api/ee/security-center/advisories/sync"
    "/api/ee/security-center/advisories/test-notification"
    "/api/ee/security-center/health-checks/recheck"
    "/api/ee/segment-test"
    "/api/ee/segment-test/{}/run"
    "/api/ee/serialization/export"
    "/api/ee/serialization/import"
    "/api/ee/session-management/revoke"
    "/api/ee/support-access-grant"
    "/api/ee/tenant"
    "/api/ee/test-suite"
    "/api/ee/test-suite/{}/run"
    "/api/ee/transform-test"
    "/api/ee/transform-test/{}/run"
    "/api/ee/transforms-python/test-run"
    "/api/ee/transforms/{}/inspect/{}/query"
    "/api/ee/workspace-instance/current"
    "/api/ee/workspace-manager"
    "/api/ee/workspace-manager/{}/schemas"
    "/api/eid-translation/translate"
    "/api/email/test"
    "/api/embed-mcp/drills"
    "/api/embed-mcp/feedback"
    "/api/embed-theme"
    "/api/embed-theme/{}/copy"
    "/api/embed-theme/seed-defaults"
    "/api/exploration"
    "/api/exploration/{}/explore-further"
    "/api/exploration/{}/summary/append"
    "/api/exploration/thread/{}/cancel"
    "/api/exploration/thread/{}/restart"
    "/api/field/{}/dimension"
    "/api/field/{}/discard_values"
    "/api/field/{}/rescan_values"
    "/api/field/{}/values"
    "/api/field/table-ids"
    "/api/frontend-errors"
    "/api/glossary"
    "/api/index/request"
    "/api/llm/extract-sources"
    "/api/llm/providers"
    "/api/logger/adjustment"
    "/api/measure"
    "/api/metabot/agent-streaming"
    "/api/metabot/conversations/{}/fork"
    "/api/metabot/conversations/{}/saved-entity"
    "/api/metabot/custom-expression/generate"
    "/api/metabot/document/generate-content"
    "/api/metabot/feedback"
    "/api/metabot/metabot/{}/prompt-suggestions/regenerate"
    "/api/metabot/slack/events"
    "/api/metabot/slack/interactive"
    "/api/metabot/source-feedback"
    "/api/metaplow-proxy/send"
    "/api/metric/{}/dimension/{}"
    "/api/metric/{}/dimension/add"
    "/api/metric/{}/dimension/remove"
    "/api/metric/{}/dimension/reorder"
    "/api/metric/{}/dimension/set-default"
    "/api/metric/breakout-values"
    "/api/metric/dataset"
    "/api/model-index"
    "/api/moderation-review"
    "/api/mt/gtap"
    "/api/mt/gtap/validate"
    "/api/native-query-snippet"
    "/api/notification"
    "/api/notification/{}/send"
    "/api/notification/{}/unsubscribe"
    "/api/notification/admin/bulk"
    "/api/notification/send"
    "/api/notification/unsubscribe"
    "/api/notification/unsubscribe/undo"
    "/api/notify/db/{}"
    "/api/notify/db/{}/new-table"
    "/api/notify/db/attached_datawarehouse"
    "/api/osi/ai-context/reconcile"
    "/api/permissions/group"
    "/api/permissions/membership"
    "/api/persist/card/{}/persist"
    "/api/persist/card/{}/refresh"
    "/api/persist/card/{}/unpersist"
    "/api/persist/database/{}/persist"
    "/api/persist/database/{}/unpersist"
    "/api/persist/disable"
    "/api/persist/enable"
    "/api/persist/set-refresh-schedule"
    "/api/premium-features/token/refresh"
    "/api/public/action/{}/execute"
    "/api/public/dashboard/{}/dashcard/{}/card/{}/{}"
    "/api/public/dashboard/{}/dashcard/{}/execute"
    "/api/public/dashboard/{}/dashcard/{}/execute/values"
    "/api/public/document/{}/card/{}/{}"
    "/api/pulse"
    "/api/pulse/test"
    "/api/pulse/unsubscribe"
    "/api/pulse/unsubscribe/undo"
    "/api/revision/revert"
    "/api/search/force-reindex"
    "/api/search/re-init"
    "/api/segment"
    "/api/session"
    "/api/session/forgot_password"
    "/api/session/google_auth"
    "/api/session/mfa/enroll"
    "/api/session/mfa/send-email-otp"
    "/api/session/mfa/verify"
    "/api/session/password-check"
    "/api/session/reset_password"
    "/api/setup"
    "/api/slack/bug-report"
    "/api/table/{}/append-csv"
    "/api/table/{}/discard_values"
    "/api/table/{}/replace-csv"
    "/api/table/{}/rescan_values"
    "/api/table/{}/sync_schema"
    "/api/timeline"
    "/api/timeline-event"
    "/api/transform"
    "/api/transform-dag-run/{}/cancel"
    "/api/transform-job"
    "/api/transform-job/{}/run"
    "/api/transform-job/{}/runs/{}/cancel"
    "/api/transform-tag"
    "/api/transform/{}/cancel"
    "/api/transform/{}/reset-checkpoint"
    "/api/transform/{}/run"
    "/api/transform/{}/run-dag"
    "/api/upload/csv"
    "/api/user"
    "/api/user/{}/password-reset-url"
    "/api/warehouse/metadata/apply"
    "/api/warehouse/metadata/changes"
    "/api/warehouse/metadata/request"})

(defn- normalize
  "A route with its parameter names removed, whether written `{name}` as OpenAPI does or `:name` as `clout` does, so
  renaming a parameter changes nothing."
  [route]
  (str/replace route #"\{[^}]*\}|:[^/]+" "{}"))

(defn- api-post-routes
  "Every POST route of the API, as the `paths` keys of its OpenAPI spec. The test-only `/api/testing` routes and the
  `/api/dev` routes exist only when their servers are on, and a preview refuses them as it refuses any unlisted POST."
  []
  (->> (:paths (open-api/root-open-api-object #'api-routes/routes))
       (into #{} (keep (fn [[route methods]]
                         (let [route (name route)]
                           (when (and (contains? methods :post)
                                      (not (str/starts-with? route "/api/testing/"))
                                      (not (str/starts-with? route "/api/dev/")))
                             (normalize route))))))))

;;; -------------------------------------------- the route coverage test -----------------------------------------------

(deftest every-post-route-is-decided-test
  (let [reading   (into #{} (map normalize) mw.preview/reading-post-routes)
        refused   (into #{} (map normalize) refused-post-routes)
        post-routes (api-post-routes)]
    (testing "a POST route that is on neither list isn't decided: list it as reading or as refused"
      (is (= #{} (set/difference post-routes reading refused))))
    (testing "no route is on both lists"
      (is (= #{} (set/intersection reading refused))))
    (when config/ee-available?
      (testing "a listed route that no longer exists comes off its list"
        (is (= #{} (set/difference (set/union reading refused) post-routes)))))))

;;; ------------------------------------------------- the middleware ---------------------------------------------------

(defn- handle
  "The outcome of `request` through the middleware: `:passed`, or the ex-data of the refusal."
  [request]
  (let [outcome (atom nil)]
    ((mw.preview/refuse-unless-reading (fn [_request _respond _raise] (reset! outcome :passed)))
     request identity #(reset! outcome (ex-data %)))
    @outcome))

(defn- preview-request
  [method uri]
  {:request-method method, :uri uri, :previewing-admin-id 2})

(def ^:private read-only-refusal
  {:status-code 403, :error-code "preview-read-only"})

(deftest ^:parallel every-refused-route-is-refused-test
  (testing "no route on the refused list slips through a wildcard of the reading list"
    (doseq [route refused-post-routes
            :let  [uri (str/replace route "{}" "1")]]
      (testing uri
        (is (= read-only-refusal
               (handle (preview-request :post uri))))))))

(deftest ^:parallel request-without-a-preview-passes-test
  (testing "guard: a write that isn't a preview's passes untouched"
    (is (= :passed (handle {:request-method :post, :uri "/api/card"})))))

(deftest ^:parallel preview-reads-pass-test
  (is (= :passed (handle (preview-request :get "/api/card/1")))))

(deftest ^:parallel preview-reads-outside-the-api-are-refused-test
  (doseq [[description method uri] [["a Slack Connect start"          :get     "/auth/sso/slack-connect"]
                                    ["a Slack Connect callback"       :get     "/auth/sso/slack-connect/callback"]
                                    ["a HEAD outside the API"         :head    "/auth/sso"]
                                    ["a path that only starts as /api" :get    "/apiary/card/1"]]]
    (testing description
      (is (= read-only-refusal (handle (preview-request method uri)))))))

(deftest ^:parallel preview-writes-are-refused-test
  (doseq [[description method uri] [["a POST that isn't listed"                   :post   "/api/card"]
                                    ["a writing method other than POST"           :put    "/api/card/1"]
                                    ["a writing method on a listed reading route" :delete "/api/dataset"]]]
    (testing description
      (is (= read-only-refusal (handle (preview-request method uri)))))))

(deftest ^:parallel preview-reading-posts-pass-test
  (doseq [[description uri] [["a literal route"                        "/api/dataset"]
                             ["a route with parameters"                "/api/card/1/query/csv"]
                             ["a literal route with a trailing slash"  "/api/dataset/"]]]
    (testing description
      (is (= :passed (handle (preview-request :post uri)))))))

(deftest ^:parallel preview-post-longer-than-a-reading-route-is-refused-test
  (is (= read-only-refusal (handle (preview-request :post "/api/card/1/query/csv/extra")))))

;;; ---------------------------------------------------- end to end ----------------------------------------------------

(defn- request-options
  [token]
  {:request-options {:headers {@#'mw.session/preview-token-header token}}})

(deftest preview-requests-through-the-handler-test
  (when config/ee-available?
    (session.tu/do-with-preview!
     (fn [{:keys [token]}]
       (let [options (request-options token)]
         (testing "a read passes: GET runs as the previewed person"
           (is (= "rasta@metabase.com"
                  (:email (client/client :get 200 "user/current" options)))))
         (testing "a reading POST passes and runs the query"
           (let [mp    (mt/metadata-provider)
                 query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                           (lib/limit 1))]
             (is (= 1 (:row_count (client/client :post 202 "dataset" options (dissoc query :lib/metadata)))))))
         (testing "a GET outside the API is a 403 and links no Slack account to the previewed person"
           (let [identities-before (t2/count :model/AuthIdentity)]
             (binding [client/*url-prefix* ""]
               (doseq [path ["auth/sso/slack-connect" "auth/sso/slack-connect/callback"]]
                 (is (= "preview-read-only"
                        (:error-code (client/client :get 403 path options))))))
             (is (= identities-before (t2/count :model/AuthIdentity)))))
         (testing "a write is a 403, and nothing is saved"
           (let [cards-before (t2/count :model/Card)]
             (is (= "preview-read-only"
                    (:error-code (client/client :post 403 "card" options {}))))
             (is (= cards-before (t2/count :model/Card))))))))))
