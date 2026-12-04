(ns metabase.driver.util-test
  (:require
   [clj-http.client :as http]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.auth-provider.core :as auth-provider]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver.h2 :as h2]
   [metabase.driver.impl :as driver.impl]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.util :as driver.u]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.settings.core :as setting]
   [metabase.startup.core :as startup]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.snake-hating-map :as snake-hating-map]
   [toucan2.core :as t2])
  (:import
   (java.sql SQLException)
   (javax.net.ssl SSLSocketFactory)))

(comment h2/keep-me)

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :plugins :test-drivers))

(deftest ^:parallel generate-identity-store-test
  (testing "proper key and cert files are read"
    (let [key-string (-> "ssl/mongo/metabase.key" io/resource slurp)
          key-passw "passw"
          cert-string (-> "ssl/mongo/metabase.crt" io/resource slurp)
          key-store (driver.u/generate-identity-store key-string key-passw cert-string)
          [alias & alien-aliases] (-> key-store .aliases enumeration-seq)]
      (is (string? alias))
      (is (str/ends-with? alias "cn=localhost,ou=metabase,o=metabase inc.,l=san francisco,st=ca,c=us"))
      (is (empty? alien-aliases))
      (is (some? (.getCertificate key-store alias)))
      (is (some? (.getKey key-store alias (char-array key-passw)))))))

;; if the CA certificate (ca.pem) used in this test is regenerated,
;; you'll need to update this DN
(def ^:private test-ca-dn
  "ou=www,o=someone,l=seattle,st=washington,c=us")

;; if the server certificate (server.pem) used in this test is regenerated,
;; you'll need to update this DN
(def ^:private test-server-dn
  "cn=server.local,ou=www,o=someone,l=seattle,st=washington,c=us")

(deftest ^:parallel generate-trust-store-test
  (testing "a proper CA file is read"
    (let [cert-string (slurp "./test_resources/ssl/ca.pem")
          keystore (driver.u/generate-trust-store cert-string)]
      (is (true? (.containsAlias keystore test-ca-dn)))))
  (testing "bad cert provided"
    (is (thrown? java.security.cert.CertificateException
                 (driver.u/generate-trust-store "fooobar"))))
  (testing "multiple certs are read"
    (let [cert-string (str (slurp "./test_resources/ssl/ca.pem")
                           (slurp "./test_resources/ssl/server.pem"))
          keystore (driver.u/generate-trust-store cert-string)]
      (is (.containsAlias keystore test-server-dn))
      (is (.containsAlias keystore test-ca-dn))))
  (testing "can create SocketFactory for CA cert"
    ;; this is a tough method to test - the resulting `SSLSocketFactory`
    ;; doesn't have any public members to access the underlying `KeyStore`
    ;; so the best we can do is make sure it doesn't throw anything on
    ;; execution
    (is (instance? javax.net.ssl.SSLSocketFactory
                   (driver.u/ssl-socket-factory :trust-cert (slurp "./test_resources/ssl/ca.pem"))))))

(deftest ^:parallel ssl-socket-factory-test
  (testing "can create socket factory from identity and trust info"
    (is (instance? SSLSocketFactory
                   (driver.u/ssl-socket-factory
                    :private-key (-> "ssl/mongo/metabase.key" io/resource slurp)
                    :password "passw"
                    :own-cert (-> "ssl/mongo/metabase.crt" io/resource slurp)
                    :trust-cert (-> "ssl/mongo/metaca.crt" io/resource slurp)))))
  (testing "can create socket factory from just trust info"
    (is (instance? SSLSocketFactory
                   (driver.u/ssl-socket-factory
                    :trust-cert (-> "ssl/mongo/metaca.crt" io/resource slurp)))))
  (testing "can create socket factory from just identity info"
    (is (instance? SSLSocketFactory
                   (driver.u/ssl-socket-factory
                    :private-key (-> "ssl/mongo/metabase.key" io/resource slurp)
                    :password "passw"
                    :own-cert (-> "ssl/mongo/metabase.crt" io/resource slurp))))))

