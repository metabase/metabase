(ns mage.dev-instance.memory-limit-test
  "Drives the `dev-instance` command with a memory limit. The backend component runs a stand-in for the
  `clojure` command, which prints its arguments, and a second component runs a small command that allocates
  memory. Both run in the real containment."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [mage.dev-instance.backend :as backend]
   [mage.dev-instance.containment :as containment]
   [mage.dev-instance.core :as dev-instance]
   [mage.dev-instance.ports :as ports]
   [mage.dev-instance.process :as process]))

(set! *warn-on-reflection* true)

(defn- mage!
  "Runs the command with `args`. Returns what it printed."
  [root components & args]
  (with-out-str
    (dev-instance/dev-instance! {:args (vec args) :root (str root) :components components :poll-ms 50})))

(defn- free-slot
  "A slot in which the backend's ports are free on this machine."
  []
  (or (first (filter (fn [slot]
                       (every? #(ports/free? (ports/port {:options {:slot slot}} %)) [:jetty :nrepl]))
                     (shuffle (range ports/slot-count))))
      (throw (ex-info "No slot has free backend ports." {}))))

(defn- settings-component
  "A component that starts nothing, and whose configure step is `configure`."
  [component-name configure]
  {:name      component-name
   :configure configure
   :start     (constantly nil)
   :stop      (constantly nil)
   :status    (constantly {:state :stopped})})

(defn- fake-clojure
  "A component that puts a `clojure` command first on the instance's PATH. The command prints its arguments
  and then stays alive."
  [bin-dir]
  (settings-component
   "fake-clojure"
   (fn [settings]
     (let [script (fs/path bin-dir "clojure")]
       (spit (str script) "#!/bin/sh\necho \"clojure $*\"\nexec sleep 300\n")
       (fs/set-posix-file-permissions script "rwx------")
       (assoc-in settings [:env "PATH"] (str bin-dir ":" (System/getenv "PATH")))))))

(defn- with-implementation
  "A component that makes the instance use the containment `implementation`."
  [implementation]
  (settings-component "implementation" #(assoc-in % [:containment :implementation] implementation)))

;; Allocates 200 MB, writes to all of it, says so, and then stays alive.
(def ^:private hog
  (process/component
   {:name "hog"
    :argv (constantly ["perl" "-e" "my $block = \"a\" x (200 * 1024 * 1024); $| = 1; print \"allocated\\n\"; sleep 300"])}))

(defn- wait-for
  "Calls `f` until it returns a truthy value or 10 seconds pass. Returns the last value."
  [f]
  (let [deadline (+ (System/currentTimeMillis) 10000)]
    (loop []
      (let [result (f)]
        (if (or result (> (System/currentTimeMillis) deadline))
          result
          (do (Thread/sleep 50) (recur)))))))

(defn- log [root component-name]
  (let [file (fs/path root "local" "dev-instance" (str component-name ".log"))]
    (if (fs/exists? file) (slurp (str file)) "")))

(defn- clojure-arguments
  "The arguments that the backend component gave to the `clojure` command, as one line."
  [root]
  (wait-for #(first (filter (fn [line] (str/starts-with? line "clojure ")) (str/split-lines (log root "backend"))))))

(defn- do-with-instance!
  "Calls `(f root components)` with a new worktree root and the backend component on a stand-in `clojure`, plus
  `extra-components`. Takes the instance down afterwards."
  [extra-components f]
  (fs/with-temp-dir [root {}]
    (fs/with-temp-dir [bin-dir {}]
      (let [components (into [(fake-clojure bin-dir) (backend/component {:after ["fake-clojure"]})]
                             extra-components)]
        (try
          (f root components)
          (finally
            (mage! root components "down")))))))

(deftest no-memory-limit-by-default-test
  (doseq [implementation (cond-> [:process-group] (containment/systemd-available?) (conj :systemd))]
    (testing (str "implementation " implementation)
      (do-with-instance!
       [(with-implementation implementation) hog]
       (fn [root components]
         (let [output (mage! root components "up" "--slot" (str (free-slot)))]
           (is (not (str/includes? output "memory limit")))
           (is (not (str/includes? (clojure-arguments root) "-Xmx")))
           (is (wait-for #(= "allocated\n" (log root "hog"))))))))))

(deftest the-fallback-containment-limits-only-the-jvm-heap-and-says-so-test
  (do-with-instance!
   [(with-implementation :process-group) hog]
   (fn [root components]
     (let [slot   (str (free-slot))
           output (mage! root components "up" "--slot" slot "--memory-limit" "50m")]
       (testing "up says what the limit covers"
         (is (str/includes? output "The memory limit of 50M applies only to the heap of the backend's JVM")))
       (testing "the JVM gets the limit as its greatest heap size"
         (is (str/starts-with? (clojure-arguments root) "clojure -J-Xmx50M -M:")))
       (testing "a process that is not the JVM is not limited"
         (is (wait-for #(= "allocated\n" (log root "hog")))))
       (testing "a rerun uses the saved limit, says so again, and restarts nothing"
         (let [output (mage! root components "up")]
           (is (str/includes? output "--memory-limit 50M"))
           (is (str/includes? output "applies only to the heap"))
           (is (str/includes? output "backend: unchanged"))))
       (testing "--memory-limit none removes the saved limit, and the backend restarts without it"
         (let [output (mage! root components "up" "--memory-limit" "none")]
           (is (not (str/includes? output "applies only to the heap")))
           (is (str/includes? output "backend: restarted"))
           (is (not (str/includes? (clojure-arguments root) "-Xmx")))))))))

(deftest a-configure-step-can-set-the-memory-limit-test
  (do-with-instance!
   [(with-implementation :process-group)
    (settings-component "limit" #(assoc-in % [:containment :memory-limit] "3G"))]
   (fn [root components]
     (let [output (mage! root components "up" "--slot" (str (free-slot)))]
       (is (str/includes? output "The memory limit of 3G applies only to the heap"))
       (is (str/includes? (clojure-arguments root) " -J-Xmx3G "))))))

(deftest systemd-limits-the-whole-instance-test
  (if-not (containment/systemd-available?)
    (println "SKIPPED: no systemd user session here, so the memory limit of a whole instance was not tested in"
             (str (ns-name *ns*)))
    (do-with-instance!
     [(with-implementation :systemd) hog]
     (fn [root components]
       (let [slot   (str (free-slot))
             output (mage! root components "up" "--slot" slot "--memory-limit" "50M")
             hog-running? #(boolean (re-find #"hog\s+running" (mage! root components "status")))]
         (testing "the limit covers the instance, so up has no warning and the JVM gets no heap option"
           (is (not (str/includes? output "memory limit")))
           (is (not (str/includes? (clojure-arguments root) "-Xmx"))))
         (testing "a process of the instance that takes it over the limit is killed"
           (is (wait-for #(not (hog-running?))))
           (is (= "" (log root "hog"))))
         (testing "a rerun without the limit removes it: the same process now gets its memory"
           (mage! root components "up" "--memory-limit" "none")
           (is (wait-for #(= "allocated\n" (log root "hog"))))
           (is (hog-running?)))
         (testing "down removes the limit: a new instance of the same worktree has none"
           (mage! root components "down")
           (mage! root components "up" "--slot" slot)
           (is (wait-for #(= "allocated\n" (log root "hog"))))))))))

(deftest memory-limit-must-be-a-size-test
  (fs/with-temp-dir [root {}]
    (doseq [value ["lots" "0" "6GB" "1.5G"]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"memory-limit.*must be a number of bytes"
                            (mage! root [] "up" "--memory-limit" value))
          value))))
