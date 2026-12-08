(ns metabase.task.secure-delegate.core-test
  (:require
   [clojure.test :refer :all]
   [metabase.classloader.core :as classloader]
   [metabase.task.secure-delegate.core :as secure-delegate]
   [metabase.test :as mt]
   [metabase.util.deserialization-allowlist :as dal])
  (:import
   (java.io ByteArrayInputStream ByteArrayOutputStream ObjectOutputStream)
   (java.sql Blob ResultSet)
   (org.quartz JobDataMap)))

(set! *warn-on-reflection* true)

(defn- serialize-bytes ^bytes [obj]
  (let [baos (ByteArrayOutputStream.)]
    (with-open [oos (ObjectOutputStream. baos)]
      (.writeObject oos obj))
    (.toByteArray baos)))

;;; A JobDataMap of the plain data a queue job carries, and a serializable class Metabase never stores
;;; (c3p0's connection-pool datasource) standing in for anything outside the EDN + Quartz value space.
(defn- job-data ^JobDataMap []
  (JobDataMap. {"database-id" (int 99)
                "payload"     {:foo 1 :bar #{:x :y} :nested {:a [1 2 3]}}
                "opts"        (doto (java.util.HashMap.) (.put "k" "v"))}))

(defn- unlisted-object [] (com.mchange.v2.c3p0.PoolBackedDataSource.))

;;; The delegates read a blob differently — StdJDBCDelegate via getBlob, PostgreSQLDelegate via getBytes
;;; — so we hand each a minimal ResultSet returning our bytes the way it expects, and call the real
;;; getObjectFromBlob override. No database needed: we're testing the delegate's read, not JDBC.

(defn- getblob-result-set ^ResultSet [^bytes bs]
  (reify ResultSet
    (^Blob getBlob [_ ^String _col]
      (reify Blob
        (length [_] (alength bs))
        (getBinaryStream [_] (ByteArrayInputStream. bs))
        (getBytes [_ pos len] (java.util.Arrays/copyOfRange bs (int (dec pos)) (int (+ (dec pos) len))))))))

(defn- getbytes-result-set ^ResultSet [^bytes bs]
  (reify ResultSet
    (^bytes getBytes [_ ^String _col] bs)))

;; The gen-class delegate classes aren't AOT-compiled at this file's compile time (from source they're
;; compiled by install! at runtime), so we can't name them literally — a `require` doesn't make them
;; resolvable to the compiler either. We construct one by name and invoke its getObjectFromBlob override
;; reflectively, unwrapping the InvocationTargetException so the filter's own exception surfaces.
(defn- read-through-delegate! [db-type result-set-fn obj]
  (let [k        (Class/forName (secure-delegate/install! db-type) true (classloader/the-classloader))
        delegate (.newInstance (.getDeclaredConstructor k (into-array Class [])) (object-array 0))
        m        (.getMethod k "getObjectFromBlob" (into-array Class [ResultSet String]))]
    (try
      (.invoke m delegate (object-array [(result-set-fn (serialize-bytes obj)) "data"]))
      (catch java.lang.reflect.InvocationTargetException e
        (throw (.getCause e))))))

(deftest getObjectFromBlob-reads-through-allow-list-test
  (testing "each secure delegate's getObjectFromBlob reads allowed job data and refuses an unlisted class"
    (doseq [[label db-type result-set-fn] [["StdJDBCDelegate (getBlob)"     :h2       getblob-result-set]
                                           ["PostgreSQLDelegate (getBytes)" :postgres getbytes-result-set]]]
      (testing label
        (testing "reconstructs a JobDataMap of allowed data"
          (is (= JobDataMap (class (read-through-delegate! db-type result-set-fn (job-data))))))
        (testing "refuses an unlisted class before constructing it"
          (is (thrown? java.io.InvalidClassException
                       (read-through-delegate! db-type result-set-fn (unlisted-object)))))))))

(deftest std-delegate-reads-the-whole-blob-first-test
  (testing "StdJDBCDelegate reads the BLOB's bytes rather than its stream, so a database failure stays a SQLException"
    (let [blob-result-set (fn [get-bytes]
                            (fn [^bytes bs]
                              (reify ResultSet
                                (^Blob getBlob [_ ^String _col]
                                  (reify Blob
                                    (length [_] (alength bs))
                                    (getBinaryStream [_] (throw (java.io.IOException. "stream read")))
                                    (getBytes [_ _pos _len] (get-bytes bs)))))))]
      (is (= {:reads-bytes JobDataMap
              :db-failure  java.sql.SQLException}
             {:reads-bytes (class (read-through-delegate! :h2 (blob-result-set identity) (job-data)))
              :db-failure  (try
                             (read-through-delegate! :h2
                                                     (blob-result-set (fn [_] (throw (java.sql.SQLException. "reset"))))
                                                     (job-data))
                             (catch Throwable t (class t)))})))))

(deftest blob-allowed-prefixes-are-edn-plus-quartz-test
  (testing "the Quartz blob allow-set is the EDN value space plus Quartz's own wrapper classes"
    (is (= (conj dal/clojure-data-prefixes "org.quartz.")
           secure-delegate/blob-allowed-prefixes))))

(deftest getObjectFromBlob-override-canary-test
  (testing "each secure delegate declares its OWN getObjectFromBlob(ResultSet, String) — if a Quartz
            bump renames or re-signs that method our override silently stops overriding, and this fails"
    (doseq [class-name ["metabase.task.secure_delegate.SecureStdDelegate"
                        "metabase.task.secure_delegate.SecurePostgresDelegate"]]
      (let [k (Class/forName class-name true (classloader/the-classloader))
            m (.getMethod k "getObjectFromBlob" (into-array Class [ResultSet String]))]
        (is (= k (.getDeclaringClass m))
            (str class-name " declares its own getObjectFromBlob override"))))))

(deftest install!-throws-when-the-compiled-class-will-not-load-test
  (testing "a compile that leaves the class unloadable throws instead of installing a class Quartz cannot load"
    (mt/with-dynamic-fn-redefs [secure-delegate/class-loadable?       (constantly false)
                                secure-delegate/dev-compile-delegate! (fn [_ns-sym])]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"SecurePostgresDelegate still cannot be loaded"
                            (secure-delegate/install! :postgres))))))

