(ns mage.dev-instance.containment-test
  "Runs the same tests against both containment implementations, with real (small) processes."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [mage.dev-instance.containment :as containment]))

(set! *warn-on-reflection* true)

(def ^:private wait-timeout-ms (* 10 1000))

(def ^:private poll-interval-ms 50)

(defn- wait-for
  "Calls `f` until it returns a truthy value or [[wait-timeout-ms]] passes. Returns the last value."
  [f]
  (let [deadline (+ (System/currentTimeMillis) wait-timeout-ms)]
    (loop []
      (let [result (f)]
        (if (or result (> (System/currentTimeMillis) deadline))
          result
          (do (Thread/sleep (long poll-interval-ms)) (recur)))))))

(defn- running?
  "Returns true if `pid` is a process that has not exited. A zombie has exited."
  [pid]
  (let [state (str/trim (:out (p/sh "ps" "-o" "stat=" "-p" (str pid))))]
    (not (or (str/blank? state) (str/starts-with? state "Z")))))

(defn- new-identity []
  (str "mage-test-" (random-uuid)))

(defn- sleepers
  "Returns the members of `identity` that are `sleep` processes."
  [identity opts]
  (filter #(str/starts-with? (:command %) "sleep ") (containment/members identity opts)))

;; A shell that starts one sleep in a new session, and then becomes a second sleep.
(def ^:private escaping-argv
  ["sh" "-c" "perl -MPOSIX -e 'setsid(); exec \"sleep\", \"300\"' & exec sleep 300"])

(defn- do-with-each-implementation
  "Calls `(f opts)` once for each implementation, where `opts` forces that implementation.
  Prints a line and does not call `f` for the systemd implementation where it cannot run."
  [f]
  (doseq [implementation [:process-group :systemd]]
    (if (and (= implementation :systemd) (not (containment/systemd-available?)))
      (println "SKIPPED: no systemd user session here, so the systemd containment was not tested in"
               (str (ns-name *ns*)))
      (testing (str "implementation " implementation)
        (f {:implementation implementation})))))

(deftest stop-kills-a-member-that-started-its-own-session-test
  (do-with-each-implementation
   (fn [opts]
     (fs/with-temp-dir [dir {}]
       (let [identity (new-identity)
             outside  (p/process {:dir (str dir) :out :discard :err :discard} "sleep" "300")
             outside-pid (.pid ^Process (:proc outside))]
         (try
           (containment/start! identity (assoc opts
                                               :argv     escaping-argv
                                               :dir      (str dir)
                                               :log-file (str (fs/path dir "out.log"))))
           (let [members (wait-for #(let [found (sleepers identity opts)]
                                      (when (= 2 (count found)) found)))]
             (is (= 2 (count members))
                 "both sleeps are members, including the one that started its own session")
             (is (not (contains? (set (map :pid (containment/members identity opts))) outside-pid))
                 "a process started outside the containment in the same directory is not a member")
             (containment/stop! identity opts)
             (is (empty? (containment/members identity opts)))
             (doseq [{:keys [pid]} members]
               (is (not (running? pid)) (str "member " pid " did not survive the stop")))
             (is (running? outside-pid) "the outside process was not killed"))
           (finally
             (containment/stop! identity opts)
             (p/destroy-tree outside))))))))

(deftest output-goes-to-the-log-file-test
  (do-with-each-implementation
   (fn [opts]
     (fs/with-temp-dir [dir {}]
       (let [identity (new-identity)
             log-file (fs/path dir "logs" "out.log")]
         (try
           (containment/start! identity (assoc opts
                                               :argv     ["sh" "-c" "echo to-stdout $GREETING; echo to-stderr >&2"]
                                               :dir      (str dir)
                                               :env      {"GREETING" "hello"}
                                               :log-file (str log-file)))
           (is (= ["to-stdout hello" "to-stderr"]
                  (wait-for #(when (fs/exists? log-file)
                               (let [lines (fs/read-all-lines log-file)]
                                 (when (= 2 (count lines)) lines))))))
           (finally
             (containment/stop! identity opts))))))))

