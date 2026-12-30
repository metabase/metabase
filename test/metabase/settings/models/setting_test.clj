(ns metabase.settings.models.setting-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojure.walk :as walk]
   [environ.core :as env]
   [malli.core :as mc]
   [medley.core :as m]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.connection :as mdb.connection]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.setting :as mdb.setting]
   [metabase.cloud-migration.models.cloud-migration :as cloud-migration]
   [metabase.config.core :as config]
   [metabase.settings.models.setting :as setting :refer [defsetting]]
   [metabase.settings.models.setting.cache :as setting.cache]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util :as tu]
   [metabase.util :as u]
   [metabase.util.encryption :as encryption]
   [metabase.util.encryption-test :as encryption-test]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.log :as log]
   [metabase.util.string :as u.str]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)
   (java.sql SQLException)
   (java.util.concurrent CyclicBarrier TimeUnit)))

(set! *warn-on-reflection* true)

;; side-effect require: registers the DML build guard exercised by
;; [[migrate-settings!-repairs-past-the-read-only-mode-guard-test]]
(comment cloud-migration/keep-me)

(use-fixtures :once (fixtures/initialize :db))

;; ## TEST SETTINGS DEFINITIONS

(defsetting test-setting-1
  "Test setting - this only shows up in dev (1)"
  :encryption :when-encryption-key-set)

(defsetting test-setting-2
  "Test setting - this only shows up in dev (2)"
  :default "[Default Value]"
  :encryption :when-encryption-key-set)

(defsetting test-setting-3
  "Test setting - this only shows up in dev (3)"
  :visibility :internal
  :encryption :when-encryption-key-set)

(defsetting test-boolean-setting
  "Test setting - this only shows up in dev (3)"
  :visibility :internal
  :type :boolean)

(defsetting test-json-setting
  "Test setting - this only shows up in dev (4)"
  :type :json
  :encryption :when-encryption-key-set)

(defsetting test-csv-setting
  "Test setting - this only shows up in dev (5)"
  :visibility :internal
  :type :csv
  :encryption :when-encryption-key-set)

(defsetting ^:private test-csv-setting-with-default
  "Test setting - this only shows up in dev (6)"
  :visibility :internal
  :type :csv
  :default ["A" "B" "C"]
  :encryption :when-encryption-key-set)

(defsetting test-env-setting
  "Test setting - this only shows up in dev (7)"
  :visibility :internal
  :encryption :when-encryption-key-set)

(defsetting test-setting-with-deprecated-name
  "Test setting with a deprecated env var name"
  :visibility :internal
  :encryption :when-encryption-key-set
  :deprecated-name :old-test-setting-name)

(defsetting toucan-name
  "Name for the Metabase Toucan mascot."
  :visibility :internal
  :encryption :when-encryption-key-set)

(defsetting test-setting-calculated-getter
  "Test setting - this only shows up in dev (8)"
  :type       :boolean
  :setter     :none
  :getter     (constantly true))

(defsetting test-setting-custom-init
  "Test setting - this only shows up in dev (0)"
  :type       :string
  :init       (comp str random-uuid)
  :encryption :when-encryption-key-set)

(defsetting test-setting-init-false
  "Test setting - this only shows up in dev (init false)"
  :visibility :internal
  :type       :boolean
  :init       (constantly false))

(defsetting test-setting-init-audit-getter
  "Test setting - this only shows up in dev (init audit getter)"
  :visibility :internal
  :encryption :no
  :audit      :getter
  :init       (constantly "initial"))

(defsetting test-setting-init-audit-raw-value
  "Test setting - this only shows up in dev (init audit raw value)"
  :visibility :internal
  :encryption :no
  :audit      :raw-value
  :init       (constantly "initial"))

(def ^:private ^:dynamic *enabled?* false)

(defsetting test-enabled-setting-no-default
  "Setting to test the `:enabled?` property of settings. This only shows up in dev."
  :visibility :internal
  :type       :string
  :enabled?   (fn [] *enabled?*)
  :encryption :when-encryption-key-set)

(defsetting test-enabled-setting-default
  "Setting to test the `:enabled?` property of settings. This only shows up in dev."
  :visibility :internal
  :type       :string
  :default    "setting-default"
  :enabled?   (fn [] *enabled?*)
  :encryption :when-encryption-key-set)

(defsetting test-feature-setting
  "Setting to test the `:feature` property of settings. This only shows up in dev."
  :visibility :internal
  :type       :string
  :default    "setting-default"
  :feature    :test-feature
  :encryption :when-encryption-key-set)

(defsetting test-never-encrypted-setting
  "Setting to test the `:encryption` property of settings. This only shows up in dev."
  :visibility :internal
  :type       :string
  :encryption :no
  :feature    :test-feature)

(defsetting test-boolean-encrypted-setting
  "Setting to test that a boolean setting can be encrypted, even though the default is not to. This only shows up in dev."
  :visibility :internal
  :type       :boolean
  :encryption :when-encryption-key-set
  :feature    :test-feature)

(defsetting test-setting-that-doesnt-allow-env
  "Setting to test that a setting can be configured to disallow setting it via an environment variable."
  :can-read-from-env? false
  :visibility :internal
  :type :string
  :encryption :no
  :default "the default value")

(defsetting test-setting-that-is-not-included-when-listing-in-api
  "Setting to test that a setting can marked as excluded from API list operations"
  :encryption :no
  :include-in-list? false)

;; ## HELPER FUNCTIONS

(defn db-fetch-setting
  "Fetch `Setting` value from the DB to verify things work as we expect."
  [setting-name]
  (t2/select-one-fn :value :model/Setting, :key (name setting-name)))

(defn setting-exists-in-db?
  "Returns a boolean indicating whether a setting has a value stored in the application DB."
  [setting-name]
  (boolean (t2/select-one :model/Setting :key (name setting-name))))

(defn- test-assert-setting-has-tag [setting-var expected-tag]
  (let [{:keys [tag arglists]} (meta setting-var)]
    (testing "There should not be a tag on the var itself"
      (is (nil? tag)))
    (testing "Arglists should be tagged\n"
      (doseq [arglist arglists]
        (testing (binding [*print-meta* true] (pr-str arglist))
          (is (= expected-tag
                 (:tag (meta arglist)))))))))