(deftest connection-props-server->client-test
  (testing "connection-props-server->client works as expected for secret types"
    (doseq [[expected is-hosted?] [[[{:name "host"}
                                     {:name        "password-value"
                                      :type        "password"
                                      :placeholder "foo"
                                      :required    false}
                                     {:name "ssl"}
                                     {:name "use-keystore"
                                      :visible-if  {"ssl" true}}
                                     {:name         "keystore-password-value"
                                      :display-name "Keystore Password",
                                      :type         "password",
                                      :required     false,
                                      :visible-if   {"use-keystore" true
                                                     ;; this should have been filled in as a transitive dependency
                                                     "ssl"          true}}
                                     {:name         "keystore-options"
                                      :display-name "Keystore"
                                      :options      [{:name  "Local file path"
                                                      :value "local"}
                                                     {:name  "Uploaded file path"
                                                      :value "uploaded"}]
                                      :type         "select"
                                      :default      "local"
                                      :visible-if   {"use-keystore" true
                                                     "ssl"          true}}
                                     {:name                 "keystore-value"
                                      :type                 "textFile"
                                      :treat-before-posting "base64"
                                      :visible-if           {"keystore-options" "uploaded"}}
                                     {:name        "keystore-path"
                                      :type        "string"
                                      :visible-if  {"keystore-options" "local"
                                                    "use-keystore" true
                                                    "ssl"          true}}]
                                    false]
                                   [[{:name "host"}
                                     {:name        "password-value"
                                      :type        "password"
                                      :placeholder "foo"
                                      :required    false}
                                     {:name "ssl"}
                                     {:name "use-keystore"
                                      :visible-if  {"ssl" true}}
                                     {:name         "keystore-password-value"
                                      :display-name "Keystore Password"
                                      :type         "password"
                                      :required     false
                                      :visible-if   {"use-keystore" true}}
                                     {:name                 "keystore-value"
                                      :type                 "textFile"
                                      :treat-before-posting "base64"
                                      :visible-if           {"use-keystore" true}}]
                                    true]]]
      (testing (str " with is-hosted? " is-hosted?)
        (mt/with-premium-features (if is-hosted? #{:hosting} #{})
          (let [client-conn-props (-> (driver.u/available-drivers-info) ; this calls connection-props-server->client
                                      :secret-test-driver
                                      :details-fields)]
            (is (= expected (mt/select-keys-sequentially expected client-conn-props)))))))
    (testing "connection-props-server->client works as expected for info field types"
      (testing "info fields with placeholder defined are unmodified"
        (is (= [{:name "test", :type :info, :placeholder "placeholder"}]
               (driver.u/connection-props-server->client
                nil
                [{:name "test", :type :info, :placeholder "placeholder"}]))))
      (testing "info fields with getter defined invoke the getter to generate the placeholder"
        (is (= [{:name "test", :type :info, :placeholder "placeholder"}]
               (driver.u/connection-props-server->client
                nil
                [{:name "test", :type :info, :getter (constantly "placeholder")}]))))
      (testing "info fields are omitted if getter returns nil, a non-string value, or throws an exception"
        (is (= []
               (driver.u/connection-props-server->client
                nil
                [{:name "test", :type :info, :getter (constantly nil)}])))
        (is (= []
               (driver.u/connection-props-server->client
                nil
                [{:name "test", :type :info, :getter (constantly 0)}])))
        (is (= []
               (driver.u/connection-props-server->client
                nil
                [{:name "test", :type :info, :getter #(throw (Exception. "test error"))}])))
        (is (= []
               (driver.u/connection-props-server->client
                nil
                [{:name "test", :type :info}])))))))

(deftest connection-props-server->client-hidden-when-hosted-test
  (let [prop   {:name    "auth-mode"
                :type    "select"
                :options [{:name "Local"   :value "local"}
                          {:name "Ambient" :value "ambient" :hidden-when-hosted true}]}
        strip  #(-> (driver.u/connection-props-server->client nil [prop]) first :options (->> (mapv :value)))]
    (testing "On Metabase Cloud, options tagged :hidden-when-hosted are stripped from the client payload."
      (mt/with-premium-features #{:hosting}
        (is (= ["local"] (strip)))))
    (testing "Off Metabase Cloud, every option passes through unchanged."
      (mt/with-premium-features #{}
        (is (= ["local" "ambient"] (strip))))))
  (testing "Group fields recurse: a tagged option inside a nested :group field is stripped on hosted."
    (let [prop  {:type   :group
                 :fields [{:name    "nested"
                           :type    "select"
                           :options [{:name "ok"    :value "ok"}
                                     {:name "nope"  :value "nope" :hidden-when-hosted true}]}]}]
      (mt/with-premium-features #{:hosting}
        (is (= ["ok"]
               (-> (driver.u/connection-props-server->client nil [prop])
                   first :fields first :options (->> (mapv :value)))))))))

(deftest ^:parallel connection-props-server->client-schema-filters-test
  (testing "connection-props-server->client works as expected for the schema-filters type"
    (is (= [{:name "first-prop"}
            {:default      "all"
             :display-name "Schemas"
             :name         "my-schema-filters-type"
             :options      [{:name  "All" :value "all"}
                            {:name  "Only these..." :value "inclusion"}
                            {:name  "All except..." :value "exclusion"}]
             :type         "select"}
            {:name        "my-schema-filters-patterns"
             :placeholder "E.x. public,auth*"
             :description "Comma separated names of schemas that should appear in Metabase"
             :helper-text "You can use patterns like \"auth*\" to match multiple schemas"
             :type        "text"
             :visible-if  {"my-schema-filters-type" "inclusion"}
             :required    true}
            {:name        "my-schema-filters-patterns"
             :placeholder "E.x. public,auth*"
             :description "Comma separated names of schemas that should NOT appear in Metabase"
             :helper-text "You can use patterns like \"auth*\" to match multiple schemas"
             :type        "text"
             :visible-if  {"my-schema-filters-type" "exclusion"}
             :required    true}
            {:name "last-prop"}]
           (driver.u/connection-props-server->client
            nil
            [{:name "first-prop"}
             {:name         "my-schema-filters"
              :type         :schema-filters
              :display-name "Schemas"}
             {:name "last-prop"}])))))

(deftest ^:parallel resolve-transitive-visible-if-test
  (testing "resolve-transitive-visible-if resolves transitive dependencies"
    (let [a {:name "prop-a"}, b {:name "prop-b" :visible-if {:prop-a true}}, c {:name "prop-c" :visible-if {:prop-b true}}, props-by-name {"prop-a" a, "prop-b" b, "prop-c" c}]
      (testing "property with no visible-if remains unchanged"
        (is (= a
               (#'driver.u/resolve-transitive-visible-if
                a
                props-by-name
                :test-driver))))
      (testing "property with single-level visible-if is preserved"
        (is (= b
               (#'driver.u/resolve-transitive-visible-if
                b
                props-by-name
                :test-driver))))
      (testing "property with transitive visible-if includes all dependencies"
        (is (= {:name "prop-c" :visible-if {:prop-b true
                                            :prop-a true}}
               (#'driver.u/resolve-transitive-visible-if
                c
                props-by-name
                :test-driver)))))))

(deftest ^:parallel resolve-transitive-visible-if-test-2
  (testing "empty visible-if is removed"
    (is (= {:name "prop-x"}
           (#'driver.u/resolve-transitive-visible-if
            {:name "prop-x" :visible-if {}}
            {}
            :test-driver)))))

(deftest ^:parallel resolve-transitive-visible-if-test-3
  (testing "dependencies on non-existent properties are kept (not filtered)"
    (let [props-by-name {"prop-a" {:name "prop-a"}}]
      (is (= {:name "prop-b" :visible-if {:non-existent-prop true}}
             (#'driver.u/resolve-transitive-visible-if
              {:name "prop-b" :visible-if {:non-existent-prop true}}
              props-by-name
              :test-driver))))))

(deftest ^:parallel resolve-transitive-visible-if-test-4
  (testing "false dependencies (from removed :checked-section) are filtered out"
    (let [props-by-name {"prop-a" {:name "prop-a"}}]
      (is (= {:name "prop-b" :visible-if {:prop-a true}}
             (#'driver.u/resolve-transitive-visible-if
              {:name "prop-b" :visible-if {:prop-a true
                                           :removed-section false}}
              props-by-name
              :test-driver))))))

(deftest ^:parallel resolve-transitive-visible-if-test-5
  (testing "multi-level transitive dependencies are fully resolved"
    (let [props-by-name {"prop-a" {:name "prop-a"}
                         "prop-b" {:name "prop-b" :visible-if {:prop-a true}}
                         "prop-c" {:name "prop-c" :visible-if {:prop-b true}}
                         "prop-d" {:name "prop-d" :visible-if {:prop-c true}}}]
      (is (= {:name "prop-d" :visible-if {:prop-c true
                                          :prop-b true
                                          :prop-a true}}
             (#'driver.u/resolve-transitive-visible-if
              {:name "prop-d" :visible-if {:prop-c true}}
              props-by-name
              :test-driver))))))

(deftest ^:parallel resolve-transitive-visible-if-test-6
  (testing "cycle detection throws exception with appropriate error data"
    (let [props-by-name {"prop-a" {:name "prop-a" :visible-if {:prop-c true}}
                         "prop-b" {:name "prop-b" :visible-if {:prop-a true}}
                         "prop-c" {:name "prop-c" :visible-if {:prop-b true}}}]
      (try
        (#'driver.u/resolve-transitive-visible-if
         {:name "prop-a" :visible-if {:prop-c true}}
         props-by-name
         :test-driver)
        (is false "Should have thrown an exception")
        (catch clojure.lang.ExceptionInfo e
          (is (str/includes? (ex-message e) "Cycle detected"))
          (is (= :test-driver (:driver (ex-data e))))
          (is (= :driver (:type (ex-data e))))
          (is (set? (:cyclic-visible-ifs (ex-data e)))))))))

(deftest ^:parallel collect-all-props-by-name-test
  (testing "collect-all-props-by-name flattens nested groups"
    (testing "flat properties without groups"
      (let [props [{:name "prop-a"} {:name "prop-b"}]]
        (is (= {"prop-a" {:name "prop-a"}
                "prop-b" {:name "prop-b"}}
               (#'driver.u/collect-all-props-by-name props)))))
    (testing "single group with nested fields"
      (let [props [{:name "top-level"}
                   {:type :group
                    :container-style ["grid" "1fr 1fr"]
                    :fields [{:name "nested-1"}
                             {:name "nested-2"}]}]]
        (is (= {"top-level" {:name "top-level"}
                "nested-1" {:name "nested-1"}
                "nested-2" {:name "nested-2"}}
               (#'driver.u/collect-all-props-by-name props)))))
    (testing "deeply nested groups"
      (let [props [{:name "top"}
                   {:type :group
                    :fields [{:name "level-1"}
                             {:type :group
                              :fields [{:name "level-2"}
                                       {:name "level-2-b"}]}]}]]
        (is (= {"top" {:name "top"}
                "level-1" {:name "level-1"}
                "level-2" {:name "level-2"}
                "level-2-b" {:name "level-2-b"}}
               (#'driver.u/collect-all-props-by-name props)))))
    (testing "properties without names are skipped"
      (let [props [{:name "has-name"}
                   {:type :info :placeholder "no name"}]]
        (is (= {"has-name" {:name "has-name"}}
               (#'driver.u/collect-all-props-by-name props)))))))

(deftest ^:parallel resolve-transitive-visible-if-recursive-test
  (testing "resolve-transitive-visible-if-recursive handles groups"
    (testing "simple group structure is preserved"
      (let [props-by-name {"field-a" {:name "field-a"}}
            group {:type :group
                   :container-style ["grid" "1fr"]
                   :fields [{:name "nested-field"}]}]
        (is (= {:type :group
                :container-style ["grid" "1fr"]
                :fields [{:name "nested-field"}]}
               (#'driver.u/resolve-transitive-visible-if-recursive
                group
                props-by-name
                :test-driver)))))
    (testing "nested field with transitive dependency"
      (let [props-by-name {"field-a" {:name "field-a"}
                           "field-b" {:name "field-b" :visible-if {:field-a true}}
                           "nested" {:name "nested" :visible-if {:field-b true}}}
            group {:type :group
                   :fields [{:name "nested" :visible-if {:field-b true}}]}]
        (is (= {:type :group
                :fields [{:name "nested" :visible-if {:field-b true
                                                      :field-a true}}]}
               (#'driver.u/resolve-transitive-visible-if-recursive
                group
                props-by-name
                :test-driver)))))
    (testing "top-level field depending on nested field"
      (let [props-by-name {"nested-a" {:name "nested-a"}
                           "nested-b" {:name "nested-b" :visible-if {:nested-a true}}}
            prop {:name "top-level" :visible-if {:nested-b true}}]
        (is (= {:name "top-level" :visible-if {:nested-b true
                                               :nested-a true}}
               (#'driver.u/resolve-transitive-visible-if-recursive
                prop
                props-by-name
                :test-driver)))))))

(deftest ^:parallel connection-props-server->client-with-groups-test
  (testing "connection-props-server->client handles transitive dependencies across group boundaries"
    (testing "top-level field depends on nested field"
      (let [props [{:type :group
                    :fields [{:name "nested-field"}]}
                   {:name "top-field" :visible-if {:nested-field true}}]
            result (driver.u/connection-props-server->client :test-driver props)]
        (is (= 2 (count result)))
        (is (= :group (:type (first result))))
        (is (= {:name "top-field" :visible-if {:nested-field true}}
               (second result)))))
    (testing "nested field depends on top-level field with transitive chain"
      (let [props [{:name "field-a"}
                   {:name "field-b" :visible-if {:field-a true}}
                   {:type :group
                    :container-style ["grid" "1fr"]
                    :fields [{:name "nested" :visible-if {:field-b true}}]}]
            result (driver.u/connection-props-server->client :test-driver props)]
        (is (= 3 (count result)))
        ;; Check that the nested field has transitive dependencies resolved
        (let [group (nth result 2)
              nested-field (first (:fields group))]
          (is (= {:field-b true :field-a true}
                 (:visible-if nested-field))))))
    (testing "deeply nested groups with cross-boundary dependencies"
      (let [props [{:name "root-field"}
                   {:type :group
                    :fields [{:name "level-1" :visible-if {:root-field true}}
                             {:type :group
                              :fields [{:name "level-2" :visible-if {:level-1 true}}]}]}]
            result (driver.u/connection-props-server->client :test-driver props)
            outer-group (second result)
            inner-group (second (:fields outer-group))
            level-2-field (first (:fields inner-group))]
        (is (= {:level-1 true :root-field true}
               (:visible-if level-2-field)))))))

(deftest ^:parallel connection-props-server->client-detect-cycles-test
  (testing "connection-props-server->client detects cycles in visible-if dependencies"
    (let [fake-props [{:name "prop-a", :visible-if {:prop-c true}}
                      {:name "prop-b", :visible-if {:prop-a true}}
                      {:name "prop-c", :visible-if {:prop-b true}}]]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Cycle detected"
           (driver.u/connection-props-server->client :fake-cyclic-driver fake-props))))))

(deftest ^:parallel semantic-version-gte-test
  (testing "semantic-version-gte works as expected"
    (are [x y] (driver.u/semantic-version-gte x y)
      [5 0]   [4 0]
      [5 0 1] [4 0]
      [5 0]   [4 0 1]
      [5 0]   [4 1]
      [4 1]   [4 1]
      [4 1]   [4]
      [4]     [4]
      [4]     [4 0 0])
    (are [x y] (not (driver.u/semantic-version-gte x y))
      [3]     [4]
      [4]     [4 1]
      [4 0]   [4 0 1]
      [4 0 1] [4 1]
      [3 9]   [4 0]
      [3 1]   [4])))

(deftest ^:parallel mark-h2-superseded-test
  (testing "H2 should have :superseded-by set so it doesn't show up in the list of available drivers in the UI DB edit forms"
    (is (=? {:driver-name "H2", :superseded-by :deprecated}
            (:h2 (driver.u/available-drivers-info))))))

(deftest ^:parallel database-id->driver-use-qp-store-test
  (qp.store/with-metadata-provider (lib.tu/mock-metadata-provider
                                    {:database (assoc meta/database :id Integer/MAX_VALUE, :engine :wow)})
    (is (= :wow
           (driver.u/database->driver Integer/MAX_VALUE)))))

(deftest supports?-failure-test
  (let [fake-test-db (mt/db)]
    (testing "supports? returns false when `driver/database-supports?` throws an exception"
      (with-redefs [driver/database-supports? (fn [_ _ _] (throw (Exception. "test exception message")))]
        (let [db      (assoc fake-test-db :name (mt/random-name))
              feature (keyword (name (ns-name *ns*)) (mt/random-name))]
          (mt/with-log-messages-for-level [log-messages [metabase.driver.util :error]]
            (is (false? (driver.u/supports? :test-driver feature db)))
            (is (some (fn [{:keys [level message]}]
                        (and (= level :error)
                             (= message (u/format-color 'red "Failed to check feature '%s' for database %s: %s"
                                                        (u/qualified-name feature)
                                                        (:id db)
                                                        "test exception message"))))
                      (log-messages)))))))))

(deftest supports?-failure-test-2
  (let [fake-test-db (mt/db)]
    (binding [driver.u/*memoize-supports?* true]
      (testing "supports? returns false when `driver/database-supports?` takes longer than the timeout"
        (let [db      (assoc fake-test-db :name (mt/random-name))
              feature (keyword (name (ns-name *ns*)) (mt/random-name))]
          (with-redefs [driver.u/supports?-timeout-ms 100
                        driver/database-supports? (fn [_ _ _] (Thread/sleep 200) true)]
            (mt/with-log-messages-for-level [log-messages [metabase.driver.util :error]]
              (is (false? (driver.u/supports? :test-driver feature db)))
              (is (some (fn [{:keys [level message]}]
                          (and (= level :error)
                               (= message (u/format-color 'red "Failed to check feature '%s' for database %s: %s"
                                                          (u/qualified-name feature)
                                                          (:id db)
                                                          "Timed out after 100.0 ms"))))
                        (log-messages)))))
          (testing "we memoize the results for the same database, so we don't log the error again"
            (mt/with-log-messages-for-level [log-messages [metabase.driver.util :error]]
              (is (false? (driver.u/supports? :test-driver feature db)))
              (is (= []
                     (log-messages))))))))))

(deftest features-batched-matches-per-feature-test
  (testing "bounding the whole scan instead of each check does not change which features come back"
    (let [db (driver.u/ensure-lib-database (mt/db))]
      (is (= (#'driver.u/features* :h2 db)
             (#'driver.u/features-batched* :h2 db))))))

(deftest features-batched-falls-back-when-budget-blown-test
  (testing "a blown batch budget falls back to the per-feature path instead of throwing or truncating"
    (let [db (driver.u/ensure-lib-database (mt/db))]
      ;; Each check is slow enough that the whole scan overruns the batch budget, but far short of the
      ;; per-feature timeout, so the fallback path answers every feature rather than degrading to false.
      (with-redefs [driver.u/features-timeout-ms (constantly 5)
                    driver/database-supports? (fn [_ _ _] (Thread/sleep 1) true)]
        (let [expected (#'driver.u/features* :h2 db)]
          (is (seq expected) "the fallback has to return a real feature set for this comparison to mean anything")
          (is (= expected
                 (#'driver.u/features-batched* :h2 db))))))))

(deftest sqlite-in-available-drivers
  (with-redefs [driver.impl/hierarchy (->  (derive (make-hierarchy) :sqlite :metabase.driver/driver)
                                           (derive :sqlite :metabase.driver.impl/concrete))]
    (testing "includes sqlite in non-hosted environment"
      (is (contains? (driver.u/available-drivers) :sqlite)))
    (mt/with-premium-features #{:hosting}
      (testing "include sqlite in hosted environment"
        (is (contains? (driver.u/available-drivers) :sqlite))))))

(deftest sqlite-creatable-engine-test
  (testing "sqlite is always present in the engines info (the FE needs its metadata for the bundled Sample Database)"
    (testing "and is creatable off hosted Metabase"
      (mt/with-premium-features #{}
        (is (true? (get-in (driver.u/available-drivers-info) [:sqlite :creatable?])))))
    (testing "but is marked not creatable on hosted Metabase, while staying in the map"
      (mt/with-premium-features #{:hosting}
        (is (contains? (driver.u/available-drivers-info) :sqlite))
        (is (false? (get-in (driver.u/available-drivers-info) [:sqlite :creatable?])))
        (testing "other warehouse engines stay creatable"
          (is (true? (get-in (driver.u/available-drivers-info) [:postgres :creatable?]))))))))

(deftest ^:parallel process-connection-prop-test
  (testing "process-connection-prop handles different property types"
    (testing ":info type with getter function"
      (let [info-prop {:name "test-info"
                       :type :info
                       :getter (constantly "Test message")}
            result (#'driver.u/process-connection-prop info-prop)]
        (is (= 1 (count result)))
        (is (= "Test message" (:placeholder (first result))))
        (is (nil? (:getter (first result))) "Getter should be removed after processing")))
    (testing ":info type with nil getter returns empty vector"
      (let [info-prop {:name "test-info"
                       :type :info
                       :getter (constantly nil)}
            result (#'driver.u/process-connection-prop info-prop)]
        (is (= [] result) "Should return empty vector when getter returns nil")))
    (testing "regular property passes through unchanged"
      (let [regular-prop {:name "host"
                          :type :string
                          :display-name "Host"}
            result (#'driver.u/process-connection-prop regular-prop)]
        (is (= [regular-prop] result))))
    (testing ":group type with simple fields"
      (let [group-prop {:type :group
                        :container-style ["grid"]
                        :fields [{:name "field1" :type :string}
                                 {:name "field2" :type :integer}]}
            result (#'driver.u/process-connection-prop group-prop)]
        (is (= 1 (count result)))
        (is (= :group (:type (first result))))
        (is (= 2 (count (:fields (first result)))))))
    (testing ":group type flattens vectors in :fields array"
      (let [vector-of-props [{:name "tunnel-host" :type :string}
                             {:name "tunnel-port" :type :integer}]
            group-prop {:type :group
                        :container-style ["backdrop"]
                        :fields [{:name "ssl" :type :boolean}
                                 vector-of-props]}
            result (#'driver.u/process-connection-prop group-prop)]
        (is (= 1 (count result)))
        (let [processed-group (first result)
              fields (:fields processed-group)]
          (is (= 3 (count fields)) "Vector should be flattened into 3 separate fields")
          (is (= ["ssl" "tunnel-host" "tunnel-port"] (map :name fields))))))
    (testing ":group type recursively processes :info fields"
      (let [group-prop {:type :group
                        :fields [{:name "regular" :type :string}
                                 {:name "info-field"
                                  :type :info
                                  :getter (constantly "Info message")}]}
            result (#'driver.u/process-connection-prop group-prop)]
        (is (= 1 (count result)))
        (let [fields (:fields (first result))]
          (is (= 2 (count fields)))
          (is (= "Info message" (:placeholder (second fields))))
          (is (nil? (:getter (second fields))) "Getter should be removed"))))
    (testing ":group type handles nested groups"
      (let [nested-group {:type :group
                          :fields [{:name "inner1" :type :string}
                                   {:name "inner-info"
                                    :type :info
                                    :getter (constantly "Nested info")}]}
            outer-group {:type :group
                         :fields [{:name "outer" :type :string}
                                  nested-group]}
            result (#'driver.u/process-connection-prop outer-group)]
        (is (= 1 (count result)))
        (let [outer-fields (:fields (first result))
              inner-group (second outer-fields)
              inner-fields (:fields inner-group)]
          (is (= 2 (count outer-fields)))
          (is (= :group (:type inner-group)))
          (is (= 2 (count inner-fields)))
          (is (= "Nested info" (:placeholder (second inner-fields)))))))))

(deftest connection-props-server->client-processes-nested-groups-test
  (testing "connection-props-server->client processes groups with nested fields and vectors correctly"
    (let [mock-driver :test-driver
          props [{:name "regular" :type :string}
                 {:name "top-level-info"
                  :type :info
                  :getter (constantly "Top level message")}
                 {:type :group
                  :container-style ["backdrop"]
                  :fields [{:name "ssl" :type :boolean}
                           [{:name "tunnel-host" :type :string}
                            {:name "tunnel-port" :type :integer}]
                           {:name "group-info"
                            :type :info
                            :getter (constantly "Group info message")}]}]
          result (driver.u/connection-props-server->client mock-driver props)]
      (testing "top-level :info property is processed"
        (let [top-info (first (filter #(= "top-level-info" (:name %)) result))]
          (is (some? top-info))
          (is (= "Top level message" (:placeholder top-info)))))
      (testing "group contains flattened fields"
        (let [group (first (filter #(= :group (:type %)) result))
              fields (:fields group)]
          (is (= 4 (count fields)) "Should have 4 fields: ssl, tunnel-host, tunnel-port, group-info")
          (is (= ["ssl" "tunnel-host" "tunnel-port" "group-info"] (map :name fields)))))
      (testing ":info property inside group is processed"
        (let [group (first (filter #(= :group (:type %)) result))
              group-info (first (filter #(= "group-info" (:name %)) (:fields group)))]
          (is (some? group-info))
          (is (= "Group info message" (:placeholder group-info)))
          (is (nil? (:getter group-info)) "Getter should be removed"))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                            SSRF: blocking connections to private network addresses                             |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest ^:parallel connection-hosts-test
  (testing "the default implementation picks the host out of the usual detail keys"
    (are [details expected] (= expected (set (driver/connection-hosts :sql details)))
      {}                                              #{}
      {:host "db.example.com"}                        #{"db.example.com"}
      {:host "  db.example.com  "}                    #{"db.example.com"}
      {:host ""}                                      #{}
      {:host nil}                                     #{}
      {:hostname "athena.example.com"}                #{"athena.example.com"}
      {:host "a.example.com" :hostname "b.example.com"} #{"a.example.com" "b.example.com"}))
  (testing "hosts given as URLs or host:port pairs are normalized (BigQuery, Databricks and Druid all accept these)"
    (are [details expected] (= expected (set (driver/connection-hosts :sql details)))
      {:host "https://db.example.com:8443"}           #{"db.example.com"}
      {:host "http://10.0.0.1"}                       #{"10.0.0.1"}
      {:host "db.example.com:5432"}                   #{"db.example.com"}
      {:host "[::1]:5432"}                            #{"::1"}
      {:host "::1"}                                   #{"::1"}
      {:host "https://user:pw@10.0.0.1:8443/path"}    #{"10.0.0.1"}))
  (testing "comma-separated host lists are split (Mongo accepts a replica-set list here)"
    (is (= #{"a.example.com" "b.example.com"}
           (set (driver/connection-hosts :sql {:host "a.example.com,b.example.com"}))))))

(defn- ssrf-error [thunk]
  (try (thunk) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest validate-connection-hosts!-hosted-test
  (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
    (testing "connections to non-public addresses are refused"
      (doseq [details [{:host "127.0.0.1" :port 5432}
                       {:host "localhost" :port 5432}
                       {:host "10.224.7.141" :port 5432}
                       {:host "169.254.169.254"}
                       {:host "https://192.168.0.1:8443"}]]
        (is (=? {:status-code 400}
                (ssrf-error #(driver.u/validate-connection-hosts! :postgres details)))
            (str "should be refused: " (pr-str details)))))
    (testing "the error is the same for every blocked host, so it cannot be used as a reachability oracle"
      (is (= (:message (ssrf-error #(driver.u/validate-connection-hosts! :postgres {:host "127.0.0.1"})))
             (:message (ssrf-error #(driver.u/validate-connection-hosts! :postgres {:host "10.224.7.141"}))))))
    (testing "public and unresolvable hosts are left alone"
      (doseq [details [{:host "8.8.8.8"}
                       {:host "metabase-ssrf-test.invalid"}]]
        (is (nil? (driver.u/validate-connection-hosts! :postgres details))
            (str "should be allowed: " (pr-str details)))))
    (testing "a database with no host of its own is refused: the client fills one in and connects anyway"
      ;; every `:sql-jdbc` client substitutes `localhost` for a host detail that is missing or blank, so reading only
      ;; the details would leave every port on the Metabase host reachable -- and an open one distinguishable from a
      ;; closed one -- to anybody who can add a database
      (doseq [details [{}
                       {:port 6379 :dbname "db"}
                       {:host "" :port 6379 :dbname "db"}
                       {:host "   " :port 6379 :dbname "db"}
                       {:db "/tmp/whatever.db"}]]
        (is (=? {:status-code 400}
                (ssrf-error #(driver.u/validate-connection-hosts! :postgres details)))
            (str "should be refused: " (pr-str details)))))
    (testing "a driver whose database really is a file, rather than a client with a default host, still has no host"
      (is (nil? (driver.u/validate-connection-hosts! :sqlite {:db "/tmp/whatever.db"}))))
    (testing "auth-provider URLs are fetched by Metabase itself, so they are checked too"
      (is (=? {:status-code 400}
              (ssrf-error #(driver.u/validate-connection-hosts!
                            :postgres
                            {:host "db.example.com" :use-auth-provider true :auth-provider "oauth"
                             :oauth-token-url "http://169.254.169.254/latest/meta-data/"}))))
      (is (=? {:status-code 400}
              (ssrf-error #(driver.u/validate-connection-hosts!
                            :postgres
                            {:host "db.example.com" :use-auth-provider true :auth-provider "http"
                             :http-auth-url "http://127.0.0.1:8080/token"}))))
      (testing "...but a public auth URL is fine, and the keys are ignored when the provider is off"
        (is (nil? (driver.u/validate-connection-hosts!
                   :postgres
                   {:host            "db.example.com" :use-auth-provider true
                    :oauth-token-url "https://login.example.com/token"})))
        (is (nil? (driver.u/validate-connection-hosts!
                   :postgres
                   {:host "db.example.com" :oauth-token-url "http://127.0.0.1:8080/token"})))))
    (testing "with an SSH tunnel the warehouse host is resolved by the tunnel server, so only the tunnel host matters"
      (is (nil? (driver.u/validate-connection-hosts!
                 :postgres
                 {:tunnel-enabled true :tunnel-host "bastion.example.com" :host "127.0.0.1" :port 5432})))
      (is (=? {:status-code 400}
              (ssrf-error #(driver.u/validate-connection-hosts!
                            :postgres
                            {:tunnel-enabled true :tunnel-host "127.0.0.1" :host "db.example.com"})))))))

(deftest can-connect-with-details?-refused-host-test
  (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
    (let [details {:host "127.0.0.1" :port 5432 :dbname "db"}]
      (testing "the boolean arity keeps its contract and answers `false` rather than throwing"
        ;; sync, the unhidden-table resync task, and the legacy-details migration loop all branch on this answer;
        ;; a throw from here abandons work that used to carry on to the next database or the next candidate details
        (is (false? (driver.u/can-connect-with-details? :postgres details))))
      (testing "the throwing arity reports the refusal, unhumanized"
        ;; a driver's `humanize-connection-error-message` must not get to rewrite this into something more revealing
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"^Cannot connect to a private or internal network address\.$"
                              (driver.u/can-connect-with-details? :postgres details :throw-exceptions)))))))

(deftest validate-connection-hosts!-connection-parameters-test
  ;; A JDBC client honors a host named in the connection parameters over the one in the URL it was handed -- pgjdbc
  ;; reads `host=`/`PGHOST=` from the query string -- and `:additional-options` is appended to that string verbatim.
  (testing "a host smuggled through `:additional-options` is checked, not just the `:host` detail"
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
      (doseq [opts ["host=169.254.169.254"
                    "PGHOST=127.0.0.1&ssl=false"
                    "ssl=false&host=[::1]"]]
        (is (=? {:status-code 400}
                (ssrf-error #(driver.u/validate-connection-hosts!
                              :postgres {:host "db.example.com" :port 5432 :dbname "db"
                                         :additional-options opts})))
            (str "should be refused: " (pr-str opts))))
      (testing "an SSH tunnel does not exempt them -- it rewrites the host detail, not the parameters"
        (is (=? {:status-code 400}
                (ssrf-error #(driver.u/validate-connection-hosts!
                              :postgres {:host "db.example.com" :port 5432 :dbname "db"
                                         :tunnel-enabled true :tunnel-host "bastion.example.com"
                                         :additional-options "host=169.254.169.254"})))))
      (testing "ordinary options are not mistaken for hosts"
        ;; only the parameters a driver declares in `driver/host-carrying-parameters` are resolved, so a value
        ;; that is not a host is never handed to the resolver -- and a name that happens to resolve inside the
        ;; cluster cannot refuse a database over its application name
        (is (nil? (driver.u/validate-connection-hosts!
                   :postgres {:host "db.example.com" :port 5432 :dbname "db"
                              :additional-options "loginTimeout=1&ApplicationName=localhost&ssl=false"}))))
      (testing "an undeclared parameter is still checked when its value is already an address"
        ;; a declaration that has fallen behind the client it describes is not a free pass; an IP costs no lookup
        (is (=? {:status-code 400}
                (ssrf-error #(driver.u/validate-connection-hosts!
                              :postgres {:host "db.example.com" :port 5432 :dbname "db"
                                         :additional-options "ApplicationName=169.254.169.254"}))))))))

(driver/register! ::no-tunnel-driver, :abstract? true)

(deftest validate-connection-hosts!-tunnel-details-do-not-disable-the-check-test
  (testing "a driver that ignores the tunnel details still has its own hosts checked"
    ;; `:tunnel-enabled` is only meaningful to drivers that route the connection through the tunnel. Details are
    ;; stored as an open map, so any driver's details can carry the key -- for one that ignores it (BigQuery), taking
    ;; the caller's word for it would leave the host it really connects to unchecked.
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
      (is (=? {:status-code 400}
              (ssrf-error #(driver.u/validate-connection-hosts!
                            ::no-tunnel-driver
                            {:tunnel-enabled true :tunnel-host "bastion.example.com" :host "169.254.169.254"}))))
      (testing "and the tunnel host it never contacts is not held against it"
        (is (nil? (driver.u/validate-connection-hosts!
                   ::no-tunnel-driver
                   {:tunnel-enabled true :tunnel-host "127.0.0.1" :host "db.example.com"}))))))
  (testing "drivers that do route through the tunnel are unaffected"
    (is (true? (driver/routes-connection-through-ssh-tunnel? :postgres)))
    (is (false? (driver/routes-connection-through-ssh-tunnel? ::no-tunnel-driver)))))

(driver/register! ::broken-hosts-driver, :abstract? true)

(defmethod driver/connection-hosts ::broken-hosts-driver
  [_driver _details]
  (throw (ex-info "boom" {:sensitive "should not reach the caller"})))

(deftest validate-connection-hosts!-fails-closed-test
  (testing "a driver that cannot say which hosts it would connect to is refused, not left unchecked"
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
      (is (=? {:status-code 400}
              (ssrf-error #(driver.u/validate-connection-hosts! ::broken-hosts-driver {:host "8.8.8.8"}))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"could not apply security policy"
                            (driver.u/validate-connection-hosts! ::broken-hosts-driver {:host "8.8.8.8"})))
      (testing "the underlying failure is chained for the logs but kept out of the message"
        (let [e (try (driver.u/validate-connection-hosts! ::broken-hosts-driver {:host "8.8.8.8"})
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (= "boom" (ex-message (ex-cause e))))
          (is (not (str/includes? (ex-message e) "boom")))))
      (testing "details the driver multimethod itself refuses to dispatch on fail closed the same way"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"could not apply security policy"
                              (driver.u/validate-connection-hosts!
                               :postgres
                               {:host "8.8.8.8" :connection-uri "jdbc:postgresql://127.0.0.1:5432/db"}))))))
  (testing "with the policy off no hosts are extracted at all, so a broken driver is not an error"
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "allow-all"]
      (is (nil? (driver.u/validate-connection-hosts! ::broken-hosts-driver {:host "8.8.8.8"}))))))

(deftest validate-connection-hosts!-allowed-test
  (testing "allow-private permits private networks but still rejects loopback and link-local addresses"
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "allow-private"]
      (is (nil? (driver.u/validate-connection-hosts! :postgres {:host "10.224.7.141"})))
      (is (=? {:status-code 400}
              (ssrf-error #(driver.u/validate-connection-hosts! :postgres {:host "127.0.0.1"}))))
      (is (=? {:status-code 400}
              (ssrf-error #(driver.u/validate-connection-hosts! :postgres {:host "169.254.169.254"}))))))
  (testing "allow-all permits every network -- the normal self-hosted case"
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "allow-all"]
      (is (nil? (driver.u/validate-connection-hosts! :postgres {:host "127.0.0.1" :port 5432})))
      (is (nil? (driver.u/validate-connection-hosts! :postgres {:host "10.224.7.141"}))))))

(deftest with-database-network-policy-test
  (mt/with-premium-features #{:attached-dwh}
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
      (if config/ee-available?
        (testing "the attached DWH relaxes an external-only policy to allow-private"
          (driver.u/with-database-network-policy {:is_attached_dwh true}
            (is (nil? (driver.u/validate-connection-hosts! :postgres {:host "10.224.7.141"})))
            (testing "and no further: loopback and link-local are still refused"
              (is (=? {:status-code 400}
                      (ssrf-error #(driver.u/validate-connection-hosts! :postgres {:host "127.0.0.1"}))))
              (is (=? {:status-code 400}
                      (ssrf-error #(driver.u/validate-connection-hosts! :postgres {:host "169.254.169.254"})))))))
        (testing "on an OSS build no token feature can be present, so not even the attached DWH is relaxed"
          (driver.u/with-database-network-policy {:is_attached_dwh true}
            (is (=? {:status-code 400}
                    (ssrf-error #(driver.u/validate-connection-hosts! :postgres {:host "10.224.7.141"})))))))
      (testing "an ordinary database is not relaxed"
        (driver.u/with-database-network-policy {:name "ordinary"}
          (is (=? {:status-code 400}
                  (ssrf-error #(driver.u/validate-connection-hosts! :postgres {:host "10.224.7.141"})))))))
    (testing "an explicit allow-all policy is left alone"
      (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "allow-all"]
        (driver.u/with-database-network-policy {:is_attached_dwh true}
          (is (nil? (driver.u/validate-connection-hosts! :postgres {:host "127.0.0.1"}))))))))

(deftest network-exempt-warehouse?-test
  (testing "the exemption needs both the database's attached-DWH flag and the :attached-dwh token feature"
    (mt/with-premium-features #{:attached-dwh}
      ;; the token can only carry a feature at all when EE code is available, so on an OSS build the flag confers
      ;; nothing even with the feature in the (test-stubbed) token
      (let [exempt? config/ee-available?]
        (testing "a Toucan row or config-file entry carries the flag in snake_case"
          (is (= exempt? (driver.u/network-exempt-warehouse? {:is_attached_dwh true})))
          (is (false? (driver.u/network-exempt-warehouse? {:is_attached_dwh false})))
          (is (false? (driver.u/network-exempt-warehouse? {:name "ordinary"}))))
        (testing "a Lib metadata database carries it in kebab-case, in a map that throws on snake_case lookups"
          (is (= exempt? (driver.u/network-exempt-warehouse?
                          (snake-hating-map/snake-hating-map {:lib/type :metadata/database, :is-attached-dwh true}))))
          (is (false? (driver.u/network-exempt-warehouse?
                       (snake-hating-map/snake-hating-map {:lib/type :metadata/database, :name "ordinary"})))))))
    (mt/with-premium-features #{}
      (is (false? (driver.u/network-exempt-warehouse? {:is_attached_dwh true}))))))

(deftest pool-creation-attached-dwh-network-exemption-test
  (mt/with-premium-features #{:attached-dwh}
    ;; the exemption requires the :attached-dwh token feature, which an OSS build can never have -- there the
    ;; attached DWH cannot even be written with these details (covered by the model-level tests)
    (when config/ee-available?
      (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
        (mt/with-temp [:model/Database database {:engine          :postgres
                                                 :is_attached_dwh true
                                                 :details         {:host "10.224.7.141", :port 5432, :dbname "dwh"}}]
          (try
            (testing "an attached DWH on a private address still gets a connection pool"
              ;; fetch by id so the database takes the metadata-provider path, which must carry `is-attached-dwh`
              (is (some? (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database (u/the-id database))))))
            (finally
              (sql-jdbc.conn/invalidate-pool-for-db! (:id database)))))))
    ;; write the ordinary row under allow-all, the way a formerly-lax instance would have, then flip the policy
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "allow-all"]
      (mt/with-temp [:model/Database database {:engine  :postgres
                                               :details {:host "10.224.7.141", :port 5432, :dbname "dwh"}}]
        (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
          (testing "an ordinary database with the same details is still refused at pool time"
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"private or internal network address"
                 (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database (u/the-id database)))))))))))

(deftest warehouse-allowed-networks-default-test
  (testing "self-hosted, with nothing configured, all networks are allowed"
    ;; a self-hosted warehouse on a private network is the normal case, not an attack
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks nil]
      (mt/with-premium-features #{}
        (is (= :allow-all (driver.settings/warehouse-allowed-networks)))
        (is (nil? (driver.u/validate-connection-hosts! :postgres {:host "127.0.0.1"}))))))
  (testing "hosted, with nothing configured, only public addresses are allowed"
    ;; on Metabase Cloud a warehouse is always reached across the public internet, so anything else is somebody
    ;; reaching for our own infrastructure
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks nil]
      (mt/with-premium-features #{:hosting}
        (is (= :external-only (driver.settings/warehouse-allowed-networks)))
        (is (=? {:status-code 400}
                (ssrf-error #(driver.u/validate-connection-hosts! :postgres {:host "127.0.0.1"}))))
        (is (nil? (driver.u/validate-connection-hosts! :postgres {:host "8.8.8.8"}))))))
  (testing "an explicit setting is honored on Cloud too, in either direction"
    (mt/with-premium-features #{:hosting}
      (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "allow-all"]
        (is (= :allow-all (driver.settings/warehouse-allowed-networks)))
        (is (nil? (driver.u/validate-connection-hosts! :postgres {:host "127.0.0.1"}))))
      (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "allow-private"]
        (is (= :allow-private (driver.settings/warehouse-allowed-networks))))))
  (testing "an explicit setting overrides the default"
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
      (is (= :external-only (driver.settings/warehouse-allowed-networks)))
      (is (=? {:status-code 400}
              (ssrf-error #(driver.u/validate-connection-hosts! :postgres {:host "127.0.0.1"}))))))
  (testing "an unrecognized policy is refused outright rather than silently leaving the instance on some other
           policy -- startup reads this Setting, so the instance does not come up at all"
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "unknown-policy"]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"Invalid MB_WAREHOUSE_ALLOWED_NETWORKS"
                            (driver.settings/warehouse-allowed-networks))))))

(deftest warehouse-allowed-networks-is-environment-only-test
  (testing "the policy is read from the environment only: a value that reached the setting table -- an older
           version's admin API, a serialization import, a direct write -- is ignored, not trusted"
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks nil]
      (mt/with-premium-features #{:hosting}
        (mt/with-temporary-raw-setting-values [warehouse-allowed-networks "allow-all"]
          (is (= :external-only (driver.settings/warehouse-allowed-networks)))
          (is (=? {:status-code 400}
                  (ssrf-error #(driver.u/validate-connection-hosts! :postgres {:host "127.0.0.1"}))))))))
  (testing "and the environment still wins over a stored value"
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "allow-private"]
      (mt/with-temporary-raw-setting-values [warehouse-allowed-networks "external-only"]
        (is (= :allow-private (driver.settings/warehouse-allowed-networks))))))
  (testing "nothing can write it: it is a read-only Setting"
    (is (thrown-with-msg? UnsupportedOperationException
                          #"read-only setting"
                          (setting/set! :warehouse-allowed-networks :allow-all)))))

(deftest warehouse-allowed-networks-startup-validation-test
  (testing "a policy the environment names but Metabase does not recognize stops the boot, rather than waiting
           for the first query to discover it"
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "allow-everything"]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"Invalid MB_WAREHOUSE_ALLOWED_NETWORKS"
                            (startup/def-startup-validation! ::driver.settings/warehouse-allowed-networks)))))
  (testing "a policy it does recognize lets the boot continue"
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "allow-private"]
      (is (= :allow-private
             (startup/def-startup-validation! ::driver.settings/warehouse-allowed-networks))))))

(driver/register! ::url-paths-driver, :abstract? true)

(defmethod driver/file-path-parameters ::url-paths-driver
  [_driver]
  {"sslrootcert" :read, "logPath" :write, "allowedLocalPaths" :read-write})

(driver/register! ::keystore-paths-driver, :abstract? true)

(defmethod driver/file-path-parameters ::keystore-paths-driver
  [_driver]
  {"trustStore" :read, "clientKey" :read})

(defn- path-refusal
  "The `:access` of the path refusal `thunk` throws, or nil when it throws none. Rethrows any other error, so a check
  that fails for another reason does not pass as no refusal."
  [thunk]
  (try
    (thunk)
    nil
    (catch clojure.lang.ExceptionInfo e
      (if (contains? (ex-data e) :file-path)
        (:access (ex-data e))
        (throw e)))))

(defn- refusal!
  [driver details]
  (path-refusal #(driver.u/validate-connection-file-paths! driver details)))

(deftest validate-connection-file-paths!-test
  ;; the working directory is outside both allowlists, so a value misread as a relative path is refused
  (mt/with-temp-env-var-value! [mb-readable-paths "/allowed-dir"
                                mb-writable-paths "/writable-dir"]
    (testing "a declared parameter is checked as a detail key or in `:additional-options`, in any case"
      (are [details access] (= access (refusal! ::url-paths-driver details))
        {:sslrootcert "/etc/ca.pem"}                                   :read
        {:SSLROOTCERT "/etc/ca.pem"}                                   :read
        {:additional-options "sslrootcert=/etc/ca.pem"}                :read
        {:additional-options "a=1&SslRootCert=/etc/ca.pem"}            :read
        {:additional-options "logPath=/allowed-dir/x.log"}             :write
        {:additional-options "logpath=/writable-dir/x.log"}            nil
        {:sslrootcert "/allowed-dir/ca.pem"}                           nil
        {:additional-options "sslrootcert=/allowed-dir/ca.pem&a=/etc"} nil
        {:additional-options "other=/etc/ca.pem"}                      nil
        {}                                                             nil))
    (testing "a name is matched the way `equalsIgnoreCase` matches it, as mssql-jdbc does"
      (are [options] (= :read (refusal! ::keystore-paths-driver {:additional-options options}))
        ;; `ſ` (long s) upper-cases to `S`, `ı` (dotless i) to `I`
        "encrypt=true;truſtStore=/etc/x.jks"
        "encrypt=true;clıentKey=/etc/x.pem"
        "trust_store=/etc/x.jks"))
    (testing "a percent-encoded name is matched as the client decodes it"
      ;; `%zz` is not valid percent-encoding, so the options cannot be decoded as a whole: only the name decodes
      (is (= :read (refusal! ::url-paths-driver {:additional-options "sslr%6Fotcert=/etc/ca.pem&x=%zz"}))))
    (testing "a percent-encoded value is checked as the client decodes it"
      (is (= :read (refusal! ::url-paths-driver
                             {:additional-options "sslrootcert=/allowed-dir/..%2F..%2Fetc%2Fpasswd&x=%zz"}))))
    (testing "a parameter smuggled inside another's percent-encoded value is seen"
      ;; presto-jdbc decodes the whole query string before splitting it, so `%26` is a `&` to it: this is one entry
      ;; to us and two to the client
      (is (= :read (refusal! ::url-paths-driver {:additional-options "other=a%26sslrootcert%3D%2Fetc%2Fca.pem"}))))
    (testing "a value that parses as a URL is checked as the URL reads"
      (are [value access] (= access (refusal! ::keystore-paths-driver {:additional-options (str "trustStore=" value)}))
        "file:///etc/ca.pem"                                                :read
        "file:/allowed-dir/ca.pem"                                          nil
        "file:///allowed-dir/ca.pem"                                        nil
        "file://localhost/allowed-dir/ca.pem"                               nil
        ;; any URL that reads from elsewhere than a local file is outside the allowlist
        "file://host/allowed-dir/x"                                         :read
        "http://example.com/allowed-dir/x"                                  :read
        ;; mariadb opens `/etc/passwd` as the archive; normalized as a path this is `/allowed-dir/x`
        "jar:file:/etc/passwd!/../../../../../../../../../../allowed-dir/x" :read
        ;; `URL` drops the `url:` prefix and opens `/etc/hosts`
        "url:file:/etc/hosts"                                               :read))
    (testing "each entry of a comma-separated list of paths is checked, a URL entry as the URL reads"
      (is (= :read (refusal! ::url-paths-driver {:sslrootcert "/allowed-dir/x,/etc"})))
      (is (= :read (refusal! ::url-paths-driver {:sslrootcert "/allowed-dir/x,file:///etc/passwd"}))))
    (testing "a parameter the client both reads and writes through has to be in both lists"
      (is (= :read (refusal! ::url-paths-driver {:additional-options "allowedLocalPaths=/writable-dir"})))
      (is (= :write (refusal! ::url-paths-driver {:additional-options "allowedLocalPaths=/allowed-dir"}))))
    (testing "surrounding whitespace, which a client may trim, does not hide a path"
      (is (= :read (refusal! ::url-paths-driver {:additional-options "sslrootcert= /etc/ca.pem "}))))
    (testing "every occurrence of a repeated parameter is checked, not just the last"
      (is (= :read (refusal! ::url-paths-driver
                             {:additional-options "sslrootcert=/etc/ca.pem&sslrootcert=/allowed-dir/ca.pem"}))))
    (testing "options are split on `&`, `;` and `,`, so a value is seen whichever one the client splits on"
      (are [options access] (= access (refusal! ::keystore-paths-driver {:additional-options options}))
        "a=1;trustStore=/etc/ts.jks"                    :read
        "a=1&trustStore=/etc/ts.jks"                    :read
        "a=1,trustStore=/etc/ts.jks"                    :read
        ;; to a client that does not split on `&`, the value is `/allowed-dir/a&b=/../../etc/x`
        "trustStore=/allowed-dir/a&b=/../../etc/x"      :read
        "a=1;trustStore=/allowed-dir/ts.jks"            nil))
    (testing "a brace-quoted value is read whole, separators and all"
      ;; mssql-jdbc reads `{/allowed-dir/x;/../../etc/passwd}` as one value, `/etc/passwd` once normalized
      (is (= :read (refusal! ::keystore-paths-driver
                             {:additional-options "trustStore={/allowed-dir/x;/../../../etc/passwd};a=1"})))
      (is (nil? (refusal! ::keystore-paths-driver {:additional-options "trustStore={/allowed-dir/ts.jks};a=1"}))))
    (testing "a value no path can be made of is refused with a 400"
      (is (=? {:status-code 400, :access :read}
              (try (driver.u/validate-connection-file-paths! ::url-paths-driver {:sslrootcert "/allowed-dir/x\u0000y"})
                   nil
                   (catch clojure.lang.ExceptionInfo e
                     (ex-data e))))))
    (testing "a driver that declares no parameters is not checked"
      (is (nil? (refusal! ::no-tunnel-driver {:sslrootcert "/etc/ca.pem"}))))))

(deftest validate-connection-file-paths!-relative-file-url-test
  (testing "a relative `file:` URL is read from the working directory, as `URL` reads it"
    (let [cwd (System/getProperty "user.dir")]
      (mt/with-temp-env-var-value! [mb-readable-paths cwd
                                    mb-writable-paths cwd]
        (is (= :read (refusal! ::keystore-paths-driver {:additional-options "trustStore=file:../x.jks"})))
        (is (nil? (refusal! ::keystore-paths-driver {:additional-options "trustStore=file:x.jks"})))))))

(driver/register! ::must-not-be-consulted-driver, :abstract? true)

(defmethod driver/file-path-parameters ::must-not-be-consulted-driver
  [_driver]
  (throw (ex-info "consulted the driver" {})))

(deftest validate-connection-file-paths!-skips-the-driver-when-every-path-is-allowed-test
  (testing "when every path is readable and writable nothing can be refused, so the driver is not consulted"
    (mt/with-temp-env-var-value! [mb-readable-paths "/"
                                  mb-writable-paths "/"]
      (is (nil? (driver.u/validate-connection-file-paths! ::must-not-be-consulted-driver
                                                          {:sslrootcert "/etc/ca.pem"})))))
  (testing "one restricted allowlist is enough for the check to run"
    (mt/with-temp-env-var-value! [mb-readable-paths "/allowed-dir"
                                  mb-writable-paths "/"]
      (is (= :read (refusal! ::url-paths-driver {:sslrootcert "/etc/ca.pem"}))))))

(deftest validate-connection-parameters!-checks-file-paths-test
  (testing "every caller of `validate-connection-parameters!` checks file paths too"
    (mt/with-temp-env-var-value! [mb-readable-paths "/allowed-dir"]
      (is (= :read (path-refusal #(driver.u/validate-connection-parameters!
                                   ::url-paths-driver {:additional-options "sslrootcert=/etc/ca.pem"}))))
      (is (nil? (driver.u/validate-connection-parameters!
                 ::url-paths-driver {:additional-options "sslrootcert=/allowed-dir/ca.pem"}))))))

(deftest file-paths-are-checked-before-a-connection-test-test
  (mt/with-temp-env-var-value! [mb-readable-paths "/allowed-dir"]
    (let [details {:host "localhost" :port 5432 :dbname "db" :additional-options "sslrootcert=/etc/ca.pem"}]
      (testing "a connection test"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Reading from path is disallowed"
                              (driver.u/can-connect-with-details? :postgres details true))))
      (testing "the health check, which calls `can-connect?` directly"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Reading from path is disallowed"
                              (driver/can-connect? :postgres details)))))))

(deftest file-path-parameters-checked-before-connecting-test
  ;; a Database stored before the paths were restricted (or imported, or provisioned from a config file) is refused
  ;; when its pool is created, and so is a path that only an auth provider's response sets
  (mt/with-temp-env-var-value! [mb-readable-paths "/allowed-dir"]
    (let [base       {:host "db.example.com" :port 5432 :dbname "db"}
          pool!      (fn [details]
                       (#'sql-jdbc.conn/create-pool!
                        (driver.u/ensure-lib-database (t2/instance :model/Database {:id      Integer/MAX_VALUE
                                                                                    :engine  :postgres
                                                                                    :details details}))))
          unpooled!  (fn [details]
                       (sql-jdbc.conn/with-connection-spec-for-testing-connection [_spec [:postgres details]]
                         ::reached))]
      (testing "a path in the stored details"
        (let [details (assoc base :additional-options "sslrootcert=/etc/ca.pem")]
          (testing "when a connection pool is created"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Reading from path is disallowed" (pool! details))))
          (testing "when a connection is opened outside the pools"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Reading from path is disallowed" (unpooled! details))))))
      (testing "a path that the auth provider's response sets"
        (let [details (assoc base
                             :use-auth-provider true
                             :auth-provider     "http"
                             :http-auth-url     "https://auth.example.com/token")]
          (mt/with-dynamic-fn-redefs [auth-provider/fetch-auth (constantly {:sslrootcert "/etc/ca.pem"})]
            (testing "when a connection pool is created"
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Reading from path is disallowed" (pool! details))))
            (testing "when a connection is opened outside the pools"
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Reading from path is disallowed"
                                    (unpooled! details))))))))))

(deftest url-building-details-cannot-carry-a-file-parameter-test
  (testing "a file parameter spliced into the URL through a detail is refused"
    (mt/with-temp-env-var-value! [mb-readable-paths "/allowed-dir"]
      (is (=? {:status-code 400}
              (try (driver.u/validate-connection-parameters!
                    :postgres {:host "localhost" :port 5432 :dbname "db?sslrootcert=/etc/x"})
                   nil
                   (catch clojure.lang.ExceptionInfo e
                     (ex-data e))))))))

(deftest ^:parallel normalize-connection-parameter-test
  (are [s expected] (= expected (#'driver.u/normalize-connection-parameter s))
    "testSetting"               "testsetting"
    "TEST_SETTING"              "testsetting"
    "test.setting-name+x y\tz"  "testsettingnamexyz"
    "%74est%53etting"           "testsetting"
    "%2574estSetting"           "%74estsetting"
    "te%C5%BFtSetting"          "testsetting"
    "teſtSetting"               "testsetting"
    "testSettİng"               "testsetting"
    "%"                         "%"
    "%zz%4"                     "%zz%4"
    "%C5"                       "�"
    nil                         ""))

(driver/register! ::denylist-driver, :abstract? true)

(defmethod driver/disallowed-connection-parameters ::denylist-driver
  [_driver]
  ["testSetting" "otherSetting"])

(deftest ^:parallel disallowed-connection-parameter-normalizes-both-sides-test
  (is (= "testSetting" (driver.u/disallowed-connection-parameter ::denylist-driver "x=te%C5%BFT_setting")))
  (is (= "otherSetting" (driver.u/disallowed-connection-parameter ::denylist-driver "OTHER-setting.x")))
  (is (= "testSetting" (driver.u/disallowed-connection-parameter ::denylist-driver "testSettİng=1")))
  (is (nil? (driver.u/disallowed-connection-parameter ::denylist-driver "harmless=1"))))

(defn- validation-error [driver details]
  (try
    (driver.u/validate-connection-parameters! driver details)
    nil
    (catch clojure.lang.ExceptionInfo e
      (assoc (ex-data e) :message (ex-message e)))))

(deftest ^:parallel validate-connection-parameters!-normalizes-names-test
  (doseq [opts ["testSetting=x" "TEST_SETTING=x" "test.setting=x" "%74est%53etting=x" "teſtSetting=x"]]
    (testing (pr-str opts)
      (is (= {:status-code 400 :disallowed-key "testSetting" :message "Potentially dangerous keys in additional options"}
             (validation-error ::denylist-driver {:additional-options opts})))))
  (doseq [k [:TEST_SETTING :test-setting "test%53etting" :teſtSetting]]
    (testing (pr-str k)
      (is (=? {:status-code 400 :message "Potentially dangerous keys in connection details"}
              (validation-error ::denylist-driver {k "x"})))))
  (testing "a disallowed name in a URL-building value is refused by the separator check"
    (is (=? {:status-code 400 :detail :db}
            (validation-error ::denylist-driver {:db "a?testSetting=x"}))))
  (is (nil? (validation-error ::denylist-driver {:host "db.example.com" :port 5432 :db "d" :user "u" :password "p&q;r"
                                                 :additional-options "harmless=1&other=2"}))))

(deftest ^:parallel validate-connection-parameters!-url-building-details-test
  (doseq [k   [:host :port :db :dbname :catalog :account]
          sep ["?" "&" ";" "#"]]
    (testing (pr-str k sep)
      (is (= {:status-code 400
              :detail      k
              :message     (str "Connection detail " (name k) " may not contain ? & ; #")}
             (validation-error :postgres {k (str "a" sep "b")})))))
  (doseq [k       [:host :db]
          encoded ["%3B" "%3b" "%3F" "%26" "%23"]]
    (testing (pr-str k encoded)
      (is (= 400 (:status-code (validation-error :postgres {k (str "a" encoded "b")}))))))
  (doseq [k [:host :db]]
    (testing (pr-str k "%253B")
      ;; clients decode once, so a double-encoded separator reaches them as the literal text %3B
      (is (nil? (validation-error :postgres {k "a%253Bb"})))))
  (is (nil? (validation-error :postgres {:host "https://db.example.com:5432/x" :port 5432 :db "my db%2Fb%41%20"
                                         :password "a?b&c;d#e f"})))
  (is (= [] (driver/url-building-detail-keys :h2)))
  (is (nil? (validation-error :h2 {:db "file:/tmp/x;USER=GUEST;PASSWORD=guest"})))
  (is (not-any? #{:db} (driver/url-building-detail-keys :sqlite)))
  (is (nil? (validation-error :sqlite {:db "/tmp/my data#1.db"}))))

(defn- fake-jwt
  "A parseable (not verifiable) JWT with `claims` as the payload."
  [claims]
  (let [encoder (java.util.Base64/getUrlEncoder)
        encode  (fn [m] (.encodeToString encoder (.getBytes ^String (json/encode m) "UTF-8")))]
    (str (encode {:alg "none"}) "." (encode claims) ".sig")))

(deftest ^:parallel jwt-claims-test
  (testing "decodes the payload as a Clojure map with keyword keys"
    (is (= {:exp 1700000000 :sub "s"}
           (driver.u/jwt-claims (fake-jwt {:exp 1700000000 :sub "s"})))))
  (testing "throws on malformed input"
    (are [input] (thrown? Exception (driver.u/jwt-claims input))
      "not-a-jwt"
      "onlyone.segment"
      "a.b.c"
      (str "hdr." (.encodeToString (java.util.Base64/getUrlEncoder) (.getBytes "{not-json" "UTF-8")) ".sig"))))

(deftest ^:parallel jwt-expiry-ms-test
  (testing "converts `exp` to integer milliseconds; RFC 7519 NumericDate allows non-integer exp"
    (let [actual (driver.u/jwt-expiry-ms (fake-jwt {:exp 1700000000.5 :sub "s"}))]
      (is (= 1700000000500 actual))
      (is (int? actual))))
  (testing "returns nil when `exp` is missing or non-numeric"
    (are [claims] (nil? (driver.u/jwt-expiry-ms (fake-jwt claims)))
      {:sub "s"}
      {:exp "nope"})))

(deftest ^:parallel wif-ambient-token-http-gcp-happy-path-test
  (testing "GCP returns the trimmed body of the metadata-server identity endpoint"
    (mt/with-dynamic-fn-redefs [http/get (fn [_url _opts] {:status 200 :body "  gcp-jwt-contents\n"})]
      (is (= "gcp-jwt-contents" (driver.u/wif-ambient-token-http "GCP" "databricks"))))))

(deftest ^:parallel wif-ambient-token-http-gcp-request-shape-test
  (testing "GCP hits the metadata server with the audience query param and the Metadata-Flavor header"
    (let [captured (atom nil)]
      (mt/with-dynamic-fn-redefs [http/get (fn [url opts]
                                             (reset! captured {:url url :opts opts})
                                             {:status 200 :body "jwt"})]
        (driver.u/wif-ambient-token-http "GCP" "my/audience:x")
        (let [{:keys [url opts]} @captured]
          (is (str/starts-with? url (str "http://metadata.google.internal"
                                         "/computeMetadata/v1/instance/service-accounts/default/identity?")))
          (is (str/includes? url "audience=my%2Faudience%3Ax"))
          (is (= "Google" (get-in opts [:headers "Metadata-Flavor"]))))))))

(deftest ^:parallel wif-ambient-token-http-unsupported-provider-test
  (testing "providers without an HTTP mode in Step 3 throw"
    (are [provider] (thrown-with-msg?
                     clojure.lang.ExceptionInfo
                     #"Unsupported WIF provider"
                     (driver.u/wif-ambient-token-http provider "aud"))
      "AWS"
      "AZURE"
      nil
      ""
      "gcp"
      "bogus")))

(deftest ^:parallel wif-ambient-token-http-blank-audience-test
  (testing "GCP requires a non-blank audience"
    (are [audience] (thrown-with-msg?
                     clojure.lang.ExceptionInfo
                     #"requires an audience"
                     (driver.u/wif-ambient-token-http "GCP" audience))
      nil
      "")))

(deftest ^:parallel wif-ambient-token-http-non-200-test
  (testing "a non-200 metadata response surfaces as an informative exception, without retrying"
    (let [calls (atom 0)]
      (mt/with-dynamic-fn-redefs [http/get (fn [_url _opts]
                                             (swap! calls inc)
                                             {:status 403 :body "forbidden"})]
        (let [thrown (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                           #"metadata server"
                                           (driver.u/wif-ambient-token-http "GCP" "aud")))]
          (is (= {:provider "GCP" :status 403}
                 (-> thrown ex-data (select-keys [:provider :status]))))
          (is (= 1 @calls)))))))

(deftest ^:parallel wif-ambient-token-http-empty-body-test
  (testing "a 200 with an empty body throws a diagnostic error instead of an NPE in str/trim"
    (are [body] (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"200 with no body"
                 (mt/with-dynamic-fn-redefs [http/get (fn [_url _opts] {:status 200 :body body})]
                   (driver.u/wif-ambient-token-http "GCP" "aud")))
      nil
      "")))

(deftest ^:parallel wif-ambient-token-http-retries-once-on-exception-test
  (testing "transient exceptions are retried once before giving up"
    (let [calls (atom 0)]
      (mt/with-dynamic-fn-redefs [http/get (fn [_url _opts]
                                             (swap! calls inc)
                                             (if (= 1 @calls)
                                               (throw (java.net.SocketTimeoutException. "boom"))
                                               {:status 200 :body "jwt-after-retry"}))]
        (is (= "jwt-after-retry" (driver.u/wif-ambient-token-http "GCP" "aud")))
        (is (= 2 @calls))))))

;;; ---------------------------------------- scrub-exceptions -------------------------------------------------

(deftest ^:parallel scrub-exceptions-test
  (testing "plain Exception: secret is redacted from message"
    (let [e (driver.u/scrub-exceptions (Exception. "PASSWORD='s3cret'") ["s3cret"])]
      (is (= "PASSWORD='****'" (ex-message e)))))
  (testing "secret not present: message unchanged"
    (let [e (driver.u/scrub-exceptions (Exception. "no secret here") ["s3cret"])]
      (is (= "no secret here" (ex-message e)))))
  (testing "cause chain is scrubbed"
    (let [e (driver.u/scrub-exceptions
             (Exception. "outer pw=s3cret" (Exception. "inner pw=s3cret"))
             ["s3cret"])]
      (is (= "outer pw=****" (ex-message e)))
      (is (= "inner pw=****" (ex-message (.getCause ^Exception e))))))
  (testing "ExceptionInfo: ex-data is preserved, message is scrubbed"
    (let [e (driver.u/scrub-exceptions (ex-info "pw=s3cret" {:code 42}) ["s3cret"])]
      (is (= "pw=****" (ex-message e)))
      (is (= {:code 42} (ex-data e)))))
  (testing "SQLException: SQLState and errorCode are preserved"
    (let [e (driver.u/scrub-exceptions (SQLException. "pw=s3cret" "42501" 7) ["s3cret"])]
      (is (= "pw=****" (ex-message e)))
      (is (= "42501" (.getSQLState ^SQLException e)))
      (is (= 7 (.getErrorCode ^SQLException e)))))
  (testing "SQLException next-exception chain is scrubbed"
    (let [next-ex (SQLException. "next pw=s3cret" "42501" 7)
          main    (doto (SQLException. "main pw=s3cret" "42000" 1)
                    (.setNextException next-ex))
          e       (driver.u/scrub-exceptions main ["s3cret"])]
      (is (= "main pw=****" (ex-message e)))
      (is (= "next pw=****" (ex-message (.getNextException ^SQLException e))))
      (is (= "42501" (.getSQLState (.getNextException ^SQLException e))))))
  (testing "multiple secrets are all redacted"
    (let [e (driver.u/scrub-exceptions
             (Exception. "user=admin password=s3cret escaped=s3cr\\et")
             ["s3cret" "s3cr\\et"])]
      (is (= "user=admin password=**** escaped=****" (ex-message e)))))
  (testing "password with backslash sequences is treated literally, not as regex"
    (let [pw "p\\nass\\r\\twor$d"
          e  (driver.u/scrub-exceptions (Exception. (str "CREATE USER x PASSWORD='" pw "'")) [pw])]
      (is (= "CREATE USER x PASSWORD='****'" (ex-message e)))))
  (testing "stack trace is preserved"
    (let [original (Exception. "pw=s3cret")
          trace    (.getStackTrace original)
          e        (driver.u/scrub-exceptions original ["s3cret"])]
      (is (= (seq trace) (seq (.getStackTrace ^Exception e)))))))

(deftest batch-exception-scrub-test
  (testing "unwrapping the batch envelope composes with password scrubbing (the init-workspace-isolation! shape)"
    (let [inner    (java.sql.SQLException. "ERROR: syntax error in CREATE USER \"u\" PASSWORD 's3cret'")
          batch    (doto (java.sql.BatchUpdateException. "Batch entry 0 CREATE USER ... PASSWORD 's3cret' was aborted" (int-array 0))
                     (.setNextException inner))
          scrubbed (driver.u/scrub-exceptions (driver.u/batch-exception batch) ["s3cret"])]
      (is (not (instance? java.sql.BatchUpdateException scrubbed))
          "the batch envelope is gone")
      (is (not (str/includes? (ex-message scrubbed) "s3cret"))
          "the password is gone from the message")
      (is (str/includes? (ex-message scrubbed) "****")
          "the password is redacted, not silently dropped"))))

(deftest batch-exception-test
  (testing "unwraps the underlying per-statement exception of a BatchUpdateException"
    (let [inner (java.sql.SQLException. "user cannot be dropped")
          batch (doto (java.sql.BatchUpdateException. "Batch entry 18 ..." (int-array 0))
                  (.setNextException inner))]
      (is (identical? inner (driver.u/batch-exception batch)))))
  (testing "the MariaDB-connector shape chains the real exception via the cause"
    (let [inner (java.sql.SQLException. "You are not allowed to create a user with GRANT")
          batch (java.sql.BatchUpdateException. "envelope" nil 0 (int-array 0) inner)]
      (is (identical? inner (driver.u/batch-exception batch)))))
  (testing "the mssql-jdbc shape (no next exception, no cause) passes through — its message is already the plain server error"
    (let [batch (java.sql.BatchUpdateException. "Cannot find the schema 'x'" "S0001" 208 (int-array 0))]
      (is (identical? batch (driver.u/batch-exception batch)))))
  (testing "non-batch throwables pass through"
    (let [e (ex-info "boom" {})]
      (is (identical? e (driver.u/batch-exception e))))))

(deftest ^:parallel random-workspace-password-character-classes-test
  (let [char-sets @#'driver.u/workspace-password-char-sets
        allowed   (set (apply str char-sets))]
    (doseq [password (repeatedly 500 driver.u/random-workspace-password)]
      (testing password
        (is (<= 32 (count password) 63)
            "length is 32 to 63")
        (is (every? allowed password)
            "every character comes from one of the sets")
        (doseq [char-set char-sets]
          (is (some (set char-set) password)
              (str "contains a character from " char-set)))))))

(deftest random-workspace-password-uses-secure-random-test
  (testing "no draw goes through clojure.core's java.util.Random-backed fns"
    (let [boom (fn [& _] (throw (ex-info "java.util.Random path used" {})))]
      (mt/with-dynamic-fn-redefs [rand-int boom
                                  rand-nth boom
                                  shuffle  boom]
        (is (string? (driver.u/random-workspace-password)))))))
