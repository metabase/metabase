(ns metabase.mcp.query-guards-test
  "Tests for the MBQL-path guards (GHY-4136). The rejection and shape-validation guards are the security
   boundary that keeps opaque base64 payloads (query handles, continuation tokens) from smuggling native SQL
   past the MBQL-only scopes. The detection they share is tested in [[metabase.metabot.toolkit.native-sql-test]].
   `check-token-query-permissions!`'s allow/deny cases need permission fixtures and are the
   DB-backed deftests toward the end of this namespace; its no-op branches (which document that
   only a stage-0 numeric source-table is checked) are covered by the pure tests."
  (:require
   [clojure.test :refer [are deftest is testing]]
   [metabase.mcp.query-guards :as query-guards]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(defn- thrown-status
  "Return the `:status-code` from the ex-data of the exception `thunk` throws. Returns `::no-throw`
   when `thunk` does not throw and `::no-status` when it throws an `ExceptionInfo` without a
   `:status-code` — two distinct sentinels so an assertion for \"does not throw\" can't be satisfied
   by a throw that merely lacks a status (which would be a 500 to the client, not the clean pass the
   test means to assert)."
  [thunk]
  (try (thunk) ::no-throw
       (catch clojure.lang.ExceptionInfo e (:status-code (ex-data e) ::no-status))))

(deftest reject-native-query!-test
  (testing "native queries throw a 400 with a steering message"
    (let [query {:stages [{:lib/type :mbql.stage/native :native "SELECT 1"}]}]
      (is (= 400 (thrown-status #(query-guards/reject-native-query! query))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"execute_sql"
                            (query-guards/reject-native-query! query)))))
  (testing "clean MBQL queries pass (return nil, do not throw)"
    (is (nil? (query-guards/reject-native-query! {:stages [{:lib/type :mbql.stage/mbql :source-table 1}]})))))

(deftest validate-serialized-query!-test
  (testing "well-formed serialized MBQL passes"
    (are [query-map] (nil? (query-guards/validate-serialized-query! query-map))
      {:stages [{:source-table 1}]}
      {:stages [{:source-table 1} {:filters []}]}
      {:stages [{:source-table 1 :limit 50}]}       ; positive int limit is fine
      {:stages [{:source-table 1 :limit 1}]}))
  (testing "Callers that support zero-sized results can allow a zero limit"
    (is (nil? (query-guards/validate-serialized-query! {:stages [{:source-table 1, :limit 0}]}
                                                       {:allow-zero-limit? true}))))
  (testing "a missing or malformed :stages is a 400, not a downstream 500"
    (are [query-map] (= 400 (thrown-status #(query-guards/validate-serialized-query! query-map)))
      {}                                 ; no :stages
      {:stages nil}
      {:stages []}                       ; empty
      {:stages {:source-table 1}}        ; not sequential
      {:stages [{:source-table 1} 42]})) ; a non-map stage
  (testing "a present-but-invalid last-stage :limit is a 400 (contains?, so explicit false/nil is caught)"
    (are [limit] (= 400 (thrown-status #(query-guards/validate-serialized-query! {:stages [{:limit limit}]})))
      false
      nil
      0
      -1
      "50"
      1.5)))

(deftest check-token-query-permissions!-no-op-test
  (testing "the guard is a no-op when there is no stage-0 numeric source-table"
    ;; Documents the partial coverage: a source-card, a nil source-table, or a non-int value is not
    ;; checked here — the QP is the authoritative backstop at execution; this guard is a stage-0
    ;; fast path for a cleaner 403, never the enforcement point.
    (are [query-map] (nil? (query-guards/check-token-query-permissions! query-map))
      {:stages [{:source-card 10}]}                 ; card source, no source-table
      {:stages [{}]}                                ; nothing to check
      {:stages [{:source-table "card__10"}]}        ; string (virtual) source, not an int
      {:stages []}
      {})))

(deftest check-token-query-permissions!-allow-deny-test
  (testing "passes (does not throw) when the current user can query the stage-0 source table"
    (mt/with-current-user (mt/user->id :rasta)
      (is (= ::no-throw (thrown-status #(query-guards/check-token-query-permissions!
                                         {:stages [{:source-table (mt/id :orders)}]}))))))
  (testing "throws 403 when the current user lacks data perms on the source table"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-current-user (mt/user->id :rasta)
        (is (= 403 (thrown-status #(query-guards/check-token-query-permissions!
                                    {:stages [{:source-table (mt/id :orders)}]}))))))))

(defn- ui-request
  "A request map shaped like one the MCP Apps iframe credential authenticated."
  [token-scopes]
  {:mcp-ui-credential {:uid 1 :sid "session" :token-scopes token-scopes}})

(def ^:private sql-allowed
  "A `check-execute-sql-allowed!` for a user whose groups allow `execute_sql`."
  (constantly nil))

(defn- sql-denied
  "A `check-execute-sql-allowed!` for a user whose groups deny `execute_sql`."
  []
  (throw (ex-info "execute_sql is not enabled for your groups" {:status-code 403})))

(def ^:private legacy-native {:database 1 :type "native" :native {:query "SELECT 1"}})
(def ^:private mbql-5-native {:lib/type "mbql/query" :database 1
                              :stages [{:lib/type "mbql.stage/native" :native "SELECT 1"}]})
(def ^:private mbql-query {:lib/type "mbql/query" :database 1
                           :stages [{:lib/type "mbql.stage/mbql" :source-table 1}]})

(deftest check-mcp-ui-native-query!-test
  (testing "GHY-4318: both query shapes /api/dataset accepts are refused when the minting session lacked
            agent:sql:run — a hand-rolled payload would most naturally use the legacy shape, while execute_sql
            mints MBQL 5"
    (are [query] (= 403 (thrown-status #(query-guards/check-mcp-ui-native-query!
                                         sql-allowed (ui-request #{"agent:content:read" "agent:query:run"})
                                         query)))
      legacy-native
      mbql-5-native))
  (testing "the refusal names the scope the client would need"
    (is (re-find #"agent:sql:run"
                 (try (query-guards/check-mcp-ui-native-query!
                       sql-allowed (ui-request #{"agent:query:run"}) legacy-native)
                      ""
                      (catch clojure.lang.ExceptionInfo e (ex-message e))))))
  (testing "a grant holding agent:sql:run passes"
    (is (= ::no-throw (thrown-status #(query-guards/check-mcp-ui-native-query!
                                       sql-allowed (ui-request #{"agent:sql:run"}) legacy-native)))))
  (testing "GHY-4942: only agent:sql:run counts. agent:sql:execute is not an MCP scope, and the unrestricted
            sentinel grants nothing in MCP"
    (are [scopes] (= 403 (thrown-status #(query-guards/check-mcp-ui-native-query!
                                          sql-allowed (ui-request scopes) legacy-native)))
      #{"agent:sql:execute"}
      #{:metabase.api.macros.scope/unrestricted}))
  (testing "non-native queries are never gated, whatever the grant"
    (is (= ::no-throw (thrown-status #(query-guards/check-mcp-ui-native-query!
                                       sql-allowed (ui-request #{}) mbql-query)))))
  (testing "requests not authenticated by a UI credential pass through untouched"
    (is (= ::no-throw (thrown-status #(query-guards/check-mcp-ui-native-query! sql-allowed {} legacy-native)))))
  (testing "a credential carrying no scopes claim fails closed — a rolling deploy can mint one"
    (is (= 403 (thrown-status #(query-guards/check-mcp-ui-native-query!
                                sql-allowed {:mcp-ui-credential {:uid 1 :sid "session"}} legacy-native)))))
  (testing "the kill switch outranks the grant"
    (mt/with-temporary-setting-values [mcp-execute-sql-enabled false]
      (is (= 403 (thrown-status #(query-guards/check-mcp-ui-native-query!
                                  sql-allowed (ui-request #{"agent:sql:run"}) legacy-native))))))
  (testing "a user whose groups deny execute_sql is refused native queries, whatever the grant"
    (are [query] (= "execute_sql is not enabled for your groups"
                    (try (query-guards/check-mcp-ui-native-query!
                          sql-denied (ui-request #{"agent:sql:run"}) query)
                         ""
                         (catch clojure.lang.ExceptionInfo e (ex-message e))))
      legacy-native
      mbql-5-native))
  (testing "the group policy is consulted only for a native query on a UI credential"
    (is (= ::no-throw (thrown-status #(query-guards/check-mcp-ui-native-query!
                                       sql-denied (ui-request #{"agent:query:run"}) mbql-query))))
    (is (= ::no-throw (thrown-status #(query-guards/check-mcp-ui-native-query! sql-denied {} legacy-native)))))
  (testing "M2: the scope check runs before the kill switch, so an unauthorized caller cannot tell the
            mcp-execute-sql-enabled state apart from the 403 it gets — the message names the missing scope,
            not the kill switch, whether the switch is on or off"
    (doseq [enabled? [true false]]
      (mt/with-temporary-setting-values [mcp-execute-sql-enabled enabled?]
        (let [msg (try (query-guards/check-mcp-ui-native-query!
                        sql-allowed (ui-request #{"agent:query:run"}) legacy-native)
                       ""
                       (catch clojure.lang.ExceptionInfo e (ex-message e)))]
          (is (re-find #"agent:sql:run" msg))
          (is (not (re-find #"mcp-execute-sql-enabled" msg))
              "the scope refusal must not reveal the kill-switch setting to an unauthorized caller"))))))

(deftest check-mcp-ui-native-query!-wildcard-test
  (testing "GHY-4942: a wildcard is not a registered scope, so it does not cover agent:sql:run"
    (are [scopes] (= 403 (thrown-status #(query-guards/check-mcp-ui-native-query!
                                          sql-allowed (ui-request scopes) legacy-native)))
      #{"*"}
      #{"agent:*"}
      #{"agent:sql:*"})))