(deftest groups-test
  (do-with-each-implementation
   (fn [opts]
     (fs/with-temp-dir [dir {}]
       (let [identity (new-identity)
             start!   (fn [group seconds]
                        (containment/start! identity (assoc opts
                                                            :group    group
                                                            :argv     ["sleep" seconds]
                                                            :dir      (str dir)
                                                            :log-file (str (fs/path dir "out.log")))))
             commands (fn [opts] (set (map :command (containment/members identity opts))))]
         (try
           (start! "backend" "301")
           (start! "front-end" "302")
           (start! nil "303")
           (wait-for #(= 3 (count (sleepers identity opts))))
           (testing "the members of a group are the processes started in it"
             (is (= #{"sleep 301"} (commands (assoc opts :group "backend"))))
             (is (= #{"sleep 302"} (commands (assoc opts :group "front-end")))))
           (testing "the members of the containment include the members of its groups"
             (is (= #{"sleep 301" "sleep 302" "sleep 303"} (commands opts))))
           (testing "stopping a group kills that group only"
             (containment/stop! identity (assoc opts :group "backend"))
             (is (= #{"sleep 302" "sleep 303"} (commands opts))))
           (testing "stopping the containment kills its groups too"
             (containment/stop! identity opts)
             (is (= #{} (commands opts))))
           (finally
             (containment/stop! identity opts))))))))

(deftest unset-env-test
  (do-with-each-implementation
   (fn [opts]
     (fs/with-temp-dir [dir {}]
       (let [identity (new-identity)
             log-file (fs/path dir "out.log")]
         (try
           (testing "the calling process has the variables that the command must not inherit"
             (is (some? (System/getenv "HOME")))
             (is (not= "/usr/bin:/bin" (System/getenv "PATH"))))
           (containment/start! identity (assoc opts
                                               :argv      ["sh" "-c" "echo \"home=[$HOME] path=[$PATH]\""]
                                               :dir       (str dir)
                                               :unset-env ["HOME" "PATH"]
                                               :env       {"PATH" "/usr/bin:/bin"}
                                               :log-file  (str log-file)))
           (is (= ["home=[] path=[/usr/bin:/bin]"]
                  (wait-for #(when (fs/exists? log-file)
                               (seq (fs/read-all-lines log-file)))))
               "an unset variable is not inherited, and one that :env also names has the value from :env")
           (finally
             (containment/stop! identity opts))))))))

(deftest arguments-reach-the-command-unchanged-test
  (do-with-each-implementation
   (fn [opts]
     (fs/with-temp-dir [dir {}]
       (let [id       (new-identity)
             log-file (fs/path dir "out.log")]
         (try
           (containment/start! id (assoc opts
                                         :argv     ["printf" "[%s]\\n" "$HOME" "${HOME}" "a$HOME" "$$" "%h" "a b"]
                                         :dir      (str dir)
                                         :log-file (str log-file)))
           (is (= ["[$HOME]" "[${HOME}]" "[a$HOME]" "[$$]" "[%h]" "[a b]"]
                  (wait-for #(when (fs/exists? log-file)
                               (let [lines (fs/read-all-lines log-file)]
                                 (when (= 6 (count lines)) lines))))))
           (finally
             (containment/stop! id opts))))))))

(defn- slices
  "The systemd slices of the user session whose names hold `id`."
  [id]
  (->> (p/sh "systemctl" "--user" "list-units" "--all" "--plain" "--no-legend" "--type=slice")
       :out
       str/split-lines
       (filter #(str/includes? % id))))

(deftest stop-leaves-no-slice-test
  (if-not (containment/systemd-available?)
    (println "SKIPPED: no systemd user session here, so the removal of slices was not tested in"
             (str (ns-name *ns*)))
    (fs/with-temp-dir [dir {}]
      (let [id     (str "magetest" (rand-int Integer/MAX_VALUE))
            opts   {:implementation :systemd}
            start! (fn [group argv]
                     (containment/start! id (assoc opts
                                                   :group    group
                                                   :argv     argv
                                                   :dir      (str dir)
                                                   :log-file (str (fs/path dir "out.log")))))]
        (try
          (testing "a stop removes the slices of the containment and of its groups"
            (start! "backend" ["sleep" "300"])
            (start! nil ["sleep" "300"])
            (wait-for #(= 2 (count (sleepers id opts))))
            (is (= 2 (count (slices id))))
            (containment/stop! id opts)
            (is (= [] (slices id))))
          (testing "also when the members had exited before the stop, and when the containment had a memory limit"
            (start! "backend" ["true"])
            (containment/limit-memory! id "1G" opts)
            (wait-for #(empty? (containment/members id opts)))
            (is (= 2 (count (slices id))))
            (containment/stop! id opts)
            (containment/limit-memory! id nil opts)
            (is (= [] (slices id))))
          (testing "stopping a group whose members had exited removes the slice of the group"
            (start! "backend" ["true"])
            (start! nil ["sleep" "300"])
            (wait-for #(= 1 (count (containment/members id opts))))
            (containment/stop! id (assoc opts :group "backend"))
            (is (= 1 (count (slices id)))))
          (finally
            (containment/limit-memory! id nil opts)
            (containment/stop! id opts)
            (is (= [] (slices id)))))))))

(deftest an-identity-with-no-processes-test
  (do-with-each-implementation
   (fn [opts]
     (let [identity (new-identity)]
       (is (empty? (containment/members identity opts)))
       (is (nil? (containment/stop! identity opts)))))))

(deftest implementation-test
  (testing "the implementation is chosen from what the machine has"
    (is (= (if (containment/systemd-available?) :systemd :process-group)
           (containment/implementation))))
  (testing "a caller can force either implementation"
    (is (= :process-group (containment/implementation {:implementation :process-group})))
    (is (= :systemd (containment/implementation {:implementation :systemd})))))

(deftest systemd-version-test
  (testing "the version is the number on the first line of `systemd-run --version`"
    (is (= 259 (#'containment/parse-systemd-version "systemd 259 (259.9-0ubuntu0.1)\n+PAM +AUDIT +SELINUX\n")))
    (is (= 253 (#'containment/parse-systemd-version "systemd 253\n")))
    (is (= 254 (#'containment/parse-systemd-version "systemd 254 (254.5-1.fc39)"))))
  (testing "an answer that is not a version has no version"
    (doseq [output ["garbage" "" "systemd abc (259)" "\nsystemd 259" nil]]
      (is (nil? (#'containment/parse-systemd-version output)) (pr-str output)))))

(deftest implementation-needs-systemd-254-test
  (let [here? (containment/systemd-available?)]
    (doseq [[version expected] [[253 :process-group]
                                [nil :process-group]
                                [254 :systemd]
                                [259 :systemd]]]
      (testing (str "with systemd version " (pr-str version))
        (if (and (= expected :systemd) (not here?))
          (println "SKIPPED: no systemd user session here, so the choice of the systemd containment was not"
                   "tested in mage.dev-instance.containment-test/implementation-needs-systemd-254-test")
          (with-redefs [containment/systemd-version (constantly version)]
            (is (= (= expected :systemd) (containment/systemd-available?)))
            (is (= expected (containment/implementation)))))))))

(deftest process-group-members-are-found-without-proc-test
  (testing "where /proc cannot be read, as on macOS, the members are found through ps"
    (with-redefs [containment/proc-environ-readable? (constantly false)]
      (fs/with-temp-dir [dir {}]
        (let [identity (new-identity)
              opts     {:implementation :process-group}]
          (try
            (containment/start! identity (assoc opts
                                                :argv     escaping-argv
                                                :dir      (str dir)
                                                :log-file (str (fs/path dir "out.log"))))
            (let [members (wait-for #(let [found (sleepers identity opts)]
                                       (when (= 2 (count found)) found)))]
              (is (= 2 (count members)))
              (containment/stop! identity opts)
              (doseq [{:keys [pid]} members]
                (is (not (running? pid)))))
            (finally
              (containment/stop! identity opts))))))))

;; Allocates 200 MB, writes to all of it, and then says so.
(def ^:private allocating-argv
  ["perl" "-e" "my $block = \"a\" x (200 * 1024 * 1024); print \"allocated\\n\""])

(defn- allocate!
  "Runs [[allocating-argv]] in the containment of `identity`, waits for it to end, and returns whether it got
  its memory."
  [identity opts dir]
  (let [log-file (fs/path dir (str (random-uuid) ".log"))
        opts     (assoc opts :group "hog")]
    (containment/start! identity (assoc opts :argv allocating-argv :dir (str dir) :log-file (str log-file)))
    (is (wait-for #(empty? (containment/members identity opts))) "the command ended")
    (= ["allocated"] (fs/read-all-lines log-file))))

(deftest a-member-that-exceeds-the-memory-limit-is-killed-test
  (if-not (containment/systemd-available?)
    (println "SKIPPED: no systemd user session here, so the memory limit of the systemd containment was not"
             "tested in" (str (ns-name *ns*)))
    (fs/with-temp-dir [dir {}]
      (let [identity (new-identity)
            opts     {:implementation :systemd}]
        (try
          (testing "with no limit, the command gets its memory"
            (is (true? (allocate! identity opts dir))))
          (testing "under a limit smaller than what it allocates, the command is killed, swap space or not"
            (is (true? (containment/limit-memory! identity "50M" opts)))
            (is (false? (allocate! identity opts dir))))
          (testing "the limit is still there after the containment was stopped"
            (containment/stop! identity opts)
            (is (false? (allocate! identity opts dir))))
          (testing "with the limit removed, the command gets its memory again"
            (is (true? (containment/limit-memory! identity nil opts)))
            (is (true? (allocate! identity opts dir))))
          (finally
            (containment/limit-memory! identity nil opts)
            (containment/stop! identity opts)))))))

(deftest the-process-group-containment-does-not-limit-memory-test
  (fs/with-temp-dir [dir {}]
    (let [identity (new-identity)
          opts     {:implementation :process-group}]
      (try
        (is (false? (containment/limit-memory! identity "50M" opts)))
        (is (true? (allocate! identity opts dir)))
        (finally
          (containment/stop! identity opts))))))

(deftest members-and-stop-find-what-the-other-implementation-started-test
  (if-not (containment/systemd-available?)
    (println "SKIPPED: no systemd user session here, so stopping across implementations was not tested in"
             (str (ns-name *ns*)))
    (doseq [[started-under stop-opts reachable?] [[:systemd {} false]
                                                  [:systemd {:implementation :process-group} false]
                                                  [:process-group {} true]
                                                  [:process-group {:implementation :systemd} true]]]
      (testing (str "started under " started-under ", then listed and stopped with " (pr-str stop-opts)
                    " while the systemd user session is " (if reachable? "reachable" "unreachable"))
        (fs/with-temp-dir [dir {}]
          (let [id     (new-identity)
                start! (fn [group]
                         (containment/start! id {:implementation started-under
                                                 :group          group
                                                 :argv           escaping-argv
                                                 :dir            (str dir)
                                                 :log-file       (str (fs/path dir "out.log"))}))]
            (try
              (start! "backend")
              (start! nil)
              (wait-for #(= 4 (count (sleepers id {:implementation started-under}))))
              (with-redefs [containment/systemd-available? (constantly reachable?)]
                (let [members (sleepers id stop-opts)]
                  (is (= 4 (count members)))
                  (is (= 2 (count (sleepers id (assoc stop-opts :group "backend")))))
                  (containment/stop! id stop-opts)
                  (is (empty? (containment/members id stop-opts)))
                  (doseq [{:keys [pid]} members]
                    (is (not (running? pid)) (str "member " pid " survived the stop")))))
              (finally
                (containment/stop! id {:implementation started-under})))))))))
