(ns metabase.search.engine-test
  (:require
   [clojure.test :refer :all]
   [environ.core :as env]
   [metabase.analytics.core :as analytics]
   [metabase.app-db.core :as mdb]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.search.api :as search.api]
   [metabase.search.core :as search]
   [metabase.search.engine :as search.engine]
   ;; Loaded for side effects: registers the engine implementations.
   [metabase.search.init]
   [metabase.search.settings :as search.settings]
   [metabase.search.task.search-index :as task.search-index]
   [metabase.search.test-util :as search.tu]
   [metabase.startup.core :as startup]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.test.util :as tu]))

(def ^:private all-engines
  #{:search.engine/semantic :search.engine/appdb :search.engine/in-place})

(defmacro ^:private with-engines
  "Run `body` with the given engine configuration, bypassing the real capability checks and settings.
  `supported` is the set of capable engines, `configured` the search-engine setting value, `source` where that value
  comes from, by default `MB_SEARCH_ENGINE`, `stored` the value in the app DB, and `additional` the
  additional-search-engines setting value."
  [{:keys [supported configured source stored additional]} & body]
  ;; with-redefs is required: supported-engine? is a multimethod, which with-dynamic-fn-redefs cannot proxy.
  `(with-redefs [search.engine/supported-engine?                  ~supported
                 search.engine/known-engines                      (constantly all-engines)
                 search.engine/known-engine?                      all-engines
                 search.settings/configured-search-engine         (constantly ~configured)
                 search.settings/configured-search-engine-source  (constantly ~(or source :env))
                 search.settings/stored-search-engine             (constantly ~stored)
                 search.settings/additional-search-engines        (constantly ~additional)]
     ~@body))

(defmacro ^:private with-engine-gauges
  "Run `body` with a fresh refresh slot and a Prometheus system bound to `system`, as if the app DB were set up."
  {:clj-kondo/lint-as 'clojure.core/fn}
  [[system] & body]
  `(mc/with-bindings {@#'search/engine-refresh (volatile! nil)}
     (mt/with-prometheus-system! [_# ~system]
       (mt/with-dynamic-fn-redefs [mdb/db-is-set-up? (constantly true)]
         ~@body))))

(defn- refresh-gauges! []
  (let [refresh! (:f (analytics/pull-collector :metabase.search.core/engine-gauges))]
    (is (not= ::timeout (deref (refresh!) 5000 ::timeout)))))

(deftest engine-gauges-test
  (with-engine-gauges [system]
    (let [value           (fn [metric engine] (mt/metric-value system metric {:engine (name engine)}))
          reduced-support (disj all-engines :search.engine/semantic)
          indexed         #{:appdb :in-place}
          everything      #{:semantic :appdb :in-place}]
      (doseq [[supported        configured                 additional   default   active     drift]
              [[all-engines     :semantic                  nil          :semantic everything 0.0]
               [reduced-support :semantic                  nil          :appdb    indexed    1.0]
               [reduced-support nil                        nil          :appdb    indexed    0.0]
               [all-engines     nil                        nil          :semantic everything 0.0]
               [all-engines     :retired                   nil          :semantic everything 1.0]
               [all-engines     :fulltext                  nil          :appdb    indexed    0.0]
               [all-engines     ""                         nil          :semantic everything 0.0]
               [all-engines     " "                        nil          :semantic everything 0.0]
               [all-engines     (keyword "search.engine/") nil          :semantic everything 1.0]
               ;; An additional engine this instance cannot run never counts as active.
               [reduced-support nil                        ["semantic"] :appdb    indexed    0.0]
               [all-engines     :appdb                     ["semantic"] :appdb    everything 0.0]]]
        (testing (pr-str [supported configured additional])
          (with-engines {:supported supported, :configured configured, :additional additional}
            (refresh-gauges!)
            (is (= drift (mt/metric-value system :metabase-search/engine-configuration-mismatch)))
            (doseq [engine [:semantic :appdb :in-place]]
              (is (= (if (= engine default) 1.0 0.0)
                     (value :metabase-search/engine-default engine)))
              (is (= (if (contains? active engine) 1.0 0.0)
                     (value :metabase-search/engine-active engine))))))))))

(deftest engine-gauge-snapshot-test
  (with-engine-gauges [system]
    (let [calls (atom 0)]
      (with-engines {:supported all-engines}
        (mt/with-dynamic-fn-redefs [search.settings/configured-search-engine
                                    #(if (= 1 (swap! calls inc)) :semantic :appdb)]
          (refresh-gauges!)
          (is (= 1.0 (mt/metric-value system :metabase-search/engine-default {:engine "semantic"})))
          (is (= 1.0 (mt/metric-value system :metabase-search/engine-active {:engine "semantic"})))
          (is (= 0.0 (mt/metric-value system :metabase-search/engine-configuration-mismatch)))
          (is (= 1 @calls)))))))

(deftest engine-refresh-recovery-test
  (with-engine-gauges [system]
    (let [snapshot #(vector (mt/metric-value system :metabase-search/engine-configuration-mismatch)
                            (mt/metric-value system :metabase-search/engine-default {:engine "semantic"})
                            (mt/metric-value system :metabase-search/engine-active {:engine "semantic"}))]
      (with-engines {:supported (disj all-engines :search.engine/semantic), :configured :semantic}
        (refresh-gauges!)
        (is (= [1.0 0.0 0.0] (snapshot))))
      (with-engines {:supported all-engines, :configured :semantic}
        (testing "a failed probe preserves the last successful values"
          (mt/with-dynamic-fn-redefs [search.engine/active-engines
                                      (fn [_] (throw (ex-info "Probe failed" {})))]
            (refresh-gauges!)
            (is (= [1.0 0.0 0.0] (snapshot)))))
        (testing "the next successful refresh clears the mismatch"
          (refresh-gauges!)
          (is (= [0.0 1.0 1.0] (snapshot))))))))

(defmacro ^:private with-blocked-refresh
  "Run `body` with every refresh job parked until `release` is delivered, after `started` reports that it began."
  {:clj-kondo/lint-as 'clojure.core/fn}
  [[started release] & body]
  `(let [~started (promise)
         ~release (promise)]
     (mt/with-dynamic-fn-redefs [mdb/db-is-set-up?             (constantly true)
                                 search/refresh-engine-gauges! (fn [_#]
                                                                 (deliver ~started true)
                                                                 ;; A driver may wrap the interrupt of a cancelled job.
                                                                 (try
                                                                   (deref ~release 5000 :timeout)
                                                                   (catch InterruptedException e#
                                                                     (throw (ex-info "Interrupted" {} e#)))))]
       ~@body)))

(deftest engine-refresh-overlap-test
  (mc/with-bindings {@#'search/engine-refresh (volatile! nil)}
    (let [refresh! (:f (analytics/pull-collector :metabase.search.core/engine-gauges))]
      (mt/with-dynamic-fn-redefs [mdb/db-is-set-up? (constantly false)]
        (is (nil? (refresh!))))
      (with-blocked-refresh [started release]
        (let [first-run (startup/def-startup-logic! :metabase.search.core/engine-gauges)]
          (try
            (is (true? (deref started 5000 :timeout)))
            (is (nil? (refresh!)))
            (finally
              (deliver release :done)))
          (is (= :done (deref first-run 5000 :timeout)))
          (is (= :done (deref (refresh!) 5000 :timeout))))))))

(deftest engine-refresh-stop-test
  (let [handle (system/mutable-component-handle ::test-refresh (constantly nil))]
    (with-redefs [search/engine-refresh handle]
      (with-blocked-refresh [started release]
        (mt/with-log-messages-for-level [messages :warn]
          (try
            (let [job (#'search/request-engine-refresh!)]
              (is (true? (deref started 5000 :timeout)))
              (is (system/stop! handle))
              (is (future-cancelled? job))
              ;; Give the cancelled job time to log if it is going to.
              (deref (promise) 200 nil)
              (is (empty? (messages)))
              (deliver release :done)
              (is (= :done (deref (#'search/request-engine-refresh!) 5000 :timeout))))
            (finally
              (deliver release :done)
              (system/stop! handle))))))))

(deftest engine-refresh-after-halt-test
  (testing "a scrape after shutdown began starts nothing and does not throw"
    (mt/with-dynamic-fn-redefs [mdb/db-is-set-up?    (constantly true)
                                system/ensure-started! (fn [& _] (throw (ex-info "The system has halted" {})))]
      (is (nil? (#'search/request-engine-refresh!))))))

(deftest stale-engine-refresh-test
  (let [previous (volatile! nil)
        current  (volatile! nil)]
    (mc/with-bindings {@#'search/engine-refresh current}
      (mt/with-prometheus-system! [_ system]
        (with-engines {:supported all-engines, :configured :semantic}
          (#'search/refresh-engine-gauges! current))
        (testing "a cancelled probe that finishes after restart cannot overwrite the new gauges"
          (with-engines {:supported (disj all-engines :search.engine/semantic), :configured :semantic}
            (#'search/refresh-engine-gauges! previous))
          (is (= 1.0 (mt/metric-value system :metabase-search/engine-default {:engine "semantic"})))
          (is (= 0.0 (mt/metric-value system :metabase-search/engine-configuration-mismatch))))))))

(deftest engine-gauges-ignore-worktree-test
  (with-engine-gauges [system]
    (with-engines {:configured :semantic
                   :supported  #(or (= % :search.engine/in-place) (not (mdb/non-default-worktree?)))}
      (mdb/with-worktree-scope 2
        (refresh-gauges!)
        (is (= 0.0 (mt/metric-value system :metabase-search/engine-configuration-mismatch)))
        (doseq [metric [:metabase-search/engine-default :metabase-search/engine-active]]
          (is (= 1.0 (mt/metric-value system metric {:engine "semantic"}))))))))

(deftest default-selection-test
  (testing "an honoured setting is the default, with no mismatch"
    (with-engines {:supported all-engines, :configured :appdb}
      (is (= {:default :search.engine/appdb, :mismatch? false}
             (search.engine/default-selection)))))
  (testing "an unsupported setting falls back to the precedence, and mismatches"
    (with-engines {:supported #{:search.engine/appdb :search.engine/in-place}, :configured :semantic}
      (is (= {:default :search.engine/appdb, :mismatch? true}
             (search.engine/default-selection))))))

(deftest default-engine-resolution-test
  (testing "the first supported engine in the precedence wins"
    (with-engines {:supported all-engines}
      (is (= :search.engine/semantic (search.engine/default-engine))))
    (with-engines {:supported #{:search.engine/appdb :search.engine/in-place}}
      (is (= :search.engine/appdb (search.engine/default-engine))))
    (testing "unless only the deprecated in-place engine is supported, which nothing chooses without asking for it"
      (with-engines {:supported #{:search.engine/in-place}}
        (is (nil? (search.engine/default-engine))))))
  (testing "a configured engine overrides the precedence"
    (with-engines {:supported all-engines :configured :appdb}
      (is (= :search.engine/appdb (search.engine/default-engine))))
    (with-engines {:supported all-engines :configured :in-place}
      (is (= :search.engine/in-place (search.engine/default-engine)))))
  (testing "a configured engine that is not supported falls back to the precedence"
    (with-engines {:supported #{:search.engine/appdb :search.engine/in-place} :configured :semantic}
      (is (= :search.engine/appdb (search.engine/default-engine)))))
  (testing "an unknown configured engine is ignored rather than breaking resolution"
    (with-engines {:supported all-engines :configured :elastic}
      (is (= :search.engine/semantic (search.engine/default-engine)))))
  (testing "a legacy engine name is canonicalized"
    (with-engines {:supported all-engines :configured :fulltext}
      (is (= :search.engine/appdb (search.engine/default-engine))))))

(deftest check-for-removed-env-vars-false-default-test
  (with-redefs [env/env {:mb-semantic-search-enabled "false"}]
    (testing "the warning names the exact fallback engine when semantic is serving search"
      (with-engines {:supported all-engines}
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"To keep semantic search off, set MB_SEARCH_ENGINE=appdb"
             (search/check-for-removed-env-vars!)))))
    (testing "the deprecated in-place engine is not offered as the fallback"
      (with-engines {:supported #{:search.engine/semantic :search.engine/in-place}}
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"only supported engine and cannot be disabled"
             (search/check-for-removed-env-vars!)))))
    (testing "there is no fallback when semantic is the only supported engine"
      (with-engines {:supported #{:search.engine/semantic}}
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"only supported engine and cannot be disabled"
             (search/check-for-removed-env-vars!)))))))

(deftest check-for-removed-env-vars-false-additional-test
  (with-redefs [env/env {:mb-semantic-search-enabled "false"}]
    (testing "the warning names both settings when semantic is the default and an additional engine"
      (with-engines {:supported all-engines :additional ["semantic"]}
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"set MB_SEARCH_ENGINE=appdb and remove semantic from additional-search-engines"
             (search/check-for-removed-env-vars!)))))
    (testing "the warning points at additional-search-engines when it alone activates semantic"
      (with-engines {:supported all-engines :configured :appdb :additional ["semantic"]}
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"To keep semantic search off, remove semantic from additional-search-engines"
             (search/check-for-removed-env-vars!)))))))

(deftest check-for-removed-env-vars-false-inactive-test
  (testing "startup proceeds with just a warning when another engine already serves search"
    (with-redefs [env/env {:mb-semantic-search-enabled "false"}]
      (with-engines {:supported #{:search.engine/appdb :search.engine/in-place}}
        (is (=? [{:level   :warn
                  :message "MB_SEMANTIC_SEARCH_ENABLED is no longer supported. Remove it from your configuration."}]
                (mt/with-log-messages-for-level [messages :warn]
                  (search/check-for-removed-env-vars!)
                  (messages))))))))

(deftest check-for-removed-env-vars-registration-test
  (testing "the check runs as a startup validation so a throw aborts the boot"
    (is (contains? (methods startup/def-startup-validation!)
                   :metabase.search.core/check-for-removed-env-vars))))

(deftest check-for-removed-env-vars-presence-test
  (testing "startup proceeds when the kill switch is absent"
    (with-redefs [env/env {}]
      (is (nil? (search/check-for-removed-env-vars!)))))
  (testing "an explicitly empty value warns that the obsolete variable must be removed"
    (with-redefs [env/env {:mb-semantic-search-enabled ""}]
      (is (=? [{:level   :warn
                :message "MB_SEMANTIC_SEARCH_ENABLED is no longer supported. Remove it from your configuration."}]
              (mt/with-log-messages-for-level [messages :warn]
                (search/check-for-removed-env-vars!)
                (messages)))))))

(deftest check-for-removed-env-vars-true-test
  (testing "startup proceeds with a warning when the kill switch is a double negative"
    (doseq [value ["true" "TRUE"]]
      (testing value
        (with-redefs [env/env {:mb-semantic-search-enabled value}]
          (testing "when semantic is the default engine"
            (with-engines {:supported all-engines}
              (is (=? [{:level   :warn
                        :message "MB_SEMANTIC_SEARCH_ENABLED is no longer supported. Remove it from your configuration."}]
                      (mt/with-log-messages-for-level [messages :warn]
                        (search/check-for-removed-env-vars!)
                        (messages))))))
          (testing "when semantic is an additional engine"
            (with-engines {:supported all-engines :configured :appdb :additional ["semantic"]}
              (is (=? [{:level   :warn
                        :message "MB_SEMANTIC_SEARCH_ENABLED is no longer supported. Remove it from your configuration."}]
                      (mt/with-log-messages-for-level [messages :warn]
                        (search/check-for-removed-env-vars!)
                        (messages))))))))))
  (testing "a true kill switch warns when semantic is not active"
    (with-redefs [env/env {:mb-semantic-search-enabled "true"}]
      (testing "with instructions to activate a supported semantic engine"
        (with-engines {:supported all-engines :configured :appdb}
          (is (=? [{:level   :warn
                    :message (str "MB_SEMANTIC_SEARCH_ENABLED is no longer supported. "
                                  "To enable semantic search, set MB_SEARCH_ENGINE=semantic, then remove "
                                  "MB_SEMANTIC_SEARCH_ENABLED.")}]
                  (mt/with-log-messages-for-level [messages :warn]
                    (search/check-for-removed-env-vars!)
                    (messages))))))
      (testing "without activation instructions when semantic is unsupported"
        (with-engines {:supported #{:search.engine/appdb :search.engine/in-place}}
          (is (=? [{:level   :warn
                    :message (str "MB_SEMANTIC_SEARCH_ENABLED is no longer supported. "
                                  "Semantic search is not supported by this instance; "
                                  "remove MB_SEMANTIC_SEARCH_ENABLED.")}]
                  (mt/with-log-messages-for-level [messages :warn]
                    (search/check-for-removed-env-vars!)
                    (messages)))))))))

(deftest check-for-removed-env-vars-invalid-test
  (testing "an unexpected value fails with the legacy boolean validation message"
    (with-redefs [env/env {:mb-semantic-search-enabled "unsupported"}]
      (is (thrown-with-msg?
           Exception
           #"Invalid value for string: must be either"
           (search/check-for-removed-env-vars!))))))

(deftest search-engine-setting-test
  (testing "the setting computes the resolved engine when no value is configured"
    (with-engines {:supported #{:search.engine/appdb :search.engine/in-place}}
      (is (= :appdb (search.settings/search-engine))))
    (with-engines {:supported all-engines}
      (is (= :semantic (search.settings/search-engine)))))
  (testing "a configured value is returned as-is"
    (with-engines {:supported all-engines :configured :in-place}
      (is (= :in-place (search.settings/search-engine)))))
  (testing "an override that cannot be honored reports the engine actually serving"
    (with-engines {:supported #{:search.engine/appdb :search.engine/in-place} :configured :semantic}
      (is (= :appdb (search.settings/search-engine))))))

(deftest supported-engines-test
  (testing "the configured engine leads, followed by the precedence"
    (with-engines {:supported all-engines :configured :in-place}
      (is (= [:search.engine/in-place :search.engine/semantic :search.engine/appdb]
             (search.engine/supported-engines))))))

(deftest active-engines-test
  (testing "a semantic default activates appdb, its dependency"
    (with-engines {:supported all-engines}
      (is (= [:search.engine/semantic :search.engine/appdb] (search.engine/active-engines)))))
  (testing "an appdb default activates only appdb"
    (with-engines {:supported all-engines :configured :appdb}
      (is (= [:search.engine/appdb] (search.engine/active-engines)))))
  (testing "an in-place default activates nothing"
    (with-engines {:supported #{:search.engine/in-place} :configured :in-place}
      (is (= [] (search.engine/active-engines)))))
  (testing "additional engines are activated alongside the default, with their dependencies"
    (with-engines {:supported all-engines :configured :appdb :additional ["semantic"]}
      (is (= [:search.engine/appdb :search.engine/semantic] (search.engine/active-engines))))
    (with-engines {:supported all-engines :configured :in-place :additional ["semantic"]}
      (is (= [:search.engine/semantic :search.engine/appdb] (search.engine/active-engines)))))
  (testing "unknown or unsupported additional engines are ignored"
    (with-engines {:supported #{:search.engine/appdb :search.engine/in-place}
                   :configured :appdb
                   :additional ["semantic" "elastic"]}
      (is (= [:search.engine/appdb] (search.engine/active-engines)))))
  (testing "legacy engine names in additional engines are canonicalized"
    (with-engines {:supported all-engines :configured :in-place :additional ["fulltext"]}
      (is (= [:search.engine/appdb] (search.engine/active-engines)))))
  (testing "additional engines tolerate csv whitespace, blanks, and qualified names"
    (with-engines {:supported all-engines :configured :appdb :additional [" semantic" "  " "search.engine/appdb"]}
      (is (= [:search.engine/appdb :search.engine/semantic] (search.engine/active-engines))))))

(deftest additional-search-engines-setter-test
  (let [triggered (atom [])]
    (mt/with-dynamic-fn-redefs [task/job-exists?             (constantly true)
                                task/trigger-now!            (fn [k] (swap! triggered conj k))
                                ;; Track the setting so the setter sees the newly added engine.
                                search.engine/active-engines (fn []
                                                               (map #(keyword "search.engine" %)
                                                                    (search.settings/additional-search-engines)))]
      (testing "activating an engine triggers the search index init task"
        (mt/with-temporary-setting-values [additional-search-engines ["semantic"]]
          ;; The setter triggers from a post-commit future.
          (is (tu/poll-until 10000 (some #{task.search-index/init-job-key} @triggered)))
          (testing "but nothing triggers when no engine is newly active"
            (reset! triggered [])
            ;; Deterministic negative: call the trigger check directly with the current engines as the baseline.
            (task.search-index/trigger-init-for-newly-active-engines! (set (search.engine/active-engines)))
            (is (empty? @triggered))))))))

(deftest in-place-deprecation-warning-test
  (testing "configuring the in-place engine warns at startup that it is deprecated"
    (with-engines {:supported all-engines :configured :in-place}
      (is (=? [{:level   :warn
                :message (str "The in-place search engine is deprecated and will be removed in a future release. "
                              "Unset MB_SEARCH_ENGINE to use the default engine.")}]
              (mt/with-log-messages-for-level [messages :warn]
                (search.engine/warn-in-place-configured!)
                (messages))))))
  (testing "an in-place value stored in the app DB, which no API can clear, warns with what overrides it"
    (with-engines {:supported all-engines :configured :in-place :source :database}
      (is (=? [{:level   :warn
                :message (str "The in-place search engine is deprecated and will be removed in a future release. "
                              "It is configured in the app database, where it can no longer be changed. Set "
                              "MB_SEARCH_ENGINE to semantic, which overrides it, to use the default engine.")}]
              (mt/with-log-messages-for-level [messages :warn]
                (search.engine/warn-in-place-configured!)
                (messages)))))
    (testing "naming appdb where semantic search is not supported"
      (with-engines {:supported #{:search.engine/appdb :search.engine/in-place} :configured :in-place :source :database}
        (is (=? [{:level :warn, :message #".*Set MB_SEARCH_ENGINE to appdb, which overrides it.*"}]
                (mt/with-log-messages-for-level [messages :warn]
                  (search.engine/warn-in-place-configured!)
                  (messages)))))))
  (testing "MB_SEARCH_ENGINE and a stored row that both say in-place warn with what overrides the row"
    (with-engines {:supported all-engines :configured :in-place :stored "in-place"}
      (is (=? [{:level :warn, :message #".*It is configured in the app database.*Set MB_SEARCH_ENGINE to semantic.*"}]
              (mt/with-log-messages-for-level [messages :warn]
                (search.engine/warn-in-place-configured!)
                (messages))))))
  (testing "configuring the in-place engine by its namespaced name warns too"
    (with-engines {:supported all-engines :configured :search.engine/in-place}
      (is (=? [{:level :warn, :message #"The in-place search engine is deprecated.*"}]
              (mt/with-log-messages-for-level [messages :warn]
                (search.engine/warn-in-place-configured!)
                (messages))))))
  (testing "configuring another engine does not"
    (with-engines {:supported all-engines :configured :appdb}
      (is (= []
             (mt/with-log-messages-for-level [messages :warn]
               (search.engine/warn-in-place-configured!)
               (messages))))))
  (testing "leaving the engine unset does not"
    (with-engines {:supported all-engines}
      (is (= []
             (mt/with-log-messages-for-level [messages :warn]
               (search.engine/warn-in-place-configured!)
               (messages))))))
  (testing "the check runs as a startup validation"
    (is (contains? (methods startup/def-startup-validation!)
                   :metabase.search.core/check-for-deprecated-engine))))

(deftest in-place-request-deprecation-warning-test
  (let [forget!   #(swap! @#'search.engine/warned-engine-values disj [:deprecated :request])
        warnings  (fn [& requests]
                    (mt/with-log-messages-for-level [messages :warn]
                      (doseq [args requests]
                        (apply mt/user-http-request :crowberto :get 200 "search" args))
                      (filterv #(re-find #"in-place search engine is deprecated" (:message %)) (messages))))
        cookie    {:request-options {:cookies {@#'search.api/engine-cookie-name {:value "in-place"}}}}]
    ;; a search that asks for no engine is served by the appdb index
    (search.tu/with-temp-index-table
      ;; the warning is once per process, so each case forgets an earlier one
      (testing "a search that asks for no engine does not warn"
        (forget!)
        (is (= [] (warnings [:q "x"]))))
      (testing "a search asking for the in-place engine warns, once however many ask"
        (forget!)
        (is (=? [{:level :warn, :message #".*search_engine parameter.*"}]
                (warnings [:q "x"] [:q "x" :search_engine "in-place"] [:q "x" :search_engine "in-place"]))))
      (testing "a search that the engine cookie pins to in-place warns too"
        (forget!)
        (is (=? [{:level :warn}]
                (warnings [cookie :q "x"])))))))
