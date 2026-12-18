(ns metabase-enterprise.security-center.matching-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [honey.sql :as sql]
   [java-time.api :as t]
   [metabase-enterprise.security-center.db :as security-center.db]
   [metabase-enterprise.security-center.matching :as matching]
   [metabase-enterprise.security-center.version :as version]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.models.interface :as mi]
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util :as tu]
   [next.jdbc]
   [toucan2.core :as t2])
  (:import
   (org.semver4j Semver)))

(use-fixtures :once (fixtures/initialize :test-users))

(set! *warn-on-reflection* true)

(deftest ^:parallel parse-version-test
  (testing "parses standard versions"
    (doseq [input ["v1.57.0" "1.57.0" "v0.50.2" "v1.57.16"]]
      (is (some? (version/parse-version input)) (str "should parse: " input))))
  (testing "the segments after the edition become the Semver"
    (are [input expected] (= expected (str (version/parse-version input)))
      "v1.63.21.1"      "63.21.1"
      "v1.57.16"        "57.16.0"
      "v0.65.0.14-beta" "65.0.14-beta"
      "v0.58.0-beta"    "58.0.0-beta"
      "1.57"            "57.0.0"))
  (testing "pre-release sorts before stable"
    (is (.isLowerThan ^Semver (version/parse-version "v0.58.0-beta")
                      ^Semver (version/parse-version "v0.58.0")))
    (is (.isLowerThan ^Semver (version/parse-version "v0.65.0.14-beta")
                      ^Semver (version/parse-version "v0.65.0.14"))))
  (testing "invalid formats return nil"
    (are [input] (nil? (version/parse-version input))
      "vLOCAL_DEV"
      "v2.57.0"
      nil
      "")))

(deftest ^:parallel effective-match-status-test
  (let [advisory (fn [status] {:match_status      status
                               :affected_versions [{:min "1.52.0" :fixed "1.58.42"}
                                                   {:min "1.59.0" :fixed "1.64.8"}
                                                   {:min "1.65.0" :fixed "1.65.6"}]})
        status   (fn [stored tag] (version/effective-match-status (advisory stored) (version/parse-version tag)))]
    (testing "out of range, the version part of the stored status is decided for the running version (GDGT-3584)"
      (are [stored tag expected] (= expected (status stored tag))
        :active       "v1.65.8"  :resolved
        :error        "v1.65.8"  :not_affected
        :unknown      "v1.65.8"  :not_affected
        :resolved     "v1.65.8"  :resolved
        :not_affected "v1.65.8"  :not_affected
        :active       "v1.64.8"  :resolved
        :active       "v1.58.42" :resolved
        :active       "v1.65.10" :resolved
        :active       "v1.51.9"  :resolved))
    (testing "in range, the stored status reads as stored"
      (are [stored tag] (= stored (status stored tag))
        :active       "v1.65.5"
        :active       "v1.65.0"
        :active       "v1.64.7"
        :active       "v1.58.41"
        :error        "v1.59.0"
        :unknown      "v1.52.0"
        :not_affected "v1.65.5"
        :resolved     "v1.65.5"))
    (testing "a running version that does not parse keeps the stored status"
      (are [stored] (= stored (status stored "vLOCAL_DEV"))
        :active :error :unknown))))

(deftest ^:parallel affected-by-version?-test
  (let [v            version/parse-version
        in-range?    version/affected-by-version?
        single-range [{:min "1.57.0" :fixed "1.57.16"}]
        multi-range  [{:min "1.57.0" :fixed "1.57.16"}
                      {:min "1.58.0" :fixed "1.58.10"}]
        narrow-range [{:min "0.50.0" :fixed "0.50.2"}]]
    (testing "single range — inclusive min, exclusive fixed"
      (are [expected version] (= expected (in-range? (v version) single-range))
        true  "1.57.0"                  ; at min boundary
        true  "1.57.5"                  ; mid-range
        true  "1.57.15"                 ; one patch before fixed
        false "1.57.16"                 ; at fixed boundary
        false "1.57.17"                 ; one patch after fixed
        false "1.56.0"                  ; before range
        false "1.59.0"                  ; past range
        true  "0.57.5"))                ; edition is ignored
    (testing "multiple ranges — any range counts"
      (are [expected version] (= expected (in-range? (v version) multi-range))
        true  "1.57.5"                  ; in first range
        true  "1.58.3"                  ; in second range
        true  "1.58.0"                  ; at second range min boundary
        false "1.57.20"                 ; between ranges
        false "1.58.10"                 ; at second range fixed
        false "1.59.0"))                ; past all ranges
    (testing "narrow patch range [0.50.0, 0.50.2)"
      (are [expected version] (= expected (in-range? (v version) narrow-range))
        true  "0.50.0"
        true  "0.50.1"
        false "0.50.2"
        false "1.0.0"))
    (testing "pre-release of fixed version is still in range"
      (is (true? (in-range? (v "1.57.16-beta") single-range)))
      (is (true? (in-range? (v "1.65.0.14-beta") [{:min "1.65.0" :fixed "1.65.0.14"}]))))
    (testing "4-segment patch builds are compared on every segment (#85923)"
      (are [expected version] (= expected (in-range? (v version) [{:min "1.59.0" :fixed "1.63.21.1"}]))
        true  "1.63.21"                 ; base release is not mitigated
        true  "1.63.21.0"
        false "1.63.21.1"               ; at fixed patch build
        false "1.63.21.2"
        false "1.63.22")
      (is (true? (in-range? (v "1.63.21.1") [{:min "1.59.0" :fixed "1.63.22"}]))
          "patch build before a 3-segment fixed version is still in range"))
    (testing "empty affected_versions → never in range"
      (is (false? (in-range? (v "1.57.5") []))))
    (testing "nil version (vLOCAL_DEV / vUNKNOWN parse to nil) → never in range"
      (is (nil? (v "vLOCAL_DEV")))
      (is (nil? (v "vUNKNOWN")))
      (is (false? (in-range? nil single-range)))
      (is (false? (in-range? nil multi-range)))
      (is (false? (in-range? nil []))))))

