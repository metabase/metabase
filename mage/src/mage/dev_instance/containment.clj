(ns mage.dev-instance.containment
  "Runs the processes of a dev instance so that all of them can be found and killed later from the
  instance identity alone.

  A containment holds every process started in it with [[start!]] and every descendant of those processes.
  It has two implementations, and [[implementation]] says which one is in use:

  - `:systemd`, on Linux with a systemd user session. Each command runs in a scope inside a slice named
    from the identity. The kernel tracks membership, so no descendant can leave the containment.
  - `:process-group`, everywhere else. Each command starts in its own session and process group, with an
    environment variable that names the identity. A member is a process that has that variable in its
    environment. A descendant that replaces its environment and leaves its process group is no longer a
    member, so this implementation is best effort.

  Every function that takes `opts` accepts `:implementation` there, to force one implementation. Use the
  same implementation to start, list and stop a containment."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]))

(set! *warn-on-reflection* true)

;; A stopped member gets this long to exit after SIGTERM, and is then sent SIGKILL.
(def ^:private stop-grace-period-ms (* 10 1000))

(def ^:private poll-interval-ms 100)

;; After SIGKILL, [[stop!]] looks this many times for members that were forked while it was killing.
(def ^:private kill-rounds 20)

;; The environment variable that marks a member of a `:process-group` containment.
(def ^:private tag-variable "MB_DEV_INSTANCE_CONTAINMENT")

(defn- linux? []
  (str/starts-with? (str/lower-case (System/getProperty "os.name")) "linux"))

(defn- mac? []
  (str/starts-with? (str/lower-case (System/getProperty "os.name")) "mac"))

(defn- check-identity!
  "Throws unless `identity` is safe to use in a unit name and as one word of `ps` output."
  [identity]
  (when-not (and (string? identity) (re-matches #"[A-Za-z0-9._-]+" identity))
    (throw (ex-info (str "A containment identity may hold only letters, digits, '.', '_' and '-': "
                         (pr-str identity))
                    {:identity identity}))))

(defn systemd-available?
  "Returns true if this machine is Linux and this process can reach a systemd user session, which is what
  the `:systemd` implementation needs."
  []
  (boolean
   (and (linux?)
        (fs/which "systemd-run")
        (fs/which "systemctl")
        (let [{:keys [exit out]} (p/sh "systemctl" "--user" "show" "--property=Version" "--value")]
          (and (zero? exit) (not (str/blank? out)))))))

(defn implementation
  "Returns the implementation that the other functions use when given the same `opts`: `:systemd` or
  `:process-group`. It is `(:implementation opts)` when that is set. Otherwise it is `:systemd` where
  [[systemd-available?]] is true, and `:process-group` elsewhere."
  ([] (implementation nil))
  ([opts]
   (let [forced (:implementation opts)]
     (when-not (contains? #{nil :systemd :process-group} forced)
       (throw (ex-info (str "Unknown containment implementation: " (pr-str forced)) {:implementation forced})))
     (or forced (if (systemd-available?) :systemd :process-group)))))

;;; Launching

(def ^:private detach-script
  ;; The fork makes sure that the process that calls setsid is not a process group leader, which setsid
  ;; refuses. It also means that the command is not a child of the mage process.
  (str "my $pid = fork; die \"fork: $!\" unless defined $pid; exit 0 if $pid; "
       "setsid() != -1 or die \"setsid: $!\"; "
       "exec { $ARGV[0] } @ARGV or die \"exec $ARGV[0]: $!\";"))

(defn- detach-argv
  "Returns the start of an argv that runs the rest of the argv in a new session and returns at once."
  []
  (cond
    (fs/which "perl")   ["perl" "-MPOSIX" "-e" detach-script "--"]
    (fs/which "setsid") ["setsid" "--fork"]
    :else               (throw (ex-info "Starting a contained process needs perl or setsid on the PATH." {}))))

(defn- slice-name
  "Returns the name of the systemd slice for `identity`. A '-' in a slice name separates a parent slice
  from its child, so each '-' of the identity is encoded."
  [identity]
  (str "mbdevinstance-" (-> identity (str/replace "_" "_5f") (str/replace "-" "_2d")) ".slice"))

(defn- systemd-run-argv
  "Returns the start of an argv that runs the rest of the argv in a new scope of the slice of `identity`."
  [identity memory-limit]
  (concat ["systemd-run" "--user" "--scope" "--quiet" "--collect"
           (str "--slice=" (slice-name identity))
           "-p" (str "TimeoutStopSec=" (quot stop-grace-period-ms 1000))]
          (when memory-limit
            ["-p" (str "MemoryMax=" memory-limit)])
          ["--"]))

(defn start!
  "Starts a command as a member of the containment of `identity`, and returns nil without waiting for the
  command. The command runs in a new session, so it outlives the calling process and its terminal.

  `identity` is a string of letters, digits, '.', '_' and '-'. `opts` has these keys:

  - `:argv` (required): the command and its arguments, a sequence of strings.
  - `:dir` (required): the working directory of the command.
  - `:log-file` (required): the file that receives the standard output and standard error of the command
    and of its descendants. Output is appended. Missing parent directories are created.
  - `:env`: a map of environment variable name to value, both strings, added to the environment of the
    calling process.
  - `:memory-limit`: the most memory that the command and its descendants may use together, as a number
    of bytes or a string such as \"6G\". If they use more, the kernel kills one of them. Only the
    `:systemd` implementation applies it; the `:process-group` implementation ignores it.
  - `:implementation`: see [[implementation]].

  Throws if the containment could not be set up. Does not throw if the command itself cannot be run or
  fails: the reason is then in the log file."
  [identity {:keys [argv dir env log-file memory-limit] :as opts}]
  (check-identity! identity)
  (let [systemd? (= :systemd (implementation opts))
        command  (concat (when systemd? (systemd-run-argv identity memory-limit))
                         (detach-argv)
                         (map str argv))]
    (when-let [parent (fs/parent log-file)]
      (fs/create-dirs parent))
    (let [process (p/process {:cmd       command
                              :dir       (str dir)
                              :extra-env (cond-> (into {} env)
                                           (not systemd?) (assoc tag-variable identity))
                              :out       :append
                              :out-file  (fs/file log-file)
                              :err       :out})]
      ;; The command must not wait for input from the mage process.
      (.close ^java.io.OutputStream (:in process))
      (when-not (zero? (:exit @process))
        (throw (ex-info (str "Could not start a process in the containment of " identity
                             ". The reason is at the end of " log-file)
                        {:identity identity, :argv argv, :log-file (str log-file)})))
      nil)))

;;; Finding members

(defn- parse-pid-lines
  "Parses lines of the form `<pid> <text>` into a sequence of `[pid text]`."
  [output]
  (keep (fn [line]
          (when-let [[_ pid text] (re-matches #"\s*(\d+)\s+(.*)" line)]
            [(parse-long pid) text]))
        (str/split-lines output)))

(defn- commands-by-pid
  "Returns a map of pid to command line for every process on the machine."
  []
  (into {} (parse-pid-lines (:out (p/sh "ps" "-A" "-ww" "-o" "pid=" "-o" "command=")))))

(defn- systemd-pids [identity]
  (let [cgroup (str/trim (:out (p/sh "systemctl" "--user" "show" (slice-name identity)
                                     "--property=ControlGroup" "--value")))]
    (when-not (str/blank? cgroup)
      (for [^java.io.File file (file-seq (fs/file (str "/sys/fs/cgroup" cgroup)))
            :when (= "cgroup.procs" (.getName file))
            ;; A scope can go away between the directory listing and the read.
            line  (try (str/split-lines (slurp file)) (catch java.io.IOException _ nil))
            :when (not (str/blank? line))]
        (parse-long (str/trim line))))))

(defn- proc-environ-readable? []
  (fs/readable? "/proc/self/environ"))

(defn- tagged-pids-from-proc
  "Returns the pids whose environment, as /proc reports it, holds `tag`."
  [tag]
  (for [^java.io.File dir (.listFiles (fs/file "/proc"))
        :when (re-matches #"\d+" (.getName dir))
        ;; Another user's process cannot be read, and any process can exit before the read.
        :when (try (some #{tag} (str/split (slurp (fs/file dir "environ") :encoding "ISO-8859-1") #"\u0000"))
                   (catch java.io.IOException _ false))]
    (parse-long (.getName dir))))

(defn- tagged-pids-from-ps
  "Returns the pids for which `ps` prints `tag` as one word after the command line. `ps` prints the
  environment there only for processes that the calling user may inspect."
  [tag]
  (let [argv    (if (mac?)
                  ["ps" "-A" "-E" "-ww" "-o" "pid=" "-o" "command="]
                  ["ps" "-A" "e" "-ww" "-o" "pid=" "-o" "command="])
        tagged? (fn [text] (some #{tag} (str/split text #"\s+")))]
    (for [[pid text] (parse-pid-lines (:out (apply p/sh argv)))
          :when (tagged? text)]
      pid)))

(defn- tagged-pids [identity]
  (let [tag (str tag-variable "=" identity)]
    (if (proc-environ-readable?)
      (tagged-pids-from-proc tag)
      (tagged-pids-from-ps tag))))

(defn members
  "Returns the processes that are in the containment of `identity` now, as a sequence of maps with `:pid`
  (a number) and `:command` (the command line, a string), ordered by pid. Returns an empty sequence if
  nothing was ever started under `identity`.

  Finds the processes from `identity` alone: no pid or file from [[start!]] is needed.
  `opts` may hold `:implementation`: see [[implementation]]."
  ([identity] (members identity nil))
  ([identity opts]
   (check-identity! identity)
   (let [pids     (case (implementation opts)
                    :systemd       (systemd-pids identity)
                    :process-group (tagged-pids identity))
         commands (when (seq pids) (commands-by-pid))]
     ;; A pid with no command exited between the two readings.
     (for [pid   (sort (distinct pids))
           :let  [command (get commands pid)]
           :when command]
       {:pid pid, :command command}))))

;;; Stopping

(defn- signal!
  "Sends `signal` to each of `pids`, and to the process group that each of them leads."
  [signal pids]
  (when (seq pids)
    ;; The exit status is ignored: a pid that has exited, or that leads no group, is not an error.
    (p/sh "sh" "-c" (str "kill -s " signal " -- " (str/join " " (mapcat (fn [pid] [(str "-" pid) pid]) pids))))))

(defn- stop-process-group! [identity]
  (signal! "TERM" (tagged-pids identity))
  (let [deadline (+ (System/nanoTime) (* stop-grace-period-ms 1000000))]
    (while (and (seq (tagged-pids identity)) (< (System/nanoTime) deadline))
      (Thread/sleep (long poll-interval-ms))))
  (loop [rounds kill-rounds]
    (when-let [pids (and (pos? rounds) (seq (tagged-pids identity)))]
      (signal! "KILL" pids)
      (Thread/sleep (long poll-interval-ms))
      (recur (dec rounds)))))

(defn stop!
  "Kills every process in the containment of `identity`, and returns nil once they have exited. Each
  process is sent SIGTERM first, and SIGKILL if it has not exited 10 seconds later. Does nothing if the
  containment has no members.

  Finds the processes from `identity` alone: no pid or file from [[start!]] is needed.
  `opts` may hold `:implementation`: see [[implementation]].

  Throws if a member is still running afterwards. The exception data holds the survivors under `:members`."
  ([identity] (stop! identity nil))
  ([identity opts]
   (check-identity! identity)
   (case (implementation opts)
     ;; The exit status is ignored: systemctl fails when the slice does not exist, which means no members.
     :systemd       (p/sh "systemctl" "--user" "stop" (slice-name identity))
     :process-group (stop-process-group! identity))
   (when-let [survivors (seq (members identity opts))]
     (throw (ex-info (str "Processes of " identity " are still running after the stop: "
                          (str/join ", " (map :pid survivors)))
                     {:identity identity, :members (vec survivors)})))
   nil))
