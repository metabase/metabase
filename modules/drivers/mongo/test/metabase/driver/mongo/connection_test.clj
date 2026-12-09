(ns ^:mb/driver-tests metabase.driver.mongo.connection-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver.mongo.connection :as mongo.connection]
   [metabase.driver.mongo.database :as mongo.db]
   [metabase.driver.mongo.util :as mongo.util]
   [metabase.driver.util :as driver.u]
   [metabase.test :as mt])
  (:import
   (com.mongodb MongoCredential ServerAddress)
   (com.mongodb.client MongoDatabase)
   (com.mongodb.spi.dns InetAddressResolver)))

(set! *warn-on-reflection* true)

(def ^:private mock-details
  {:user "test-user"
   :pass "test-pass"
   :host "test-host.place.com"
   :dbname "datadb"
   :authdb "authdb"
   :use-srv true})

(deftest warehouse-inet-address-resolver-test
  (let [resolver (-> (mongo.connection/db-details->mongo-client-settings {:host "db.example.com"})
                     .getInetAddressResolver)]
    (testing "external-only rejects private and loopback topology hosts"
      (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"private or internal network address"
                              (.lookupByName ^InetAddressResolver resolver "127.0.0.1")))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"private or internal network address"
                              (.lookupByName ^InetAddressResolver resolver "10.0.0.5")))))
    (testing "allow-private permits private addresses but still rejects loopback"
      (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "allow-private"]
        (is (seq (.lookupByName ^InetAddressResolver resolver "10.0.0.5")))
        (is (thrown? clojure.lang.ExceptionInfo
                     (.lookupByName ^InetAddressResolver resolver "127.0.0.1"))))))
  (testing "a Mongo connection using an SSH tunnel permits its local tunnel entrance"
    (let [resolver (-> (mongo.connection/db-details->mongo-client-settings
                        {:host "localhost" :tunnel-enabled true})
                       .getInetAddressResolver)]
      (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
        (is (seq (.lookupByName ^InetAddressResolver resolver "localhost")))))))

