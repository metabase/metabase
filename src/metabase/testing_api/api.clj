(ns metabase.testing-api.api
  "Endpoints for testing."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.walk :as walk]
   [java-time.api :as t]
   [java-time.clock]
   [medley.core :as m]
   [metabase.analytics.core :as analytics]
   [metabase.api-keys.usage :as api-keys.usage]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.documents.models.document :as document]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.llm.provider :as llm.provider]
   [metabase.llm.settings :as llm.settings]
   [metabase.mcp.usage :as mcp.usage]
   [metabase.metabot.config :as metabot.config]
   [metabase.metabot.models.ai-usage-log :as ai-usage-log]
   [metabase.metabot.models.metabot-conversation :as metabot-conversation]
   [metabase.metabot.models.metabot-message :as metabot-message]
   [metabase.metabot.tools :as metabot.tools]
   [metabase.permissions.models.permissions-group :as permissions-group]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.queries.models.card :as card]
   [metabase.request.core :as request]
   [metabase.search.core :as search]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.task.search-index :as task.search-index]
   [metabase.security-center.schema :as security-center.schema]
   [metabase.session.api :as session.api]
   [metabase.settings.core :as setting]
   [metabase.testing-api.db :as testing-api.db]
   [metabase.transforms.models.transform :as transform]
   [metabase.transforms.models.transform-run :as transform-run]
   [metabase.users.models.user :as user]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.files :as u.files]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms])
  (:import
   (com.mchange.v2.c3p0 PoolBackedDataSource)
   (java.util.concurrent.locks ReentrantReadWriteLock)))

(set! *warn-on-reflection* true)

;; EVERYTHING BELOW IS FOR H2 ONLY.

(def ^:private llm-provider-fixture-schema
  ;; Keep the outer map closed; config keys are allowlisted below before persistence.
  [:map {:closed true}
   [:key ms/NonBlankString]
   [:type ms/NonBlankString]
   [:name ms/NonBlankString]
   [:config (ms/string-keyed-map [:maybe :string])]])

(defn- validate-llm-provider-fixture!
  [{:keys [type config]}]
  (let [provider-type (llm.provider/provider-type type)
        known-fields  (into (set (:stored-config-fields provider-type)) (map :key) (:fields provider-type))
        unknown-fields (remove known-fields (keys config))]
    (api/check-400 provider-type (str "Unknown provider type " (pr-str type) "."))
    (api/check-400 (empty? unknown-fields)
                   (str "Unknown " type " provider config fields: " (pr-str (vec unknown-fields)) "."))
    (llm.provider/validate-config! type config)))

(defn- assert-h2 [app-db]
  (assert (= (:db-type app-db) :h2)
          "Snapshot/restore only works for :h2 application databases."))

