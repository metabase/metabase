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

(def ^:private v3-entry
  "An entry for a future engine whose query has a shape this instance's schema refuses."
  {"engine_version" 3
   "query"          {"sql" ["SELECT 1"] "params" {"nested" true}}})

(defn- stored-matching-query!
  "Sync an advisory with `matching_query` set to `legacy-query` and `matching_queries` to `entries` (left out when
  `::absent`), and return the matching query stored for it."
  [advisory-id entries]
  (sync-json-advisories! [(cond-> (make-json-advisory advisory-id "matching_query" (update-vals legacy-query pr-str))
                            (not= entries ::absent) (assoc "matching_queries" entries))])
  (:matching_query (t2/select-one :model/SecurityAdvisory :advisory_id advisory-id)))

(deftest fetch-versioned-matching-queries-test
  (mt/with-model-cleanup [:model/SecurityAdvisory]
    (testing "the v2 entry is stored, over the v1 entry and the legacy query"
      (is (= query-v2
             (stored-matching-query! "SC-VQ-001" [(versioned-entry 1 v1-query) (versioned-entry 2 query-v2)])))
      (is (= query-v2
             (stored-matching-query! "SC-VQ-002" [(versioned-entry 2 query-v2) (versioned-entry 1 v1-query)]))))
    (testing "a v1 entry alone is stored over the legacy query"
      (is (= v1-query (stored-matching-query! "SC-VQ-003" [(versioned-entry 1 v1-query)]))))
    (testing "an entry for a newer engine is ignored, even with a query shape this instance refuses"
      (is (= legacy-query (stored-matching-query! "SC-VQ-004" [v3-entry])))
      (is (= query-v2 (stored-matching-query! "SC-VQ-005" [(versioned-entry 2 query-v2) v3-entry]))))
    (testing "a chosen entry with a null query is stored as no query, over the legacy query"
      (is (nil? (stored-matching-query! "SC-VQ-009" [(versioned-entry 1 v1-query) {"engine_version" 2 "query" nil}]))))
    (testing "without matching_queries, or with none in it, matching_query is stored"
      (doseq [[advisory-id entries] [["SC-VQ-006" ::absent] ["SC-VQ-007" nil] ["SC-VQ-008" []]]]
        (testing (pr-str entries)
          (is (= legacy-query (stored-matching-query! advisory-id entries))))))))

(deftest fetch-rejects-invalid-chosen-matching-query-test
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

(deftest fetch-rejects-chosen-entry-of-wrong-shape-test
  (testing "the chosen entry's query must have the matching_query shape"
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

(defn- since-sent!
  "Run [[fetch/sync-advisories!]] against a store with no new advisories, and return the `since` param it was sent."
  []
  (let [sent (atom nil)]
    (with-redefs [http/get                                                    (fn [_ {:keys [query-params]}]
                                                                                (reset! sent query-params)
                                                                                (fake-store-response []))
                  premium-features/premium-embedding-token                    (constantly "fake-token")
                  premium-features/site-uuid-for-premium-features-token-checks (constantly "fake-uuid")]
      (fetch/sync-advisories!))
    (:since @sent)))

(deftest fetch-all-advisories-for-another-engine-test
  (mt/with-temp [:model/SecurityAdvisory _ (make-advisory "SC-ENGINE-001" :match_status "unknown")]
    (mt/with-premium-features #{:admin-security-center}
      (testing "the last complete sync ran on another engine: fetches every advisory"
        (doseq [engine-version [nil (dec matching/engine-version)]]
          (mt/with-temporary-setting-values [security-center-fetched-engine-version engine-version]
            (is (nil? (since-sent!))))))
      (testing "the last complete sync ran on this engine: fetches only the advisories changed since"
        (mt/with-temporary-setting-values [security-center-fetched-engine-version matching/engine-version]
          (is (some? (since-sent!))))))))

(deftest sync-advisories-handles-fetch-error-test
  (testing "network error is rethrown so the sync is reported as failed"
    (mt/with-dynamic-fn-redefs [fetch/fetch-advisories-from-store (fn [] (throw (Exception. "connection refused")))]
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