(deftest ^:parallel evaluate-advisory-test
  (testing ":error only survives when the version check didn't already settle it"
    (is (= :error (matching/evaluate-advisory true :error)))
    (testing "out-of-range: the version alone rules the instance out, so an
              undeterminable query must not escalate to :error"
      (is (= :not_affected (matching/evaluate-advisory false :error)))))
  (testing "falsey query-result → :not_affected regardless of in-range?"
    (is (= :not_affected (matching/evaluate-advisory true  false)))
    (is (= :not_affected (matching/evaluate-advisory false false))))
  (testing "query matched + in-range → :active"
    (is (= :active (matching/evaluate-advisory true true))))
  (testing "query matched + out-of-range → :resolved (was affected, now past the fix)"
    (is (= :resolved (matching/evaluate-advisory false true)))))

(deftest execute-matching-query-test
  (testing "nil query means affects all — returns true"
    (is (true? (matching/execute-matching-query! nil))))
  (testing "query that matches"
    (is (true? (matching/execute-matching-query!
                {:default {:select [1] :from [:core_user] :limit 1}}))))
  (testing "query that doesn't match"
    (is (false? (matching/execute-matching-query!
                 {:default {:select [1] :from [:core_user]
                            :where [:= :email "nonexistent-user@example.com"] :limit 1}}))))
  (testing "dialect-specific query is preferred over default"
    (is (true? (matching/execute-matching-query!
                {(mdb/db-type) {:select [1] :from [:core_user] :limit 1}
                 :default      {:select [1] :from [:core_user]
                                :where [:= :email "nonexistent@example.com"] :limit 1}}))))
  (testing "falls back to :default when dialect not present"
    (is (true? (matching/execute-matching-query!
                {(first (disj #{:h2 :mysql :postgres} (mdb/db-type))) {:select [1] :from [:core_user]
                                                                       :where [:= :email "nonexistent@example.com"] :limit 1}
                 :default                                             {:select [1] :from [:core_user] :limit 1}}))))
  (testing "no dialect match and no default → :error"
    (is (= :error (matching/execute-matching-query!
                   {(first (disj #{:h2 :mysql :postgres} (mdb/db-type))) {:select [1] :from [:core_user] :limit 1}}))))
  (testing "query against missing table returns :error"
    (is (= :error (matching/execute-matching-query!
                   {:default {:select [1] :from [:nonexistent_table_xyz] :limit 1}}))))
  (testing "write query is rejected by read-only connection"
    (matching/execute-matching-query!
     {:default {:delete-from :core_user}})
    (testing "no rows were actually deleted"
      (is (pos? (t2/count :model/User))))))

(defn- app-db-table-exists? [table-name]
  (with-open [^java.sql.Connection conn (.getConnection (mdb/data-source))
              rs   (.getTables (.getMetaData conn) nil nil table-name nil)]
    (.next rs)))

(deftest execute-matching-query-h2-ddl-test
  (when (= :h2 (mdb/db-type))
    (testing "a second statement smuggled in through :raw is refused, and its DDL never runs"
      (try
        (is (= :error (matching/execute-matching-query!
                       {:default {:select [[[:raw "1; CREATE TABLE SEC_1459_RAW (ID INT)"]]]}})))
        (is (not (app-db-table-exists? "SEC_1459_RAW")))
        (finally
          (next.jdbc/execute! (mdb/data-source) ["DROP TABLE IF EXISTS SEC_1459_RAW"]))))
    (testing "a built-in function that writes a file is refused"
      (let [file (java.io.File/createTempFile "sec-1459" ".txt")]
        (.delete file)
        (try
          (is (= :error (matching/execute-matching-query!
                         {:default {:select [[[:file_write [:inline "x"] (str file)]]]}})))
          (is (not (.exists file)))
          (finally
            (.delete file)))))))

(def ^:private boolean-setting-enabled-query
  "Matches when `sc-matching-boolean-setting` is true, as the instance sees it."
  {:select [1]
   :where  [:= [:effective_setting "sc-matching-boolean-setting"] "true"]})

(defn- setting-row? [setting-key]
  (t2/exists? :model/Setting :key setting-key))

(deftest execute-matching-query-effective-setting-test
  (testing "set to true through its env var, with no setting row, matches"
    (mt/with-temporary-raw-setting-values [sc-matching-boolean-setting nil]
      (mt/with-temp-env-var-value! [mb-sc-matching-boolean-setting "true"]
        (is (true? (setting/get :sc-matching-boolean-setting)))
        (is (not (setting-row? "sc-matching-boolean-setting")))
        (is (true? (matching/execute-matching-query! {:default boolean-setting-enabled-query}))))))
  (testing "set to true through the setting row matches"
    (mt/with-temporary-raw-setting-values [sc-matching-boolean-setting "true"]
      (is (setting-row? "sc-matching-boolean-setting"))
      (is (true? (matching/execute-matching-query! {:default boolean-setting-enabled-query})))))
  (testing "set to false does not match"
    (mt/with-temporary-raw-setting-values [sc-matching-boolean-setting "false"]
      (is (false? (matching/execute-matching-query! {:default boolean-setting-enabled-query})))))
  (testing "unset does not match"
    (mt/with-temporary-raw-setting-values [sc-matching-boolean-setting nil]
      (is (nil? (setting/get :sc-matching-boolean-setting)))
      (is (false? (matching/execute-matching-query! {:default boolean-setting-enabled-query})))))
  (testing "a value with SQL metacharacters is a bound parameter, matched as data"
    (let [site-name "'; drop table core_user; --"
          query     {:select [1] :where [:= [:effective_setting "site-name"] site-name]}]
      (mt/with-temporary-raw-setting-values [site-name site-name]
        (is (true? (matching/execute-matching-query! {:default query})))
        (let [[sql-string & params] (sql/format (#'matching/resolve-effective-settings query) {:quoted true})]
          (is (not (str/includes? sql-string "drop")))
          (is (= [1 site-name site-name] params)))
        (is (pos? (t2/count :model/User))))))
  (testing "a query naming a key that is not a string literal, an unknown setting or a sensitive one fails"
    (doseq [key-expr [:site-name [:lower "site-name"] "not-a-real-setting-xyz" "email-smtp-password"]]
      (testing (pr-str key-expr)
        (is (= :error (matching/execute-matching-query!
                       {:default {:select [1] :where [:= [:effective_setting key-expr] "x"]}}))))))
  (testing "a setting that is encrypted when a key is set, though not sensitive, fails"
    (is (= :error (matching/execute-matching-query!
                   {:default {:select [1] :where [:= [:effective_setting "sc-matching-encrypted-setting"] "x"]}})))))

(defsetting sc-matching-string-setting
  "A :string setting for the matching tests."
  :visibility :internal
  :encryption :no)

(defsetting sc-matching-encrypted-setting
  "A :string setting encrypted when an encryption key is set, not :sensitive?, for the matching tests."
  :visibility :internal
  :encryption :when-encryption-key-set)

(defsetting sc-matching-boolean-setting
  "A :boolean setting for the matching tests."
  :visibility :internal
  :type :boolean
  :encryption :no)

(defsetting sc-matching-integer-setting
  "An :integer setting for the matching tests."
  :visibility :internal
  :type :integer)

(defsetting sc-matching-positive-integer-setting
  "A :positive-integer setting for the matching tests."
  :visibility :internal
  :type :positive-integer)

(defsetting sc-matching-double-setting
  "A :double setting for the matching tests."
  :visibility :internal
  :type :double)

(defsetting sc-matching-keyword-setting
  "A :keyword setting for the matching tests."
  :visibility :internal
  :type :keyword)

(defsetting sc-matching-timestamp-setting
  "A :timestamp setting for the matching tests."
  :visibility :internal
  :type :timestamp)

(defsetting sc-matching-json-setting
  "A :json setting for the matching tests."
  :visibility :internal
  :type :json
  :encryption :no)

(defsetting sc-matching-csv-setting
  "A :csv setting for the matching tests."
  :visibility :internal
  :type :csv
  :encryption :no)

(defsetting sc-matching-init-setting
  "A :string setting with an :init for the matching tests."
  :visibility :internal
  :encryption :no
  :init       (constantly "initialized"))

(def ^:private typed-setting-values
  "A test setting of each type, and a value to set it to."
  [[:sc-matching-string-setting           "it's; a \"value\""]
   [:sc-matching-boolean-setting          true]
   [:sc-matching-boolean-setting          false]
   [:sc-matching-integer-setting          -42]
   [:sc-matching-positive-integer-setting 42]
   [:sc-matching-double-setting           1.5]
   [:sc-matching-keyword-setting          :some/keyword]
   [:sc-matching-timestamp-setting        (t/offset-date-time "2026-12-16T09:42:40.123Z")]
   [:sc-matching-json-setting             {:a [1 "two" 3.5] :b {:c true} :d nil}]
   [:sc-matching-csv-setting              ["a" "b,c" "d \"e\""]]])

(defn- stored-value
  "The `value` column of the setting row of `setting-key`, or nil when there is no row."
  [setting-key]
  (t2/select-one-fn :value :setting :key (name setting-key)))

(defn- bound-value
  "The parameter that `[:effective_setting setting-key]` binds."
  [setting-key]
  (let [[_sql & params] (sql/format (#'matching/resolve-effective-settings
                                     {:select [[[:effective_setting (name setting-key)]]]}))]
    (is (= 1 (count params)))
    (first params)))

(defn- value-matches-setting-row-query
  "Matches when the setting row of `setting-key` holds the string `:effective_setting` binds for it."
  [setting-key]
  {:default {:select [1]
             :from   [:setting]
             :where  [:and
                      [:= :key (name setting-key)]
                      [:= :value [:effective_setting (name setting-key)]]]}})

(defn- with-env-var
  "Call `thunk` with the env var of `setting-key` set to `value`."
  [setting-key value thunk]
  (tu/do-with-temp-env-var-value! (keyword (str "mb-" (name setting-key))) value thunk))

(deftest effective-setting-binds-stored-string-test
  (doseq [[setting-key value] typed-setting-values]
    (testing (format "%s = %s" setting-key (pr-str value))
      (try
        (setting/set! setting-key value)
        (let [stored (stored-value setting-key)]
          (testing "set in the DB: binds the string `setting/set!` wrote"
            (is (string? stored))
            (is (= stored (bound-value setting-key)))
            (is (true? (matching/execute-matching-query! (value-matches-setting-row-query setting-key)))))
          (setting/set! setting-key nil)
          (testing "set by env var: binds the string `setting/set!` writes for the same value"
            (with-env-var setting-key stored
              (fn []
                (is (nil? (stored-value setting-key)))
                (is (= stored (bound-value setting-key)))))))
        (finally
          (setting/set! setting-key nil)))))
  (testing "unset with no default: binds nil"
    (is (nil? (bound-value :sc-matching-json-setting))))
  (testing "a :csv env var binds the canonical string `setting/set!` writes for it"
    (let [env-value " a ,\"b,c\",, "]
      (try
        (setting/set! :sc-matching-csv-setting env-value)
        (let [stored (stored-value :sc-matching-csv-setting)]
          (is (= "a,\"b,c\"" stored))
          (setting/set! :sc-matching-csv-setting nil)
          (with-env-var :sc-matching-csv-setting env-value
            #(is (= stored (bound-value :sc-matching-csv-setting)))))
        (finally
          (setting/set! :sc-matching-csv-setting nil)))))
  (testing "a :json setting matches by its whole JSON text"
    (with-env-var :sc-matching-json-setting "{\"a\": [1, 2]}"
      (fn []
        (is (true? (matching/execute-matching-query!
                    {:default {:select [1] :where [:= [:effective_setting "sc-matching-json-setting"] "{\"a\":[1,2]}"]}})))
        (is (false? (matching/execute-matching-query!
                     {:default {:select [1] :where [:= [:effective_setting "sc-matching-json-setting"] "{\"a\":[1]}"]}}))))))
  (testing "a setting with an :init that has no value binds nil and is not initialized"
    (try
      (setting/set! :sc-matching-init-setting nil)
      (is (nil? (bound-value :sc-matching-init-setting)))
      (is (nil? (stored-value :sc-matching-init-setting)))
      (finally
        (setting/set! :sc-matching-init-setting nil))))
  (testing "a value that does not fit the setting's type fails the query"
    (mt/with-dynamic-fn-redefs [setting/read-setting (constantly {:not "a boolean"})]
      (is (= :error (matching/execute-matching-query!
                     {:default {:select [1] :where [:= [:effective_setting "sc-matching-boolean-setting"] "true"]}}))))))

(deftest evaluate-advisory!-test
  (with-redefs [config/mb-version-info {:tag "v1.55.0"}]
    (testing "query matches + version in range → active"
      (mt/with-temp [:model/SecurityAdvisory advisory
                     {:advisory_id       "SC-MATCH-001"
                      :severity          "critical"
                      :title             "Test"
                      :description       "Test"
                      :remediation       "Upgrade"
                      :affected_versions [{:min "0.1.0" :fixed "1.999.0"}]
                      :matching_query    {:default {:select [1] :from [:core_user] :limit 1}}
                      :match_status      "not_affected"
                      :published_at      #t "2026-03-24T00:00:00Z"
                      :updated_at        #t "2026-03-24T00:00:00Z"}]
        (matching/evaluate-advisory! advisory)
        (is (=? {:match_status     :active
                 :last_evaluated_at some?}
                (t2/select-one :model/SecurityAdvisory :id (:id advisory))))))
    (testing "query doesn't match → not_affected"
      (mt/with-temp [:model/SecurityAdvisory advisory
                     {:advisory_id       "SC-MATCH-002"
                      :severity          "high"
                      :title             "Test"
                      :description       "Test"
                      :remediation       "Upgrade"
                      :affected_versions [{:min "0.1.0" :fixed "1.999.0"}]
                      :matching_query    {:default {:select [1] :from [:core_user]
                                                    :where [:= :email "nonexistent@example.com"] :limit 1}}
                      :match_status      "active"
                      :published_at      #t "2026-03-24T00:00:00Z"
                      :updated_at        #t "2026-03-24T00:00:00Z"}]
        (matching/evaluate-advisory! advisory)
        (is (=? {:match_status :not_affected}
                (t2/select-one :model/SecurityAdvisory :id (:id advisory))))))
    (testing "nil matching_query (affects all) + version in range → active"
      (mt/with-temp [:model/SecurityAdvisory advisory
                     {:advisory_id       "SC-MATCH-003"
                      :severity          "medium"
                      :title             "Test"
                      :description       "Test"
                      :remediation       "Upgrade"
                      :affected_versions [{:min "0.1.0" :fixed "1.999.0"}]
                      :matching_query    nil
                      :match_status      "not_affected"
                      :published_at      #t "2026-03-24T00:00:00Z"
                      :updated_at        #t "2026-03-24T00:00:00Z"}]
        (matching/evaluate-advisory! advisory)
        (is (=? {:match_status :active}
                (t2/select-one :model/SecurityAdvisory :id (:id advisory))))))
    (testing "query error → error status persisted"
      (mt/with-temp [:model/SecurityAdvisory advisory
                     {:advisory_id       "SC-MATCH-004"
                      :severity          "low"
                      :title             "Test"
                      :description       "Test"
                      :remediation       "Upgrade"
                      :affected_versions [{:min "0.1.0" :fixed "1.999.0"}]
                      :matching_query    {:default {:select [1] :from [:nonexistent_table] :limit 1}}
                      :match_status      "not_affected"
                      :published_at      #t "2026-03-24T00:00:00Z"
                      :updated_at        #t "2026-03-24T00:00:00Z"}]
        (matching/evaluate-advisory! advisory)
        (is (=? {:match_status      :error
                 :last_evaluated_at some?}
                (t2/select-one :model/SecurityAdvisory :id (:id advisory))))))))

;;; matching_queries: the entry is picked when the advisory is evaluated.

(def ^:private matches-query {:select [1]})

(def ^:private misses-query {:select [1] :where [:= 1 2]})

(defn- versioned-match-status!
  "The match status of an in-range advisory whose `matching_query` misses and whose `matching_queries` are `entries`."
  [entries]
  (with-redefs [config/mb-version-info {:tag "v1.55.0"}]
    (mt/with-temp [:model/SecurityAdvisory advisory
                   {:advisory_id       "SC-MATCH-VQ"
                    :severity          "high"
                    :title             "Test"
                    :description       "Test"
                    :remediation       "Upgrade"
                    :affected_versions [{:min "0.1.0" :fixed "1.999.0"}]
                    :matching_query    {:default misses-query}
                    :matching_queries  entries
                    :match_status      "unknown"
                    :published_at      #t "2026-03-24T00:00:00Z"
                    :updated_at        #t "2026-03-24T00:00:00Z"}]
      (matching/evaluate-advisory! advisory)
      (t2/select-one-fn :match_status :model/SecurityAdvisory :id (:id advisory)))))

(deftest evaluate-advisory!-matching-queries-test
  (testing "the entry with the highest engine version this code runs is picked over matching_query"
    (is (= :active (versioned-match-status! [{:engine_version 1 :query {:default misses-query}}
                                             {:engine_version 2 :query {:default matches-query}}])))
    (testing "control: with the engine at version 1, the v1 entry is picked"
      (with-redefs [matching/engine-version 1]
        (is (= :not_affected (versioned-match-status! [{:engine_version 1 :query {:default misses-query}}
                                                       {:engine_version 2 :query {:default matches-query}}]))))))
  (testing "an entry stored as EDN strings is read when picked"
    (is (= :active (versioned-match-status! [{:engine_version 2 :query {:default (pr-str matches-query)}}]))))
  (testing "with only an entry for a newer engine, matching_query runs"
    (is (= :not_affected (versioned-match-status! [{:engine_version 3 :query {:default (pr-str matches-query)}}]))))
  (testing "without entries, matching_query runs"
    (is (= :not_affected (versioned-match-status! nil))))
  (testing "a picked entry with a null query affects every instance"
    (is (= :active (versioned-match-status! [{:engine_version 2 :query nil}]))))
  (testing "a picked entry with an invalid query is an error"
    (doseq [query [{:default "{:insert-into :core_user :values [{:email \"x\"}]}"}
                   {:default "{:select [1] :where [:= 1 [:raw \"1\"]]}"}
                   {:default "not edn {"}
                   {:sql ["SELECT 1"]}
                   ["SELECT 1"]]]
      (testing (pr-str query)
        (is (= :error (versioned-match-status! [{:engine_version 2 :query query}])))))))

;; Out-of-range: current instance version is not covered by [0.0.1, 0.0.2).
(deftest evaluate-advisory!-out-of-range-test
  (with-redefs [config/mb-version-info {:tag "v1.55.0"}]
    ;; An advisory whose query names a table this version doesn't have yet. Reported as
    ;; :error before, which the notification task treats the same as :active — so instances
    ;; the version check had already cleared got notified anyway. See GDGT-2972.
    (testing "out-of-range + query error → :not_affected, never :error"
      (mt/with-temp [:model/SecurityAdvisory advisory
                     {:advisory_id       "SC-MATCH-005"
                      :severity          "high"
                      :title             "Test"
                      :description       "Test"
                      :remediation       "Upgrade"
                      :affected_versions [{:min "0.0.1" :fixed "0.0.2"}]
                      :matching_query    {:default {:select [1] :from [:nonexistent_table] :limit 1}}
                      :match_status      "unknown"
                      :published_at      #t "2026-03-24T00:00:00Z"
                      :updated_at        #t "2026-03-24T00:00:00Z"}]
        (matching/evaluate-advisory! advisory)
        (is (=? {:match_status      :not_affected
                 :last_evaluated_at some?}
                (t2/select-one :model/SecurityAdvisory :id (:id advisory))))))
    ;; The matching_query in these tests would throw if executed — that's how we
    ;; verify the short-circuit actually avoids running the query.
    (let [past #t "2020-01-01T00:00:00Z"]
      (testing "out-of-range + already :resolved → skip entirely (query not run, timestamp preserved)"
        (mt/with-temp [:model/SecurityAdvisory advisory
                       {:advisory_id       "SC-MATCH-SKIP-001"
                        :severity          "high"
                        :title             "Test"
                        :description       "Test"
                        :remediation       "Upgrade"
                        :affected_versions [{:min "0.0.1" :fixed "0.0.2"}]
                        :matching_query    {:default {:select [1] :from [:nonexistent_table] :limit 1}}
                        :match_status      "resolved"
                        :last_evaluated_at past
                        :published_at      #t "2026-03-24T00:00:00Z"
                        :updated_at        #t "2026-03-24T00:00:00Z"}]
          (matching/evaluate-advisory! advisory)
          (let [reloaded (t2/select-one :model/SecurityAdvisory :id (:id advisory))]
            (is (= :resolved (:match_status reloaded)))
            (is (= (t/instant past) (t/instant (:last_evaluated_at reloaded)))))))
      (testing "out-of-range + already :not_affected → skip entirely"
        (mt/with-temp [:model/SecurityAdvisory advisory
                       {:advisory_id       "SC-MATCH-SKIP-002"
                        :severity          "low"
                        :title             "Test"
                        :description       "Test"
                        :remediation       "Upgrade"
                        :affected_versions [{:min "0.0.1" :fixed "0.0.2"}]
                        :matching_query    {:default {:select [1] :from [:nonexistent_table] :limit 1}}
                        :match_status      "not_affected"
                        :last_evaluated_at past
                        :published_at      #t "2026-03-24T00:00:00Z"
                        :updated_at        #t "2026-03-24T00:00:00Z"}]
          (matching/evaluate-advisory! advisory)
          (let [reloaded (t2/select-one :model/SecurityAdvisory :id (:id advisory))]
            (is (= :not_affected (:match_status reloaded)))
            (is (= (t/instant past) (t/instant (:last_evaluated_at reloaded))))))))
    (testing "out-of-range + :active + query match → transitions to :resolved"
      (mt/with-temp [:model/SecurityAdvisory advisory
                     {:advisory_id       "SC-MATCH-RESOLVE-001"
                      :severity          "high"
                      :title             "Test"
                      :description       "Test"
                      :remediation       "Upgrade"
                      :affected_versions [{:min "0.0.1" :fixed "0.0.2"}]
                      :matching_query    {:default {:select [1] :from [:core_user] :limit 1}}
                      :match_status      "active"
                      :published_at      #t "2026-03-24T00:00:00Z"
                      :updated_at        #t "2026-03-24T00:00:00Z"}]
        (matching/evaluate-advisory! advisory)
        (is (=? {:match_status      :resolved
                 :last_evaluated_at some?}
                (t2/select-one :model/SecurityAdvisory :id (:id advisory))))))))

;; vLOCAL_DEV / vUNKNOWN both parse to nil. An unparseable instance version
;; must never produce :active — we cannot claim an instance is affected when
;; we can't even compare its version to the affected ranges.
(deftest evaluate-advisory!-unparseable-version-test
  (with-redefs [config/mb-version-info {:tag "v1.55.0"}]
    (doseq [tag ["vLOCAL_DEV" "vUNKNOWN"]]
      (testing (str "unparseable instance version " (pr-str tag) " never yields :active")
        (is (nil? (version/parse-version tag)))
        (mt/with-temp [:model/SecurityAdvisory advisory
                       {:advisory_id       (str "SC-MATCH-NIL-VER-" tag)
                        :severity          "high"
                        :title             "Test"
                        :description       "Test"
                        :remediation       "Upgrade"
                        ;; Range that would normally match any realistic version.
                        :affected_versions [{:min "0.1.0" :fixed "1.999.0"}]
                        :matching_query    {:default {:select [1] :from [:core_user] :limit 1}}
                        :match_status      "unknown"
                        :published_at      #t "2026-03-24T00:00:00Z"
                        :updated_at        #t "2026-03-24T00:00:00Z"}]
          (matching/evaluate-advisory! advisory (version/parse-version tag))
          (let [reloaded (t2/select-one :model/SecurityAdvisory :id (:id advisory))]
            (is (not= :active (:match_status reloaded)))))))))

(deftest evaluate-advisory!-reactivation-test
  (with-redefs [config/mb-version-info {:tag "v1.55.0"}]
    (let [acked-at #t "2026-04-01T00:00:00Z"
          notified #t "2026-04-02T00:00:00Z"]
      (testing "acked unaffected advisory transitioning to :active or :error clears the ack but preserves last_notified_at"
        (doseq [prior-status        ["resolved" "not_affected"]
                [label new-status query]
                [["active" :active {:default {:select [1] :from [:core_user] :limit 1}}]
                 ["error"  :error  {:default {:select [1] :from [:nonexistent_table] :limit 1}}]]]
          (testing (str prior-status " -> " label)
            (mt/with-temp [:model/SecurityAdvisory advisory
                           {:advisory_id       (str "SC-REACT-" prior-status "-" label)
                            :severity          "high"
                            :title             "Test"
                            :description       "Test"
                            :remediation       "Upgrade"
                            :affected_versions [{:min "0.1.0" :fixed "1.999.0"}]
                            :matching_query    query
                            :match_status      prior-status
                            :acknowledged_at   acked-at
                            :acknowledged_by   (mt/user->id :rasta)
                            :last_notified_at  notified
                            :published_at      #t "2026-03-24T00:00:00Z"
                            :updated_at        #t "2026-03-24T00:00:00Z"}]
              (matching/evaluate-advisory! advisory)
              (let [reloaded (t2/select-one :model/SecurityAdvisory :id (:id advisory))]
                (is (= new-status (:match_status reloaded)))
                (is (nil? (:acknowledged_at reloaded)))
                (is (nil? (:acknowledged_by reloaded)))
                (is (= (t/instant notified) (t/instant (:last_notified_at reloaded)))))))))
      (testing "advisory already :active stays acked"
        (mt/with-temp [:model/SecurityAdvisory advisory
                       {:advisory_id       "SC-REACT-NOOP"
                        :severity          "high"
                        :title             "Test"
                        :description       "Test"
                        :remediation       "Upgrade"
                        :affected_versions [{:min "0.1.0" :fixed "1.999.0"}]
                        :matching_query    {:default {:select [1] :from [:core_user] :limit 1}}
                        :match_status      "active"
                        :acknowledged_at   acked-at
                        :acknowledged_by   (mt/user->id :rasta)
                        :published_at      #t "2026-03-24T00:00:00Z"
                        :updated_at        #t "2026-03-24T00:00:00Z"}]
          (matching/evaluate-advisory! advisory)
          (let [reloaded (t2/select-one :model/SecurityAdvisory :id (:id advisory))]
            (is (= :active (:match_status reloaded)))
            (is (= (t/instant acked-at) (t/instant (:acknowledged_at reloaded))))
            (is (= (mt/user->id :rasta) (:acknowledged_by reloaded))))))
      (testing "unacked advisory transitioning to :active is unaffected by reactivation logic"
        (mt/with-temp [:model/SecurityAdvisory advisory
                       {:advisory_id       "SC-REACT-UNACKED"
                        :severity          "high"
                        :title             "Test"
                        :description       "Test"
                        :remediation       "Upgrade"
                        :affected_versions [{:min "0.1.0" :fixed "1.999.0"}]
                        :matching_query    {:default {:select [1] :from [:core_user] :limit 1}}
                        :match_status      "not_affected"
                        :published_at      #t "2026-03-24T00:00:00Z"
                        :updated_at        #t "2026-03-24T00:00:00Z"}]
          (matching/evaluate-advisory! advisory)
          (let [reloaded (t2/select-one :model/SecurityAdvisory :id (:id advisory))]
            (is (= :active (:match_status reloaded)))
            (is (nil? (:acknowledged_at reloaded)))))))))

(deftest evaluate-all-advisories!-test
  (with-redefs [config/mb-version-info {:tag "v1.55.0"}]
    (mt/with-temp [:model/SecurityAdvisory _active
                   {:advisory_id       "SC-EVAL-001"
                    :severity          "high"
                    :title             "Active advisory"
                    :description       "Test"
                    :remediation       "Upgrade"
                    :affected_versions [{:min "0.1.0" :fixed "1.999.0"}]
                    :matching_query    {:default {:select [1] :from [:core_user] :limit 1}}
                    :match_status      "not_affected"
                    :published_at      #t "2026-03-24T00:00:00Z"
                    :updated_at        #t "2026-03-24T00:00:00Z"}
                   :model/SecurityAdvisory _not-affected
                   {:advisory_id       "SC-EVAL-002"
                    :severity          "medium"
                    :title             "Not affected advisory"
                    :description       "Test"
                    :remediation       "Upgrade"
                    :affected_versions [{:min "0.1.0" :fixed "1.999.0"}]
                    :matching_query    {:default {:select [1] :from [:core_user]
                                                  :where [:= :email "nonexistent@example.com"] :limit 1}}
                    :match_status      "not_affected"
                    :published_at      #t "2026-03-24T00:00:00Z"
                    :updated_at        #t "2026-03-24T00:00:00Z"}
                   :model/SecurityAdvisory _erroring
                   {:advisory_id       "SC-EVAL-003"
                    :severity          "low"
                    :title             "Erroring advisory"
                    :description       "Test"
                    :remediation       "Upgrade"
                    :affected_versions [{:min "0.1.0" :fixed "1.999.0"}]
                    :matching_query    {:default {:select [1] :from [:nonexistent_table] :limit 1}}
                    :match_status      "not_affected"
                    :published_at      #t "2026-03-24T00:00:00Z"
                    :updated_at        #t "2026-03-24T00:00:00Z"}]
      (matching/evaluate-all-advisories!)
      (let [fetch (fn [id] (t2/select-one :model/SecurityAdvisory :advisory_id id))
            past #t "2020-01-01T00:00:00Z"]
        (testing "each advisory gets the correct status and timestamp"
          (is (=? {:match_status      :active
                   :last_evaluated_at some?}
                  (fetch "SC-EVAL-001")))
          (is (=? {:match_status      :not_affected
                   :last_evaluated_at some?}
                  (fetch "SC-EVAL-002")))
          (is (=? {:match_status      :error
                   :last_evaluated_at some?}
                  (fetch "SC-EVAL-003"))))
        (testing "acknowledged + active advisories are still re-evaluated"
          (t2/update! :model/SecurityAdvisory {:advisory_id "SC-EVAL-001"}
                      {:acknowledged_at (mi/now) :acknowledged_by (mt/user->id :rasta)
                       :last_evaluated_at past})
          (matching/evaluate-all-advisories!)
          (is (not= past (:last_evaluated_at (fetch "SC-EVAL-001")))))
        (testing "acknowledged + not_affected + in-range advisories are still re-evaluated"
          (t2/update! :model/SecurityAdvisory {:advisory_id "SC-EVAL-002"}
                      {:acknowledged_at (mi/now) :acknowledged_by (mt/user->id :rasta)
                       :last_evaluated_at past})
          (matching/evaluate-all-advisories!)
          (is (not= past (:last_evaluated_at (fetch "SC-EVAL-002")))))
        (testing "acknowledged + error advisories are still re-evaluated"
          (t2/update! :model/SecurityAdvisory {:advisory_id "SC-EVAL-003"}
                      {:acknowledged_at (mi/now) :acknowledged_by (mt/user->id :rasta)
                       :last_evaluated_at past})
          (matching/evaluate-all-advisories!)
          (is (not= past (:last_evaluated_at (fetch "SC-EVAL-003")))))))
    (testing "acknowledged + terminal + out-of-range advisories are skipped (version-range opt)"
      (let [past #t "2020-01-01T00:00:00Z"]
        (mt/with-temp [:model/SecurityAdvisory _resolved
                       {:advisory_id       "SC-EVAL-OOR-001"
                        :severity          "high"
                        :title             "Out-of-range resolved"
                        :description       "Test"
                        :remediation       "Upgrade"
                        :affected_versions [{:min "0.0.1" :fixed "0.0.2"}]
                        ;; would error if executed — proves the short-circuit avoids the query
                        :matching_query    {:default {:select [1] :from [:nonexistent_table] :limit 1}}
                        :match_status      "resolved"
                        :acknowledged_at   (mi/now)
                        :acknowledged_by   (mt/user->id :rasta)
                        :last_evaluated_at past
                        :published_at      #t "2026-03-24T00:00:00Z"
                        :updated_at        #t "2026-03-24T00:00:00Z"}
                       :model/SecurityAdvisory _not-affected
                       {:advisory_id       "SC-EVAL-OOR-002"
                        :severity          "low"
                        :title             "Out-of-range not_affected"
                        :description       "Test"
                        :remediation       "Upgrade"
                        :affected_versions [{:min "0.0.1" :fixed "0.0.2"}]
                        :matching_query    {:default {:select [1] :from [:nonexistent_table] :limit 1}}
                        :match_status      "not_affected"
                        :acknowledged_at   (mi/now)
                        :acknowledged_by   (mt/user->id :rasta)
                        :last_evaluated_at past
                        :published_at      #t "2026-03-24T00:00:00Z"
                        :updated_at        #t "2026-03-24T00:00:00Z"}]
          (matching/evaluate-all-advisories!)
          (let [fetch (fn [id] (t2/select-one :model/SecurityAdvisory :advisory_id id))]
            (is (= (t/instant past) (t/instant (:last_evaluated_at (fetch "SC-EVAL-OOR-001")))))
            (is (= :resolved (:match_status (fetch "SC-EVAL-OOR-001"))))
            (is (= (t/instant past) (t/instant (:last_evaluated_at (fetch "SC-EVAL-OOR-002")))))
            (is (= :not_affected (:match_status (fetch "SC-EVAL-OOR-002"))))))))))

(deftest evaluate-all-advisories!-exception-test
  (testing "when evaluating an advisory throws, the version check still decides (GDGT-3584)"
    (let [advisory (fn [advisory-id ranges]
                     {:advisory_id       advisory-id
                      :severity          "high"
                      :title             "Throwing advisory"
                      :description       "Test"
                      :remediation       "Upgrade"
                      :affected_versions ranges
                      :matching_query    {:default {:select [1] :from [:core_user] :limit 1}}
                      :match_status      "active"
                      :published_at      #t "2026-03-24T00:00:00Z"
                      :updated_at        #t "2026-03-24T00:00:00Z"})]
      (mt/with-temp [:model/SecurityAdvisory out (advisory "SC-3584-THROW-OUT" [{:min "1.65.0" :fixed "1.65.6"}])
                     :model/SecurityAdvisory in  (advisory "SC-3584-THROW-IN" [{:min "1.65.0" :fixed "1.65.9"}])]
        (let [status (fn [id] (t2/select-one-fn :match_status :model/SecurityAdvisory :advisory_id id))]
          (mt/with-dynamic-fn-redefs [security-center.db/advisories-reducible (constantly [out in])
                                      matching/evaluate-advisory!             (fn [_ _] (throw (Exception. "boom")))]
            (with-redefs [config/mb-version-info {:tag "v1.65.8"}]
              (matching/evaluate-all-advisories!)
              (is (= :not_affected (status "SC-3584-THROW-OUT")))
              (is (= :error (status "SC-3584-THROW-IN"))))
            (testing "an unparseable version cannot rule out either advisory"
              (with-redefs [config/mb-version-info {:tag "vUNKNOWN"}]
                (matching/evaluate-all-advisories!)
                (is (= :error (status "SC-3584-THROW-OUT")))
                (is (= :error (status "SC-3584-THROW-IN")))))))))))

(deftest evaluate-all-advisories!-malformed-ranges-test
  (testing "an advisory whose ranges make the version check throw does not stop the evaluation of the next one"
    (let [advisory (fn [advisory-id ranges]
                     {:advisory_id       advisory-id
                      :severity          "high"
                      :title             "Test"
                      :description       "Test"
                      :remediation       "Upgrade"
                      :affected_versions ranges
                      :matching_query    nil
                      :match_status      "unknown"
                      :published_at      #t "2026-03-24T00:00:00Z"
                      :updated_at        #t "2026-03-24T00:00:00Z"})]
      (mt/with-temp [:model/SecurityAdvisory bad  (advisory "SC-MALFORMED-BAD" [{:min 165 :fixed "1.65.6"}])
                     :model/SecurityAdvisory good (advisory "SC-MALFORMED-GOOD" [{:min "1.65.0" :fixed "1.65.6"}])]
        (let [status (fn [id] (t2/select-one-fn :match_status :model/SecurityAdvisory :advisory_id id))]
          (with-redefs [config/mb-version-info {:tag "v1.65.5"}]
            (testing "without the malformed advisory, the well-formed one is evaluated"
              (mt/with-dynamic-fn-redefs [security-center.db/advisories-reducible (constantly [good])]
                (matching/evaluate-all-advisories!)
                (is (= :active (status "SC-MALFORMED-GOOD")))))
            (t2/update! :model/SecurityAdvisory :id (:id good) {:match_status "unknown"})
            (testing "after the malformed advisory, the well-formed one is still evaluated"
              (mt/with-dynamic-fn-redefs [security-center.db/advisories-reducible (constantly [bad good])]
                (is (nil? (matching/evaluate-all-advisories!)))
                (is (= :active (status "SC-MALFORMED-GOOD")))))))))))