(defn- snapshot-path-for-name
  ^String [snapshot-name]
  (let [path (u.files/get-path "e2e" "snapshots"
                               (str (str/replace (name snapshot-name) #"\W" "_") ".sql"))]
    (str (.toAbsolutePath path))))

;;;; SAVE

(defn- save-snapshot! [snapshot-name]
  (assert-h2 (mdb/app-db))
  (let [path (snapshot-path-for-name snapshot-name)]
    (log/infof "Saving snapshot to %s" path)
    (jdbc/query {:datasource (mdb/app-db)} ["SCRIPT TO ?" path]))
  :ok)

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
(api.macros/defendpoint :post "/snapshot/:name"
  "Snapshot the database for testing purposes."
  [{snapshot-name :name} :- [:map {:closed true}
                             [:name ms/NonBlankString]]]
  (task.search-index/wait-for-init!)
  (search.ingestion/wait-for-idle!)
  (save-snapshot! snapshot-name)
  nil)

;;;; RESTORE

(mu/defn- reset-app-db-connection-pool! :- :nil
  "Immediately destroy all open connections in the app DB and Quartz connection pools."
  []
  (let [{:keys [data-source quartz-data-source]} (mdb/app-db)
        pools (cond-> []
                (instance? PoolBackedDataSource data-source)
                (conj data-source)

                (and (instance? PoolBackedDataSource quartz-data-source)
                     (not (identical? quartz-data-source data-source)))
                (conj quartz-data-source))]
    (doseq [^PoolBackedDataSource pool pools]
      (log/infof "Destroying connection pool %s" (.getDataSourceName pool))
      (.hardReset pool)))
  nil)

(defn- restore-app-db-from-snapshot!
  "Drop all objects in the application DB, then reload everything from the SQL dump at `snapshot-path`."
  [^String snapshot-path]
  (log/infof "Restoring snapshot from %s" snapshot-path)
  (api/check-404 (.exists (java.io.File. snapshot-path)))
  (with-open [conn (.getConnection (mdb/app-db))]
    ;; Keep H2's lock timeout well below Cypress's 60s request timeout so a lock conflict returns HTTP 500
    ;; and releases writeLock instead of wedging subsequent restores.
    (doseq [sql-args [["SET LOCK_TIMEOUT 15000"]
                      ["DROP ALL OBJECTS"]
                      ["RUNSCRIPT FROM ?" snapshot-path]]]
      (jdbc/execute! {:connection conn} sql-args))
    (mdb/recompile-h2-views! conn)))

(defn- restore-snapshot! [snapshot-name]
  (assert-h2 (mdb/app-db))
  (let [path                         (snapshot-path-for-name snapshot-name)
        ^ReentrantReadWriteLock lock (:lock (mdb/app-db))]
    ;; acquire the application DB WRITE LOCK which will prevent any other threads from getting any new connections until
    ;; we release it.
    (try
      (.. lock writeLock lock)
      (reset-app-db-connection-pool!)
      (restore-app-db-from-snapshot! path)
      (mdb/increment-app-db-unique-indentifier!)
      (finally
        (.. lock writeLock unlock)
        ;; don't know why this happens but when I try to test things locally with `bun run test-cypress-open-no-backend`
        ;; and a backend server started with `dev/start!` the snapshots are always missing columns added by DB
        ;; migrations. So let's just check and make sure it's fully up to date in this scenario. Not doing this outside
        ;; of dev because it seems to work fine for whatever reason normally and we don't want tests taking 5 million
        ;; years to run because we're wasting a bunch of time initializing Liquibase and checking for unrun migrations
        ;; for every test when we don't need to. -- Cam
        ;;
        ;; Important! This needs to happen AFTER we unlock the app DB, otherwise migrations will hang for the evil ones
        ;; that are initializing Quartz and opening new connections to do stuff on different threads.
        (when config/is-dev?
          (mdb/migrate! (mdb/app-db) :up)))))
  :ok)

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
(api.macros/defendpoint :post "/restore/:name"
  "Restore a database snapshot for testing purposes."
  [{snapshot-name :name} :- [:map {:closed true}
                             [:name ms/NonBlankString]]
   _query-params
   {premium-embedding-token :premium_embedding_token}
   :- [:maybe [:map {:closed true}
               [:premium_embedding_token {:optional true} [:maybe ms/NonBlankString]]]]]
  ;; reset the system clock, in case `/set-time` was called without cleanup
  (alter-var-root #'java-time.clock/*clock* (constantly nil))
  (search.ingestion/clear-queue!)
  (api/check (search.ingestion/await-pending-updates! 30000)
             [500 "Timed out waiting for search indexing before restoring a snapshot."])
  (restore-snapshot! snapshot-name)
  (search/sync-from-restored-db!)
  (premium-features/sync-restored-token! premium-embedding-token)
  nil)

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
(mr/def ::echo.body
  "The body of an echo request, returned as it arrived."
  [:map {:closed false, :description "echo request body"}])

(api.macros/defendpoint :post "/echo"
  "Simple echo handler. Fails when you POST with `?fail=true`."
  [_route-params
   {:keys [fail]} :- [:map {:closed true}
                      [:fail {:default false} ms/BooleanValue]]
   body :- ::echo.body]
  (if fail
    {:status 400
     :body {:error-code "oops"}}
    {:status 200
     :body body}))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
(api.macros/defendpoint :post "/set-time"
  "Make java-time see world at exact time."
  [_route-params
   _query-params
   {:keys [time add-ms]} :- [:map {:closed true}
                             [:time   {:optional true} [:maybe ms/TemporalString]]
                             [:add-ms {:optional true} [:maybe ms/Int]]]]
  (let [clock (when-let [time' (cond
                                 time   (u.date/parse time)
                                 add-ms (t/plus (t/zoned-date-time)
                                                (t/duration add-ms :millis)))]
                (t/mock-clock (t/instant time') (t/zone-id time')))]
    ;; if time' is `nil`, we'll get system clock back
    (alter-var-root #'java-time.clock/*clock* (constantly clock))
    {:result (if clock :set :reset)
     :time   (t/instant)}))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
(api.macros/defendpoint :get "/echo"
  "Simple echo handler. Fails when you GET with `?fail=true`."
  [_route-params
   {:keys [fail body]} :- [:map {:closed true}
                           [:fail {:default false} ms/BooleanValue]
                           [:body :string]]]
  (if fail
    {:status 400
     :body {:error-code "oops"}}
    {:status 200
     :body (json/decode+kw body)}))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
(api.macros/defendpoint :post "/mark-stale"
  "Backdate an entity's activity so the staleness checks treat it as stale. Cards and dashboards carry
  the timestamp directly, a document is stale once it has not been viewed since the cutoff, and a
  transform is stale once it was created before the cutoff with no later run. Intended only for E2E tests."
  [_route-params
   _query-params
   {:keys [id model date-str]} :- [:map {:closed true}
                                   [:id       ms/PositiveInt]
                                   [:model    :string]
                                   [:date-str {:optional true} [:maybe :string]]]]
  (let [date (if date-str
               (try (t/local-date "yyyy-MM-dd" date-str)
                    (catch Exception _
                      (throw (ex-info (str "invalid date: '"
                                           date-str
                                           "' expected format: 'yyyy-MM-dd'")
                                      {:status-code 400}))))
               (t/minus (t/local-date) (t/months 7)))]
    (case model
      "card"      (card/set-last-used-at! id date)
      "dashboard" (dashboard/set-last-viewed-at! id date)
      "document"  (document/set-last-viewed-at! id date)
      "transform" (do
                    (transform/update-transforms! [{:id id :created_at date}])
                    ;; collapsed to a zero-length run so backdating staleness can't also make the
                    ;; transform look slow
                    (transform-run/set-run-times! id date))
      (throw (ex-info (str "unknown model: '" model "'") {:status-code 400})))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
(api.macros/defendpoint :post "/stats"
  "Triggers a send of instance usage stats"
  []
  (analytics/phone-home-stats!)
  {:success true})

(defenterprise refresh-cache-configs!
  "Manually triggers the preemptive caching refresh job on EE. No-op on OSS."
  metabase-enterprise.cache.task.refresh-cache-configs
  [])

(defenterprise run-content-diagnostics-scan!
  "Runs a content diagnostics scan on EE and returns its topline. No-op on OSS."
  metabase-enterprise.content-diagnostics.scan
  [])

(api.macros/defendpoint :post "/content-diagnostics/scan"
  :- [:maybe [:map
              [:scan_id       :string]
              [:finding_count :int]
              [:duration_ms   :int]]]
  "Run a content diagnostics scan synchronously and return its topline. Findings only reach the UI
  through a scan, and the production trigger is a nightly job, so E2E tests need a way to run one on
  demand. Intended only for E2E tests."
  []
  (run-content-diagnostics-scan!))

(defenterprise reset-mfa-throttlers-for-testing!
  "Clears the accumulated MFA management throttle state (enroll/disable/regenerate) on EE.
  No-op on OSS."
  metabase-enterprise.mfa.management
  [])

(api.macros/defendpoint :post "/reset-throttlers" :- [:map [:success [:= true]]]
  "Reset all in-memory login/MFA throttle state. Throttlers count failed attempts for up to an
  hour and are not touched by a snapshot restore, so repeated E2E runs that deliberately submit
  wrong credentials or codes would otherwise trip \"Too many attempts\". Intended only for E2E
  tests."
  []
  (session.api/reset-throttlers-for-testing!)
  (reset-mfa-throttlers-for-testing!)
  {:success true})

(api.macros/defendpoint :put "/llm-providers" :- :nil
  "Replace the stored LLM provider connections without probing their credentials. E2E tests use fake credentials and
  mock provider responses, so they cannot seed their fixtures through the production provider API."
  [_route-params
   _query-params
   {:keys [value]} :- [:map {:closed true} [:value [:sequential llm-provider-fixture-schema]]]]
  (let [value (mapv #(update % :config update-keys keyword) value)]
    (run! validate-llm-provider-fixture! value)
    (llm.settings/set-llm-providers! value))
  nil)

(api.macros/defendpoint :put "/isolated-origin" :- :nil
  "Set `MB_ISOLATED_ORIGIN`, or unset it with a nil `value`. It is an environment-only setting, and the E2E backend is
  one process for every spec, so a spec turns the isolated origin on here. A snapshot restore unsets it."
  [_route-params
   _query-params
   {:keys [value]} :- [:map {:closed true} [:value [:maybe ms/NonBlankString]]]]
  (setting/set! :isolated-origin value :bypass-read-only? true)
  nil)

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
(api.macros/defendpoint :post "/refresh-caches"
  "Manually triggers the cache refresh task, if Enterprise code is available."
  []
  (refresh-cache-configs!))

(mr/def ::query-spec
  "A test query spec, of which only the database is read here."
  [:map {:closed false, :description "a test query spec"}
   [:database ::lib.schema.id/database]])

(api.macros/defendpoint :post "/query" :- ::lib.schema/query
  "Creates a query from a test query spec."
  [_route-params
   _query-params
   query-spec :- ::query-spec]
  (-> (lib-be/application-database-metadata-provider (:database query-spec))
      (lib/test-query query-spec)))

(def ^:private TestAdvisory
  "Schema for a single advisory in the testing seed endpoint."
  [:map {:closed true}
   [:advisory_id       ms/NonBlankString]
   [:title             ms/NonBlankString]
   [:severity          [:enum "critical" "high" "medium" "low"]]
   [:description       ms/NonBlankString]
   [:advisory_url      {:optional true} [:maybe ms/NonBlankString]]
   [:remediation       ms/NonBlankString]
   [:affected_versions [:sequential [:map {:closed true} [:min :string] [:fixed :string]]]]
   [:download_jar_urls {:optional true} [:maybe [:sequential [:map {:closed true} [:version :string] [:url :string]]]]]
   [:matching_query    {:optional true} [:maybe ::security-center.schema/matching-query]]
   [:match_status      [:enum "unknown" "active" "resolved" "not_affected" "error"]]
   [:published_at      [:maybe :string]]
   [:updated_at        [:maybe :string]]])

(defenterprise replace-security-advisories!
  "Delete every SecurityAdvisory and insert `advisories`, which only EE has."
  metabase-enterprise.security-center.models.security-advisory
  [_advisories]
  (throw (ex-info "Security advisories need the enterprise edition." {:status-code 400})))

(api.macros/defendpoint :post "/security-advisories"
  "Nuke all existing security advisories and insert the provided ones."
  [_route-params
   _query-params
   {:keys [advisories]} :- [:map {:closed true}
                            [:advisories [:sequential TestAdvisory]]]]
  (replace-security-advisories! (mapv #(m/update-existing % :matching_query walk/keywordize-keys) advisories)))

(api.macros/defendpoint :post "/native-query" :- ::lib.schema/query
  "Creates a native query from a test query spec."
  [_route-params
   _query-params
   native-query-spec :- ::query-spec]
  (-> (lib-be/application-database-metadata-provider (:database native-query-spec))
      (lib/test-native-query native-query-spec)))

;;;; Metabot AI usage seeding

(def ^:private e2e-usage-auditing-group-name "E2E Usage Auditing")

(def ^:private e2e-usage-auditing-conversation-ids
  ["00000000-0000-0000-0000-000000000101"
   "00000000-0000-0000-0000-000000000102"
   "00000000-0000-0000-0000-000000000103"
   "00000000-0000-0000-0000-000000000104"
   "00000000-0000-0000-0000-000000000105"
   "00000000-0000-0000-0000-000000000106"
   "00000000-0000-0000-0000-000000000107"
   "00000000-0000-0000-0000-000000000108"
   "00000000-0000-0000-0000-000000000109"
   "00000000-0000-0000-0000-000000000110"
   "00000000-0000-0000-0000-000000000111"])

(defn- e2e-usage-auditing-group-id!
  []
  (or (testing-api.db/permissions-group-id e2e-usage-auditing-group-name)
      (:id (first (permissions-group/create-permissions-groups! [{:name e2e-usage-auditing-group-name}])))))

(defn- ensure-seeded-usage-auditing-group-membership!
  [user-id]
  (let [group-id (e2e-usage-auditing-group-id!)]
    (when-not (testing-api.db/group-membership-exists? user-id group-id)
      (perms-group-membership/add-users-to-groups! [{:user user-id :group group-id}]))))

(defn- delete-seeded-usage-auditing-data!
  []
  (ai-usage-log/delete-ai-usage-logs! (ai-usage-log/ids-for-conversations e2e-usage-auditing-conversation-ids))
  (metabot-conversation/delete-metabot-conversations! e2e-usage-auditing-conversation-ids))

(defn- insert-seeded-usage-auditing-conversation!
  [{:keys [id user-id created-at source profile-id prompt-tokens completion-tokens total-tokens roles ip-address tenant-id]}]
  (metabot-conversation/seed-metabot-conversation!
   {:id         id
    :user_id    user-id
    :title      "E2E usage auditing conversation"
    :created_at created-at
    :ip_address ip-address})
  (doseq [role roles]
    (metabot-message/seed-metabot-message!
     {:conversation_id id
      :user_id         user-id
      :role            role
      :profile_id      profile-id
      :data            []
      :data_version    2
      :total_tokens    0
      :created_at      created-at}))
  (ai-usage-log/seed-ai-usage-log!
   (cond-> {:source            source
            :model             "anthropic/claude-sonnet-4-6"
            :conversation_id   id
            :user_id           user-id
            :prompt_tokens     prompt-tokens
            :completion_tokens completion-tokens
            :total_tokens      total-tokens
            :created_at        created-at}
     tenant-id (assoc :tenant_id tenant-id))))

(defn- seed-usage-auditing-data!
  ([user-id second-user-id]
   (seed-usage-auditing-data! user-id second-user-id nil nil))
  ([user-id second-user-id tenant-id second-tenant-id]
   ;; Anchor "today" at noon in the instance's own timezone (the JVM default
   ;; zone), not UTC. The charts resolve relative date filters (past7days~,
   ;; Yesterday, the per-day buckets) through the query processor, which falls
   ;; back to the system timezone when no report/database timezone is set, so the
   ;; app's notion of "today" follows the JVM zone. Anchoring the seed in UTC
   ;; desyncs the two whenever that zone is behind UTC: e2e CI runs the instance
   ;; (and browser) in US/Pacific, so a UTC-noon "today" lands on the app's
   ;; *next* calendar day for ~7-8 hours after UTC midnight. That dropped the
   ;; seeded "today" rows out of the window and made the "Conversations by day"
   ;; drill report the wrong date. Noon in the JVM zone keeps every "today" event
   ;; firmly inside the app's current day regardless of run time. Truncating to
   ;; days and adding 12h (rather than a wall-clock instant) also keeps the
   ;; neighbouring days clear of their own midnight boundaries.
   (let [today          (-> (t/zoned-date-time)
                            (t/truncate-to :days)
                            (t/plus (t/hours 12)))
         yesterday      (t/minus today (t/days 1))
         two-days       (t/minus today (t/days 2))
         previous-week  (t/minus today (t/days 8))
         previous-month (t/minus today (t/days 45))
         out-of-bounds  (t/minus today (t/days 395))]
     (ensure-seeded-usage-auditing-group-membership! user-id)
     (ensure-seeded-usage-auditing-group-membership! second-user-id)
     (user/update-users! (cond-> []
                           tenant-id        (conj {:id user-id :tenant_id tenant-id})
                           second-tenant-id (conj {:id second-user-id :tenant_id second-tenant-id})))
     (delete-seeded-usage-auditing-data!)
     (doseq [conversation [{:id                (nth e2e-usage-auditing-conversation-ids 0)
                            :user-id           user-id
                            :created-at        (t/minus today (t/hours 2))
                            :source            "metabot_agent"
                            :profile-id        "nlq"
                            :prompt-tokens     100
                            :completion-tokens 50
                            :total-tokens      150
                            :roles             ["user" "assistant"]
                            :ip-address        "10.0.0.1"}
                           {:id                (nth e2e-usage-auditing-conversation-ids 1)
                            :user-id           user-id
                            :created-at        (t/minus two-days (t/hours 1))
                            :source            "slackbot"
                            :profile-id        "internal"
                            :prompt-tokens     200
                            :completion-tokens 100
                            :total-tokens      300
                            :roles             ["user" "user" "assistant"]
                            :ip-address        "10.0.0.2"}
                           {:id                (nth e2e-usage-auditing-conversation-ids 2)
                            :user-id           second-user-id
                            :created-at        yesterday
                            :source            "sql-gen"
                            :profile-id        "sql"
                            :prompt-tokens     300
                            :completion-tokens 150
                            :total-tokens      450
                            :roles             ["user" "assistant"]
                            :ip-address        "10.0.0.3"}
                           {:id                (nth e2e-usage-auditing-conversation-ids 3)
                            :user-id           second-user-id
                            :created-at        (t/minus yesterday (t/hours 2))
                            :source            "document_generate_content"
                            :profile-id        "document-generate-content"
                            :prompt-tokens     400
                            :completion-tokens 200
                            :total-tokens      600
                            :roles             ["user" "assistant" "assistant"]
                            :ip-address        "10.0.0.4"}
                           {:id                (nth e2e-usage-auditing-conversation-ids 4)
                            :user-id           user-id
                            :created-at        two-days
                            :source            "metabot_agent"
                            :profile-id        "nlq"
                            :prompt-tokens     500
                            :completion-tokens 250
                            :total-tokens      750
                            :roles             ["user" "assistant"]
                            :ip-address        "10.0.0.1"}
                           {:id                (nth e2e-usage-auditing-conversation-ids 5)
                            :user-id           second-user-id
                            :created-at        (t/minus two-days (t/hours 3))
                            :source            "sql-gen"
                            :profile-id        "embedding_next"
                            :prompt-tokens     600
                            :completion-tokens 300
                            :total-tokens      900
                            :roles             ["user" "assistant"]
                            :ip-address        "10.0.0.5"}
                           {:id                (nth e2e-usage-auditing-conversation-ids 6)
                            :user-id           user-id
                            :created-at        (t/minus today (t/minutes 30))
                            :source            "slackbot"
                            :profile-id        "slackbot"
                            :prompt-tokens     700
                            :completion-tokens 350
                            :total-tokens      1050
                            :roles             ["user" "assistant"]
                            :ip-address        "10.0.0.6"}
                           {:id                (nth e2e-usage-auditing-conversation-ids 7)
                            :user-id           user-id
                            :created-at        (t/minus today (t/minutes 15))
                            :source            "metabot_agent"
                            :profile-id        "transforms_codegen"
                            :prompt-tokens     800
                            :completion-tokens 400
                            :total-tokens      1200
                            :roles             ["user" "assistant"]
                            :ip-address        "10.0.0.7"}
                           {:id                (nth e2e-usage-auditing-conversation-ids 8)
                            :user-id           second-user-id
                            :created-at        previous-month
                            :source            "sql-gen"
                            :profile-id        "sql"
                            :prompt-tokens     900
                            :completion-tokens 450
                            :total-tokens      1350
                            :roles             ["user" "assistant"]
                            :ip-address        "10.0.0.8"}
                           {:id                (nth e2e-usage-auditing-conversation-ids 9)
                            :user-id           user-id
                            :created-at        out-of-bounds
                            :source            "metabot_agent"
                            :profile-id        "internal"
                            :prompt-tokens     1000
                            :completion-tokens 500
                            :total-tokens      1500
                            :roles             ["user" "assistant"]
                            :ip-address        "10.0.0.99"}
                           {:id                (nth e2e-usage-auditing-conversation-ids 10)
                            :user-id           user-id
                            :created-at        previous-week
                            :source            "metabot_agent"
                            :profile-id        "nlq"
                            :prompt-tokens     110
                            :completion-tokens 55
                            :total-tokens      165
                            :roles             ["user" "assistant"]
                            :ip-address        "10.0.0.1"}]]
       (insert-seeded-usage-auditing-conversation!
        (cond-> conversation
          (= (:user-id conversation) user-id) (assoc :tenant-id tenant-id)
          (= (:user-id conversation) second-user-id) (assoc :tenant-id second-tenant-id))))
     {:inserted (count e2e-usage-auditing-conversation-ids)
      :date     (str (t/local-date today))})))

(api.macros/defendpoint :post "/metabot/seed-usage-auditing"
  :- [:map
      [:inserted :int]
      [:date ms/NonBlankString]]
  "Seed deterministic Metabot conversation, message, and token usage rows for the usage auditing E2E charts."
  [_route-params
   _query-params
   {:keys [user_id second_user_id tenant_id second_tenant_id]} :- [:map {:closed true}
                                                                   [:user_id ms/PositiveInt]
                                                                   [:second_user_id ms/PositiveInt]
                                                                   [:tenant_id {:optional true} [:maybe ms/PositiveInt]]
                                                                   [:second_tenant_id {:optional true} [:maybe ms/PositiveInt]]]]
  (seed-usage-auditing-data! user_id second_user_id tenant_id second_tenant_id))

(mr/def ::retriever-arguments
  "The arguments of a retrieval tool, passed through as they arrived: the selected tool's own schema validates them."
  [:map {:closed false, :description "retrieval tool arguments"}])

(api.macros/defendpoint :get "/metabot/search-config"
  :- [:map {:closed true}
      [:vector_selection [:enum :cutoff :floor]]
      [:vector_k [:maybe ms/PositiveInt]]]
  "Return the effective vector-selection rule for Metabot and MCP general search, for eval capture provenance.
  Admins only, because the testing routes are not behind the authentication middleware."
  [_route-params _query-params _body _request]
  (api/check-superuser)
  (let [rule (if (setting/registered? :metabot-search-vector-selection)
               (setting/get :metabot-search-vector-selection)
               :cutoff)]
    {:vector_selection rule
     :vector_k         (when (= rule :floor)
                         (setting/get :metabot-search-vector-k))}))

(def ^:private search-debug-schema
  [:map {:closed true}
   [:engines [:sequential :string]]
   [:vector_selection [:enum :floor :cutoff]]
   [:vector_k [:maybe ms/PositiveInt]]
   [:candidates ms/IntGreaterThanOrEqualToZero]
   [:close_candidates ms/IntGreaterThanOrEqualToZero]
   [:page_candidates ms/IntGreaterThanOrEqualToZero]
   [:visible ms/IntGreaterThanOrEqualToZero]
   [:beyond_page ms/IntGreaterThanOrEqualToZero]])

(defn- replay-retriever
  [retriever arguments metabot-id debug?]
  (let [metabot (metabot.config/resolve-metabot metabot-id)
        {:keys [output error failed-queries debug]} (metabot.tools/run-retriever retriever arguments metabot :debug? debug?)]
    (when error
      (throw (ex-info output {:status-code   (if (metabot.tools/retriever-caller-error? error) 400 502)
                              :error-code    (u/qualified-name (:code error))
                              :error-class   (:class error)
                              :response/keys #{:error-class}})))
    (let [response (cond-> {:output output}
                     debug (assoc :debug debug))]
      (when failed-queries
        (throw (ex-info "The search failed for some of its queries."
                        (assoc response
                               :status-code 502
                               :error-code "search-incomplete"
                               :failed-queries failed-queries
                               :response/keys (conj (set (keys response)) :failed-queries)))))
      response)))

(api.macros/defendpoint :post "/metabot/retrieve"
  :- [:map {:closed true} [:output :string] [:debug {:optional true} search-debug-schema]]
  "Replay a read-only retrieval tool as an admin, optionally under the permissions of `for_user_id` and using
  `metabot_id`. The retriever selects the tool and its profile. For general, nlq and sql, `debug` includes the
  engines invoked (including fallbacks), vector settings, and candidate counts before and after page validation.
  Candidates beyond the page have not been validated. Tool argument errors return 400. Tool failures return 502.
  A partial failure includes the surviving output and, when requested, its diagnostics."
  [_route-params
   _query-params
   {:keys [retriever arguments debug for_user_id metabot_id]}
   :- [:map {:closed true}
       [:retriever (into [:enum] metabot.tools/retriever-names)]
       [:arguments ::retriever-arguments]
       [:debug {:optional true} :boolean]
       [:for_user_id {:optional true} ms/PositiveInt]
       [:metabot_id {:optional true} [:or ms/PositiveInt ms/NonBlankString]]]]
  (api/check-superuser)
  (api/check-400 (not (and debug (= retriever "library"))) "Search debug is available for general, nlq and sql.")
  (if (and for_user_id (not= for_user_id api/*current-user-id*))
    (request/with-current-user for_user_id
      (api/check-404 (:is_active @api/*current-user*))
      (replay-retriever retriever arguments metabot_id debug))
    (replay-retriever retriever arguments metabot_id debug)))

(api.macros/defendpoint :post "/mcp/seed-tool-call"
  :- [:map
      [:session_id ms/NonBlankString]
      [:tool_name ms/NonBlankString]]
  "Seed one `mcp_session_log` + one `mcp_tool_call_log` row so the MCP analytics E2E page has a
  visible tool-call row. Routes through the production `metabase.mcp.usage` recording helpers
  (rather than hand-rolled inserts) so the seeded rows can't drift from real MCP writes.
  Intended only for E2E tests."
  [_route-params
   _query-params
   {:keys [user_id tool_name client_name client_version status error_code error_message duration_ms]}
   :- [:map {:closed true}
       [:user_id        ms/PositiveInt]
       [:tool_name       {:optional true} [:maybe ms/NonBlankString]]
       [:client_name     {:optional true} [:maybe ms/NonBlankString]]
       [:client_version  {:optional true} [:maybe ms/NonBlankString]]
       [:status          {:optional true} [:maybe ms/NonBlankString]]
       [:error_code      {:optional true} [:maybe :int]]
       [:error_message   {:optional true} [:maybe ms/NonBlankString]]
       [:duration_ms     {:optional true} [:maybe ms/IntGreaterThanOrEqualToZero]]]]
  (let [session-id (str "e2e-mcp-" (random-uuid))
        tool-name  (or tool_name "execute_query")]
    (mcp.usage/record-mcp-session!
     {:session-id  session-id
      :user-id     user_id
      :client-info {:name    (or client_name "claude")
                    :version (or client_version "1.0.0")}})
    (mcp.usage/record-mcp-tool-call!
     {:tool-name     tool-name
      :user-id       user_id
      :session-id    session-id
      :status        (or status "success")
      :duration-ms   (or duration_ms 42)
      :error-code    error_code
      :error-message error_message})
    {:session_id session-id :tool_name tool-name}))

(api.macros/defendpoint :post "/api-keys/seed-usage"
  :- [:map [:inserted :int]]
  "Record one completed API-key-authenticated request so the API-key usage E2E page has a visible
  row, then force an immediate flush of the usage-log and last_used_at batches (both normally
  flushed on a scheduled interval) so the row is queryable without waiting. Routes through the
  production `metabase.api-keys.usage/record-api-key-usage!` path (rather than a hand-rolled insert)
  so the seeded row can't drift from real writes. Intended only for E2E tests."
  [_route-params
   _query-params
   {:keys [api_key_id user_id created_by_id route_template status duration_ms]}
   :- [:map {:closed true}
       [:api_key_id     ms/PositiveInt]
       [:user_id        ms/PositiveInt]
       [:created_by_id  ms/PositiveInt]
       [:route_template {:optional true} [:maybe ms/NonBlankString]]
       [:status         {:optional true} [:maybe :int]]
       [:duration_ms    {:optional true} [:maybe ms/IntGreaterThanOrEqualToZero]]]]
  (api-keys.usage/record-api-key-usage!
   {:api-key-id          api_key_id
    :metabase-user-id    user_id
    :api-key-creator-id  created_by_id
    :request-method      :get
    :headers             {"user-agent" "curl/8.0.1"}}
   {:status (or status 200)}
   {:route-template (or route_template "/api/testing/api-keys/seed-usage")
    :duration-ms    (or duration_ms 42)})
  (api-keys.usage/flush-pending-writes!)
  {:inserted 1})
