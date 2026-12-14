(ns metabase.driver.sql-jdbc-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver.sql-jdbc-test]}}}}}}
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.quoting :as quoting]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.test :as mt])
  (:import
   (java.sql SQLTimeoutException)))

(set! *warn-on-reflection* true)

(deftest ^:parallel describe-database-test
  (is (set/subset? (set (for [table ["CATEGORIES" "VENUES" "CHECKINS" "USERS"
                                     "ORDERS" "PEOPLE" "PRODUCTS" "REVIEWS"]]
                          {:name table, :schema "PUBLIC",
                           :description nil, :is_writable true}))
                   (into #{} (:tables (driver/describe-database :h2 (lib.metadata/database (mt/metadata-provider))))))))

(deftest validate-db-details-additional-options-test
  (testing "validate-db-details! rejects disallowed connection properties in additional-options"
    (doseq [opt ["socketFactory=a.b.C"
                 "sslfactory=a.b.C"
                 "sslhostnameverifier=a.b.C"
                 "sslpasswordcallback=a.b.C"
                 "xmlFactoryFactory=a.b.C"
                 "loggerFile=a/b"
                 ;; class-instantiation sinks on drivers that inherit this method:
                 "queryInterceptors=a.b.C"   ; presto-jdbc
                 "dnsResolver=a.b.C"         ; starburst / trino
                 "hostnameverifier=a.b.C"    ; vertica (bare, not just the ssl-prefixed form)
                 "socketfactoryname=a.b.C"   ; vertica
                 "sslsocketfactoryname=a.b.C" ; vertica
                 "socketFactoryClass=a.b.C"  ; sqlserver-style spelling
                 ;; matching is case-insensitive
                 "SOCKETFACTORY=a.b.C"
                 "DnsResolver=a.b.C"]]
      (testing opt
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"dangerous"
             (driver/validate-db-details! :sql-jdbc {:additional-options opt}))))))
  (testing "benign additional options and no additional options are allowed"
    (doseq [details [{}
                     {:additional-options nil}
                     {:additional-options "prepareThreshold=5&tcpKeepAlive=true"}]]
      (is (nil? (driver/validate-db-details! :sql-jdbc details))))))

(deftest validate-db-details-detail-keys-test
  ;; several drivers (postgres, mysql, redshift, vertica, snowflake, ...) hand detail keys they do not recognize to the
  ;; client as connection properties, so a disallowed property sent as a detail key is as dangerous as one written
  ;; into `:additional-options`
  (testing "validate-db-details! rejects disallowed connection properties sent as detail keys"
    (doseq [details [{:host "h" :socketFactory "a.b.C"}
                     {:host "h" :sslfactory "a.b.C"}
                     {:host "h" :queryInterceptors "a.b.C"}
                     {:host "h" "dnsResolver" "a.b.C"}
                     ;; matching is case-insensitive
                     {:host "h" :SOCKETFACTORY "a.b.C"}]]
      (testing (pr-str details)
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"dangerous"
             (driver/validate-db-details! :sql-jdbc details))))))
  (testing "Metabase's own detail keys are allowed"
    (is (nil? (driver/validate-db-details! :sql-jdbc {:host                  "h"
                                                      :ssl                   true
                                                      :ssl-root-cert-options "uploaded"
                                                      :ssl-root-cert-value   "..."
                                                      :tunnel-enabled        false
                                                      :additional-options    "tcpKeepAlive=true"})))))

(deftest query-canceled-test?
  (testing "walks a chain of exceptions"
    (let [e (Exception. (Exception. (Exception. (SQLTimeoutException.))))]
      (testing "checks for SQLTimeoutException as the default case"
        (is (true? (driver/query-canceled? :sql-jdbc e)))))))

(deftest ^:parallel dot-qualified-test
  (testing "the whole dotted path lands in the keyword's name, which HoneySQL leaves alone"
    (are [table-name expected] (= expected (quoting/dot-qualified table-name))
      (keyword "test-data" "some_tbl") :test-data.some_tbl
      (keyword "test-data" "a.b")      :test-data.a.b
      (keyword "some_tbl")             :some_tbl
      "test-data.tbl"                  :test-data.tbl
      "some_tbl"                       :some_tbl)))