(deftest preserve-metadata-test
  (testing "defsetting should preserve metadata on the setting symbol in the getter/setter functions"
    (doseq [varr [#'test-csv-setting-with-default #'test-csv-setting-with-default!]]
      (testing (format "\nvar = %s" (pr-str varr))
        (is (:private (meta varr)))))))

(deftest string-tag-test
  (testing "String vars defined by `defsetting` should have correct `:tag` metadata\n"
    (doseq [varr [#'test-setting-1 #'test-setting-1!]]
      (testing (format "\nVar = %s" (pr-str varr))
        (test-assert-setting-has-tag varr 'java.lang.String)))))

(deftest defsetting-getter-fn-test
  (testing "Test defsetting getter fn. Should return the value from env var MB_TEST_ENV_SETTING"
    (test-env-setting! nil)
    (is (= "ABCDEFG"
           (test-env-setting))))
  (testing "Test getting a default value -- if you clear the value of a Setting it should revert to returning the default value"
    (test-setting-2! nil)
    (is (= "[Default Value]"
           (test-setting-2)))))

(deftest user-facing-value-test
  (testing "`user-facing-value` should return `nil` for a Setting that is using the default value"
    (test-setting-2! nil)
    (is (= nil
           (setting/user-facing-value :test-setting-2))))
  (testing "`user-facing-value` should work correctly for calculated Settings (no underlying value)"
    (is (true?
         (test-setting-calculated-getter)))
    (is (true?
         (setting/user-facing-value :test-setting-calculated-getter))))
  (testing "`user-facing-value` will initialize pending values"
    (mt/discard-setting-changes [:test-setting-custom-init]
      (is (some? (setting/user-facing-value :test-setting-custom-init))))))

(deftest do-not-define-setter-function-for-setter-none-test
  (testing "Settings with `:setter` `:none` should not have a setter function defined"
    (testing "Sanity check: getter should be defined"
      (is (some? (resolve `test-setting-calculated-getter))))
    (is (not (resolve `test-setting-calculated-getter!)))))

;; TODO: I suspect we're seeing stale values in CI due to parallel tests or state persisting between runs
;;  We should at least make this an error when running locally without parallelism.
(defn- clear-setting-if-leak! []
  (when-let [existing-value (some? (#'setting/read-setting :test-setting-custom-init))]
    (log/warn "Test environment corrupted, perhaps due to parallel tests or state kept between runs" existing-value)
    (setting/set! :test-setting-custom-init nil :bypass-read-only? true)))

(deftest setting-initialization-test
  (testing "The value will be initialized and saved"
    (clear-setting-if-leak!)
    (mt/discard-setting-changes [:test-setting-custom-init]
      (let [val (setting/get :test-setting-custom-init)]
        (is (some? val))
        (is (= val (test-setting-custom-init)))
        (is (= val (#'setting/read-setting :test-setting-custom-init)))))))

(deftest validate-without-initialization-test
  (testing "Validation does not initialize the setting"
    (clear-setting-if-leak!)
    (setting/validate-settings-formatting!)
    (is (= nil (#'setting/read-setting :test-setting-custom-init)))))

(deftest export-without-initialization-test
  (testing "An export does not initialize a setting that it leaves out"
    (mt/discard-setting-changes [:test-setting-custom-init]
      (clear-setting-if-leak!)
      (setting/exportable-settings)
      (is (nil? (#'setting/read-setting :test-setting-custom-init))))))

(deftest init-requires-db-test
  (testing "We will fail instead of implicitly initializing a setting if the db is not ready"
    (mt/discard-setting-changes [:test-setting-custom-init]
      (clear-setting-if-leak!)
      (mdb.connection/with-application-db {:status (atom @#'mdb.connection/initial-db-status)}
        (is (= false (mdb/db-is-set-up?)))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Cannot initialize setting before the db is set up"
             (test-setting-custom-init)))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Cannot initialize setting before the db is set up"
             (setting/get :test-setting-custom-init)))))))

(deftest discard-setting-changes-with-init-test
  (testing "discard-setting-changes correctly handles settings with :init"
    (clear-setting-if-leak!)
    (let [value-inside (atom nil)]
      (mt/discard-setting-changes [:test-setting-custom-init]
        (reset! value-inside (test-setting-custom-init))
        (testing "the setting returns its initialized value inside the macro, not nil"
          (is (some? @value-inside))))
      (testing "after the macro, the setting's initialized value is preserved (not re-initialized)"
        (is (= @value-inside (test-setting-custom-init)))))))

(deftest change-handler-failure-test
  (let [seen    (atom #{})
        handler (fn [_ value]
                  (swap! seen conj value)
                  (throw (ex-info "handler failed" {})))]
    (is (thrown-with-msg? Exception #"handler failed"
                          (#'setting/run-change-handlers! {:a {:on-change handler} :b {:on-change handler}}
                                                          {} {"a" "one" "b" "two"})))
    (is (= #{"one" "two"} @seen))))

(deftest init-false-is-stored-test
  (testing "An :init that returns false is stored, so later reads return false without calling it again"
    (setting/set! :test-setting-init-false nil)
    (try
      (is (false? (test-setting-init-false)))
      (is (= "false" (t2/select-one-fn :value :model/Setting :key "test-setting-init-false")))
      (is (false? (test-setting-init-false)))
      (finally
        (setting/set! :test-setting-init-false nil)))))

(defsetting test-setting-init-elsewhere
  "Test setting - this only shows up in dev (initialized by another instance)"
  :visibility :internal
  :encryption :no
  :init       (constantly "ours"))

(deftest init-keeps-a-value-another-instance-stored-test
  (testing "An :init setting that another instance initialized after this one loaded its cache keeps that value"
    (setting/set! :test-setting-init-elsewhere nil)
    (try
      ;; another instance writes the row; this instance's cache doesn't see it until its next poll
      (t2/insert! :model/Setting {:key "test-setting-init-elsewhere", :value "theirs"})
      (is (nil? (get (setting.cache/cache) "test-setting-init-elsewhere")))
      (is (= "theirs" (test-setting-init-elsewhere)))
      (is (= "theirs" (t2/select-one-fn :value :model/Setting :key "test-setting-init-elsewhere")))
      (finally
        (setting/set! :test-setting-init-elsewhere nil)))))

(deftest initialize-legacy-row-test
  ;; Conversion depends on the database's encryption state. Give the test its own sentinel.
  (mt/with-temporary-raw-setting-values [encryption-check "unencrypted"]
    (doseq [[legacy expected] [["legacy" "legacy"] ["" "ours"]]]
      (mt/with-temporary-raw-setting-values [test-setting-init-elsewhere nil]
        (t2/insert! (t2/table-name :model/Setting) {:key "test-setting-init-elsewhere" :value legacy})
        (is (= expected (test-setting-init-elsewhere)))
        (is (= expected (#'setting/read-setting :test-setting-init-elsewhere)))
        (is (= expected (t2/select-one-fn :value :model/Setting :key "test-setting-init-elsewhere")))))))

(deftest initialize-encrypted-empty-row-test
  (mt/with-temp-empty-app-db [_conn :h2]
    (mdb/setup-db! :create-sample-content? false)
    (encryption-test/with-secret-key "ABCDEFGH12345678"
      (mdb/encrypt-db (mdb/db-type) (mdb/data-source) nil)
      (t2/insert! (t2/table-name :model/Setting) {:key "test-setting-init-elsewhere" :value (encryption/encrypt "")})
      (is (= "ours" (test-setting-init-elsewhere)))
      (is (= "ours" (t2/select-one-fn :value :model/Setting :key "test-setting-init-elsewhere"))))))

(deftest rollback-legacy-conversion-test
  (mt/with-temporary-raw-setting-values [encryption-check "unencrypted"
                                         test-setting-init-elsewhere nil]
    (let [table (t2/table-name :model/Setting)
          k     "test-setting-init-elsewhere"]
      (t2/insert! table {:key k :value "legacy"})
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (is (= "legacy" (test-setting-init-elsewhere)))
        (is (= "legacy" (get (setting.cache/transaction-view) k)))
        (is (nil? (get (setting.cache/cache) k))))
      (is (= "legacy" (t2/select-one-fn :value table :key k)))
      (is (nil? (t2/select-one-fn :value_with_aad table :key k)))
      (is (nil? (get (setting.cache/cache) k))))))

(deftest retry-legacy-conversion-test
  ;; H2 uses a JVM lock without retries.
  (when (= :postgres (mdb/db-type))
    (mt/with-temporary-raw-setting-values [encryption-check "unencrypted"
                                           test-setting-init-elsewhere nil]
      (let [k "test-setting-init-elsewhere"]
        (t2/insert! (t2/table-name :model/Setting) {:key k :value "legacy"})
        (mt/with-dynamic-fn-redefs [mdb/migrate-legacy-setting!
                                    (fn [_]
                                      (mdb.connection/with-unshared-connection [conn]
                                        (t2/update! :conn conn :model/Setting :key k {:value "winner"}))
                                      (throw (java.sql.SQLException. "deadlock" "40P01")))]
          (is (= "winner" (test-setting-init-elsewhere)))
          (is (= "winner" (#'setting/read-setting :test-setting-init-elsewhere))))))))

(deftest initialize-legacy-row-without-key-test
  (mt/with-temporary-raw-setting-values [encryption-check "unreadable"
                                         test-setting-init-elsewhere nil]
    (let [table (t2/table-name :model/Setting)
          k     "test-setting-init-elsewhere"]
      (t2/insert! table {:key k :value "legacy"})
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"test-setting-init-elsewhere.*unreadable legacy value"
                            (test-setting-init-elsewhere)))
      (is (= "legacy" (t2/select-one-fn :value table :key k)))
      (is (nil? (t2/select-one-fn :value_with_aad table :key k))))))

(deftest initialize-legacy-row-converts-only-that-row-test
  (testing "Initializing a setting that an older node stored leaves the other rows that it stored alone"
    (mt/with-temporary-raw-setting-values [encryption-check            nil
                                           test-setting-init-elsewhere nil
                                           test-setting-custom-init    nil]
      (doseq [k ["test-setting-init-elsewhere" "test-setting-custom-init"]]
        (t2/insert! (t2/table-name :model/Setting) {:key k :value "legacy"}))
      (is (= "legacy" (test-setting-init-elsewhere)))
      (is (nil? (t2/select-one-fn :value_with_aad (t2/table-name :model/Setting) :key "test-setting-custom-init"))))))

(deftest initialize-empty-columns-test
  ;; Only an unencrypted database stores empty strings in both columns.
  (mt/with-temp-empty-app-db [_conn :h2]
    (encryption-test/with-secret-key nil
      (mdb/setup-db! :create-sample-content? false)
      (let [k "test-setting-init-elsewhere"]
        (setting/create-setting! k "")
        (is (= "" (t2/select-one-fn :value_with_aad (t2/table-name :model/Setting) :key k)))
        (is (= "ours" (test-setting-init-elsewhere)))
        (is (= "ours" (t2/select-one-fn :value :model/Setting :key k)))))))

(deftest init-loses-an-insert-race-test
  (doseq [target [#'setting/set! #'setting/create-setting!]]
    (testing (str "another node inserts just before " target)
      (setting/set! :test-setting-init-elsewhere nil)
      (try
        (let [original (mt/original-fn target)
              race     (fn [& args]
                         ;; An independent commit, like a Galera node outside our lock.
                         (mdb.connection/with-unshared-connection [conn]
                           (t2/insert! :conn conn :model/Setting {:key "test-setting-init-elsewhere" :value "theirs"}))
                         (apply original args))]
          (if (= target #'setting/set!)
            (mt/with-dynamic-fn-redefs [setting/set! race]
              (is (= "theirs" (test-setting-init-elsewhere))))
            (mt/with-dynamic-fn-redefs [setting/create-setting! race]
              (is (= "theirs" (test-setting-init-elsewhere)))))
          (is (= "theirs" (t2/select-one-fn :value :model/Setting :key "test-setting-init-elsewhere"))))
        (finally
          (setting/set! :test-setting-init-elsewhere nil))))))

(def ^:private init-masked-calls (atom 0))

(defsetting test-setting-init-masked
  "Test setting - this only shows up in dev (an initialized secret whose getter masks it)"
  :visibility :internal
  :encryption :no
  :init       (fn [] (swap! init-masked-calls inc) "ours")
  :getter     (fn [] (some-> (setting/get-value-of-type :string :test-setting-init-masked) (u.str/mask 1))))

(deftest init-returns-the-raw-value-another-instance-stored-test
  (testing "The first read past a masking getter returns the stored value, not the masked one"
    (setting/set! :test-setting-init-masked nil)
    (try
      (t2/insert! :model/Setting {:key "test-setting-init-masked", :value "their-secret"})
      (let [unmasked #(setting/get-value-of-type :string :test-setting-init-masked)]
        (is (= ["their-secret" "their-secret"] [(unmasked) (unmasked)])))
      (is (= (u.str/mask "their-secret" 1) (test-setting-init-masked)))
      (finally
        (setting/set! :test-setting-init-masked nil)))))

(deftest init-waits-for-the-lock-test
  (testing "An initializer waits for another instance that is initializing, and takes the value it stored"
    (setting/set! :test-setting-init-masked nil)
    (reset! init-masked-calls 0)
    (try
      (let [started (promise)
            reader  (atom nil)]
        ;; this thread stands for the other instance: it holds the lock while it stores its value
        (cluster-lock/with-cluster-lock ::setting/init-setting
          ;; a plain thread, which inherits no transaction
          (reset! reader (let [result (promise)]
                           (.start (Thread. ^Runnable (fn []
                                                        (deliver started true)
                                                        (deliver result
                                                                 (try
                                                                   (setting/get-value-of-type :string :test-setting-init-masked)
                                                                   (catch Throwable e e))))))
                           result))
          (deref started 5000 ::timeout)
          (is (= ::waiting (deref @reader 300 ::waiting)) "the reader waits while the lock is held")
          (t2/insert! :model/Setting {:key "test-setting-init-masked", :value "theirs"}))
        (is (= "theirs" (deref @reader 10000 ::timeout))))
      (is (zero? @init-masked-calls) "its own initializer never ran")
      (is (= "theirs" (t2/select-one-fn :value :model/Setting :key "test-setting-init-masked")))
      (finally
        (setting/set! :test-setting-init-masked nil)))))

(def ^:private init-counted-calls (atom 0))

(defsetting test-setting-init-counted
  "Test setting - this only shows up in dev (initialized to a new value on each call)"
  :visibility :internal
  :encryption :no
  :init       (fn [] (swap! init-counted-calls inc) (str (random-uuid))))

(deftest init-from-many-threads-test
  (testing "Threads that read an uninitialized setting at the same time all get the one value that is stored"
    (mt/with-temporary-raw-setting-values [test-setting-init-counted nil]
      (reset! init-counted-calls 0)
      (let [threads 8
            lock    (mt/original-fn #'cluster-lock/do-with-cluster-lock)
            missing (CyclicBarrier. threads)
            read    (fn []
                      (if (= :h2 (mdb/db-type))
                        ;; H2's local lock lets one thread at a time get as far as the cluster lock
                        (test-setting-init-counted)
                        ;; every thread finds the value missing before any of them takes the lock
                        (mt/with-dynamic-fn-redefs [cluster-lock/do-with-cluster-lock (fn [opts thunk]
                                                                                        (.await missing 10 TimeUnit/SECONDS)
                                                                                        (lock opts thunk))]
                          (test-setting-init-counted))))
            readers (doall (repeatedly threads (fn []
                                                 (let [result (promise)]
                                                   ;; a plain thread, which inherits no transaction
                                                   (.start (Thread. ^Runnable (fn []
                                                                                (deliver result
                                                                                         (try
                                                                                           (read)
                                                                                           (catch Throwable e e))))))
                                                   result))))
            values  (mapv #(deref % 30000 ::timeout) readers)]
        (is (= #{(t2/select-one-fn :value :model/Setting :key "test-setting-init-counted")} (set values)))
        (is (= 1 @init-counted-calls))))))

(deftest init-in-a-transaction-that-holds-the-lock-test
  (testing "A transaction that initialized a setting can initialize another while a thread waits to initialize a third"
    ;; H2's cluster lock is free again as soon as a value is stored
    (when-not (= :h2 (mdb/db-type))
      (mt/with-temporary-raw-setting-values [test-setting-init-elsewhere nil
                                             test-setting-custom-init    nil
                                             test-setting-init-masked    nil]
        (let [waiter (promise)]
          (t2/with-transaction [_conn]
            (is (= "ours" (test-setting-init-elsewhere)))
            ;; a plain thread, which inherits no transaction
            (.start (Thread. ^Runnable (fn []
                                         (deliver waiter (try
                                                           (setting/get-value-of-type :string :test-setting-init-masked)
                                                           (catch Throwable e e))))))
            (is (= ::waiting (deref waiter 500 ::waiting)))
            (is (some? (test-setting-custom-init))))
          (is (= "ours" (deref waiter 10000 ::timeout))))))))

(deftest init-retries-a-transient-error-test
  (testing "A write that loses to another node as a deadlock is retried, and finds the value that node stored"
    ;; H2's cluster lock retries nothing
    (when-not (= :h2 (mdb/db-type))
      (mt/with-temporary-raw-setting-values [test-setting-init-elsewhere nil]
        (let [calls (atom 0)]
          (mt/with-dynamic-fn-redefs [setting/create-setting!
                                      (fn [setting-key _value]
                                        (swap! calls inc)
                                        ;; An independent commit, like a Galera node outside our lock.
                                        (mdb.connection/with-unshared-connection [conn]
                                          (t2/insert! :conn conn :model/Setting {:key setting-key, :value "theirs"}))
                                        (throw (case (mdb/db-type)
                                                 :postgres (SQLException. "deadlock detected" "40P01")
                                                 :mysql    (SQLException. "Deadlock found" "40001" 1213))))]
            (is (= "theirs" (test-setting-init-elsewhere))))
          (is (= 1 @calls)))))))

(deftest init-failure-leaves-no-value-in-the-cache-test
  (testing "When the write of an initial value rolls back, the cache doesn't keep the value"
    (setting/set! :test-setting-init-masked nil)
    (setting.cache/restore-cache!)
    (let [read-unmasked  #(setting/get-value-of-type :string :test-setting-init-masked)
          stored         #(t2/select-one-fn :value :model/Setting :key "test-setting-init-masked")
          ;; the cache as it is, without a check that would reload it
          cached         #(get (setting.cache/cache) "test-setting-init-masked")
          roll-back!     (fn [] (throw (ex-info "roll back" {})))]
      (try
        (doseq [[message thunk]
                {"with the transaction of its caller"
                 #(t2/with-transaction [_conn]
                    (is (= "ours" (read-unmasked)))
                    (roll-back!))

                 "with its own transaction"
                 #(mt/with-dynamic-fn-redefs [cluster-lock/do-with-cluster-lock (fn [_opts thunk]
                                                                                  (t2/with-transaction [_conn]
                                                                                    (thunk)
                                                                                    (roll-back!)))]
                    (read-unmasked))}]
          (testing message
            (is (thrown-with-msg? Exception #"roll back" (thunk)))
            (is (= [nil nil] [(stored) (cached)]))))
        (finally
          (setting/set! :test-setting-init-masked nil))))))

(defsetting test-setting-init-gated
  "Test setting - this only shows up in dev (initialized, but only when its feature is on)"
  :visibility :internal
  :encryption :no
  :feature    :test-feature
  :init       (constantly "gated"))

(def ^:private init-fails? (atom false))

(defsetting test-setting-init-can-fail
  "Test setting - this only shows up in dev (its initializer can be made to fail)"
  :visibility :internal
  :encryption :no
  :init       (fn [] (if @init-fails? (throw (ex-info "no value today" {})) "generated")))

(defn- stored-setting [setting-key]
  (t2/select-one-fn :value :model/Setting :key setting-key))

(deftest initialize-missing-settings-test
  (mt/with-temp-empty-app-db [_conn :h2]
    (mdb/setup-db! :create-sample-content? false)
    (t2/insert! :model/Setting {:key "test-setting-init-elsewhere", :value "theirs"})
    (setting/initialize-missing-settings!)
    (testing "every setting with an initializer that makes a value has a stored one"
      (is (= [] (for [{setting-name :name, :keys [init feature]} (vals @setting/registered-settings)
                      :when (and init
                                 (not feature)
                                 (some? (init))
                                 (nil? (stored-setting (name setting-name))))]
                  setting-name))))
    (testing "a value that was already stored is kept"
      (is (= "theirs" (stored-setting "test-setting-init-elsewhere"))))
    (testing "running it again generates nothing"
      (let [generated (stored-setting "test-setting-init-counted")]
        (reset! init-counted-calls 0)
        (setting/initialize-missing-settings!)
        (is (= [generated 0] [(stored-setting "test-setting-init-counted") @init-counted-calls]))))))

(deftest initialize-missing-settings-with-a-feature-test
  (mt/with-temp-empty-app-db [_conn :h2]
    (mdb/setup-db! :create-sample-content? false)
    (testing "a setting whose feature is off is left missing, without a warning"
      (mt/with-premium-features #{}
        (mt/with-log-messages-for-level [messages [metabase.settings.models.setting :warn]]
          (setting/initialize-missing-settings!)
          (is (not-any? #(str/includes? (:message %) "test-setting-init-gated") (messages)))))
      (is (nil? (stored-setting "test-setting-init-gated"))))
    (testing "and is generated once the feature is on"
      (mt/with-premium-features #{:test-feature}
        (setting/initialize-missing-settings!))
      (is (= "gated" (stored-setting "test-setting-init-gated"))))))

(deftest initialize-missing-settings-continues-after-a-failure-test
  (mt/with-temp-empty-app-db [_conn :h2]
    (mdb/setup-db! :create-sample-content? false)
    (try
      (reset! init-fails? true)
      (mt/with-log-messages-for-level [messages [metabase.settings.models.setting :warn]]
        (setting/initialize-missing-settings!)
        (is (= 1 (count (filter #(str/includes? (:message %) "initialize setting test-setting-init-can-fail") (messages))))))
      (is (nil? (stored-setting "test-setting-init-can-fail")))
      (testing "settings after the one that failed are initialized"
        (is (some? (stored-setting "test-setting-init-counted"))))
      (testing "its first read tries again"
        (reset! init-fails? false)
        (is (= "generated" (test-setting-init-can-fail)))
        (is (= "generated" (stored-setting "test-setting-init-can-fail"))))
      (finally
        (reset! init-fails? false)))))

(deftest init-with-audited-value-test
  (doseq [setting-k [:test-setting-init-audit-getter :test-setting-init-audit-raw-value]]
    (testing (str setting-k " initializes once, without its audit reads initializing it again")
      (setting/set! setting-k nil)
      (try
        (is (= "initial" (setting/get setting-k)))
        (is (= "initial" (#'setting/read-setting setting-k)))
        (testing "clearing it leaves it cleared until the next read"
          (setting/set! setting-k nil)
          (is (nil? (#'setting/read-setting setting-k))))
        (finally
          (setting/set! setting-k nil))))))

(def ^:private base-options
  {:setter   :none
   :default  "totally-basic"})

(defsetting test-no-default-with-base-setting
  "Setting to test the `:base` property of settings. This only shows up in dev."
  :visibility :internal
  :base       base-options
  :encryption :when-encryption-key-set)

(defsetting test-default-with-base-setting
  "Setting to test the `:base` property of settings. This only shows up in dev."
  :visibility :internal
  :base       base-options
  :default    "fully-bespoke"
  :encryption :when-encryption-key-set)

(deftest ^:parallel defsetting-with-base-test
  (testing "A setting which specifies some base options"
    (testing "Uses base options when no top-level options are specified"
      (let [without-override (setting/resolve-setting :test-no-default-with-base-setting)]
        (is (= "totally-basic" (:default without-override)))
        (is (= "totally-basic" (test-no-default-with-base-setting)))))
    (testing "Uses top-level options when they are specified"
      (let [with-override (setting/resolve-setting :test-default-with-base-setting)]
        (is (= "fully-bespoke" (:default with-override)))
        (is (= "fully-bespoke" (test-default-with-base-setting)))))))

;; Avoid a false positive from `deftest-check-parallel` due to referencing the setter function.
;; Even though we only resolve the (non-existent) setter, and don't call anything, the linter flags it.
#_{:clj-kondo/ignore [:metabase/validate-deftest]}
(deftest ^:parallel defsetting-with-setter-in-base-test
  (testing "A setting which inherits :setter from the base options"
    (let [setting (setting/resolve-setting :test-default-with-base-setting)]
      (testing "Does not generate a setter"
        (is (= :none (:setter setting)))
        (is (nil? (resolve 'test-default-with-base-setting!)))))))

(deftest defsetting-setter-fn-test
  (test-setting-2! "FANCY NEW VALUE <3")
  (is (= "FANCY NEW VALUE <3"
         (test-setting-2)))
  (is (= "FANCY NEW VALUE <3"
         (db-fetch-setting :test-setting-2))))

(deftest set!-test
  (setting/set! :test-setting-2 "WHAT A NICE VALUE <3")
  (is (= "WHAT A NICE VALUE <3"
         (test-setting-2)))
  (is (= "WHAT A NICE VALUE <3"
         (db-fetch-setting :test-setting-2))))

(deftest set-many!-test
  (testing "should be able to set multiple settings at one time"
    (setting/set-many! {:test-setting-1 "I win!"
                        :test-setting-2 "For realz"})
    (is (= "I win!"
           (db-fetch-setting :test-setting-1)))
    (is (= "For realz"
           (db-fetch-setting :test-setting-2))))
  (testing "unregistered settings should be silently skipped"
    (setting/set-many! {:test-setting-1 "known value"
                        :totally-fake-setting "unknown value"})
    (is (= "known value"
           (db-fetch-setting :test-setting-1)))
    (is (not (setting/registered? :totally-fake-setting))))
  (testing "if one change fails, the entire set of changes should be reverted"
    (mt/with-temporary-setting-values [test-setting-1 "123"
                                       test-setting-2 "123"]
      (let [orig  (mt/original-fn #'setting/set!)
            calls (atom 0)]
        ;; allow the first Setting change to succeed, then throw an Exception after that
        (mt/with-dynamic-fn-redefs [setting/set! (fn [& args]
                                                   (if (zero? @calls)
                                                     (do
                                                       (swap! calls inc)
                                                       (apply orig args))
                                                     (throw (ex-info "Oops!" {}))))]
          (is (thrown-with-msg?
               Throwable
               #"Oops"
               (setting/set-many! {:test-setting-1 "ABC", :test-setting-2 "DEF"})))
          (testing "changes should be reverted"
            (is (= "123"
                   (test-setting-1)))
            (is (= "123"
                   (test-setting-2)))))))))

(deftest delete-test
  (testing "delete"
    (testing "w/o default value"
      (test-setting-1! "COOL")
      (is (= "COOL"
             (test-setting-1)))
      (is (true?
           (setting-exists-in-db? :test-setting-1)))
      (test-setting-1! nil)
      (is (= nil
             (test-setting-1)))
      (is (= nil
             (setting/get :test-setting-1)))
      (is (= false
             (setting-exists-in-db? :test-setting-1))))
    (testing "w/ default value"
      (test-setting-2! "COOL")
      (is (= "COOL"
             (test-setting-2)))
      (is (true?
           (setting-exists-in-db? :test-setting-2)))
      (test-setting-2! nil)
      (is (= "[Default Value]"
             (test-setting-2))
          "default value should get returned if none is set")
      (is (= false
             (setting-exists-in-db? :test-setting-2))
          "setting still shouldn't exist in the DB"))))

;;; --------------------------------------------- all & user-facing-info ---------------------------------------------

;; these tests are to check that settings get returned with the correct information; these functions are what feed
;; into the API

(defn- user-facing-info-with-db-and-env-var-values! [setting db-value env-var-value]
  (tu/do-with-temporary-setting-value!
   setting db-value
   (fn []
     (tu/do-with-temp-env-var-value!
      (setting/setting-env-map-name (keyword setting))
      env-var-value
      (fn []
        (dissoc (#'setting/user-facing-info (#'setting/resolve-setting setting))
                :key :description))))))

(deftest user-facing-info-test
  (testing "user-facing info w/ no db value, no env var value, no default value"
    (is (= {:value nil, :is_env_setting false, :env_name "MB_TEST_SETTING_1", :default nil}
           (user-facing-info-with-db-and-env-var-values! :test-setting-1 nil nil))))
  (testing "user-facing info w/ no db value, no env var value, default value"
    (is (= {:value nil, :is_env_setting false, :env_name "MB_TEST_SETTING_2", :default "[Default Value]"}
           (user-facing-info-with-db-and-env-var-values! :test-setting-2 nil nil))))
  (testing "user-facing info w/ no db value, env var value, no default value -- shouldn't leak env var value"
    (is (= {:value nil, :is_env_setting true, :env_name "MB_TEST_SETTING_1", :default "Using value of env var $MB_TEST_SETTING_1"}
           (user-facing-info-with-db-and-env-var-values! :test-setting-1 nil "TOUCANS"))))
  (testing "user-facing info w/ no db value, env var value, default value"
    (is (= {:value nil, :is_env_setting true, :env_name "MB_TEST_SETTING_2", :default "Using value of env var $MB_TEST_SETTING_2"}
           (user-facing-info-with-db-and-env-var-values! :test-setting-2 nil "TOUCANS"))))
  (testing "user-facing info w/ db value, no env var value, no default value"
    (is (= {:value "WOW", :is_env_setting false, :env_name "MB_TEST_SETTING_1", :default nil}
           (user-facing-info-with-db-and-env-var-values! :test-setting-1 "WOW" nil))))
  (testing "user-facing info w/ db value, no env var value, default value"
    (is (= {:value "WOW", :is_env_setting false, :env_name "MB_TEST_SETTING_2", :default "[Default Value]"}
           (user-facing-info-with-db-and-env-var-values! :test-setting-2 "WOW" nil))))
  (testing "user-facing info w/ db value, env var value, no default value -- the env var should take precedence over the db value, but should be obfuscated"
    (is (= {:value nil, :is_env_setting true, :env_name "MB_TEST_SETTING_1", :default "Using value of env var $MB_TEST_SETTING_1"}
           (user-facing-info-with-db-and-env-var-values! :test-setting-1 "WOW" "ENV VAR"))))
  (testing "user-facing info w/ db value, env var value, default value -- env var should take precedence over default, but should be obfuscated"
    (is (= {:value nil, :is_env_setting true, :env_name "MB_TEST_SETTING_2", :default "Using value of env var $MB_TEST_SETTING_2"}
           (user-facing-info-with-db-and-env-var-values! :test-setting-2 "WOW" "ENV VAR")))))

(deftest writable-settings-test
  (testing `setting/writable-settings
    (mt/with-test-user :crowberto
      (test-setting-1! nil)
      (test-setting-2! "TOUCANS")
      (is (= {:key            :test-setting-2
              :value          "TOUCANS"
              :description    "Test setting - this only shows up in dev (2)"
              :is_env_setting false
              :env_name       "MB_TEST_SETTING_2"
              :default        "[Default Value]"}
             (some (fn [setting]
                     (when (re-find #"^test-setting-2$" (name (:key setting)))
                       setting))
                   (setting/writable-settings))))
      (testing "with a custom getter"
        (test-setting-1! nil)
        (test-setting-2! "TOUCANS")
        (is (= {:key            :test-setting-2
                :value          7
                :description    "Test setting - this only shows up in dev (2)"
                :is_env_setting false
                :env_name       "MB_TEST_SETTING_2"
                :default        "[Default Value]"}
               (some (fn [setting]
                       (when (re-find #"^test-setting-2$" (name (:key setting)))
                         setting))
                     (setting/writable-settings :getter (comp count (partial setting/get-value-of-type :string)))))))
      ;; TODO -- probably don't need both this test and the "TOUCANS" test above, we should combine them
      (testing "test settings"
        (test-setting-1! nil)
        (test-setting-2! "S2")
        (is (= [{:key            :test-setting-1
                 :value          nil
                 :is_env_setting false
                 :env_name       "MB_TEST_SETTING_1"
                 :description    "Test setting - this only shows up in dev (1)"
                 :default        nil}
                {:key            :test-setting-2
                 :value          "S2"
                 :is_env_setting false
                 :env_name       "MB_TEST_SETTING_2"
                 :description    "Test setting - this only shows up in dev (2)"
                 :default        "[Default Value]"}]
               (for [setting (setting/writable-settings)
                     :when   (re-find #"^test-setting-\d$" (name (:key setting)))]
                 setting)))))))

(defsetting test-i18n-setting
  (deferred-tru "Test setting - with i18n")
  :encryption :when-encryption-key-set)

(deftest validate-description-test
  (testing "Validate setting description with i18n string"
    (mt/with-test-user :crowberto
      (mt/with-mock-i18n-bundles! {"zz" {:messages {"Test setting - with i18n" "TEST SETTING - WITH I18N"}}}
        (letfn [(description []
                  (some (fn [{:keys [key description]}]
                          (when (= :test-i18n-setting key)
                            description))
                        (setting/writable-settings)))]
          (is (= "Test setting - with i18n"
                 (description)))
          (mt/with-user-locale "zz"
            (is (= "TEST SETTING - WITH I18N"
                   (description)))))))))

(defsetting test-dynamic-i18n-setting
  (deferred-tru "Test setting - with i18n: {0}" (test-i18n-setting))
  :encryption :when-encryption-key-set)

(deftest dynamic-description-test
  (testing "Descriptions with i18n string should update if it depends on another setting's value."
    (mt/with-test-user :crowberto
      (mt/with-mock-i18n-bundles! {"zz" {:messages {"Test setting - with i18n: {0}" "TEST SETTING - WITH I18N: {0}"}}}
        (letfn [(description []
                  (some (fn [{:keys [key description]}]
                          (when (= :test-dynamic-i18n-setting key)
                            description))
                        (setting/writable-settings)))]
          (test-i18n-setting! "test-setting-value!")
          (is (= "Test setting - with i18n: test-setting-value!"
                 (description)))
          (mt/with-user-locale "zz"
            (is (= "TEST SETTING - WITH I18N: test-setting-value!"
                   (description))))
          (test-i18n-setting! nil))))))

;;; ------------------------------------------------ BOOLEAN SETTINGS ------------------------------------------------

(deftest boolean-settings-tag-test
  (testing "Boolean settings should have correct `:tag` metadata"
    (test-assert-setting-has-tag #'test-boolean-setting 'java.lang.Boolean)))

(deftest boolean-setting-user-facing-info-test
  (is (= {:value nil, :is_env_setting false, :env_name "MB_TEST_BOOLEAN_SETTING", :default nil}
         (user-facing-info-with-db-and-env-var-values! :test-boolean-setting nil nil))))

(deftest boolean-setting-env-vars-test
  (testing "values set by env vars should never be shown to the User"
    (let [expected {:value          nil
                    :is_env_setting true
                    :env_name       "MB_TEST_BOOLEAN_SETTING"
                    :default        "Using value of env var $MB_TEST_BOOLEAN_SETTING"}]
      (is (= expected
             (user-facing-info-with-db-and-env-var-values! :test-boolean-setting nil "true")))
      (testing "env var values should be case-insensitive"
        (is (= expected
               (user-facing-info-with-db-and-env-var-values! :test-boolean-setting nil "TRUE"))))))
  (testing "if value isn't true / false"
    (testing "getter should throw exception"
      (is (thrown-with-msg?
           Exception
           #"Invalid value for string: must be either \"true\" or \"false\" \(case-insensitive\)"
           (test-boolean-setting! "X"))))
    (testing "user-facing info should just return `nil` instead of failing entirely"
      (is (= {:value          nil
              :is_env_setting true
              :env_name       "MB_TEST_BOOLEAN_SETTING"
              :default        "Using value of env var $MB_TEST_BOOLEAN_SETTING"}
             (user-facing-info-with-db-and-env-var-values! :test-boolean-setting nil "X"))))))

(deftest set-boolean-setting-test
  (testing "should be able to set value with a string..."
    (is (= "false"
           (test-boolean-setting! "FALSE")))
    (is (= false
           (test-boolean-setting)))
    (testing "... or a boolean"
      (is (= "false"
             (test-boolean-setting! false)))
      (is (= false
             (test-boolean-setting))))))

;;; ------------------------------------------------- JSON SETTINGS --------------------------------------------------

(deftest set-json-setting-test
  (is (= "{\"a\":100,\"b\":200}"
         (test-json-setting! {:a 100, :b 200})))
  (is (= {:a 100, :b 200}
         (test-json-setting))))

(deftest db-stored-value-test
  (testing "should expose the raw DB/cache value through the public API"
    (is (= "raw-value"
           (mt/with-dynamic-fn-redefs [setting/db-or-cache-value (constantly "raw-value")]
             (setting/db-stored-value :test-setting-1))))))

;;; -------------------------------------------------- CSV Settings --------------------------------------------------

(defn- fetch-csv-setting-value! [v]
  (mt/with-dynamic-fn-redefs [setting/db-or-cache-value (constantly v)]
    (test-csv-setting)))

(deftest get-csv-setting-test
  (testing "should be able to fetch a simple CSV setting"
    (is (= ["A" "B" "C"]
           (fetch-csv-setting-value! "A,B,C"))))
  (testing "should also work if there are quoted values that include commas in them"
    (is  (= ["A" "B" "C1,C2" "ddd"]
            (fetch-csv-setting-value! "A,B,\"C1,C2\",ddd"))))
  (testing "ignores spaces around entries, and blank entries, as an env var or a stored string can have them"
    (is (= ["A" "B" "C"]
           (fetch-csv-setting-value! " A , B,, C ,"))))
  (testing "reads only the first line"
    (is (= ["A" "B"]
           (fetch-csv-setting-value! "A,B\nC"))))
  (testing "reads an empty string as nil, and only blank entries as an empty list"
    (is (nil? (fetch-csv-setting-value! "")))
    (is (= [] (fetch-csv-setting-value! ",")))))

(defn- set-and-fetch-csv-setting-value! [v]
  (test-csv-setting! v)
  {:db-value     (t2/select-one-fn :value :model/Setting :key "test-csv-setting")
   :parsed-value (test-csv-setting)})

(deftest csv-setting-test
  (testing "should be able to correctly set a simple CSV setting"
    (is (= {:db-value "A,B,C", :parsed-value ["A" "B" "C"]}
           (set-and-fetch-csv-setting-value! ["A" "B" "C"]))))
  (testing "should be a able to set a CSV setting with a value that includes commas"
    (is (= {:db-value "A,B,C,\"D1,D2\"", :parsed-value ["A" "B" "C" "D1,D2"]}
           (set-and-fetch-csv-setting-value! ["A" "B" "C" "D1,D2"]))))
  (testing "stores entries without surrounding spaces, and drops blank ones"
    (is (= {:db-value "A,B,C,D", :parsed-value ["A" "B" "C" "D"]}
           (set-and-fetch-csv-setting-value! ["A" "B" "" "C" " D "]))))
  (testing "stores numbers and booleans in a list as text"
    (is (= {:db-value "1,true,A", :parsed-value ["1" "true" "A"]}
           (set-and-fetch-csv-setting-value! [1 true "A"]))))
  (testing "keeps spaces and newlines inside an entry"
    (is (= {:db-value "A,\"B\nC\",D E", :parsed-value ["A" "B\nC" "D E"]}
           (set-and-fetch-csv-setting-value! ["A" "B\nC" "D E"]))))
  (testing "should be able to set nil CSV setting"
    (is (= {:db-value nil, :parsed-value nil}
           (set-and-fetch-csv-setting-value! nil))))
  (testing "default values for CSV settings should work"
    (test-csv-setting-with-default! nil)
    (is (= ["A" "B" "C"]
           (test-csv-setting-with-default)))))

(deftest csv-setting-string-value-test
  (testing "stores a CSV string in the same form as a list"
    (is (= {:db-value "A,B,\"C1,C2\"", :parsed-value ["A" "B" "C1,C2"]}
           (set-and-fetch-csv-setting-value! " A , B,,\"C1,C2\""))))
  (testing "drops spaces inside quotes too, as the stored form has no quotes to keep them"
    (is (= {:db-value "A,E", :parsed-value ["A" "E"]}
           (set-and-fetch-csv-setting-value! "A,\" E \""))))
  (testing "accepts a string that ends in blank lines"
    (doseq [trailing ["A,B\n\n" "A,B\r\n \r\n"]]
      (testing (pr-str trailing)
        (is (= {:db-value "A,B", :parsed-value ["A" "B"]}
               (set-and-fetch-csv-setting-value! trailing)))))))

(deftest csv-setting-invalid-string-test
  (testing "rejects a CSV string that does not parse, or spans several lines, and keeps the stored value"
    (test-csv-setting! "C,D")
    (doseq [[bad message] [["A,\"B"  "Invalid comma-separated value."]
                           ["A\nB"   "Put comma-separated values on one line."]]]
      (testing (pr-str bad)
        (is (= [message {:status-code 400}]
               (try
                 (test-csv-setting! bad)
                 nil
                 (catch clojure.lang.ExceptionInfo e
                   [(ex-message e) (ex-data e)]))))
        (is (= ["C" "D"] (test-csv-setting)))))))

(deftest csv-setting-empty-value-test
  (testing "stores nothing for a value with no entries, so the default applies"
    (try
      (doseq [empty-value ["" " " " , " [] [" "]]]
        (testing (pr-str empty-value)
          (is (= {:db-value nil, :parsed-value nil}
                 (set-and-fetch-csv-setting-value! empty-value)))
          (test-csv-setting-with-default! ["X"])
          (test-csv-setting-with-default! empty-value)
          (is (= ["A" "B" "C"] (test-csv-setting-with-default)))))
      (finally
        (test-csv-setting-with-default! nil)))))

(deftest csv-setting-user-facing-value-test
  (testing "`user-facing-value` should be `nil` for CSV Settings with default values"
    (test-csv-setting-with-default! nil)
    (is (= nil
           (setting/user-facing-value :test-csv-setting-with-default)))))

;;; ----------------------------------------------- Encrypted Settings -----------------------------------------------

(defn- raw-setting-value-with-aad
  "The setting's `value_with_aad` exactly as it sits in the DB, bypassing the model's decrypting read."
  [setting-key]
  (-> (mdb/query {:select [:value_with_aad]
                  :from   [(t2/table-name :model/Setting)]
                  :where  [:= :key (name setting-key)]})
      first :value_with_aad))

(defn- aad-opts
  "Encryption opts binding a value to `setting-key`, as the Setting model stores one."
  [setting-key & {:as more}]
  (merge {:aad (mdb.setting/setting-aad (name setting-key))} more))

(defn- decrypt-setting-value
  "Decrypt `raw`, a `value_with_aad`, under the AAD of `setting-key`."
  [setting-key raw]
  (encryption/decrypt raw (aad-opts setting-key)))

(deftest encrypted-settings-test
  (testing "If encryption is *enabled*, make sure Settings get saved as encrypted!"
    ;; Setting an encryption key without running encrypt-db leaves the other encrypted settings in the shared app DB
    ;; stored plaintext, and restoring the whole-table settings cache strictly decrypts every one of them. Use an
    ;; isolated app DB so this test's key only meets settings it wrote itself -- and write without a key first: every
    ;; write under a key leaves ciphertext behind (the last-updated marker included) that nothing can read once the
    ;; key is gone.
    (mt/with-temp-empty-app-db [_conn :h2]
      (mdb/setup-db! :create-sample-content? false)
      (testing "If encryption is not enabled, of course Settings shouldn't get saved as encrypted."
        (encryption-test/with-secret-key nil
          (toucan-name! "Sad Can")
          (is (= "Sad Can"
                 (raw-setting-value-with-aad :toucan-name)))))
      (encryption-test/with-secret-key "ABCDEFGH12345678"
        ;; every row so far is plaintext, which a strict read under a key rejects -- so do what `enable-encryption`
        ;; does before the first write restores the settings cache over them
        (mdb/encrypt-db (mdb/db-type) (mdb/data-source) nil)
        (toucan-name! "Sad Can")
        (is (u/base64-string? (raw-setting-value-with-aad :toucan-name)))
        (testing "the ciphertext is bound to the setting it belongs to: it decrypts under that name and no other"
          (is (= "Sad Can"
                 (decrypt-setting-value :toucan-name (raw-setting-value-with-aad :toucan-name))))
          (is (thrown? Throwable (encryption/decrypt (raw-setting-value-with-aad :toucan-name))))
          (is (thrown? Throwable (decrypt-setting-value :site-name (raw-setting-value-with-aad :toucan-name)))))
        (testing "make sure it can be decrypted as well..."
          (is (= "Sad Can"
                 (toucan-name))))))))

(deftest decrypt-error-names-setting-test
  (testing "a Setting row that fails the decrypting read names the setting in the message (and never the value)"
    (encryption-test/with-secret-key "0123456789abcdef"
      (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                    #"Error reading setting \"toucan-name\": Expected an encrypted value"
                                    (#'setting/read-setting-value {:key "toucan-name" :value_with_aad "plaintext-sekret"})))]
        (is (not (re-find #"sekret" (ex-message e))))
        (is (= "toucan-name" (:setting-key (ex-data e))))))))

(deftest setting-value-aad-test
  (let [read-value #'setting/read-setting-value]
    (encryption-test/with-secret-key "ABCDEFGH12345678"
      (testing "a value round trips through the AAD naming its setting"
        (is (= "Sad Can"
               (:value (read-value {:key "test-setting-1"
                                    :value_with_aad (encryption/encrypt "Sad Can" (aad-opts :test-setting-1))})))))
      (testing "a value moved to another setting's row is rejected, and the message never carries the value"
        (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                      #"Error reading setting \"test-setting-2\""
                                      (read-value {:key "test-setting-2"
                                                   :value_with_aad (encryption/encrypt "Sad Can" (aad-opts :test-setting-1))})))]
          (is (not (re-find #"Sad Can" (ex-message e))))))
      (testing "a plaintext value is rejected while a key is set"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"Expected an encrypted value"
                              (read-value {:key "test-setting-1" :value_with_aad "Sad Can"}))))
      (testing "a row written only by a version predating `value_with_aad` reads as no value at all"
        (is (= {:key "test-setting-1" :value nil :value_with_aad nil}
               (read-value {:key "test-setting-1" :value "Sad Can" :value_with_aad nil}))))
      (testing "a key with no `defsetting` reads as no value at all, without so much as a decrypt"
        (is (= {:key "no-such-setting" :value nil :value_with_aad "not even ciphertext"}
               (read-value {:key "no-such-setting" :value_with_aad "not even ciphertext"})))))
    (testing "a key with no `defsetting` cannot be written: how it is stored is the setting's to decide"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown setting: no-such-setting"
                            (#'setting/write-setting-value {:key "no-such-setting" :value "Sad Can"}))))))

(deftest settings-last-updated-row-written-only-by-cache-test
  (testing "settings-last-updated row cannot be written through the model"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You cannot update `settings-last-updated` yourself"
                          (t2/insert! :model/Setting :key setting.cache/settings-last-updated-key :value "2020-01-01")))
    (setting.cache/update-settings-last-updated!)
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You cannot update `settings-last-updated` yourself"
                          (t2/update! :model/Setting :key setting.cache/settings-last-updated-key {:value "2020-01-01"})))
    (testing "nor through the setting framework"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You cannot update `settings-last-updated` yourself"
                            (setting/set-value-of-type! :string :settings-last-updated "2020-01-01"))))))

(deftest previously-encrypted-settings-test
  (testing "Make sure settings that were encrypted don't cause `user-facing-info` to blow up if encyrption key changed"
    (mt/with-temp-empty-app-db [_conn :h2]
      (mdb/setup-db! :create-sample-content? false)
      ;; No `discard-setting-changes`: restoring the setting means writing it back without the key it was written
      ;; under, and a write restores the whole settings cache over the row it cannot read. The temp app DB is thrown
      ;; away either way.
      (encryption-test/with-secret-key "0B9cD6++AME+A7/oR7Y2xvPRHX3cHA2z7w+LbObd/9Y="
        (test-json-setting! {:abc 123})
        (is (not= "{\"abc\":123}"
                  (raw-setting-value-with-aad :test-json-setting))))
      (testing (str "If fetching the Setting fails (e.g. because key changed) `user-facing-info` should return `nil` "
                    "rather than failing entirely")
        (encryption-test/with-secret-key nil
          (binding [config/*disable-setting-cache* true]
            (is (= {:key            :test-json-setting
                    :value          nil
                    :is_env_setting false
                    :env_name       "MB_TEST_JSON_SETTING"
                    :description    "Test setting - this only shows up in dev (4)"
                    :default        nil}
                   (#'setting/user-facing-info (setting/resolve-setting :test-json-setting))))))))))

;;; ----------------------------------------------- TIMESTAMP SETTINGS -----------------------------------------------

(defsetting test-timestamp-setting
  "Test timestamp setting"
  :visibility :internal
  :type :timestamp)

(deftest timestamp-settings-test
  (test-assert-setting-has-tag #'test-timestamp-setting 'java.time.temporal.Temporal)
  (testing "make sure we can set & fetch the value and that it gets serialized/deserialized correctly"
    (test-timestamp-setting! #t "2018-07-11T09:32:00.000Z")
    (is (= #t "2018-07-11T09:32:00.000Z"
           (test-timestamp-setting)))))

;;; ----------------------------------------------- Uncached Settings ------------------------------------------------

(defn clear-settings-last-updated-value-in-db!
  "Deletes the timestamp for the last updated setting from the DB."
  []
  (t2/delete! (t2/table-name :model/Setting) :key setting.cache/settings-last-updated-key))

(defn settings-last-updated-value-in-db
  "Fetches the timestamp of the last updated setting."
  []
  (t2/select-one-fn :value :model/Setting :key setting.cache/settings-last-updated-key))

(defsetting uncached-setting
  "A test setting that should *not* be cached."
  :visibility :internal
  :cache? false
  :encryption :when-encryption-key-set)

(deftest uncached-settings-test
  (encryption-test/with-secret-key nil
    (testing "make sure uncached setting still saves to the DB"
      (uncached-setting! "ABCDEF")
      (is (= "ABCDEF"
             (raw-setting-value-with-aad "uncached-setting"))))
    (testing "make sure that fetching the Setting always fetches the latest value from the DB"
      (uncached-setting! "ABCDEF")
      (t2/update! :model/Setting {:key "uncached-setting"}
                  {:value "123456"})
      (is (= "123456"
             (uncached-setting))))
    (testing "make sure that updating the setting doesn't update the last-updated timestamp in the cache $$"
      (clear-settings-last-updated-value-in-db!)
      (uncached-setting! "abcdef")
      (is (= nil
             (settings-last-updated-value-in-db))))))

;;; ---------------------------------------------- Runtime Setting Options ----------------------------------------------

(def my-setter :none)

(defsetting test-dynamic-setting
  (deferred-tru "This is a sample sensitive Setting.")
  :type       :integer
  :setter     my-setter
  :visibility (if (some? my-setter) :internal :public))

(deftest var-value-test
  (let [setting-definition (setting/resolve-setting :test-dynamic-setting)]
    (testing "The defsetting macro allows references to vars for inputs"
      (is (= :none (:setter setting-definition)))
      (testing "And these options are used everywhere as expected"
        (is (not (resolve `test-dynamic-setting!)))))
    (testing "The defsetting macro allows arbitrary code forms for values"
      (is (= :internal (:visibility setting-definition))))))

;;; ----------------------------------------------- Sensitive Settings -----------------------------------------------

(defsetting test-sensitive-setting
  (deferred-tru "This is a sample sensitive Setting.")
  :sensitive? true)

(deftest sensitive-settings-test
  (testing "`user-facing-value` should obfuscate sensitive settings"
    (test-sensitive-setting! "ABC123")
    (is (=  "**********23"
            (setting/user-facing-value "test-sensitive-setting"))))
  (testing "Attempting to set a sensitive setting to an obfuscated value should be ignored -- it was probably done accidentally"
    (test-sensitive-setting! "123456")
    (test-sensitive-setting! "**********56")
    (is (= "123456"
           (test-sensitive-setting)))))

(defsetting test-sensitive-multi-line-setting
  (deferred-tru "This is a sample sensitive multi-line Setting.")
  :sensitive? true)

(deftest sensitive-settings-multi-line-test
  (testing "`user-facing-value` should obfuscate multi-line sensitive settings"
    (test-sensitive-multi-line-setting! "ABC1\n3")
    (is (=  "**********\n3"
            (setting/user-facing-value "test-sensitive-multi-line-setting"))))
  (testing "Attempting to set a sensitive setting to a multi-line obfuscated value should be ignored"
    (test-sensitive-multi-line-setting! "1234\n6")
    (test-sensitive-multi-line-setting! "**********\n6")
    (is (= "1234\n6"
           (test-sensitive-multi-line-setting)))))

(deftest obfuscated-value-spanning-a-line-break-test
  (testing "obfuscated-value? works for values ending in a newline"
    (let [key-file "{\n  \"type\": \"service_account\"\n}\n"]
      (is (= "**********}\n" (setting/obfuscate-value key-file)))
      (is (setting/obfuscated-value? (setting/obfuscate-value key-file))))))

;;; ------------------------------------------------- CACHE SYNCING --------------------------------------------------

(deftest cache-sync-test
  (testing "make sure that if for some reason the cache gets out of sync it will reset so we can still set new settings values (#4178)"
    ;; clear out any existing values of `toucan-name`
    (t2/delete! (t2/table-name :model/Setting) :key "toucan-name")
    ;; restore the cache
    (setting.cache/restore-cache-if-needed!)
    ;; now set a value for the `toucan-name` setting the wrong way
    (t2/insert! :model/Setting {:key "toucan-name", :value "Reggae"})
    ;; ok, now try to set the Setting the correct way
    (toucan-name! "Banana Beak")
    ;; ok, make sure the setting was set
    (is (= "Banana Beak"
           (toucan-name)))))

;;; ------------------------------------------------- Setting Visibility ------------------------------------------------

(defsetting test-internal-setting
  "test Setting"
  :visibility :internal
  :encryption :when-encryption-key-set)

(defsetting test-public-setting
  (deferred-tru "test Setting")
  :visibility :public
  :encryption :when-encryption-key-set)

(defsetting test-authenticated-setting
  (deferred-tru "test Setting")
  :visibility :authenticated
  :encryption :when-encryption-key-set)

(defsetting test-settings-manager-setting
  (deferred-tru "test Setting")
  :visibility :settings-manager
  :encryption :when-encryption-key-set)

(defsetting test-admin-setting
  (deferred-tru "test Setting")
  :visibility :admin
  :encryption :when-encryption-key-set)

(deftest can-read-setting-test
  (testing "no authenticated user"
    (mt/with-current-user nil
      (doseq [[setting expected] {:test-public-setting           true
                                  :test-authenticated-setting    false
                                  :test-settings-manager-setting false
                                  :test-admin-setting            false}]
        (testing setting
          (is (= expected (setting/can-read-setting? setting (setting/current-user-readable-visibilities))))))))
  (testing "authenticated non-admin user"
    (mt/with-current-user (mt/user->id :rasta)
      (doseq [[setting expected] {:test-public-setting           true
                                  :test-authenticated-setting    true
                                  :test-settings-manager-setting false
                                  :test-admin-setting            false}]
        (testing setting
          (is (= expected (setting/can-read-setting? setting (setting/current-user-readable-visibilities))))))))
  (testing "non-admin user with advanced setting access"
    (mt/with-dynamic-fn-redefs [setting/has-advanced-setting-access? (constantly true)]
      (mt/with-current-user (mt/user->id :rasta)
        (doseq [[setting expected] {:test-public-setting           true
                                    :test-authenticated-setting    true
                                    :test-settings-manager-setting true
                                    :test-admin-setting            false}]
          (testing setting
            (is (= expected (setting/can-read-setting? setting (setting/current-user-readable-visibilities)))))))))
  (testing "admin user"
    (mt/with-current-user (mt/user->id :crowberto)
      (doseq [[setting expected] {:test-public-setting           true
                                  :test-authenticated-setting    true
                                  :test-settings-manager-setting true
                                  :test-admin-setting            true}]
        (testing setting
          (is (= expected (setting/can-read-setting? setting (setting/current-user-readable-visibilities)))))))))

(deftest ^:parallel write-visibility-sets-partition-visibilities-test
  (testing "every visibility but :internal is in exactly one of the admin and non-admin write sets"
    (is (= (sort (mc/children @#'setting/Visibility))
           (sort (concat @#'setting/admin-write-visibilities
                         @#'setting/non-admin-write-visibilities
                         [:internal]))))))

;;; ------------------------------------------------- DB-local Settings ------------------------------------------------

(defsetting ^:private test-database-local-only-setting
  "test Setting"
  :visibility     :internal
  :type           :integer
  :database-local :only
  :encryption :when-encryption-key-set)

(defsetting ^:private test-database-local-allowed-setting
  (deferred-tru "test Setting")
  :visibility     :authenticated
  :type           :integer
  :database-local :allowed
  :encryption :when-encryption-key-set)

(defsetting ^:private test-database-local-never-setting
  "test Setting"
  :visibility :internal
  :type       :integer
  :encryption :when-encryption-key-set) ; `:no` should be the default for `:database-local`

(deftest database-local-settings-test
  (doseq [[database-local-type {:keys [setting-name setting-getter-fn setting-setter-fn returns]}]
          {:only    {:setting-name      :test-database-local-only-setting
                     :setting-getter-fn test-database-local-only-setting
                     :setting-setter-fn test-database-local-only-setting!
                     :returns           [:database-local]}
           :allowed {:setting-name      :test-database-local-allowed-setting
                     :setting-getter-fn test-database-local-allowed-setting
                     :setting-setter-fn test-database-local-allowed-setting!
                     :returns           [:database-local :site-wide]}
           :never   {:setting-name      :test-database-local-never-setting
                     :setting-getter-fn test-database-local-never-setting
                     :setting-setter-fn test-database-local-never-setting!
                     :returns           [:site-wide]}}]
    (testing (format "A Setting with :database-local = %s" database-local-type)
      (doseq [site-wide-value         [1 nil]
              database-local-value    [2 nil]
              do-with-site-wide-value [(fn [thunk]
                                         (testing "\nsite-wide value set in application DB"
                                           ;; Write the row to the table directly, because the model refuses a
                                           ;; site-wide row for a Database-local-only Setting
                                           (t2/delete! :model/Setting :key (name setting-name))
                                           (when site-wide-value
                                             (t2/insert! (t2/table-name :model/Setting)
                                                         :key            (name setting-name)
                                                         :value          (str site-wide-value)
                                                         :value_with_aad (encryption/maybe-encrypt
                                                                          (str site-wide-value)
                                                                          {:aad (mdb.setting/setting-aad (name setting-name))})))
                                           (setting.cache/restore-cache!)
                                           (try
                                             (thunk)
                                             (finally
                                               (t2/delete! :model/Setting :key (name setting-name))
                                               (setting.cache/restore-cache!)))))
                                       (fn [thunk]
                                         (tu/do-with-temp-env-var-value!
                                          (setting/setting-env-map-name setting-name)
                                          site-wide-value
                                          thunk))]]
        ;; clear out Setting if it was already set for some reason (except for `:only` where this is explicitly
        ;; disallowed)
        (when-not (= database-local-type :only)
          (setting-setter-fn nil))
        ;; now set the Site-wide value
        (testing (format "\nSite-wide value = %s\nDatabase-local value = %s"
                         (pr-str site-wide-value) (pr-str database-local-value))
          (do-with-site-wide-value
           (fn []
             ;; set the database-local-value
             (binding [setting/*database-local-values* {setting-name (some-> database-local-value str)}]
               ;; now fetch the value
               (let [[expected-value-type expected-value] (some (fn [return-value-type]
                                                                  (when-let [value ({:database-local database-local-value
                                                                                     :site-wide      site-wide-value}
                                                                                    return-value-type)]
                                                                    [return-value-type value]))
                                                                returns)]
                 (testing (format "\nShould return %s value %s" (pr-str expected-value-type) (pr-str expected-value))
                   (is (= expected-value
                          (setting-getter-fn)))))))))))))

(defsetting ^:private test-boolean-database-local-setting
  "test Setting"
  :visibility     :internal
  :type           :boolean
  :database-local :allowed)

(deftest boolean-database-local-settings-test
  (testing "Boolean Database-local Settings\n"
    (testing "Site-wide value is `true`"
      (test-boolean-database-local-setting! true)
      (is (true?
           (test-boolean-database-local-setting))))
    (testing "Site-wide value is `false`"
      (test-boolean-database-local-setting! false)
      (is (= false
             (test-boolean-database-local-setting)))
      (testing "Database-local value is `true`"
        (binding [setting/*database-local-values* {:test-boolean-database-local-setting "true"}]
          (is (true?
               (test-boolean-database-local-setting)))))
      (testing "Database-local value is explicitly set to `nil` -- fall back to site-wide value"
        (binding [setting/*database-local-values* {:test-boolean-database-local-setting nil}]
          (is (= false
                 (test-boolean-database-local-setting))))))))

(defsetting ^:private test-database-local-only-setting-with-default
  (deferred-tru "test Setting")
  :visibility     :authenticated
  :database-local :only
  :default        "DEFAULT"
  :encryption     :when-encryption-key-set)

(deftest database-local-only-settings-test
  (testing "Disallow setting Database-local-only Settings"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Site-wide values are not allowed for Setting :test-database-local-only-setting"
         (test-database-local-only-setting! 2)))
    (testing "through the model"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Site-wide values are not allowed for Setting :test-database-local-only-setting"
           (t2/insert! :model/Setting :key "test-database-local-only-setting" :value "2")))))
  (testing "Default values should be allowed for Database-local-only Settings"
    (binding [setting/*database-local-values* {}]
      (is (= "DEFAULT"
             (test-database-local-only-setting-with-default))))
    (binding [setting/*database-local-values* {:test-database-local-only-setting-with-default "WOW"}]
      (is (= "WOW"
             (test-database-local-only-setting-with-default))))))

(deftest database-local-settings-api-functions-test
  ;; we'll use `::not-present` below to signify that the Setting isn't returned AT ALL (as opposed to being returned
  ;; with a `nil` value)
  (mt/with-test-user :crowberto
    (doseq [[fn-name f] {`setting/writable-settings
                         (fn [k]
                           (let [m (into {} (map (juxt :key :value)) (setting/writable-settings))]
                             (get m k ::not-present)))

                         `setting/user-readable-values-map
                         (fn [k]
                           (get (setting/user-readable-values-map #{:authenticated}) k ::not-present))}]
      (testing fn-name
        (testing "should return Database-local-allowed Settings (site-wide-value only)"
          (mt/with-temporary-setting-values [test-database-local-allowed-setting 2]
            (binding [setting/*database-local-values* {:test-database-local-allowed-setting "1"}]
              (is (= 2
                     (f :test-database-local-allowed-setting))))))
        (testing "should not return Database-local-only Settings regardless of visibility even if they have a default value"
          (is (= ::not-present
                 (f :test-database-local-only-setting-with-default))))))))

;;; ------------------------------------------------- User-local Settings ----------------------------------------------

(defsetting test-user-local-only-setting
  (deferred-tru  "test Setting")
  :visibility :authenticated
  :user-local :only
  :encryption :when-encryption-key-set)

(defsetting test-user-local-allowed-setting
  (deferred-tru "test Setting")
  :visibility :authenticated
  :user-local :allowed
  :encryption :when-encryption-key-set)

(defsetting ^:private test-user-local-never-setting
  (deferred-tru "test Setting")
  :visibility :internal
  :encryption :when-encryption-key-set) ; `:no` should be the default for `:user-local`

(deftest user-local-settings-test
  (testing "Reading and writing a user-local-only setting in the context of a user uses the user-local value"
    (mt/with-current-user (mt/user->id :rasta)
      (test-user-local-only-setting! "ABC")
      (is (= "ABC" (test-user-local-only-setting))))
    (mt/with-current-user (mt/user->id :crowberto)
      (test-user-local-only-setting! "DEF")
      (is (= "DEF" (test-user-local-only-setting))))
    (mt/with-current-user (mt/user->id :rasta)
      (is (= "ABC" (test-user-local-only-setting)))))
  (testing "A user-local-only setting cannot have a site-wide value"
    (is (thrown-with-msg? Throwable #"Site-wide values are not allowed" (test-user-local-only-setting! "ABC"))))
  (testing "Reading and writing a user-local-allowed setting in the context of a user uses the user-local value"
    ;; TODO: mt/with-temporary-setting-values only affects site-wide value, we should figure out whether it should also
    ;; affect user-local settings.
    (mt/with-temporary-setting-values [test-user-local-allowed-setting nil]
      (mt/with-current-user (mt/user->id :rasta)
        (test-user-local-allowed-setting! "ABC")
        (is (= "ABC" (test-user-local-allowed-setting))))
      (mt/with-current-user (mt/user->id :crowberto)
        (test-user-local-allowed-setting! "DEF")
        (is (= "DEF" (test-user-local-allowed-setting))))
      (mt/with-current-user (mt/user->id :rasta)
        (is (= "ABC" (test-user-local-allowed-setting))))
      ;; Calling the setter when not in the context of a user should set the site-wide value
      (is (nil? (test-user-local-allowed-setting)))
      (test-user-local-allowed-setting! "GHI")
      (mt/with-current-user (mt/user->id :crowberto)
        (is (= "DEF" (test-user-local-allowed-setting))))
      (mt/with-current-user (mt/user->id :rasta)
        (is (= "ABC" (test-user-local-allowed-setting))))))
  (testing "Reading and writing a user-local-never setting in the context of a user uses the site-wide value"
    (mt/with-current-user (mt/user->id :rasta)
      (test-user-local-never-setting! "ABC")
      (is (= "ABC" (test-user-local-never-setting))))
    (mt/with-current-user (mt/user->id :crowberto)
      (test-user-local-never-setting! "DEF")
      (is (= "DEF" (test-user-local-never-setting))))
    (mt/with-current-user (mt/user->id :rasta)
      (is (= "DEF" (test-user-local-never-setting))))
    (is (= "DEF" (test-user-local-never-setting))))
  (testing "A setting cannot be defined to allow both user-local and database-local values"
    (is (thrown-with-msg?
         Throwable
         #"Setting .* allows both user-local and database-local values; this is not supported"
         (defsetting test-user-local-and-db-local-setting
           (deferred-tru "test Setting")
           :user-local     :allowed
           :database-local :allowed
           :encryption     :when-encryption-key-set)))))

(defsetting test-admin-user-local-setting
  (deferred-tru "test Setting")
  :visibility :admin
  :user-local :only
  :encryption :when-encryption-key-set)

(defsetting test-admin-write-public-read-user-local-setting
  (deferred-tru "test Setting")
  :visibility :admin-write-public-read
  :user-local :only
  :encryption :when-encryption-key-set)

(defsetting test-admin-write-authed-read-user-local-setting
  (deferred-tru "test Setting")
  :visibility :admin-write-authed-read
  :user-local :only
  :encryption :when-encryption-key-set)

(deftest non-admins-cannot-access-user-local-settings-of-unknown-visibility-test
  (testing "the user-local access check refuses a non-admin a visibility it does not name"
    (mt/with-current-user (mt/user->id :rasta)
      (binding [setting/*enforce-setting-access-checks* true]
        (let [can-access? #'setting/current-user-can-access-setting?
              setting     {:name :test-unknown-visibility-user-local-setting, :user-local :only}]
          (testing "control: an :authenticated user-local setting is accessible"
            (is (can-access? (assoc setting :visibility :authenticated))))
          (is (not (can-access? (assoc setting :visibility :future)))))))))

(deftest non-admins-cannot-write-admin-write-only-user-local-settings-test
  (doseq [k [:test-admin-user-local-setting
             :test-admin-write-public-read-user-local-setting
             :test-admin-write-authed-read-user-local-setting]]
    (testing k
      (try
        (testing "a non-admin cannot write their own value"
          (mt/with-current-user (mt/user->id :rasta)
            (binding [setting/*enforce-setting-access-checks* true]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You do not have access to the setting"
                                    (setting/set! k "RASTA"))))
            (is (nil? (setting/get k)))))
        (testing "while an admin can"
          (mt/with-current-user (mt/user->id :crowberto)
            (binding [setting/*enforce-setting-access-checks* true]
              (setting/set! k "CROWBERTO"))
            (is (= "CROWBERTO" (setting/get k)))))
        (finally
          (doseq [user [:rasta :crowberto]]
            (mt/with-current-user (mt/user->id user)
              (setting/set! k nil))))))))

;;; ------------------------------------------------- Driver-feature Settings -----------------------------------------

(defsetting ^:private test-driver-feature-only-setting
  (deferred-tru "test Setting")
  :database-local :only
  :driver-feature :actions
  :encryption     :when-encryption-key-set)

(deftest driver-feature-validation-test
  (testing "A setting with :driver-feature must be :database-local"
    (is (thrown-with-msg?
         Throwable
         #"Setting :test-driver-feature-non-local-setting requires a driver feature, but is not limited to only database-local values"
         (defsetting test-driver-feature-non-local-setting
           (deferred-tru "test Setting")
           :driver-feature :actions
           :encryption     :when-encryption-key-set))))
  (testing "Having :database-local :allowed is not enough to use :driver-feature"
    (is (thrown-with-msg?
         Throwable
         #"Setting :test-driver-feature-allowed-setting requires a driver feature, but is not limited to only database-local values"
         (defsetting test-driver-feature-allowed-setting
           (deferred-tru "test Setting 2")
           :database-local :allowed
           :driver-feature :actions/data-editing
           :encryption     :when-encryption-key-set))))
  (testing "Having :database-local :only is OK"
    (is (some? test-driver-feature-only-setting))))

(deftest validate-settable-for-db-test
  (testing "validate-settable-for-db validates database feature requirements"
    (let [database                       {:id 1, :engine :h2}
          setting-with-driver-feature    :test-driver-feature-only-setting
          setting-without-driver-feature :test-database-local-allowed-setting
          driver-supports-everything?    (constantly true)
          driver-supports-nothing?       (constantly false)]
      (testing "should succeed when driver supports required feature"
        (is (nil? (setting/validate-settable-for-db setting-with-driver-feature database driver-supports-everything?))))
      (testing "should throw when driver does not support required feature"
        (is (thrown-with-msg?
             ExceptionInfo
             #"Setting test-driver-feature-only-setting requires driver feature :actions, but the database does not support it"
             (setting/validate-settable-for-db setting-with-driver-feature database driver-supports-nothing?))))
      (testing "should succeed for settings without driver-feature requirement"
        (is (nil? (setting/validate-settable-for-db setting-without-driver-feature database driver-supports-nothing?)))))))

;;; ------------------------------------------------ Database-enabled Settings ----------------------------------------

(defsetting ^:private test-enabled-for-db-setting
  (deferred-tru "test Setting")
  :database-local   :only
  :enabled-for-db?  (fn [db] (not (:router_database_id db)))
  :encryption       :when-encryption-key-set)

(deftest enabled-for-db-validation-test
  (testing ":enabled-for-db? must only be used with database-local settings"
    (is (thrown-with-msg?
         ExceptionInfo
         #"Setting .* uses :enabled-for-db\?, but is not limited to only database-local values"
         (defsetting test-enabled-for-db-non-local-setting
           (deferred-tru "test Setting")
           :enabled-for-db? (constantly true)
           :encryption :when-encryption-key-set))))
  (testing "Having :database-local :allowed is not enough to use :enabled-for-db?"
    (is (thrown-with-msg?
         ExceptionInfo
         #"Setting .* uses :enabled-for-db\?, but is not limited to only database-local values"
         (defsetting test-enabled-for-db-allowed-setting
           (deferred-tru "test Setting")
           :database-local :allowed
           :enabled-for-db? (constantly true)
           :encryption :when-encryption-key-set))))
  (testing "A setting with :enabled-for-db? and :database-local :only should be valid"
    (is (some? test-enabled-for-db-setting))))

(deftest validate-settable-for-db-enabled-test
  (testing "validate-settable-for-db validates database-specific enablement"
    (let [regular-database {:id 1 :engine :h2}
          routed-database  {:id 2 :engine :h2 :router_database_id 3}]
      (testing "should succeed when database passes enabled-for-db? predicate"
        (is (nil? (setting/validate-settable-for-db :test-enabled-for-db-setting
                                                    regular-database
                                                    (constantly true)))))
      (testing "should throw when database fails enabled-for-db? predicate"
        (is (thrown-with-msg?
             ExceptionInfo
             #"Setting test-enabled-for-db-setting is not enabled for this database"
             (setting/validate-settable-for-db :test-enabled-for-db-setting
                                               routed-database
                                               (constantly true)))))
      (testing "should succeed for settings without enabled-for-db? requirement"
        (is (nil? (setting/validate-settable-for-db :test-database-local-allowed-setting
                                                    routed-database
                                                    (constantly true))))))))

(defsetting ^:private test-warn-vs-error-setting
  (deferred-tru "test Setting for warnings vs errors")
  :database-local   :only
  :enabled-for-db?  (fn [db]
                      (setting/custom-disabled-reasons!
                       [(when (:has-error db)    {:key :test/error,   :type :error,   :message "Error reason"})
                        (when (:has-warning db)  {:key :test/warning, :type :warning, :message "Warning reason"})]))
  :default "default-value"
  :encryption :when-encryption-key-set)

(defmacro ^:private with-database [db & body]
  `(binding [setting/*database*              ~db
             setting/*database-local-values* (:settings ~db)]
     ~@body))

(deftest warning-vs-error-disabled-reasons-test
  (let [settings        {:test-warn-vs-error-setting "custom-value"}
        db-with-warning {:id 1                 :has-warning true :settings settings}
        db-with-error   {:id 2 :has-error true                   :settings settings}
        db-with-both    {:id 3 :has-error true :has-warning true :settings settings}
        every-feature   (constantly true)]
    (testing "Settings with only warning reasons should not be disabled"
      (with-database db-with-warning
        (testing "configured value is still returned"
          (is (= "custom-value" (test-warn-vs-error-setting))))))
    (testing "Settings with error reasons should be disabled"
      (with-database db-with-error
        (testing "configured value is not returned"
          (is (= "default-value" (test-warn-vs-error-setting))))))
    (testing "Settings with both warning and error reasons should be disabled"
      (with-database db-with-both
        (testing "configured value is not returned"
          (is (= "default-value" (test-warn-vs-error-setting))))))
    (testing "validate-settable-for-db should only throw for error reasons"
      (testing "should not throw for warnings"
        (is (nil? (setting/validate-settable-for-db :test-warn-vs-error-setting db-with-warning every-feature))))
      (testing "should throw for errors"
        (is (thrown-with-msg?
             ExceptionInfo
             #"Setting test-warn-vs-error-setting is not enabled for this database"
             (setting/validate-settable-for-db :test-warn-vs-error-setting db-with-error every-feature)))))))

(deftest enabled?-test
  (testing "Settings can be disabled"
    (testing "With no default returns nil"
      (is (nil? (test-enabled-setting-no-default)))
      (testing "Updating the value throws an exception"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Setting test-enabled-setting-no-default is not enabled"
             (test-enabled-setting-no-default! "a value")))))
    (testing "Returns default value"
      (is (= "setting-default" (test-enabled-setting-default)))
      (testing "Updating the value throws an exception"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Setting test-enabled-setting-default is not enabled"
             (test-enabled-setting-default! "a value"))))))
  (testing "When enabled, the setting can be read and written as normal"
    (binding [*enabled?* true]
      (test-enabled-setting-default! "custom")
      (test-enabled-setting-no-default! "custom")
      (is (= "custom" (test-enabled-setting-default)))
      (is (= "custom" (test-enabled-setting-no-default))))))

(deftest feature-test
  (testing "Settings can be assigned an Enterprise feature flag, required for them to be enabled"
    (mt/with-premium-features #{:test-feature}
      (test-feature-setting! "custom")
      (is (= "custom" (test-feature-setting))))
    (mt/with-premium-features #{}
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Setting test-feature-setting is not enabled because feature :test-feature is not available"
           (test-feature-setting! "custom 2")))
      (is (= "setting-default" (test-feature-setting)))))
  (testing "A setting cannot have both the :enabled? and :feature options at once"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Setting :test-enabled-and-feature uses both :enabled\? and :feature options, which are mutually exclusive"
         (defsetting test-enabled-and-feature
           "Setting with both :enabled? and :feature options"
           :visibility :internal
           :type       :string
           :default    "setting-default"
           :enabled?   (fn [] false)
           :feature    :test-feature
           :encryption :when-encryption-key-set)))))

(deftest validate-settable-ex-data-test
  (testing "Settings that can't be written report a status code, so the API doesn't surface them as a 500"
    (testing "premium feature not available"
      (mt/with-premium-features #{}
        (is (= {:status-code 402
                :status      "error-premium-feature-not-available"
                :setting     "test-feature-setting"
                :feature     :test-feature}
               (try (test-feature-setting! "custom")
                    (catch ExceptionInfo e (dissoc (ex-data e) :response/keys)))))))
    (testing ":enabled? returns false"
      (is (= {:status-code 400
              :setting     "test-enabled-setting-default"}
             (try (test-enabled-setting-default! "custom")
                  (catch ExceptionInfo e (ex-data e))))))))

;;; ------------------------------------------------- Misc tests -------------------------------------------------------

(defsetting ^:private test-no-default-setting
  "Setting with a falsey default"
  :visibility :internal
  :type       :boolean)

(defsetting ^:private test-falsey-default-setting
  "Setting with a falsey default"
  :visibility :internal
  :type       :boolean
  :default    false)

(deftest ^:parallel falsey-default-setting-test
  (testing "We should use default values even if they are falsey"
    (is (= false (test-falsey-default-setting))))
  (testing "We should return no value for an uninitialized setting with no default or initializer"
    (is (= nil (test-no-default-setting)))))

(defsetting ^:private test-integer-setting
  "test Setting"
  :visibility :internal
  :type       :integer
  :encryption :when-encryption-key-set)

(deftest integer-setting-test
  (testing "Should be able to set integer setting with a string"
    (test-integer-setting! "100")
    (is (= 100
           (test-integer-setting)))
    (testing "should be able to set to a negative number (thanks Howon for spotting this)"
      (test-integer-setting! "-2")
      (is (= -2
             (test-integer-setting))))))

(deftest retired-settings-test
  (testing "Should not be able to define a setting with a retired name"
    (with-redefs [setting/retired-setting-names #{"retired-setting"}]
      (try
        (defsetting retired-setting (deferred-tru "A retired setting name") :encryption :when-encryption-key-set)
        (catch Exception e
          (is (= "Setting name 'retired-setting' is retired; use a different name instead"
                 (ex-message e))))))))

(deftest ^:parallel llm-max-tokens-is-retired-test
  (testing "the removed llm-max-tokens setting's name cannot be reused by a new setting"
    (is (contains? @#'setting/retired-setting-names "llm-max-tokens"))))

(deftest ^:parallel agent-api-settings-are-retired-test
  (testing "the names of the removed Agent API settings cannot be reused: an upgraded instance can still store a row"
    (is (contains? @#'setting/retired-setting-names "agent-api-enabled?"))
    (is (contains? @#'setting/retired-setting-names "deprecated-agent-api-enabled?"))))

(deftest duplicated-setting-name
  (testing "can re-register a setting in the same ns (redefining or reloading ns)"
    (is (defsetting foo (deferred-tru "A testing setting") :visibility :public :encryption :when-encryption-key-set))
    (is (defsetting foo (deferred-tru "A testing setting") :visibility :public :encryption :when-encryption-key-set)))
  (testing "if attempt to register in a different ns throws an error"
    (let [current-ns (ns-name *ns*)]
      (try
        (ns nested-setting-test
          (:require
           [metabase.settings.models.setting :refer [defsetting]]
           [metabase.util.i18n :as i18n :refer [deferred-tru]]))
        (defsetting foo (deferred-tru "A testing setting") :visibility :public :encryption :when-encryption-key-set)
        (catch Exception e
          (is (=? {:existing-setting
                   {:description (deferred-tru "A testing setting")
                    :name        :foo
                    :munged-name "foo"
                    :type        :string
                    :sensitive?  false
                    :tag         'java.lang.String
                    :namespace   current-ns
                    :visibility  :public}}
                  (ex-data e)))
          (is (= (str "Setting :foo already registered in " current-ns)
                 (ex-message e))))
        (finally (in-ns current-ns))))))

(defsetting test-setting-with-question-mark?
  "Test setting - this only shows up in dev (6)"
  :visibility :internal
  :encryption :when-encryption-key-set)

(deftest munged-setting-name-test
  (testing "Only valid characters used for environment lookup"
    (is (nil? (test-setting-with-question-mark?)))
    ;; note now question mark on the environmental setting
    (with-redefs [env/env {:mb-test-setting-with-question-mark "resolved"}]
      (binding [config/*disable-setting-cache* false]
        (is (= "resolved" (test-setting-with-question-mark?))))))
  (testing "Setting a setting that would munge the same throws an error"
    (is (= {:existing-setting
            {:name :test-setting-with-question-mark?
             :munged-name "test-setting-with-question-mark"}
            :new-setting
            {:name :test-setting-with-question-mark????
             :munged-name "test-setting-with-question-mark"}}
           (m/map-vals #(select-keys % [:name :munged-name])
                       (try (defsetting test-setting-with-question-mark????
                              "Test setting - this only shows up in dev (6)"
                              :visibility :internal
                              :encryption :when-encryption-key-set)
                            (catch Exception e (ex-data e)))))))
  (testing "Munge collision on first definition"
    (defsetting test-setting-normal
      "Test setting - this only shows up in dev (6)"
      :visibility :internal
      :encryption :when-encryption-key-set)
    (is (= {:existing-setting {:name :test-setting-normal, :munged-name "test-setting-normal"},
            :new-setting {:name :test-setting-normal??, :munged-name "test-setting-normal"}}
           (m/map-vals #(select-keys % [:name :munged-name])
                       (try (defsetting test-setting-normal??
                              "Test setting - this only shows up in dev (6)"
                              :visibility :internal
                              :encryption :when-encryption-key-set)
                            (catch Exception e (ex-data e)))))))
  (testing "Munge collision on second definition"
    (defsetting test-setting-normal-1??
      "Test setting - this only shows up in dev (6)"
      :visibility :internal
      :encryption :when-encryption-key-set)
    (is (= {:new-setting {:munged-name "test-setting-normal-1", :name :test-setting-normal-1},
            :existing-setting {:munged-name "test-setting-normal-1", :name :test-setting-normal-1??}}
           (m/map-vals #(select-keys % [:name :munged-name])
                       (try (defsetting test-setting-normal-1
                              "Test setting - this only shows up in dev (6)"
                              :visibility :internal
                              :encryption :when-encryption-key-set)
                            (catch Exception e (ex-data e)))))))
  (testing "Removes characters not-compliant with shells"
    (is (= "aa1aa-b2b_cc3c"
           (#'setting/munge-setting-name "aa1'aa@#?-b2@b_cc'3?c?")))))

(deftest validate-default-value-for-type-test
  (letfn [(validate [tag default]
            (@#'setting/validate-default-value-for-type
             {:tag tag, :default default, :name :a-setting, :type :fake-type}))]
    (testing "No default value"
      (is (nil? (validate `String nil))))
    (testing "No tag"
      (is (nil? (validate nil "abc"))))
    (testing "tag is not a symbol or string"
      (is (thrown-with-msg?
           AssertionError
           #"Setting :tag should be a symbol or string, got: \^clojure\.lang\.Keyword :string"
           (validate :string "Green Friend"))))
    (doseq [[tag valid-tag?]     {"String"           false
                                  "java.lang.String" true
                                  'STRING            false
                                  `str               false
                                  `String            true}
            [value valid-value?] {"Green Friend" true
                                  :green-friend  false}]
      (testing (format "Tag = %s (valid = %b)" (pr-str tag) valid-tag?)
        (testing (format "Value = %s (valid = %b)" (pr-str value) valid-value?)
          (cond
            (and valid-tag? valid-value?)
            (is (nil? (validate tag value)))

            (not valid-tag?)
            (is (thrown-with-msg?
                 Exception
                 #"Cannot resolve :tag .+ to a class"
                 (validate tag value)))

            (not valid-value?)
            (is (thrown-with-msg?
                 Exception
                 #"Wrong :default type: got \^clojure\.lang\.Keyword :green-friend, but expected a java\.lang\.String"
                 (validate tag value)))))))))

(deftest validate-description-translation-test
  (mt/with-dynamic-fn-redefs [setting/ns-in-test? (constantly false)]
    (testing "When not in a test, defsetting descriptions must be i18n'ed"
      (try
        (walk/macroexpand-all
         `(defsetting ~'test-asdf-asdf-asdf
            "untranslated description"
            :encryption :when-encryption-key-set))
        (catch Exception e
          (is (re-matches #"defsetting docstrings must be a \*deferred\* i18n form.*"
                          (:cause (Throwable->map e)))))))))

(defsetting test-setting-audit-never
  "Test setting with no auditing"
  :audit :never
  :encryption :when-encryption-key-set)

(defsetting test-setting-audit-raw-value
  "Test setting with auditing raw values"
  :type  :integer
  :audit :raw-value)

(defsetting test-setting-audit-getter
  "Test setting with auditing values returned from getter"
  :type       :string
  :getter     (constantly "GETTER VALUE")
  :audit      :getter
  :encryption :when-encryption-key-set)

(defsetting test-sensitive-setting-audit
  "Test that a sensitive setting has its value obfuscated before being audited"
  :type       :string
  :sensitive? true
  :audit      :getter
  :encryption :when-encryption-key-set)

(deftest setting-audit-test
  (mt/with-premium-features #{:audit-app}
    (let [last-audit-event-fn #(t2/select-one [:model/AuditLog :topic :user_id :model :details]
                                              :topic :setting-update
                                              {:order-by [[:id :desc]]})]
      (testing "Settings are audited by default without their value included"
        (mt/with-test-user :rasta
          (test-setting-1! "DON'T INCLUDE THIS VALUE"))
        (is (= {:topic   :setting-update
                :user_id  (mt/user->id :rasta)
                :model   "Setting"
                :details {:key "test-setting-1"}}
               (last-audit-event-fn))))
      (testing "Auditing can be disabled with `:audit :never`"
        (test-setting-audit-never! "DON'T AUDIT")
        (is (not= "test-setting-audit-never"
                  (-> (last-audit-event-fn) :details :key))))
      (testing "Raw values (as stored in the DB) can be logged with `:audit :raw-value`"
        (mt/with-temporary-setting-values [test-setting-audit-raw-value 99]
          (test-setting-audit-raw-value! 100)
          (is (= {:topic   :setting-update
                  :user_id  nil
                  :model   "Setting"
                  :details {:key            "test-setting-audit-raw-value"
                            :previous-value "99"
                            :new-value      "100"}}
                 (last-audit-event-fn)))))
      (testing "Values returned from the setting's getter can be logged with `:audit :getter`"
        (mt/with-temporary-setting-values [test-setting-audit-getter "PREVIOUS VALUE"]
          (test-setting-audit-getter! "NEW RAW VALUE")
          (is (= {:topic   :setting-update
                  :user_id  nil
                  :model   "Setting"
                  :details {:key            "test-setting-audit-getter"
                            :previous-value "GETTER VALUE"
                            :new-value      "GETTER VALUE"}}
                 (last-audit-event-fn)))))
      (testing "Sensitive settings have their values obfuscated automatically"
        (mt/with-temporary-setting-values [test-sensitive-setting-audit nil]
          (test-sensitive-setting-audit! "old password")
          (test-sensitive-setting-audit! "new password")
          (is (= {:topic   :setting-update
                  :user_id  nil
                  :model   "Setting"
                  :details {:key            "test-sensitive-setting-audit"
                            :previous-value "**********rd"
                            :new-value      "**********rd"}}
                 (last-audit-event-fn))))))))

(defsetting test-user-local-only-audited-setting
  (deferred-tru  "Audited user-local setting")
  :visibility :authenticated
  :user-local :only
  :encryption :when-encryption-key-set
  :audit      :raw-value)

(deftest user-local-settings-audit-test
  (mt/with-premium-features #{:audit-app}
    (testing "User-local settings are not audited by default"
      (mt/with-test-user :rasta
        (test-user-local-only-setting! "DON'T AUDIT"))
      (is (not= "test-user-local-only-setting"
                (-> (mt/latest-audit-log-entry :setting-update) :details :key))))
    (testing "User-local settings can be audited"
      (mt/with-test-user :rasta
        (mt/with-temporary-setting-values [test-user-local-only-audited-setting nil]
          (test-user-local-only-audited-setting! "AUDIT ME")
          (is (= {:topic   :setting-update
                  :user_id  (mt/user->id :rasta)
                  :model_id nil
                  :model   "Setting"
                  :details {:key            "test-user-local-only-audited-setting"
                            :previous-value nil
                            :new-value      "AUDIT ME"}}
                 (mt/latest-audit-log-entry :setting-update))))))))

(defsetting exported-setting
  "Marked :export?, but :internal, so an export leaves it out"
  :export? true
  :encryption :when-encryption-key-set
  ;; make sure it's internal so it doesn't interfere with export test
  :visibility :internal)

(defsetting non-exported-setting
  "This setting would not be serialized"
  :encryption :when-encryption-key-set
  :export? false)

(deftest unexportable-reason-test
  (let [exported {:name :exported, :export? true, :visibility :admin}]
    (testing "an export can contain a setting marked :export? that isn't :internal and has a site-wide value"
      (is (nil? (setting/unexportable-reason exported)))
      (is (nil? (setting/unexportable-reason :site-name))))
    (testing "the reason names what keeps a setting out of an export"
      (are [reason setting] (= reason (setting/unexportable-reason setting))
        "it is internal"            :exported-setting
        "it is not exported"        :non-exported-setting
        ;; settings are not exported by default
        "it is not exported"        :test-setting-1
        "it has no site-wide value" (assoc exported :user-local :only)
        "it has no site-wide value" (assoc exported :database-local :only)))
    (testing "a snake_case or deprecated name is the setting it names"
      (is (nil? (setting/unexportable-reason "site_name")))
      (is (= "it is internal" (setting/unexportable-reason :old-test-setting-name))))
    (testing "an unknown setting throws"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown setting"
                            (setting/unexportable-reason :no-such-setting))))))

(deftest exportable-settings-test
  (letfn [(exported-keys [] (into #{} (map :key) (setting/exportable-settings)))]
    (mt/with-temp-env-var-value! [mb-site-name nil]
      (is (contains? (exported-keys) :site-name))
      (is (not (contains? (exported-keys) :exported-setting))))
    (testing "a setting whose value an environment variable sets is left out"
      (mt/with-temp-env-var-value! [mb-site-name "Env Name"]
        (is (not (contains? (exported-keys) :site-name)))))))

(deftest realize-throwing-test
  (testing "The realize function ensures all nested lazy values are calculated"
    (let [ok (lazy-seq (cons 1 (lazy-seq (list 2))))
          ok-deep (lazy-seq (cons 1 (lazy-seq (list (lazy-seq (list 2))))))
          shallow (lazy-seq (cons 1 (throw (ex-info "Surprise!" {}))))
          deep (lazy-seq (cons 1 (cons 2 (list (lazy-seq (throw (ex-info "Surprise!" {})))))))]
      (is (= '(1 2) (#'setting/realize ok)))
      (is (= '(1 (2)) (#'setting/realize ok-deep)))
      (doseq [x [shallow deep]]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"^Surprise!$"
             (#'setting/realize x)))))))

(defn- validation-setting-symbol [format]
  (symbol (str "test-" (name format) "-validation-setting")))

(defmacro define-setting-for-type [format]
  `(defsetting ~(validation-setting-symbol format)
     "Setting to test validation of this format - this only shows up in dev"
     :type ~(keyword (name format))
     :encryption :when-encryption-key-set))

(defmacro get-parse-exception [format raw-value]
  `(mt/with-temp-env-var-value! [~(symbol (str "mb-" (validation-setting-symbol format))) ~raw-value]
     (try
       (setting/validate-settings-formatting!)
       nil
       (catch java.lang.Exception e# e#))))

(defn- assert-parser-exception! [format-type ex cause-message]
  (is (= (format "Invalid %s configuration for setting: %s"
                 (u/upper-case-en (name format-type))
                 (validation-setting-symbol format-type))
         (ex-message ex)))
  (is (= cause-message (ex-message (ex-cause ex)))))

(define-setting-for-type :json)

(deftest valid-json-setting-test
  (testing "Validation is a no-op if the JSON is valid"
    (is (nil? (get-parse-exception :json "[1, 2]")))))

(deftest invalid-json-setting-test
  (testing "Validation will throw an exception if a setting has invalid JSON via an environment variable"
    (let [ex (get-parse-exception :json "[1, 2,")]
      (assert-parser-exception!
       :json ex
       ;; TODO it would be safe to expose the raw Jackson exception here, we could improve redaction logic
       #_(str "Unexpected end-of-input within/between Array entries\n"
              " at [Source: REDACTED (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); line: 1, column: 7]")
       "Error of type class com.fasterxml.jackson.core.JsonParseException thrown while parsing a setting"))))

(deftest sensitive-data-redacted-test
  (testing "The exception thrown by validation will not contain sensitive info from the config"
    (let [password "$ekr3t"
          ex (get-parse-exception :json (str "[" password))]
      (is (not (str/includes? (pr-str ex) password)))
      (assert-parser-exception!
       :json ex "Error of type class com.fasterxml.jackson.core.JsonParseException thrown while parsing a setting"))))

(deftest safe-exceptions-not-redacted-test
  (testing "An exception known not to contain sensitive info will not be redacted"
    (let [password "123abc"
          ex (get-parse-exception :json "{\"a\": \"123abc\", \"b\": 2")]
      (is (not (str/includes? (pr-str ex) password)))
      (assert-parser-exception!
       :json ex
       (str "Unexpected end-of-input: expected close marker for Object (start marker at [Source: REDACTED"
            " (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); line: 1, column: 1])\n"
            " at [Source: REDACTED (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); line: 1, column: 23]")))))

(define-setting-for-type :csv)

(deftest valid-csv-setting-test
  (testing "Validation is a no-op if the CSV is valid"
    (is (nil? (get-parse-exception :csv "1, 2")))))

(defsetting test-csv-custom-getter-setting
  "Test setting - this only shows up in dev (CSV with a custom getter)"
  :visibility :internal
  :type       :csv
  :encryption :no
  :getter     (constantly []))

(deftest csv-setting-ignored-lines-warning-test
  (letfn [(warnings-about [env-var]
            (mt/with-log-messages-for-level [messages [metabase.settings.models.setting :warn]]
              (try
                (setting/validate-settings-formatting!)
                ;; A first line that fails validation throws after the warnings are logged, and only they matter here.
                (catch Exception _))
              (into [] (comp (map :message) (filter #(str/includes? % env-var))) (messages))))
          (warnings [raw-value]
            (mt/with-temp-env-var-value! [mb-test-csv-validation-setting raw-value]
              (warnings-about "MB_TEST_CSV_VALIDATION_SETTING")))]
    (testing "warns that only the first line of a multi-line env var is read"
      (doseq [raw-value ["1,2\n3" "1,2\n\"3" "1,2\n\n3"]]
        (testing (pr-str raw-value)
          (is (= [(str "Only the first line of MB_TEST_CSV_VALIDATION_SETTING is used. "
                       "Put comma-separated values on one line.")]
                 (warnings raw-value))))))
    (testing "says nothing about a setting with a custom getter, which may read every line"
      (mt/with-temp-env-var-value! [mb-test-csv-custom-getter-setting "1\n2"]
        (is (= [] (warnings-about "MB_TEST_CSV_CUSTOM_GETTER_SETTING")))))
    (testing "says nothing about one line, blank lines after it, or a first line that fails validation instead"
      (doseq [raw-value ["1,2" "1,2\n\n" "1,\"2"]]
        (testing (pr-str raw-value)
          (is (= [] (warnings raw-value))))))))

(deftest invalid-csv-setting-eof-test
  (testing "Validation will throw an exception if a setting has invalid CSV via an environment variable"
    (let [ex (get-parse-exception :csv "1,2,2,\",,")]
      (assert-parser-exception!
       :csv ex "CSV error (unexpected end of file)"))))

(deftest invalid-csv-setting-char-test
  (testing "Validation will throw an exception if a setting has invalid CSV via an environment variable"
    (let [ex (get-parse-exception :csv "\"1\"$ekr3t")]
      (assert-parser-exception!
       :csv ex
       ;; we don't expose the raw exception here, as it would give away the first character of the secret
       #_"CSV error (unexpected character: $)"
       "Error of type class java.lang.Exception thrown while parsing a setting"))))

(define-setting-for-type :boolean)

(deftest valid-boolean-setting-test
  (testing "Validation is a no-op if the string represents a boolean"
    (is (nil? (get-parse-exception :boolean "")))
    (is (nil? (get-parse-exception :boolean "true")))
    (is (nil? (get-parse-exception :boolean "false")))))

(deftest invalid-boolean-setting-test
  (doseq [raw-value ["0" "1" "2" "a" ":b" "[true]"]]
    (testing (format "Validation will throw an exception when trying to parse %s as a boolean" raw-value)
      (let [ex (get-parse-exception :boolean raw-value)]
        (assert-parser-exception!
         :boolean ex "Invalid value for string: must be either \"true\" or \"false\" (case-insensitive).")))))

(define-setting-for-type :double)

(deftest valid-double-setting-test
  (testing "Validation is a no-op if the string represents a double"
    (is (nil? (get-parse-exception :double "1")))
    (is (nil? (get-parse-exception :double "-1")))
    (is (nil? (get-parse-exception :double "2.4")))
    (is (nil? (get-parse-exception :double "1e9")))))

(deftest invalid-double-setting-test
  (doseq [raw-value ["a" "1.2.3" "0x3" "[2]"]]
    (testing (format "Validation will throw an exception when trying to parse %s as a double" raw-value)
      (let [ex (get-parse-exception :double raw-value)]
        (assert-parser-exception!
         #_"For input string: \"{raw-value}\""
         :double ex "Error of type class java.lang.NumberFormatException thrown while parsing a setting")))))

(define-setting-for-type :keyword)

(deftest valid-keyword-setting-test
  (testing "Validation is a no-op if the string represents a keyword"
    (is (nil? (get-parse-exception :keyword "1")))
    (is (nil? (get-parse-exception :keyword "a")))
    (is (nil? (get-parse-exception :keyword "a/b")))
    ;; [[keyword]] actually accepts any string without complaint, there is no way to have a parse failure
    (is (nil? (get-parse-exception :keyword ":a/b")))
    (is (nil? (get-parse-exception :keyword "a/b/c")))
    (is (nil? (get-parse-exception :keyword "\"")))))

(define-setting-for-type :integer)

(deftest valid-integer-setting-test
  (testing "Validation is a no-op if the string represents a integer"
    (is (nil? (get-parse-exception :integer "1")))
    (is (nil? (get-parse-exception :integer "-1")))))

(deftest invalid-integer-setting-test
  (doseq [raw-value ["a" "2.4" "1e9" "1.2.3" "0x3" "[2]"]]
    (testing (format "Validation will throw an exception when trying to parse %s as a integer" raw-value)
      (let [ex (get-parse-exception :integer raw-value)]
        (assert-parser-exception!
         #_"For input string: \"{raw-value}\""
         :integer ex "Error of type class java.lang.NumberFormatException thrown while parsing a setting")))))

(define-setting-for-type :positive-integer)

(deftest valid-positive-integer-setting-test
  (testing "Validation is a no-op if the string represents a positive-integer"
    (is (nil? (get-parse-exception :positive-integer "1")))
    ;; somewhat un-intuitively this is legal input, and parses to nil
    (is (nil? (get-parse-exception :positive-integer "-1")))))

(deftest invalid-positive-integer-setting-test
  (doseq [raw-value ["a" "2.4" "1e9" "1.2.3" "0x3" "[2]"]]
    (testing (format "Validation will throw an exception when trying to parse %s as a positive-integer" raw-value)
      (let [ex (get-parse-exception :positive-integer raw-value)]
        (assert-parser-exception!
         #_"For input string: \"{raw-value}\""
         :positive-integer ex "Error of type class java.lang.NumberFormatException thrown while parsing a setting")))))

(define-setting-for-type :timestamp)

(deftest valid-timestamp-setting-test
  (testing "Validation is a no-op if the string represents a timestamp"
    (is (nil? (get-parse-exception :timestamp "2024-01-01")))))

(deftest invalid-timestamp-setting-test
  (testing "Validation will throw an exception when trying to parse an invalid timestamp"
    (let [ex (get-parse-exception :timestamp "2024-01-48")]
      (assert-parser-exception!
       #_"Text '{raw-value}' could not be parsed, unparsed text found at index 0"
       :timestamp ex "Error of type class java.time.format.DateTimeParseException thrown while parsing a setting"))))

(defn ns-validation-setting-symbol [format]
  (symbol "metabase.settings.models.setting-test" (name (validation-setting-symbol format))))

(deftest validation-completeness-test
  (let [formats-to-check (disj (set (keys (methods setting/get-value-of-type))) :string)]
    (testing "Every settings format has its redaction predicate defined"
      (doseq [fmt formats-to-check]
        (testing (format "We have defined a redaction multimethod for the %s format" fmt)
          (is (some? (fmt (methods setting/may-contain-raw-token?)))))))
    (testing "Every settings format has tests for its validation"
      (doseq [fmt formats-to-check]
        ;; We operate on trust that tests are added along with this var
        (testing (format "We have defined a setting for the %s validation tests" fmt)
          (is (var? (resolve (ns-validation-setting-symbol fmt)))))))))

(deftest migrate-settings!-test
  (testing "rows a version predating `value_with_aad` wrote get it filled in from `value` on startup"
    (mt/with-temp-empty-app-db [_conn :h2]
      (mdb/setup-db! :create-sample-content? false)
      (encryption-test/with-secret-key "ABCDEFGH12345678"
        (t2/delete! (t2/table-name :model/Setting) :key "toucan-name")
        (t2/delete! (t2/table-name :model/Setting) :key "test-never-encrypted-setting")
        ;; `value` only, as that version writes it: encrypted for a setting that encrypts, plaintext for one that does not
        (t2/insert! (t2/table-name :model/Setting) [{:key "toucan-name", :value (encryption/encrypt "Lenny")}
                                                    {:key "test-never-encrypted-setting", :value "foobar"}])
        (mdb.setting/migrate-settings!)
        (testing "an encrypted row's value is stored under its AAD"
          (is (= "Lenny" (decrypt-setting-value :toucan-name (raw-setting-value-with-aad :toucan-name)))))
        (testing "a plaintext row's value is too -- every setting's is, whatever its :encryption says"
          (is (= "foobar" (decrypt-setting-value :test-never-encrypted-setting
                                                 (raw-setting-value-with-aad :test-never-encrypted-setting)))))
        (testing "and the values are readable again"
          (setting.cache/restore-cache!)
          (is (= "Lenny" (toucan-name))))
        (testing "a row that already has a stored value is left byte-identical, whatever `value` says beside it"
          (toucan-name! "Sad Can")
          (let [before (raw-setting-value-with-aad :toucan-name)]
            (t2/update! (t2/table-name :model/Setting) :key "toucan-name" {:value (encryption/encrypt "Bird Can")})
            (mdb.setting/migrate-settings!)
            (is (= before (raw-setting-value-with-aad :toucan-name)))
            (is (= "Sad Can" (decrypt-setting-value :toucan-name (raw-setting-value-with-aad :toucan-name))))))))))

(deftest migrate-settings!-writes-past-the-read-only-mode-guard-test
  ;; The cloud-migration guard on Toucan DML (registered when `metabase.cloud-migration.models.cloud-migration`
  ;; loads -- required above so this holds in a targeted run too) reads `read-only-mode` through the model before
  ;; every update, and the model's read is strict. The backfill's writes must not go through it: here that row holds a
  ;; plaintext value under a key, which the strict read rejects, and the backfill still has to get its other rows done.
  (mt/with-temp-empty-app-db [_conn :h2]
    (mdb/setup-db! :create-sample-content? false)
    (encryption-test/with-secret-key "ABCDEFGH12345678"
      (mdb/encrypt-db (mdb/db-type) (mdb/data-source) nil)
      (t2/insert! (t2/table-name :model/Setting) [{:key "read-only-mode", :value "false", :value_with_aad "false"}
                                                  {:key "toucan-name", :value (encryption/encrypt "Lenny")}])
      (mdb.setting/migrate-settings!)
      (is (= "Lenny" (decrypt-setting-value :toucan-name (raw-setting-value-with-aad :toucan-name)))))))

(deftest setter-none-does-not-imply-encryption-test
  (testing "`:setter :none` does not imply encryption -- it is decided by type or stated explicitly, like any setting"
    (testing "a :setter :none setting of a plaintext type is not encrypted"
      (is (= :no (:encryption (setting/resolve-setting :version)))))
    (testing "a :setter :none setting that is secret or integrity-critical states it explicitly"
      (is (= :when-encryption-key-set (:encryption (setting/resolve-setting :setup-token)))))
    (testing "a :setter :none string setting must state `:encryption`, rather than defaulting to encrypted"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"`:encryption` is a required option"
                            (#'setting/extract-encryption-or-default
                             {:name :test-unstated-setter-none-setting :type :string :setter :none}))))))

(deftest boolean-settings-default-to-never-encrypted
  (testing "Boolean settings default to never encrypted"
    (is (= :no (:encryption (setting/resolve-setting :test-boolean-setting)))))
  (testing "Boolean settings can be encrypted"
    (is (= :when-encryption-key-set (:encryption (setting/resolve-setting :test-boolean-encrypted-setting))))))

(deftest settings-can-disallow-being-set-via-env-vars
  (test-setting-that-doesnt-allow-env! nil)
  (is (= "the default value" (test-setting-that-doesnt-allow-env)))
  (with-redefs [env/env {:mb-test-setting-that-doesnt-allow-env "doesn't work"}]
    (is (= "the default value" (test-setting-that-doesnt-allow-env))))
  (testing "You can set them normally though"
    (test-setting-that-doesnt-allow-env! "this works")
    (is (= "this works" (test-setting-that-doesnt-allow-env)))))

(deftest hide-settings-from-list-test
  ;; we'll use `::not-present` below to signify that the Setting isn't returned AT ALL (as opposed to being returned
  ;; with a `nil` value)
  (mt/with-test-user :crowberto
    (doseq [[fn-name f] {`setting/writable-settings
                         (fn [k]
                           (let [m (into {} (map (juxt :key :value)) (setting/writable-settings))]
                             (get m k ::not-present)))

                         `setting/user-readable-values-map
                         (fn [k]
                           (get (setting/user-readable-values-map #{:authenticated}) k ::not-present))}]
      (testing fn-name
        (testing "should not return settings that are excluded from being listed"
          (mt/with-temporary-setting-values [test-setting-that-is-not-included-when-listing-in-api "fun-times"]
            (is (= ::not-present
                   (f :test-setting-that-is-not-included-when-listing-in-api)))))))))

;;; ----------------------------------------- deprecated-name env var fallback -----------------------------------------

(defn- deprecated-env-var-warnings
  "Return warning log messages mentioning the deprecated env var after running [[setting/log-deprecated-env-var-usage!]]."
  []
  (mt/with-log-messages-for-level [messages :warn]
    (setting/log-deprecated-env-var-usage!)
    (->> (messages) (mapv :message) (filterv #(str/includes? % "OLD_TEST_SETTING")))))

(deftest deprecated-name-only-legacy-set-test
  (mt/with-temp-env-var-value! [mb-old-test-setting-name "LEGACY"]
    (is (= "LEGACY" (setting/env-var-value :test-setting-with-deprecated-name)))
    (is (= ["Deprecated MB_OLD_TEST_SETTING_NAME is set; rename it to MB_TEST_SETTING_WITH_DEPRECATED_NAME."]
           (deprecated-env-var-warnings)))))

(deftest deprecated-name-both-set-different-values-test
  (mt/with-temp-env-var-value! [mb-test-setting-with-deprecated-name "PRIMARY"
                                mb-old-test-setting-name             "LEGACY"]
    (is (= "PRIMARY" (setting/env-var-value :test-setting-with-deprecated-name)))
    (is (= [(str "MB_TEST_SETTING_WITH_DEPRECATED_NAME and deprecated MB_OLD_TEST_SETTING_NAME"
                 " have conflicting values; using MB_TEST_SETTING_WITH_DEPRECATED_NAME."
                 " Remove MB_OLD_TEST_SETTING_NAME.")]
           (deprecated-env-var-warnings)))))

(deftest deprecated-name-both-set-same-value-test
  (mt/with-temp-env-var-value! [mb-test-setting-with-deprecated-name "SAME"
                                mb-old-test-setting-name             "SAME"]
    (is (= "SAME" (setting/env-var-value :test-setting-with-deprecated-name)))
    (is (= ["MB_TEST_SETTING_WITH_DEPRECATED_NAME and deprecated MB_OLD_TEST_SETTING_NAME are both set. Remove MB_OLD_TEST_SETTING_NAME."]
           (deprecated-env-var-warnings)))))

(deftest deprecated-name-only-primary-set-test
  (mt/with-temp-env-var-value! [mb-test-setting-with-deprecated-name "PRIMARY"]
    (is (= "PRIMARY" (setting/env-var-value :test-setting-with-deprecated-name)))
    (is (= [] (deprecated-env-var-warnings)))))

(deftest deprecated-name-neither-set-test
  (is (nil? (setting/env-var-value :test-setting-with-deprecated-name)))
  (is (= [] (deprecated-env-var-warnings))))

(deftest deprecated-name-resolves-to-setting-test
  (mt/with-temporary-setting-values [test-setting-with-deprecated-name nil]
    (testing "a deprecated name is registered, and an unknown name is not"
      (is (setting/registered? :old-test-setting-name))
      (is (not (setting/registered? :no-such-test-setting-name))))
    (testing "setting a deprecated name sets the setting, stored under its current name"
      (setting/set! :old-test-setting-name "via-old-name")
      (is (= "via-old-name" (test-setting-with-deprecated-name)))
      (is (= "via-old-name" (setting/get :old-test-setting-name)))
      (is (not (t2/exists? :model/Setting :key "old-test-setting-name"))))))

(deftest re-registering-drops-the-old-deprecated-name-test
  (let [setting-name :test-setting-re-registered-deprecated-name
        register!    #(setting/register-setting! (merge {:name       setting-name
                                                         :namespace  (ns-name *ns*)
                                                         :encryption :no
                                                         :visibility :internal}
                                                        %))]
    (try
      (register! {:deprecated-name :test-setting-first-old-name})
      (is (setting/registered? :test-setting-first-old-name))
      (testing "a changed deprecated name replaces the old one"
        (register! {:deprecated-name :test-setting-second-old-name})
        (is (setting/registered? :test-setting-second-old-name))
        (is (not (setting/registered? :test-setting-first-old-name))))
      (testing "a dropped deprecated name no longer resolves"
        (register! {})
        (is (not (setting/registered? :test-setting-second-old-name)))
        (is (thrown-with-msg? ExceptionInfo #"Unknown setting"
                              (#'setting/resolve-setting :test-setting-second-old-name))))
      (finally
        (swap! setting/registered-settings dissoc setting-name)
        (swap! @#'setting/settings-by-deprecated-name
               dissoc "test-setting-first-old-name" "test-setting-second-old-name")))))

(deftest set-many-current-name-wins-over-deprecated-name-test
  (mt/with-temporary-setting-values [test-setting-with-deprecated-name nil]
    (testing "a deprecated name alone sets the setting"
      (setting/set-many! {:old-test-setting-name "old"})
      (is (= "old" (test-setting-with-deprecated-name))))
    (testing "the current name wins over the deprecated name, in either order"
      (doseq [settings [{:old-test-setting-name "old" :test-setting-with-deprecated-name "current"}
                        {:test-setting-with-deprecated-name "current" :old-test-setting-name "old"}]]
        (setting/set! :test-setting-with-deprecated-name nil)
        (setting/set-many! settings)
        (is (= "current" (test-setting-with-deprecated-name)))))))

(deftest env-var-source-names-the-variable-actually-set-test
  (testing "the value comes back with the name of the variable that supplied it, so a message about the value can
           point at the variable the operator set rather than at one they did not"
    (mt/with-temp-env-var-value! [mb-test-setting-with-deprecated-name "PRIMARY"]
      (is (= ["MB_TEST_SETTING_WITH_DEPRECATED_NAME" "PRIMARY"]
             (setting/env-var-source :test-setting-with-deprecated-name))))
    (mt/with-temp-env-var-value! [mb-old-test-setting-name "LEGACY"]
      (is (= ["MB_OLD_TEST_SETTING_NAME" "LEGACY"]
             (setting/env-var-source :test-setting-with-deprecated-name))))
    (testing "the primary wins when both are set"
      (mt/with-temp-env-var-value! [mb-test-setting-with-deprecated-name "PRIMARY"
                                    mb-old-test-setting-name             "LEGACY"]
        (is (= ["MB_TEST_SETTING_WITH_DEPRECATED_NAME" "PRIMARY"]
               (setting/env-var-source :test-setting-with-deprecated-name)))))
    (testing "an empty primary means explicitly unset, and blocks the deprecated fallback"
      (mt/with-temp-env-var-value! [mb-test-setting-with-deprecated-name ""
                                    mb-old-test-setting-name             "LEGACY"]
        (is (nil? (setting/env-var-source :test-setting-with-deprecated-name)))))
    (testing "nil when neither is set"
      (is (nil? (setting/env-var-source :test-setting-with-deprecated-name))))))

(deftest user-facing-info-names-env-var-that-sets-value-test
  (let [info #(select-keys (#'setting/user-facing-info (#'setting/resolve-setting :test-setting-with-deprecated-name))
                           [:is_env_setting :env_name :default])]
    (testing "a value from the deprecated env var is reported under the name of that variable"
      (mt/with-temp-env-var-value! [mb-old-test-setting-name "LEGACY"]
        (is (= {:is_env_setting true
                :env_name       "MB_OLD_TEST_SETTING_NAME"
                :default        "Using value of env var $MB_OLD_TEST_SETTING_NAME"}
               (info)))))
    (testing "with no env var set, the variable of the current name is reported"
      (is (= {:is_env_setting false
              :env_name       "MB_TEST_SETTING_WITH_DEPRECATED_NAME"
              :default        nil}
             (info))))))

(deftest deprecated-name-empty-primary-blocks-fallback-test
  (mt/with-temp-env-var-value! [mb-test-setting-with-deprecated-name ""
                                mb-old-test-setting-name             "LEGACY"]
    (is (nil? (setting/env-var-value :test-setting-with-deprecated-name)))))

;;; ----------------------------------------- deprecated-name DB fallback -----------------------------------------

(defmacro ^:private with-setting-row-in-db
  "Set up a raw DB row for a setting key (primary or deprecated), refresh the cache, execute body, then clean up.
  Binds a fresh warned-set so warning behaviour can be tested in isolation."
  [[k v] & body]
  `(let [k# (name ~k)]
     (binding [setting/*deprecated-db-key-warned* (atom #{})]
       (try
         (if (t2/select-one :model/Setting :key k#)
           (t2/update! :model/Setting :key k# {:value ~v})
           (t2/insert! :model/Setting {:key k# :value ~v}))
         (setting.cache/restore-cache!)
         ~@body
         (finally
           (t2/delete! (t2/table-name :model/Setting) :key k#)
           (setting.cache/restore-cache!))))))

(deftest deprecated-name-db-fallback-only-legacy-test
  (testing "When only the deprecated key exists in the DB, the new setting reads its value"
    (with-setting-row-in-db [:old-test-setting-name "DB_LEGACY"]
      (is (= "DB_LEGACY" (test-setting-with-deprecated-name))))))

(deftest deprecated-name-db-fallback-primary-takes-precedence-test
  (testing "When both keys exist in the DB, the primary value wins"
    (with-setting-row-in-db [:old-test-setting-name "DB_LEGACY"]
      (mt/with-temporary-setting-values [test-setting-with-deprecated-name "DB_PRIMARY"]
        (is (= "DB_PRIMARY" (test-setting-with-deprecated-name)))))))

(deftest deprecated-name-db-fallback-neither-set-test
  (testing "When neither key exists in the DB, returns nil (or default)"
    (mt/with-temporary-setting-values [test-setting-with-deprecated-name nil]
      (is (nil? (test-setting-with-deprecated-name))))))

(deftest deprecated-name-clearing-primary-does-not-resurface-legacy-test
  (testing "Clearing the primary setting does not cause the deprecated value to resurface"
    (with-setting-row-in-db [:old-test-setting-name "DB_LEGACY"]
      ;; sanity check: deprecated value is visible
      (is (= "DB_LEGACY" (test-setting-with-deprecated-name)))
      ;; now explicitly clear the setting — deprecated value should not resurface
      (test-setting-with-deprecated-name! nil)
      (is (nil? (test-setting-with-deprecated-name))))))

;;; ----------------------------------------- deprecated-name env+DB interaction -----------------------------------------

(deftest deprecated-name-env-var-takes-precedence-over-db-test
  (testing "When the deprecated env var and deprecated DB key are both set, the env var wins (checked first)"
    (mt/with-temp-env-var-value! [mb-old-test-setting-name "ENV_LEGACY"]
      (with-setting-row-in-db [:old-test-setting-name "DB_LEGACY"]
        (is (= "ENV_LEGACY" (test-setting-with-deprecated-name))))))
  (testing "When the deprecated env var is set and primary DB key is also set, env var wins (env > DB)"
    (mt/with-temp-env-var-value! [mb-old-test-setting-name "ENV_LEGACY"]
      (with-setting-row-in-db [:test-setting-with-deprecated-name "DB_PRIMARY"]
        (is (= "ENV_LEGACY" (test-setting-with-deprecated-name))))))
  (testing "When the primary env var is set and deprecated DB key exists, primary env var wins"
    (mt/with-temp-env-var-value! [mb-test-setting-with-deprecated-name "ENV_PRIMARY"]
      (with-setting-row-in-db [:old-test-setting-name "DB_LEGACY"]
        (is (= "ENV_PRIMARY" (test-setting-with-deprecated-name)))))))

(deftest get-raw-value-source-test
  (testing "Returns :default when only the default is set"
    (mt/with-temporary-setting-values [test-setting-2 nil]
      (is (= :default (setting/get-raw-value-source :test-setting-2)))))
  (testing "Returns nil when no value is available from any source"
    (mt/with-temporary-setting-values [test-setting-1 nil]
      (is (nil? (setting/get-raw-value-source :test-setting-1)))))
  (testing "Returns :database when set via the database"
    (mt/with-temporary-setting-values [test-setting-1 "DB_VALUE"]
      (is (= :database (setting/get-raw-value-source :test-setting-1)))))
  (testing "Returns :env when provided via env var"
    (mt/with-temp-env-var-value! [mb-test-setting-1 "ENV_VALUE"]
      (is (= :env (setting/get-raw-value-source :test-setting-1)))))
  (testing "Env var takes precedence over database value"
    (mt/with-temporary-setting-values [test-setting-1 "DB_VALUE"]
      (mt/with-temp-env-var-value! [mb-test-setting-1 "ENV_VALUE"]
        (is (= :env (setting/get-raw-value-source :test-setting-1)))))))

(deftest set-value-stored-outside-cache-test
  (testing "Setting a value that is already stored, but missing from the cache, keeps it"
    (test-setting-1! nil)
    (try
      (t2/insert! (t2/table-name :model/Setting) :key "test-setting-1" :value "ABC")
      (test-setting-1! "ABC")
      (is (= "ABC" (t2/select-one-fn :value :model/Setting :key "test-setting-1")))
      (test-setting-1! "DEF")
      (is (= "DEF" (t2/select-one-fn :value :model/Setting :key "test-setting-1")))
      (finally
        (t2/delete! (t2/table-name :model/Setting) :key "test-setting-1")
        (setting.cache/restore-cache!)))))