(deftest refuses-unlisted-classes?-test
  (testing "true for a delegate that refuses an unlisted class, false for Quartz's own or for a class that won't load"
    ;; installing compiles the secure delegates from source; it also sets the property, which this puts back after
    (mt/with-temp-system-property! [secure-delegate/driver-delegate-property "unset"]
      (secure-delegate/install! :h2)
      (secure-delegate/install! :postgres)
      (let [expected {"metabase.task.secure_delegate.SecureStdDelegate"      true
                      "metabase.task.secure_delegate.SecurePostgresDelegate" true
                      "org.quartz.impl.jdbcjobstore.StdJDBCDelegate"        false
                      "org.quartz.impl.jdbcjobstore.PostgreSQLDelegate"     false
                      "metabase.not.a.RealDelegate"                         false
                      nil                                                   false}]
        (is (= expected
               (into {} (map (juxt identity secure-delegate/refuses-unlisted-classes?)) (keys expected))))))))

(deftest ^:parallel refuses-unlisted-classes?-judges-behaviour-not-the-declaring-class-test
  (testing "a delegate that overrides getObjectFromBlob only to call Quartz's own read does not pass"
    ;; A proxy class declares every method it can override, and an instance built without fn mappings calls super.
    (let [calls-super (class (proxy [org.quartz.impl.jdbcjobstore.StdJDBCDelegate] []))]
      (is (= {:declares-its-own? true, :refuses? false}
             {:declares-its-own? (some? (.getDeclaredMethod calls-super "getObjectFromBlob"
                                                            (into-array Class [ResultSet String])))
              :refuses?          (#'secure-delegate/class-refuses-unlisted-classes? calls-super)})))))

(deftest ^:parallel refuses-unlisted-classes?-accepts-only-the-allow-list-refusal-test
  (testing "the JDK's own filter refusal, which a JVM-wide filter throws, does not count as the allow-list's"
    (let [refusal? #'secure-delegate/allow-list-refusal-of-probe?]
      (is (= {:allow-list true, :jvm-wide-filter false, :other-class false}
             {:allow-list      (refusal? (#'dal/refusal "java.net.URI" @#'dal/refusal-reason (Exception.)))
              :jvm-wide-filter (refusal? (java.io.InvalidClassException. "filter status: REJECTED"))
              :other-class     (refusal? (#'dal/refusal "java.awt.Point" @#'dal/refusal-reason (Exception.)))})))))

(deftest refuses-unlisted-classes?-logs-why-it-cannot-probe-test
  (testing "a class that cannot be built to probe is refused, with a log that says why"
    (mt/with-log-messages-for-level [messages [metabase.task.secure-delegate.core :warn]]
      (is (= {:refuses? false
              :logged?  true}
             {:refuses? (#'secure-delegate/class-refuses-unlisted-classes? java.util.AbstractList)
              :logged?  (boolean (some #(re-find #"Could not build Quartz delegate java.util.AbstractList" (:message %))
                                       (messages)))})))))

(deftest refuses-unlisted-classes?-logs-a-read-that-fails-another-way-test
  (testing "a delegate whose BLOB read throws something other than the allow-list's refusal is refused, with a log"
    ;; installing compiles the secure delegate from source; it also sets the property, which this puts back after
    (mt/with-temp-system-property! [secure-delegate/driver-delegate-property "unset"]
      (let [klass (Class/forName (secure-delegate/install! :h2) true (classloader/the-classloader))]
        (mt/with-dynamic-fn-redefs [secure-delegate/object-from-blob-std
                                    (fn [_rs _col] (throw (java.io.IOException. "disk on fire")))]
          (mt/with-log-messages-for-level [messages [metabase.task.secure-delegate.core :warn]]
            (is (= {:refuses? false
                    :logged?  true}
                   {:refuses? (#'secure-delegate/class-refuses-unlisted-classes? klass)
                    :logged?  (boolean (some #(re-find #"failed its allow-list probe" (:message %))
                                             (messages)))}))))))))