(deftest ^:parallel fqdn?-test
  (testing "test hostname is fqdn"
    (is (true? (#'mongo.db/fqdn? "db.mongo.com")))
    (is (true? (#'mongo.db/fqdn? "replica-01.db.mongo.com")))
    (is (false? (#'mongo.db/fqdn? "localhost")))
    (is (false? (#'mongo.db/fqdn? "localhost.localdomain")))))

(deftest ^:parallel validate-db-details-test
  (testing "DNS SRV on a host that is not fully qualified, and a connection URI with no database, are refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Using DNS SRV requires a FQDN for host"
                          (driver/validate-db-details! :mongo (assoc mock-details :host "localhost"))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"No database name specified in URI\."
                          (driver/validate-db-details! :mongo {:use-conn-uri true
                                                               :conn-uri     "mongodb://db.example.com:27017"}))))
  (testing "other details are accepted"
    (is (nil? (driver/validate-db-details! :mongo mock-details)))
    (is (nil? (driver/validate-db-details! :mongo {:use-conn-uri true
                                                   :conn-uri     "mongodb://db.example.com:27017/datadb"}))))
  (testing "a `mongodb+srv://` URI is checked without a DNS lookup, which a host label over 63 characters would fail"
    (is (nil? (driver/validate-db-details! :mongo {:use-conn-uri true
                                                   :conn-uri     (str "mongodb+srv://" (str/join (repeat 64 "a"))
                                                                      ".example.com/datadb")})))))

(deftest ^:parallel srv-conn-str-test
  (let [db-details {:user "test-user"
                    :pass "test-pass"
                    :host "test-host.place.com"
                    :dbname "datadb"
                    :authdb "authdb"
                    :use-srv true}]
    (testing "mongo+srv connection string used when :use-srv is thruthy"
      (is (str/includes? (mongo.connection/db-details->connection-string db-details)
                         "mongodb+srv://test-host.place.com/"))
      (let [settings (mongo.connection/db-details->mongo-client-settings db-details)
            ^MongoCredential credential (.getCredential settings)]
        (is (= "test-user" (.getUserName credential)))
        (is (= "test-pass" (str/join "" (.getPassword credential))))
        (is (= "authdb" (.getSource credential)))))
    (testing "Only fqdn may be used with mongo+srv"
      (is (thrown-with-msg? Throwable
                            #"Using DNS SRV requires a FQDN for host"
                            (-> db-details
                                (assoc :host "localhost")
                                mongo.db/details-normalized
                                mongo.connection/db-details->connection-string))))
    (testing "uses x509 credentials"
      (let [db-details (assoc db-details
                              :additional-options "authMechanism=MONGODB-X509"
                              :use-conn-uri false
                              :ssl true
                              :ssl-use-client-auth true
                              :client-ssl-key (-> "ssl/mongo/metabase.key" io/resource slurp)
                              :client-ssl-cert (-> "ssl/mongo/metabase.crt" io/resource slurp)
                              :ssl-cert (-> "ssl/mongo/metaca.crt" io/resource slurp))
            settings (mongo.connection/db-details->mongo-client-settings db-details)
            ^MongoCredential credential (.getCredential settings)]
        (is (= "test-user" (.getUserName credential)))
        (is (= "MONGODB-X509" (.getMechanism credential)))))))

(deftest ^:parallel srv-connection-properties-test
  (testing "connection properties when using SRV"
    (are [host msg]
         (thrown-with-msg? Throwable msg
                           (mongo.connection/with-mongo-database [^MongoDatabase db
                                                                  {:host               host
                                                                   :port               1015
                                                                   :user               "test-user"
                                                                   :authdb             "test-authdb"
                                                                   :pass               "test-passwd"
                                                                   :dbname             "test-dbname"
                                                                   :ssl                true
                                                                   :additional-options "connectTimeoutMS=2000&serverSelectionTimeoutMS=2000"
                                                                   :use-srv            true}]
                             (mongo.util/list-collection-names db)))
      "db.fqdn.test" #"Failed looking up SRV record"
      "local.test" #"Using DNS SRV requires a FQDN for host")
    (testing "test host and port are correct for both srv and normal"
      (let [host                            "localhost"
            details                         {:host               host
                                             :port               1010
                                             :user               "test-user"
                                             :authdb             "test-authdb"
                                             :pass               "test-passwd"
                                             :dbname             "test-dbname"
                                             :ssl                true
                                             :additional-options ""}
            client-settings (mongo.connection/db-details->mongo-client-settings details)
            ^ServerAddress server-address (-> client-settings .getClusterSettings .getHosts first)]
        (is (= "localhost"
               (.getHost server-address)))
        (is (= 1010
               (.getPort server-address)))))))

(deftest ^:parallel additional-connection-options-test
  (mt/test-driver
    :mongo
    (testing "test that people can specify additional connection options like `?readPreference=nearest`"
      (is (= (com.mongodb.ReadPreference/nearest)
             (-> (assoc mock-details :additional-options "readPreference=nearest")
                 mongo.connection/db-details->mongo-client-settings
                 .getReadPreference)))
      (is (= (com.mongodb.ReadPreference/secondaryPreferred)
             (-> mock-details
                 (assoc :additional-options "readPreference=secondaryPreferred")
                 mongo.connection/db-details->mongo-client-settings
                 .getReadPreference))))
    (testing "make sure we can specify multiple options"
      (let [settings (-> mock-details
                         (assoc :additional-options "readPreference=secondary&replicaSet=test")
                         mongo.connection/db-details->mongo-client-settings)]
        (is (= "test"
               (-> settings .getClusterSettings .getRequiredReplicaSetName)))
        (is (= (com.mongodb.ReadPreference/secondary)
               (.getReadPreference settings)))))
    (testing "make sure that invalid additional options throw an Exception"
      (is (thrown-with-msg?
           IllegalArgumentException
           #"No match for read preference of ternary"
           (-> mock-details
               (assoc :additional-options "readPreference=ternary")
               mongo.connection/db-details->mongo-client-settings))))))

(deftest ^:parallel test-ssh-connection
  (testing "Gets an error when it can't connect to mongo via ssh tunnel"
    (mt/test-driver
      :mongo
      (is (thrown?
           java.net.ConnectException
           (try
             (let [engine :mongo
                   details {:ssl            false
                            :password       "changeme"
                            :tunnel-host    "localhost"
                            :tunnel-pass    "BOGUS-BOGUS"
                            :port           5432
                            :dbname         "test"
                            :host           "localhost"
                            :tunnel-enabled true
                            ;; we want to use a bogus port here on purpose -
                            ;; so that locally, it gets a ConnectionRefused,
                            ;; and in CI it does too. Apache's SSHD library
                            ;; doesn't wrap every exception in an SshdException
                            :tunnel-port    21212
                            :tunnel-user    "bogus"}]
               (driver.u/can-connect-with-details? engine details :throw-exceptions))
             (catch Throwable e
               (loop [^Throwable e e]
                 (or (when (instance? java.net.ConnectException e)
                       (throw e))
                     (some-> (.getCause e) recur))))))))))

(deftest ^:parallel hard-password-test
  (mt/test-driver
    :mongo
    (testing "Passwords and usernames containing `$ : / ? # [ ] @` are usable (#38697)"
      (let [s "$ : / ? # [ ] @"
            settings (mongo.connection/db-details->mongo-client-settings {:user s
                                                                          :pass s
                                                                          :host "localhost"
                                                                          :dbname "justdb"})
            ^MongoCredential credential (.getCredential settings)]
        (is (= s (.getUserName credential)))
        (is (= s (str/join "" (.getPassword credential))))
        (is (= "admin" (.getSource credential)))))))

(deftest application-name-test
  (mt/test-driver
    :mongo
    (with-redefs [config/mb-app-id-string "$ : / ? # [ ] @"]
      (let [db-details {:host "test-host.place.com"
                        :dbname "datadb"}
            settings (mongo.connection/db-details->mongo-client-settings db-details)]
        (is (= "$ : / ? # [ ] @"
               (.getApplicationName settings)))))))

(deftest disallowed-connection-parameters-checked-before-connecting-test
  (mt/initialize-if-needed! :db)
  (doseq [[message details]
          [[#"^Potentially dangerous keys in connection string$"
            {:use-conn-uri true :conn-uri "mongodb://db.example.com/db?proxyHost=10.0.0.5&proxyPort=1080"}]
           [#"^Potentially dangerous keys in connection string$"
            {:use-conn-uri true :conn-uri "mongodb://db.example.com/db?authMechanism=MONGODB-OIDC"}]
           [#"^Potentially dangerous keys in additional options$"
            {:host "db.example.com" :dbname "db" :additional-options "proxyHost=10.0.0.5&proxyPort=1080"}]
           [#"^Potentially dangerous keys in additional options$"
            {:host "db.example.com" :dbname "db" :additional-options "authMechanism=MONGODB-OIDC"}]]]
    (testing (pr-str details)
      (let [client-created? (atom false)]
        (mt/with-dynamic-fn-redefs [mongo.util/mongo-client (fn [_settings]
                                                              (reset! client-created? true)
                                                              (throw (ex-info "client created" {})))]
          (testing "when a connection is tested"
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo message
                 (driver.u/can-connect-with-details? :mongo details :throw-exceptions))))
          (testing "when a connection is opened for a stored Database"
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo message
                 (mongo.connection/with-mongo-client [_client {:lib/type :metadata/database
                                                               :id       Integer/MAX_VALUE
                                                               :engine   :mongo
                                                               :details  details}]
                   ::reached))))
          (is (false? @client-created?)))))))

(deftest ^:parallel details-without-disallowed-connection-parameters-reach-the-client-test
  (doseq [details [{:use-conn-uri true :conn-uri "mongodb://user:pw@db.example.com/db?authSource=admin"}
                   {:host "db.example.com" :dbname "db" :additional-options "replicaSet=rs0"}]]
    (testing (pr-str details)
      (mt/with-dynamic-fn-redefs [mongo.util/mongo-client (fn [_settings]
                                                            (throw (ex-info "client created" {})))]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"client created"
             (mongo.connection/with-mongo-client [_client details]
               ::reached)))))))

(deftest ^:parallel disallowed-conn-uri-is-saved-but-refused-on-connect-test
  (let [details {:use-conn-uri true :conn-uri "mongodb://db.example.com/db?proxyHost=10.0.0.5&proxyPort=1080"}]
    (mt/with-temp [:model/Database db {:engine :mongo :details details}]
      (mt/with-dynamic-fn-redefs [mongo.util/mongo-client (fn [_settings]
                                                            (throw (ex-info "client created" {})))]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"^Potentially dangerous keys in connection string$"
             (mongo.connection/with-mongo-client [_client (:id db)]
               ::reached)))))))

(defn- refused-connection-parameter [details]
  (try
    (#'mongo.connection/check-connection-parameters details)
    nil
    (catch clojure.lang.ExceptionInfo e
      (:disallowed-key (ex-data e)))))

(deftest ^:parallel disallowed-connection-parameters-in-conn-uri-test
  (testing "every spelling the Mongo client honours is refused"
    (are [options expected] (= expected (refused-connection-parameter
                                         {:use-conn-uri true
                                          :conn-uri     (str "mongodb://user:pw@db.example.com:27017/db?" options)}))
      "proxyHost=10.0.0.5&proxyPort=1080"                 "proxyHost"
      "PROXYHOST=10.0.0.5"                                "proxyHost"
      "ssl=false;proxyHost=10.0.0.5"                      "proxyHost"
      "authMechanism=MONGODB-OIDC"                        "MONGODB-OIDC"
      "authSource=admin&authMechanism=MONGODB-OIDC&authMechanismProperties=ENVIRONMENT:azure,TOKEN_RESOURCE:x"
      "MONGODB-OIDC"
      "authMechanism=MONGODB%2DOIDC"                      "MONGODB-OIDC"
      "authMechanism=%4DONGODB-OIDC"                      "MONGODB-OIDC"))
  (testing "with no database in the path"
    (is (= "proxyHost" (refused-connection-parameter
                        {:use-conn-uri true :conn-uri "mongodb://db.example.com/?proxyHost=10.0.0.5"}))))
  (testing "an ordinary connection string is accepted"
    (are [conn-uri] (nil? (refused-connection-parameter {:use-conn-uri true :conn-uri conn-uri}))
      "mongodb://db.example.com/db"
      "mongodb://user:pw@a.example.com:27017,b.example.com:27017/db?authSource=admin&replicaSet=rs0&tls=true"
      "mongodb+srv://user:pw@cluster.example.com/db?retryWrites=true&w=majority&authMechanism=SCRAM-SHA-256"
      "mongodb://proxyHost:MONGODB-OIDC@db.example.com/db?authSource=admin"))
  (testing "a connection string that is not in use is not searched"
    (is (nil? (refused-connection-parameter
               {:host "db.example.com" :dbname "db" :conn-uri "mongodb://db.example.com/db?proxyHost=10.0.0.5"}))))
  (testing "additional options are refused, whether or not the connection string is in use"
    (doseq [details [{:host "db.example.com" :dbname "db"}
                     {:use-conn-uri true :conn-uri "mongodb://db.example.com/db?authSource=admin"}]]
      (are [options expected] (= expected (refused-connection-parameter
                                           (assoc details :additional-options options)))
        "proxyHost=10.0.0.5"         "proxyHost"
        "authMechanism=MONGODB-OIDC" "MONGODB-OIDC"))))
