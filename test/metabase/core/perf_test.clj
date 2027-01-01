(ns metabase.core.perf-test
  (:require
   [clojure.set :as set]
   [clojure.test :refer [deftest is testing]]
   [metabase.config.core :as config]
   [metabase.core.perf :as perf]
   [metabase.global-system.system :as global-system]
   [metabase.global-system.test-util :as global-system.tu]
   [metabase.test :as mt]
   [metabase.util :as u])
  (:import
   (clojure.lang ExceptionInfo)
   (java.io File IOException)
   (java.nio.file Path)
   (java.util.concurrent ScheduledThreadPoolExecutor)
   (jdk.jfr FlightRecorder Recording RecordingState)))

(set! *warn-on-reflection* true)

(deftest ^:parallel resolve-output-path-test
  (testing "\"true\" generates a timestamped filename with date and time"
    (let [^Path path (#'perf/resolve-output-path "true")]
      (is (instance? Path path))
      (is (.isAbsolute path))
      (is (re-matches #".*metabase-\d{8}_\d{6}\.jfr" (str path)))))
  (testing "custom filename is used as-is when it has .jfr extension"
    (let [^Path path (#'perf/resolve-output-path "my-profile.jfr")]
      (is (= "my-profile.jfr" (str (.getFileName path)))))))

(deftest save-rate-minutes-test
  (testing "a positive whole number of minutes is used, and anything else, including the blank default, falls back"
    (let [expected {"10"   10
                    " 7 "  7
                    nil    5
                    ""     5
                    "soon" 5
                    "0"    5
                    "-3"   5}]
      (is (= expected
             (u/for-map [value (keys expected)]
               [value (mt/with-dynamic-fn-redefs [config/config-str (constantly value)]
                        (#'perf/save-rate-minutes 5))]))))))

(deftest ^:parallel directory-mode?-test
  (testing "blank string is not directory mode"
    (is (not (#'perf/directory-mode? ""))))
  (testing "\"false\" is not directory mode"
    (is (not (#'perf/directory-mode? "false"))))
  (testing "\"true\" is not directory mode"
    (is (not (#'perf/directory-mode? "true"))))
  (testing ".jfr file is not directory mode"
    (is (not (#'perf/directory-mode? "my-profile.jfr"))))
  (testing "plain string is directory mode"
    (is (#'perf/directory-mode? "/tmp/perf-data")))
  (testing "relative path is directory mode"
    (is (#'perf/directory-mode? "perf-data"))))

(def ^:private later-component
  (global-system/mutable-component-handle ::later (constantly nil)))

(deftest recording-starts-through-the-global-system-test
  (testing "the recording starts through the global system, so a halt stops it after what started later"
    (let [handle     @#'perf/recording-component
          halt-order #(filterv #{handle later-component} (global-system.tu/halt-order))
          stops      (atom 0)]
      (global-system.tu/with-root handle nil
        (global-system.tu/with-root later-component nil
          (mt/with-dynamic-fn-redefs [config/config-str    (constantly "true")
                                      perf/start-recording! (constantly ::recording)
                                      perf/stop-recording!  #(swap! stops inc)]
            (try
              (perf/maybe-enable-monitoring!)
              (global-system/start! later-component (constantly ::later) (constantly nil))
              (let [after-start (halt-order)]
                (perf/stop-monitoring!)
                (is (= {:after-start [later-component handle]
                        :after-stop  {:halt-order [later-component], :stops 1}}
                       {:after-start after-start
                        :after-stop  {:halt-order (halt-order), :stops @stops}})))
              (finally
                (global-system/stop! later-component)
                (global-system/stop! handle)))))))))

(deftest stop-monitoring-stops-a-recording-left-by-a-failed-start-test
  (testing "a start that throws after creating the recording registers nothing, but stopping still stops it"
    (let [stops (atom 0)]
      (global-system.tu/with-root @#'perf/recording-component nil
        (mt/with-dynamic-fn-redefs [config/config-str     (constantly "true")
                                    perf/start-recording! (fn [_] (throw (ex-info "save rate rejected" {})))
                                    perf/stop-recording!  #(swap! stops inc)]
          (perf/maybe-enable-monitoring!)
          (perf/stop-monitoring!)
          (is (= 1 @stops)))))))

(defn- running-recordings []
  (into #{}
        (filter #(= RecordingState/RUNNING (.getState ^Recording %)))
        (.getRecordings (FlightRecorder/getFlightRecorder))))

(deftest start-recording-stops-what-a-failed-start-began-test
  (testing "a start that fails after creating the recording leaves no recording running"
    (let [output (doto (File/createTempFile "perf-test" ".jfr") (.deleteOnExit))
          before (running-recordings)]
      (try
        (mt/with-dynamic-fn-redefs [perf/start-periodic-dump! (fn [& _] (throw (ex-info "dump not scheduled" {})))]
          (is (thrown-with-msg? ExceptionInfo #"dump not scheduled" (#'perf/start-recording! (str output)))))
        (is (= {:left-running #{}, :recording nil}
               {:left-running (set/difference (running-recordings) before)
                :recording    @@#'perf/recording-atom}))
        (finally
          ;; so a failure here cannot leave an unbounded recording running for the rest of the test run
          (doseq [^Recording recording (set/difference (running-recordings) before)]
            (.close recording)))))))

(defn- do-with-rolling-recording!
  "Call `(f dir-path)` while a recording runs in rolling mode, and close every recording it leaves."
  [f]
  (let [before (running-recordings)]
    (mt/with-temp-dir [dir "perf-test"]
      (try
        (#'perf/start-recording! dir)
        (f (Path/of dir (into-array String [])))
        (finally
          (#'perf/stop-recording!)
          (doseq [^Recording recording (set/difference (running-recordings) before)]
            (.close recording)))))))

(deftest failed-rotation-keeps-the-new-recording-test
  (testing "a rotation that cannot write its file closes the old recording, and the new one is the current one"
    (let [before (running-recordings)]
      (do-with-rolling-recording!
       (fn [^Path dir]
         (is (thrown? IOException (#'perf/rotate-recording! (.resolve dir "missing"))))
         (is (= #{@@#'perf/recording-atom} (set/difference (running-recordings) before))))))))

(deftest stopping-waits-for-a-running-rotation-test
  (testing "a rotation that is running when monitoring stops leaves no recording behind"
    (let [before   (running-recordings)
          create   (mt/original-fn #'perf/create-recording!)
          rotating (promise)
          resume   (promise)]
      (do-with-rolling-recording!
       (fn [dir]
         (let [executor ^ScheduledThreadPoolExecutor @@#'perf/dump-executor-atom]
           (.execute executor
                     (fn []
                       (mt/with-dynamic-fn-redefs [perf/create-recording! (fn []
                                                                            (deliver rotating true)
                                                                            (deref resume 10000 nil)
                                                                            (create))]
                         (#'perf/rotate-recording! dir))))
           (is (true? (deref rotating 10000 ::timeout)))
           (let [stopping (future (#'perf/stop-recording!))]
             ;; the stop has reached the executor, and the rotation has yet to replace the recording
             (is (true? (u/poll {:thunk #(.isShutdown executor), :done? true?, :timeout-ms 10000, :interval-ms 10})))
             (deliver resume true)
             (is (not= ::timeout (deref stopping 20000 ::timeout))))
           (is (= {:left-running #{}, :recording nil}
                  {:left-running (set/difference (running-recordings) before)
                   :recording    @@#'perf/recording-atom}))))))))

(deftest final-dump-keeps-the-last-rotation-test
  (testing "a stop in the same second as a rotation writes its own file"
    (mt/with-dynamic-fn-redefs [perf/generate-timestamped-filename (constantly "metabase-20260115_143000.jfr")]
      (do-with-rolling-recording!
       (fn [^Path dir]
         (#'perf/rotate-recording! dir)
         (#'perf/stop-recording!)
         (is (= #{"metabase-20260115_143000.jfr" "metabase-20260115_143000-2.jfr"}
                (set (.list (.toFile dir))))))))))

(deftest failed-final-dump-closes-the-recording-test
  (testing "a final dump that cannot write its file still closes the recording and forgets it"
    (let [before (running-recordings)]
      (do-with-rolling-recording!
       (fn [^Path dir]
         (let [^Recording recording @@#'perf/recording-atom]
           (reset! @#'perf/rolling-dir-atom (.resolve dir "missing"))
           (#'perf/stop-recording!)
           (is (= {:state RecordingState/CLOSED, :left-running #{}, :recording nil, :dir nil}
                  {:state        (.getState recording)
                   :left-running (set/difference (running-recordings) before)
                   :recording    @@#'perf/recording-atom
                   :dir          @@#'perf/rolling-dir-atom}))))))))
