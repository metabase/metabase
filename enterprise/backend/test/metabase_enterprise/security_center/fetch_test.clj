(ns metabase-enterprise.security-center.fetch-test
  (:require
   [clj-http.client :as http]
   [clojure.test :refer :all]
   [metabase-enterprise.security-center.fetch :as fetch]
   [metabase-enterprise.security-center.matching :as matching]
   [metabase.config.core :as config]
   [metabase.premium-features.core :as premium-features]
   [metabase.settings.core :refer [defsetting]]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users))

(defn- make-advisory
  "Build a minimal advisory map matching `parse-advisory` output. `overrides` are merged in."
  [advisory-id & {:as overrides}]
  (merge {:advisory_id       advisory-id
          :severity          "high"
          :title             (str "Advisory " advisory-id)
          :description       "Test advisory"
          :remediation       "Upgrade"
          :affected_versions [{:min "0.1.0" :fixed "1.999.0"}]
          :matching_query    nil
          :published_at      #t "2026-03-24T00:00:00Z"
          :updated_at        #t "2026-03-24T00:00:00Z"}
         overrides))

(deftest sync-advisories-inserts-new-test
  (mt/with-model-cleanup [:model/SecurityAdvisory]
    (mt/with-dynamic-fn-redefs [fetch/fetch-advisories-from-store (constantly [(make-advisory "SC-FETCH-001")])]
      (fetch/sync-advisories!)
      (let [row (t2/select-one :model/SecurityAdvisory :advisory_id "SC-FETCH-001")]
        (is (some? row))
        (is (=? {:advisory_id  "SC-FETCH-001"
                 :match_status :unknown
                 :fetched_at   some?}
                row))))))

(deftest sync-advisories-updates-existing-test
  (mt/with-temp [:model/SecurityAdvisory _existing
                 (make-advisory "SC-FETCH-002" :severity "low" :title "Old title" :match_status "active"
                                :published_at #t "2026-03-24T00:00:00Z" :updated_at #t "2026-03-24T00:00:00Z")]
    (mt/with-dynamic-fn-redefs [fetch/fetch-advisories-from-store
                                (constantly [(make-advisory "SC-FETCH-002" :title "New title" :severity "critical")])]
      (fetch/sync-advisories!)
      (is (=? {:title        "New title"
               :severity     :critical
               :match_status :active}
              (t2/select-one :model/SecurityAdvisory :advisory_id "SC-FETCH-002"))))))

(deftest sync-advisories-preserves-acknowledgement-test
  (mt/with-temp [:model/User {user-id :id} {:is_superuser true}
                 :model/SecurityAdvisory _existing
                 (make-advisory "SC-FETCH-003"
                                :match_status    "active"
                                :published_at    #t "2026-03-24T00:00:00Z"
                                :updated_at      #t "2026-03-24T00:00:00Z"
                                :acknowledged_by user-id
                                :acknowledged_at #t "2026-03-25T00:00:00Z")]
    (mt/with-dynamic-fn-redefs [fetch/fetch-advisories-from-store
                                (constantly [(make-advisory "SC-FETCH-003" :title "Updated title")])]
      (fetch/sync-advisories!)
      (is (=? {:title           "Updated title"
               :acknowledged_by some?
               :acknowledged_at some?}
              (t2/select-one :model/SecurityAdvisory :advisory_id "SC-FETCH-003"))))))

(defn- make-json-advisory
  "Build a JSON-shaped advisory map (as it arrives from the store API, before parsing).
   Uses string severity and `id` instead of `advisory_id`."
  [advisory-id & {:as overrides}]
  (merge {"id"                advisory-id
          "severity"          "high"
          "title"             (str "Advisory " advisory-id)
          "description"       "Test advisory"
          "remediation"       "Upgrade"
          "affected_versions" [{"min" "0.1.0" "fixed" "1.999.0"}]
          "matching_query"    nil
          "published_at"      "2026-03-24T00:00:00Z"
          "updated_at"        "2026-03-24T00:00:00Z"
          "advisory_url"      nil}
         overrides))

(defn- fake-store-response
  "Build a ring-style HTTP response whose body is JSON containing the given advisories."
  [advisories]
  {:status 200
   :body   (json/encode {"advisories" advisories})})

(deftest fetch-advisories-from-json-test
  (testing "full pipeline: JSON response → schema validation → EDN parsing → upsert"
    (let [query-edn "{:select [1] :from [:core_user] :where [:= :email \"x\"] :limit 1}"
          advisory  (make-json-advisory "SC-2026-001"
                                        "matching_query" {"default" query-edn})]
      (mt/with-model-cleanup [:model/SecurityAdvisory]
        (with-redefs [http/get                                      (constantly (fake-store-response [advisory]))
                      premium-features/premium-embedding-token      (constantly "fake-token")
                      premium-features/site-uuid-for-premium-features-token-checks (constantly "fake-uuid")]
          (fetch/sync-advisories!)
          (let [row (t2/select-one :model/SecurityAdvisory :advisory_id "SC-2026-001")]
            (is (some? row))
            (is (= {:default {:select [1] :from [:core_user] :where [:= :email "x"] :limit 1}}
                   (:matching_query row)))
            (is (=? {:advisory_id "SC-2026-001"
                     :severity    :high
                     :title       "Advisory SC-2026-001"}
                    row))))))))

(deftest fetch-advisory-with-download-jar-urls-test
  (testing "download_jar_urls side field passes validation and is stored"
    (let [advisory (make-json-advisory "SC-DL-001"
                                       "affected_versions" [{"min" "0.58.0" "fixed" "0.58.11"}
                                                            {"min" "0.59.0" "fixed" "0.59.6"}]
                                       "download_jar_urls" [{"version" "0.58.11"
                                                             "url" "https://downloads.example.com/metabase.jar"}])]
      (mt/with-model-cleanup [:model/SecurityAdvisory]
        (with-redefs [http/get                                                    (constantly (fake-store-response [advisory]))
                      premium-features/premium-embedding-token                    (constantly "fake-token")
                      premium-features/site-uuid-for-premium-features-token-checks (constantly "fake-uuid")]
          (fetch/sync-advisories!)
          (let [row (t2/select-one :model/SecurityAdvisory :advisory_id "SC-DL-001")]
            (is (some? row))
            (is (= [{:min "0.58.0" :fixed "0.58.11"} {:min "0.59.0" :fixed "0.59.6"}]
                   (:affected_versions row)))
            (is (= [{:version "0.58.11" :url "https://downloads.example.com/metabase.jar"}]
                   (:download_jar_urls row)))))))))

(deftest fetch-advisory-with-unknown-entry-fields-test
  (testing "fields the store adds to version ranges and download JARs don't stop advisory sync"
    (let [advisory (make-json-advisory "SC-DL-002"
                                       "affected_versions" [{"min" "0.58.0" "fixed" "0.58.11" "cve" "CVE-2026-0001"}]
                                       "download_jar_urls" [{"version" "0.58.11"
                                                             "url"     "https://downloads.example.com/metabase.jar"
                                                             "sha256"  "abc123"}])]
      (mt/with-model-cleanup [:model/SecurityAdvisory]
        (with-redefs [http/get                                                    (constantly (fake-store-response [advisory]))
                      premium-features/premium-embedding-token                    (constantly "fake-token")
                      premium-features/site-uuid-for-premium-features-token-checks (constantly "fake-uuid")]
          (fetch/sync-advisories!)
          (is (=? {:affected_versions [{:min "0.58.0" :fixed "0.58.11"}]
                   :download_jar_urls [{:version "0.58.11" :url "https://downloads.example.com/metabase.jar"}]}
                  (t2/select-one :model/SecurityAdvisory :advisory_id "SC-DL-002"))))))))

(deftest sync-advisories-stores-updated-at-test
  (mt/with-model-cleanup [:model/SecurityAdvisory]
    (mt/with-dynamic-fn-redefs [fetch/fetch-advisories-from-store
                                (constantly [(make-advisory "SC-UPD-001" :updated_at #t "2026-04-01T12:00:00Z")])]
      (fetch/sync-advisories!)
      (let [row (t2/select-one :model/SecurityAdvisory :advisory_id "SC-UPD-001")]
        (is (some? (:updated_at row)))
        (is (not= (:published_at row) (:updated_at row)))))))

(deftest sync-advisories-updates-updated-at-on-resync-test
  (testing "updated_at is refreshed when an existing advisory is re-synced"
    (mt/with-temp [:model/SecurityAdvisory _
                   (make-advisory "SC-UPD-003" :match_status "unknown" :published_at #t "2026-03-24T00:00:00Z" :updated_at #t "2026-03-24T00:00:00Z")]
      (mt/with-dynamic-fn-redefs [fetch/fetch-advisories-from-store
                                  (constantly [(make-advisory "SC-UPD-003" :updated_at #t "2026-04-02T08:00:00Z")])]
        (fetch/sync-advisories!)
        (is (=? {:updated_at some?}
                (t2/select-one :model/SecurityAdvisory :advisory_id "SC-UPD-003")))
        (is (not= #t "2026-03-24T00:00:00Z"
                  (:updated_at (t2/select-one :model/SecurityAdvisory :advisory_id "SC-UPD-003"))))))))

(deftest fetch-rejects-non-select-matching-query-test
  (testing "matching_query with mutation keys is rejected during sync"
    (doseq [[label query-edn] [["insert"       "{:insert-into :core_user :values [{:email \"x\"}]}"]
                               ["delete"       "{:delete-from :core_user :where [:= :id 1]}"]
                               ["update"       "{:update :core_user :set {:email \"x\"} :where [:= :id 1]}"]
                               ["truncate"     "{:truncate :core_user}"]
                               ["drop-table"   "{:drop-table :core_user}"]
                               ["no-select"    "{:from [:core_user]}"]
                               ["raw"          "{:select [[[:raw \"1; DROP TABLE core_user\"]]]}"]
                               ["nested-raw"   "{:select [1] :from [:core_user] :where [:= :id [:raw \"1\"]]}"]
                               ["not-a-map"    "[:select 1]"]]]
      (testing label
        (let [advisory (make-json-advisory (str "SC-BAD-" label)
                                           "matching_query" {"default" query-edn})]
          (mt/with-model-cleanup [:model/SecurityAdvisory]
            (with-redefs [http/get                                                    (constantly (fake-store-response [advisory]))
                          premium-features/premium-embedding-token                    (constantly "fake-token")
                          premium-features/site-uuid-for-premium-features-token-checks (constantly "fake-uuid")]
              (is (thrown-with-msg? Exception #"[Mm]atching query"
                                    (fetch/sync-advisories!)))
              (testing "advisory was NOT inserted"
                (is (nil? (t2/select-one :model/SecurityAdvisory :advisory_id (str "SC-BAD-" label))))))))))))

(deftest fetch-allows-valid-select-queries-test
  (doseq [[label query-edn] [["subquery"  "{:select [1] :from [{:select [:id] :from [:core_user]}] :limit 1}"]
                             ["cte"       "{:with [[:active_users {:select [:id] :from [:core_user]
                                             :where [:= :is_active true]}]] :select [1] :from [:active_users] :limit 1}"]]]
    (testing label
      (let [advisory (make-json-advisory (str "SC-OK-" label)
                                         "matching_query" {"default" query-edn})]
        (mt/with-model-cleanup [:model/SecurityAdvisory]
          (with-redefs [http/get                                                    (constantly (fake-store-response [advisory]))
                        premium-features/premium-embedding-token                    (constantly "fake-token")
                        premium-features/site-uuid-for-premium-features-token-checks (constantly "fake-uuid")]
            (fetch/sync-advisories!)
            (is (some? (t2/select-one :model/SecurityAdvisory :advisory_id (str "SC-OK-" label))))))))))

(defn- sync-json-advisories!
  "Run `fetch/sync-advisories!` against a store that serves `advisories`."
  [advisories]
  (with-redefs [http/get                                                    (constantly (fake-store-response advisories))
                premium-features/premium-embedding-token                    (constantly "fake-token")
                premium-features/site-uuid-for-premium-features-token-checks (constantly "fake-uuid")]
    (fetch/sync-advisories!)))

(defsetting sc-fetch-boolean-setting
  "A :boolean setting for the fetch tests."
  :visibility :internal
  :type :boolean
  :encryption :no)

(def ^:private legacy-query
  "Matches only a setting row of `sc-fetch-boolean-setting` holding true."
  {:default {:select [1] :from [:setting] :where [:and [:= :key "sc-fetch-boolean-setting"] [:= :value "true"]]}})

(def ^:private query-v2
  "Matches when `sc-fetch-boolean-setting` is true, as the instance sees it."
  {:default {:select [1] :where [:= [:effective_setting "sc-fetch-boolean-setting"] "true"]}})

(def ^:private v1-query
  {:default {:select [1] :from [:core_user] :where [:= :sso_source "v1"]}})

(defn- versioned-entry
  "A `matching_queries` entry as the store serves it: `query` with its values as EDN strings."
  [engine-version query]
  {"engine_version" engine-version
   "query"          (update-vals query pr-str)})

(defn- versioned-entry-stored-raw
  "How an entry the instance's engine does not run is stored: its query values left as EDN strings."
  [engine-version query]
  {:engine_version engine-version
   :query          (update-vals query pr-str)})

(def ^:private v3-entry
  "An entry for a future engine whose query has a shape this instance's schema refuses."
  {"engine_version" 3
   "query"          {"sql" ["SELECT 1"] "params" {"nested" true}}})

(defn- stored-queries!
  "Sync an advisory with `matching_query` set to `legacy-query` and `matching_queries` to `entries` (left out when
  `::absent`), and return its stored `matching_query` and `matching_queries`."
  [advisory-id entries]
  (sync-json-advisories! [(cond-> (make-json-advisory advisory-id "matching_query" (update-vals legacy-query pr-str))
                            (not= entries ::absent) (assoc "matching_queries" entries))])
  (t2/select-one [:model/SecurityAdvisory :matching_query :matching_queries] :advisory_id advisory-id))

(deftest fetch-versioned-matching-queries-test
  (mt/with-model-cleanup [:model/SecurityAdvisory]
    (testing "every entry is stored, parsed, and matching_query keeps the legacy query"
      (is (= {:matching_query   legacy-query
              :matching_queries [{:engine_version 1 :query v1-query} {:engine_version 2 :query query-v2}]}
             (into {} (stored-queries! "SC-VQ-001" [(versioned-entry 1 v1-query) (versioned-entry 2 query-v2)])))))
    (testing "an entry for a newer engine is stored as served, even with a query shape this instance refuses"
      (is (= {:matching_query   legacy-query
              :matching_queries [{:engine_version 2 :query query-v2}
                                 {:engine_version 3 :query {:sql ["SELECT 1"] :params {:nested true}}}]}
             (into {} (stored-queries! "SC-VQ-002" [(versioned-entry 2 query-v2) v3-entry])))))
    (testing "an entry with a null query is stored with a null query"
      (is (= [{:engine_version 2 :query nil}]
             (:matching_queries (stored-queries! "SC-VQ-003" [{"engine_version" 2 "query" nil}])))))
    (testing "without matching_queries, or with none in it, matching_queries is stored as no entries, never NULL"
      (doseq [[advisory-id entries] [["SC-VQ-004" ::absent] ["SC-VQ-005" nil] ["SC-VQ-006" []]]]
        (testing (pr-str entries)
          (is (= {:matching_query legacy-query :matching_queries []}
                 (into {} (stored-queries! advisory-id entries)))))))))

(deftest fetch-rejects-invalid-supported-matching-query-test
  (doseq [[label query-edn] [["insert" "{:insert-into :core_user :values [{:email \"x\"}]}"]
                             ["raw"    "{:select [1] :where [:= [:effective_setting \"site-name\"] [:raw \"1\"]]}"]]]
    (testing label
      (let [advisory-id (str "SC-VQ-BAD-" label)]
        (mt/with-model-cleanup [:model/SecurityAdvisory]
          (is (thrown-with-msg? Exception #"[Mm]atching query"
                                (sync-json-advisories! [(make-json-advisory advisory-id
                                                                            "matching_query"   {"default" "{:select [1]}"}
                                                                            "matching_queries" [{"engine_version" 2
                                                                                                 "query" {"default" query-edn}}])])))
          (is (nil? (t2/select-one :model/SecurityAdvisory :advisory_id advisory-id))))))))

(deftest fetch-rejects-supported-entry-of-wrong-shape-test
  (testing "the query of an entry this instance runs must have the matching_query shape"
    (mt/with-model-cleanup [:model/SecurityAdvisory]
      (is (thrown? Exception
                   (sync-json-advisories! [(make-json-advisory "SC-VQ-SHAPE"
                                                               "matching_query"   {"default" "{:select [1]}"}
                                                               "matching_queries" [(assoc v3-entry "engine_version" 2)])])))
      (is (nil? (t2/select-one :model/SecurityAdvisory :advisory_id "SC-VQ-SHAPE"))))))

(deftest fetch-and-evaluate-versioned-matching-query-test
  (testing "a setting set through its env var: the legacy query misses it, the v2 entry served alongside it matches"
    (mt/with-model-cleanup [:model/SecurityAdvisory]
      (mt/with-temporary-raw-setting-values [sc-fetch-boolean-setting nil]
        (mt/with-temp-env-var-value! [mb-sc-fetch-boolean-setting "true"]
          (with-redefs [config/mb-version-info {:tag "v1.55.0"}]
            (sync-json-advisories! [(make-json-advisory "SC-VQ-E2E"
                                                        "matching_query"   (update-vals legacy-query pr-str)
                                                        "matching_queries" [(versioned-entry 2 query-v2)])])
            (let [advisory (t2/select-one :model/SecurityAdvisory :advisory_id "SC-VQ-E2E")]
              (is (false? (matching/execute-matching-query! legacy-query)))
              (matching/evaluate-advisory! advisory)
              (is (= :active (:match_status (t2/select-one :model/SecurityAdvisory :id (:id advisory))))))))))))

(deftest fetch-stores-newer-entry-unchecked-test
  (testing "an entry for a newer engine whose query this instance would refuse does not fail the sync"
    (mt/with-model-cleanup [:model/SecurityAdvisory]
      (sync-json-advisories! [(make-json-advisory "SC-VQ-NEWER"
                                                  "matching_query"   {"default" "{:select [1]}"}
                                                  "matching_queries" [{"engine_version" 3
                                                                       "query" {"default" "{:insert-into :core_user}"}}])])
      (is (= [{:engine_version 3 :query {:default "{:insert-into :core_user}"}}]
             (t2/select-one-fn :matching_queries :model/SecurityAdvisory :advisory_id "SC-VQ-NEWER"))))))

(deftest upgraded-engine-picks-stored-entry-without-refetch-test
  (testing "an advisory fetched while the engine was at version 1 runs its v2 entry once the engine is at version 2"
    (mt/with-model-cleanup [:model/SecurityAdvisory]
      (mt/with-temporary-raw-setting-values [sc-fetch-boolean-setting nil]
        (mt/with-temp-env-var-value! [mb-sc-fetch-boolean-setting "true"]
          (with-redefs [config/mb-version-info {:tag "v1.55.0"}]
            (with-redefs [matching/engine-version 1]
              (sync-json-advisories! [(make-json-advisory "SC-VQ-UPGRADE"
                                                          "matching_query"   (update-vals legacy-query pr-str)
                                                          "matching_queries" [(versioned-entry 2 query-v2)])])
              (let [advisory (t2/select-one :model/SecurityAdvisory :advisory_id "SC-VQ-UPGRADE")]
                (is (= [(versioned-entry-stored-raw 2 query-v2)] (:matching_queries advisory)))
                (testing "control: at version 1 the legacy query runs, and misses the env var"
                  (matching/evaluate-advisory! advisory)
                  (is (= :not_affected (t2/select-one-fn :match_status :model/SecurityAdvisory :id (:id advisory)))))))
            (with-redefs [http/get (fn [& _] (throw (ex-info "no refetch expected" {})))]
              (matching/evaluate-advisory! (t2/select-one :model/SecurityAdvisory :advisory_id "SC-VQ-UPGRADE"))
              (is (= :active (t2/select-one-fn :match_status :model/SecurityAdvisory :advisory_id "SC-VQ-UPGRADE"))))))))))

(defn- sync-recording-since!
  "Run `fetch/sync-advisories!` against a store that serves `full-advisories` to a request without `since` and none to
  one with it, and return the `since` the request sent, or `::none`."
  [full-advisories]
  (let [since (atom ::none)]
    (with-redefs [http/get                                                    (fn [_url {:keys [query-params]}]
                                                                                (reset! since (get query-params :since ::none))
                                                                                (fake-store-response
                                                                                 (if (= ::none @since) full-advisories [])))
                  premium-features/premium-embedding-token                    (constantly "fake-token")
                  premium-features/site-uuid-for-premium-features-token-checks (constantly "fake-uuid")]
      (fetch/sync-advisories!))
    @since))

(defn- pre-entries-advisory
  "An advisory row as a build that does not store `matching_queries` left it: `matching_queries` NULL."
  [advisory-id]
  (make-advisory advisory-id
                 :matching_query   legacy-query
                 :matching_queries nil
                 :match_status     "unknown"
                 :updated_at       #t "2026-03-25T00:00:00Z"))

(deftest fetch-everything-while-matching-queries-null-test
  (mt/with-model-cleanup [:model/SecurityAdvisory]
    (mt/with-temp [:model/SecurityAdvisory _ (pre-entries-advisory "SC-NULL-001")]
      (testing "a row with matching_queries NULL makes the fetch leave out since"
        (is (= ::none (sync-recording-since! [(make-json-advisory "SC-NULL-001"
                                                                  "updated_at"       "2026-03-25T00:00:00Z"
                                                                  "matching_queries" [(versioned-entry 2 query-v2)])]))))
      (testing "the refetched advisory stores its entries"
        (is (= [{:engine_version 2 :query query-v2}]
               (t2/select-one-fn :matching_queries :model/SecurityAdvisory :advisory_id "SC-NULL-001"))))
      (testing "the next fetch sends since again"
        (is (= "2026-03-25T00:00:00Z" (sync-recording-since! [])))))))

(deftest withdrawn-advisory-does-not-keep-forcing-full-fetch-test
  (testing "a NULL row the store no longer returns is set to no entries after the full fetch"
    (mt/with-model-cleanup [:model/SecurityAdvisory]
      (mt/with-temp [:model/SecurityAdvisory _ (pre-entries-advisory "SC-NULL-WITHDRAWN")]
        (is (= ::none (sync-recording-since! [])))
        (is (= [] (t2/select-one-fn :matching_queries :model/SecurityAdvisory :advisory_id "SC-NULL-WITHDRAWN")))
        (is (= "2026-03-25T00:00:00Z" (sync-recording-since! [])))))))

(deftest failed-full-fetch-keeps-null-rows-test
  (testing "a full fetch that fails leaves NULL rows NULL, so the next sync fetches everything again"
    (mt/with-model-cleanup [:model/SecurityAdvisory]
      (mt/with-temp [:model/SecurityAdvisory _ (pre-entries-advisory "SC-NULL-FAIL")]
        (with-redefs [http/get                                                    (constantly {:status 502 :body "Bad Gateway"})
                      premium-features/premium-embedding-token                    (constantly "fake-token")
                      premium-features/site-uuid-for-premium-features-token-checks (constantly "fake-uuid")]
          (is (thrown? Exception (fetch/sync-advisories!))))
        (is (nil? (t2/select-one-fn :matching_queries :model/SecurityAdvisory :advisory_id "SC-NULL-FAIL")))))))

(deftest upgrade-from-build-without-entries-test
  (testing "an advisory fetched by a build that dropped matching_queries is fetched again and runs its v2 entry"
    (mt/with-model-cleanup [:model/SecurityAdvisory]
      (mt/with-temporary-raw-setting-values [sc-fetch-boolean-setting nil]
        (mt/with-temp-env-var-value! [mb-sc-fetch-boolean-setting "true"]
          (with-redefs [config/mb-version-info {:tag "v1.55.0"}]
            (mt/with-temp [:model/SecurityAdvisory {id :id} (pre-entries-advisory "SC-NULL-UPGRADE")]
              (testing "control: before the sync the legacy query runs, and misses the env var"
                (matching/evaluate-advisory! (t2/select-one :model/SecurityAdvisory :id id))
                (is (= :not_affected (t2/select-one-fn :match_status :model/SecurityAdvisory :id id))))
              (sync-recording-since! [(make-json-advisory "SC-NULL-UPGRADE"
                                                          "updated_at"       "2026-03-25T00:00:00Z"
                                                          "matching_query"   (update-vals legacy-query pr-str)
                                                          "matching_queries" [(versioned-entry 2 query-v2)])])
              (matching/evaluate-advisory! (t2/select-one :model/SecurityAdvisory :id id))
              (is (= :active (t2/select-one-fn :match_status :model/SecurityAdvisory :id id))))))))))

(deftest sync-advisories-handles-fetch-error-test
  (testing "network error is rethrown so the sync is reported as failed"
    (mt/with-dynamic-fn-redefs [fetch/fetch-advisories-from-store (fn [_since] (throw (Exception. "connection refused")))]
      (is (thrown-with-msg? Exception #"connection refused"
                            (fetch/sync-advisories!))))))

(deftest sync-advisories-throws-on-non-2xx-test
  (testing "non-2xx response from the store throws instead of looking like an empty fetch"
    (with-redefs [http/get                                                    (constantly {:status 502 :body "Bad Gateway"})
                  premium-features/premium-embedding-token                    (constantly "fake-token")
                  premium-features/site-uuid-for-premium-features-token-checks (constantly "fake-uuid")]
      (is (thrown-with-msg? Exception #"Advisory fetch failed with status 502"
                            (fetch/sync-advisories!))))))

(deftest sync-advisories-handles-upsert-error-test
  (testing "error on one advisory doesn't block others"
    (mt/with-model-cleanup [:model/SecurityAdvisory]
      (mt/with-dynamic-fn-redefs [fetch/fetch-advisories-from-store
                                  (constantly [(make-advisory "SC-FETCH-BAD" :title nil)
                                               (make-advisory "SC-FETCH-GOOD")])]
        (is (thrown-with-msg? Exception #"Failed to upsert 1/2 advisories"
                              (fetch/sync-advisories!)))
        (testing "bad advisory was not inserted"
          (is (nil? (t2/select-one :model/SecurityAdvisory :advisory_id "SC-FETCH-BAD"))))
        (testing "good advisory was still inserted"
          (is (some? (t2/select-one :model/SecurityAdvisory :advisory_id "SC-FETCH-GOOD"))))))))
