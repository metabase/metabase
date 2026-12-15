(ns metabase.logger.core-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   ;; exercises the raw tools.logging pipeline that metabase.logger.core plugs into
   ^{:clj-kondo/ignore [:discouraged-namespace]}
   [clojure.tools.logging :as log]
   [clojure.tools.logging.impl :as log.impl]
   [metabase.global-system.mutable-component :as mc]
   [metabase.logger.core :as logger]
   [metabase.test :as mt])
  (:import
   (org.apache.logging.log4j Level ThreadContext)
   (org.apache.logging.log4j.core Logger)
   (org.apache.logging.log4j.core.config LoggerConfig)))

(set! *warn-on-reflection* true)

(defn logger
  ^Logger [ns-symb]
  (log.impl/get-logger log/*logger-factory* ns-symb))

(deftest added-appender-tests
  (testing "appender is added to the root logger"
    (is (contains? (.getAppenders ^LoggerConfig (logger/effective-ns-logger "")) "metabase-appender")
        "Root logger does not contain `metabase-appender` logger"))
  (testing "logging adds to in-memory ringbuffer"
    (mt/with-log-level :debug
      (log/debug "testing in-memory logger")
      (is (some (fn [{message :msg, :as entry}]
                  (when (str/includes? (str message) "testing in-memory logger")
                    entry))
                (logger/messages))
          "In memory ring buffer did not receive log message")))
  (testing "set isAdditive = false if parent logger is root to prevent logging to console (#26468)"
    (testing "make sure it's true to starts with"
      (is (.isAdditive (logger 'metabase))))
    (testing "set to false if parent logger is root"
      (mt/with-log-level :warn
        (is (not (.isAdditive (logger 'metabase))))))
    (testing "still true if the parent logger is not root"
      (mt/with-log-level [metabase.logger.core :warn]
        (is (.isAdditive (logger 'metabase.logger.core)))))))

(deftest ^:parallel logger-test
  (testing "Using log4j2 logger"
    (is (= "org.apache.logging.log4j"
           (log.impl/name log/*logger-factory*))
        "Not using log4j2 logger factory. This could add two orders of magnitude of time to logging calls")))

(deftest logger-respect-configured-log-level-test
  (testing "The appender that we programmatically added should respect the log levels in the config file"
    ;; whether we're in the REPL or in test mode this should not show up
    (log/debug "THIS SHOULD NOT SHOW UP")
    (is (not (some (fn [{message :msg, :as entry}]
                     (when (str/includes? (str message) "THIS SHOULD NOT SHOW UP")
                       entry))
                   (logger/messages))))))

(deftest fork-logs-test
  (testing "logger/for-ns works properly"
    (mt/with-temp-file [filename]
      (let [f (io/file filename)]
        (with-open [_ (logger/for-ns f 'metabase.logger.core-test {:additive false})]
          (log/info "just a test"))
        (is (=? [#".*just a test.+"]
                (line-seq (io/reader f))))))))

(deftest fork-logs-test-2
  (testing "logger/for-ns works properly"
    (let [baos (java.io.ByteArrayOutputStream.)]
      (with-open [_ (logger/for-ns baos 'metabase.logger.core-test {:additive false})]
        (log/info "just a test"))
      (log/info "this line is not going into our stream")
      (testing "We catched the line we needed and did not catch the other one"
        (is (=? [#".*just a test.+"]
                (line-seq (io/reader (.toByteArray baos)))))))))

(deftest fork-logs-test-3
  (testing "We can capture few separate namespaces"
    (mt/with-temp-file [filename]
      (let [f (io/file filename)]
        (with-open [_ (logger/for-ns f ['metabase.logger.core-test
                                        'metabase.unknown]
                                     {:additive false})]
          (log/info "just a test")
          (log/log 'metabase.unknown :info nil "separate test")
          (testing "Check that `for-ns` will skip non-specified namespaces"
            (log/log 'metabase.unknown2 :info nil "this one going into standard log")))
        (is (=? [#".*just a test.+"
                 #".*separate test.+"]
                (line-seq (io/reader f))))))))

(deftest level-enabled?-test
  (are [set-level check-level expected-value] (= expected-value
                                                 (mt/with-log-level [metabase.logger.core-test set-level]
                                                   (logger/level-enabled? 'metabase.logger.core-test check-level)))
    :error Level/ERROR true
    :error Level/WARN  false
    :error Level/INFO  false
    :error Level/DEBUG false
    :error Level/TRACE false

    :warn Level/ERROR true
    :warn Level/WARN  true
    :warn Level/INFO  false
    :warn Level/DEBUG false
    :warn Level/TRACE false

    :info Level/ERROR true
    :info Level/WARN  true
    :info Level/INFO  true
    :info Level/DEBUG false
    :info Level/TRACE false

    :debug Level/ERROR true
    :debug Level/WARN  true
    :debug Level/INFO  true
    :debug Level/DEBUG true
    :debug Level/TRACE false

    :trace Level/ERROR true
    :trace Level/WARN  true
    :trace Level/INFO  true
    :trace Level/DEBUG true
    :trace Level/TRACE true))

(defn- deep-throw
  "Throws an exception with `message` and an optional `cause` from a stack that is `depth` calls deeper than the
  caller."
  [depth message & [cause]]
  (if (zero? depth)
    (throw (ex-info message {} cause))
    (deep-throw (dec depth) message cause)))

(defn- caught
  "The exception with `message` and an optional `cause` that [[deep-throw]] throws from a stack 40 calls deep."
  [message & [cause]]
  (try
    (deep-throw 40 message cause)
    (catch Exception e e)))

(defn- cause-chain
  "An exception with two causes. Each exception comes from a stack 40 calls deep. Each comes from its own line, so
  the printed trace does not cut the frames of a cause as frames in common with its exception."
  []
  (let [innermost (caught "innermost cause")
        middle    (caught "middle cause" innermost)]
    (caught "outer exception" middle)))

(deftest ^:parallel exception-lines-test
  (let [lines  (logger/exception-lines (cause-chain))
        index  (fn [re] (first (keep-indexed (fn [i line] (when (re-find re line) i)) lines)))
        middle (index #"^Caused by: .*middle cause")
        inner  (index #"^Caused by: .*innermost cause")]
    (testing "it keeps the line of each exception in the cause chain, also the innermost one"
      (is (re-find #"outer exception" (first lines)))
      (is (some? middle))
      (is (some? inner)))
    (testing "10 frames of the outer exception, 3 of each cause between, and 20 of the innermost cause"
      (is (= (+ 1 10 1) middle))
      (is (= (+ middle 1 3 1) inner))
      (is (= (+ inner 1 20 1) (count lines))))
    (testing "a last line of each block tells how many lines it cut"
      (is (re-find #"^\t\.\.\. \d+ more lines cut$" (nth lines (dec middle))))
      (is (re-find #"^\t\.\.\. \d+ more lines cut$" (last lines)))))
  (testing "the lines of a multi-line message do not count as frames"
    (let [lines (logger/exception-lines (caught "line 1\nline 2\nline 3\nline 4\nline 5"))]
      (is (= 5 (count (take-while #(not (str/starts-with? % "\t")) lines))))
      (is (= 20 (count (filter #(str/starts-with? % "\tat ") lines))))))
  (testing "it keeps at most 10 lines of the message of one exception"
    (let [lines (logger/exception-lines (caught (str/join "\n" (range 30))))]
      (is (= 10 (count (take-while #(not (str/starts-with? % "\t")) lines))))
      (is (= (+ 10 20 1) (count lines)))
      (is (re-find #"^\t\.\.\. \d+ more lines cut$" (last lines)))))
  (testing "a long cause chain keeps the outer exception, the innermost cause and the 8 causes nearest to it"
    (let [chain (reduce (fn [cause i] (ex-info (str "cause " i) {} cause))
                        (ex-info "cause 0" {})
                        (range 1 100))
          lines (logger/exception-lines chain)
          heads (filterv #(re-find #"ExceptionInfo: cause \d+" %) lines)]
      (is (= 10 (count heads)))
      (is (re-find #"cause 99" (first heads)))
      (is (some #(= "\t... 90 more causes cut" %) lines))
      (is (= (map #(str "cause " %) (range 8 -1 -1))
             (map #(re-find #"cause \d+" %) (rest heads))))))
  (testing "it keeps about 10000 characters of lines, and the first line of each exception that it keeps"
    (let [long-message (fn [i] (str/join "\n" (repeat 10 (str "cause " i " " (apply str (repeat 490 "x"))))))
          chain        (reduce (fn [cause i] (ex-info (long-message i) {} cause))
                               (ex-info (long-message 0) {})
                               (range 1 20))
          lines        (logger/exception-lines chain)]
      ;; the lines that tell about a cut do not count: one for each of the 10 exceptions, and one for the cut causes
      (is (<= (reduce + (map count lines)) (+ 10000 (* 11 30))))
      (is (= (map #(str "cause " %) (cons 19 (range 8 -1 -1)))
             (keep #(second (re-find #"ExceptionInfo: (cause \d+) " %)) lines)))
      (is (some #(= "\t... 10 more causes cut" %) lines))
      (testing "it cuts the other lines of the causes between"
        (is (= 1 (count (filter #(str/includes? % "cause 5 ") lines)))))))
  (testing "long messages of the outer exceptions do not remove a short cause near the innermost cause"
    (let [long-message (fn [text] (str/join "\n" (repeat 10 (str text " " (apply str (repeat 600 "x"))))))
          lines        (->> (caught "root error")
                            (caught "Error running query for card 42")
                            (caught (long-message "wrapper"))
                            (caught (long-message "outer exception"))
                            logger/exception-lines)]
      (is (= ["outer exception" "wrapper" "Error running query for card 42" "root error"]
             (keep #(second (re-find #"ExceptionInfo: (outer exception|wrapper|Error running query for card 42|root error)" %))
                   lines)))
      (is (= 20 (count (filter #(str/starts-with? % "\tat ")
                               (drop-while #(not (str/includes? % "root error")) lines)))))))
  (testing "a long innermost cause keeps its first line, which has its class and the start of its message"
    (let [message   (fn [first-line] (str/join "\n" (cons first-line (repeat 9 (apply str (repeat 490 "x"))))))
          innermost (caught (message "ERRCODE-42P01"))
          lines     (logger/exception-lines (caught (message "outer exception") innermost))]
      (is (= 1 (count (filter #(re-find #"^Caused by: .*ERRCODE-42P01" %) lines))))
      (is (= 20 (count (filter #(str/starts-with? % "\tat ")
                               (drop-while #(not (str/includes? % "ERRCODE-42P01")) lines)))))))
  (testing "an exception without causes keeps 20 frames"
    (let [lines (logger/exception-lines (caught "no cause"))]
      (is (= (+ 1 20 1) (count lines)))))
  (testing "a message line that starts with a tab is a message line, not a frame"
    (let [lines (logger/exception-lines (caught "line 1\n\tline 2\n\tline 3"))]
      (is (= ["\tline 2" "\tline 3 {}"] (subvec lines 1 3)))
      (is (= 20 (count (filter #(str/starts-with? % "\tat ") lines))))))
  (testing "a message line that starts with 'Caused by:' does not start a cause"
    (let [lines (logger/exception-lines (caught "outer exception\nCaused by: a quoted error" (caught "real cause")))]
      (is (= "Caused by: a quoted error {}" (second lines)))
      (is (= 10 (count (filter #(str/starts-with? % "\tat ") (take-while #(not (re-find #"real cause" %)) lines)))))
      (is (re-find #"^Caused by: .*real cause" (nth lines (+ 2 10 1))))))
  (testing "a cause chain with a cycle ends before the cycle, so its deepest cause is the innermost cause"
    (let [innermost (Exception. "innermost cause")
          middle    (caught "middle cause" innermost)
          _         (.initCause innermost middle)
          lines     (logger/exception-lines (caught "outer exception" middle))]
      (is (re-find #"^Caused by: .*innermost cause" (last (filter #(str/starts-with? % "Caused by:") lines))))
      (is (not-any? #(str/includes? % "CIRCULAR REFERENCE") lines))))
  (testing "it keeps the first line of each suppressed exception"
    (let [e (caught "outer exception")]
      (.addSuppressed ^Throwable e (caught "suppressed error\nsecond line"))
      (let [lines (logger/exception-lines e)]
        (is (= "\tSuppressed: clojure.lang.ExceptionInfo: suppressed error" (last lines)))
        (is (= 20 (count (filter #(str/starts-with? % "\tat ") lines))))))))

(deftest ^:parallel cut-to-max-chars-test
  ;; each line holds 1000 characters, so at most 10 lines stay; the exceptions have the names a, b, c and d
  (let [blocks (fn [line-counts]
                 (mapv (fn [block-name n] (mapv #(format "%-1000s" (str block-name %)) (range n)))
                       ["a" "b" "c" "d"]
                       line-counts))
        cut    (fn [line-counts]
                 (mapv str/trim (#'logger/cut-to-max-chars (blocks line-counts))))]
    (are [line-counts expected] (= expected (cut line-counts))
      ;; all the lines fit
      [4 6]     ["a0" "a1" "a2" "a3" "b0" "b1" "b2" "b3" "b4" "b5"]
      ;; the innermost cause uses all the characters that the first lines do not use
      [7 3 12]  ["a0" "... 6 more lines cut" "b0" "... 2 more lines cut"
                 "c0" "... 4 more lines cut" "c5" "c6" "c7" "c8" "c9" "c10" "c11"]
      ;; the outer exception comes after the innermost cause, and before the cause between
      [7 3 4]   ["a0" "a1" "a2" "a3" "a4" "... 2 more lines cut" "b0" "... 2 more lines cut" "c0" "c1" "c2" "c3"]
      ;; of the causes between, the one nearest to the innermost cause comes first
      [3 3 3 3] ["a0" "a1" "a2" "b0" "... 2 more lines cut" "c0" "c1" "c2" "d0" "d1" "d2"]
      ;; the innermost cause has no frames and a message of one line
      [12 1]    ["a0" "a1" "a2" "a3" "a4" "a5" "a6" "a7" "a8" "... 3 more lines cut" "b0"]
      ;; no causes
      [12]      ["a0" "... 2 more lines cut" "a3" "a4" "a5" "a6" "a7" "a8" "a9" "a10" "a11"])
    (testing "the result is not a part of a longer vector, which would keep the cut lines in memory"
      (is (instance? clojure.lang.PersistentVector
                     (#'logger/cut-to-max-chars (blocks [12 12])))))))

(deftest ^:parallel buffer-with-test
  (let [entry  (fn [n chars] {:msg (apply str n (repeat (dec chars) "x"))})
        add    (fn [buffer entries max-entries max-chars]
                 (reduce #(#'logger/buffer-with %1 %2 max-entries max-chars) buffer entries))
        ;; the first character of each message, oldest event first
        firsts (fn [entries] (map #(subs (:msg (val %)) 0 1) (sort-by key entries)))
        empty* @#'logger/empty-buffer]
    (testing "it keeps at most max-entries events, newest last"
      (let [{:keys [entries chars dropped]} (add empty* (map #(entry % 10) (range 5)) 3 1000)]
        (is (= ["2" "3" "4"] (firsts entries)))
        (is (= 30 chars))
        (is (= 2 dropped))))
    (testing "it keeps at most max-chars characters of messages and exception lines"
      (let [{:keys [entries chars dropped]} (add empty* (concat (map #(entry % 10) (range 3))
                                                                [(assoc (entry 3 10) :exception ["12345" "12345"])])
                                                 100 35)]
        (is (= ["2" "3"] (firsts entries)))
        (is (= 30 chars))
        (is (= 2 dropped))))
    (testing "it always keeps the newest event, also when it alone is over the budget"
      (let [{:keys [entries dropped]} (add empty* [(entry 0 10) (entry 1 50)] 100 20)]
        (is (= ["1"] (firsts entries)))
        (is (= 1 dropped))))))

(defmacro ^:private with-empty-buffer
  "Runs `body` with an empty log buffer of its own, so other threads do not add events to it."
  [& body]
  `(mc/with-bindings {@#'logger/buffer (atom @#'logger/empty-buffer)} ~@body))

(deftest memory-log-limits-characters-test
  (testing "The memory log buffer limits the characters of messages and their length"
    (with-empty-buffer
      ;; the level of this namespace itself: an exact logger that another test leaves wins over `metabase`
      (mt/with-log-level [metabase.logger.core-test :debug]
        (dotimes [_ 1500]
          (log/debug (apply str (repeat 5000 "a"))))
        (log/debug (ex-info (apply str (repeat 600 "b")) {}) "exception message")
        (log/debug (cause-chain) "exception message")
        (let [messages (logger/messages)]
          (is (< 0 (count messages) 1500))
          (is (<= (reduce + (map #'logger/entry-chars messages)) @#'logger/max-log-chars))
          (is (= 4000 (reduce max 0 (map #(count (:msg %)) messages))))
          (is (= 500 (reduce max 0 (map count (mapcat :exception messages)))))
          (testing "a logged exception keeps the line of its innermost cause"
            (is (some #(re-find #"^Caused by: .*innermost cause" %) (:exception (first messages))))))))))

(deftest buffer-keeps-2500-events-test
  (with-empty-buffer
    (dotimes [i 2600]
      (log/warn (str "event " i)))
    (let [{:keys [events dropped]} (logger/buffer-snapshot)]
      (is (= 2500 (count events)))
      (is (= 100 dropped))
      (is (= "event 100" (:msg (last events)))))))

(deftest buffer-keeps-each-event-once-test
  (let [marker   (str "buffer-keeps-each-event-once-test " (random-uuid))
        logged   (fn [] (filterv #(= marker (str (:msg %))) (logger/messages)))]
    (testing "an event of a namespace under the metabase logger"
      (with-empty-buffer
        (log/warn marker)
        (is (= 1 (count (logged))))))
    (testing "an event of a namespace with its own logger"
      (with-empty-buffer
        (mt/with-log-level [metabase.logger.core-test :debug]
          (log/debug marker)
          (log/warn marker))
        (is (= [Level/DEBUG Level/WARN] (map :level (reverse (logged)))))))
    (testing "an event of a logger that does not pass its events to its parent"
      (with-empty-buffer
        (mt/with-log-level :info
          (is (not (.isAdditive (logger 'metabase))))
          (log/info marker))
        (is (= 1 (count (logged))))))
    (testing "an event below the level of a logger that holds the buffer appender, from a child at a lower level"
      (with-empty-buffer
        (mt/with-log-level :info
          (mt/with-log-level [metabase.logger.core-test :debug]
            (log/debug marker)))
        (is (= 1 (count (logged))))))
    (testing "an event of a logger that `for-ns` makes"
      (doseq [additive [true false]]
        (with-empty-buffer
          (with-open [_ (logger/for-ns (java.io.ByteArrayOutputStream.) 'metabase.logger.core-test
                                       {:additive additive})]
            (log/info marker))
          (is (= 1 (count (logged))) (str "additive " additive)))))))

(deftest ^:parallel ns-under?-test
  (are [ns-name logger-name expected] (= expected (logger/ns-under? ns-name logger-name))
    "metabase.task" "metabase.task"                true
    "metabase.task" "metabase.task.sync-databases" true
    "metabase.task" "metabase.task-history"        false
    "metabase.task" "metabase"                     false
    'metabase.task  'metabase.task.sync            true))

(defn- with-thread-context-entries
  "Calls `thunk` with the `entries`, a map of strings, in the Log4j thread context."
  [entries thunk]
  (doseq [[k v] entries] (ThreadContext/put k v))
  (try
    (thunk)
    (finally
      (doseq [k (keys entries)] (ThreadContext/remove k)))))

(deftest buffer-keeps-log-context-test
  (let [marker (str "buffer-keeps-log-context-test " (random-uuid))
        logged (fn [] (first (filter #(= marker (str (:msg %))) (logger/messages))))]
    (testing "an event keeps the log context that Metabase set, without the mb- prefix"
      (with-empty-buffer
        (with-thread-context-entries {"mb-db-id" "1", "mb-db-name" "Toucans"} #(log/warn marker))
        (is (= {"db-id" "1", "db-name" "Toucans"} (select-keys (:context (logged)) ["db-id" "db-name"])))))
    (testing "an event keeps no log context that other code set"
      (with-empty-buffer
        (with-thread-context-entries {"not-metabase" "value of other code"} #(log/warn marker))
        (is (some? (logged)))
        (is (not-any? #{"value of other code"} (vals (:context (logged)))))))
    (testing "the buffer cuts a long value, and counts the characters of the log context"
      (with-empty-buffer
        (with-thread-context-entries {"mb-db-name" (apply str (repeat 1000 "x"))} #(log/warn marker))
        (let [entry (logged)]
          (is (= 200 (count (get-in entry [:context "db-name"]))))
          (is (<= (+ (count marker) (count "db-name") 200) (#'logger/entry-chars entry))))))))
