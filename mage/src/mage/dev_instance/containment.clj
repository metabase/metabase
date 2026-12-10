(ns mage.dev-instance.containment
  "Runs the processes of a dev instance so that all of them can be found and killed later from the
  instance identity alone.

  A containment holds every process started in it with [[start!]] and every descendant of those processes.
  It has two implementations, and [[implementation]] says which one is in use:

  - `:systemd`, on Linux with a systemd user session and systemd 254 or newer. Each command runs in a
    scope inside a slice named from the identity. The kernel tracks membership, so no descendant can
    leave the containment.
  - `:process-group`, everywhere else. Each command starts in its own session and process group. A
    descendant that replaces its environment and leaves its process group is no longer a member, so this
    implementation is best effort.

  Under both implementations a command starts with an environment variable that names the identity.
  [[members]] and [[stop!]] find a process by that variable, and also in the slice when the systemd user
  session can be reached. So they find what either implementation started, whichever one [[implementation]]
  returns when they are called.

  A containment can be divided into groups. A command started with `:group` in `opts` belongs, with its
  descendants, to that group of the containment. [[members]] and [[stop!]] given the same `:group` act on
  that group alone, and without `:group` they act on the whole containment, groups included. A group name
  has the same form as an identity.

  [[start!]] and [[limit-memory!]] accept `:implementation` in `opts`, to force one implementation."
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

;; The environment variables that mark a member of a containment, and its group.
(def ^:private tag-variable "MB_DEV_INSTANCE_CONTAINMENT")
(def ^:private group-tag-variable "MB_DEV_INSTANCE_CONTAINMENT_GROUP")

(defn- linux? []
  (str/starts-with? (str/lower-case (System/getProperty "os.name")) "linux"))

(defn- mac? []
  (str/starts-with? (str/lower-case (System/getProperty "os.name")) "mac"))

(defn- safe-name? [s]
  (and (string? s) (re-matches #"[A-Za-z0-9._-]+" s)))

(defn- check-identity!
  "Throws unless `identity`, and `group` when there is one, are safe to use in a unit name and as one word
  of `ps` output."
  ([identity] (check-identity! identity nil))
  ([identity group]
   (when-not (safe-name? identity)
     (throw (ex-info (str "A containment identity may hold only letters, digits, '.', '_' and '-': "
                          (pr-str identity))
                     {:identity identity})))
   (when-not (or (nil? group) (safe-name? group))
     (throw (ex-info (str "A containment group may hold only letters, digits, '.', '_' and '-': "
                          (pr-str group))
                     {:group group})))))

(def ^:private minimum-systemd-version
  ;; The first version whose systemd-run has `--expand-environment`.
  254)

(defn- parse-systemd-version
  "Returns the version number in the first line of the output of `systemd-run --version`, such as
  `systemd 259 (259.9-0ubuntu0.1)`, or nil if that line holds none."
  [output]
  (some->> (first (str/split-lines (str output)))
           (re-matches #"systemd (\d+)\b.*")
           second
           parse-long))

(def ^:private systemd-version
  (memoize (fn [] (parse-systemd-version (:out (p/sh "systemd-run" "--version"))))))

(defn systemd-available?
  "Returns true if this machine is Linux with systemd 254 or newer and this process can reach a systemd
  user session, which is what the `:systemd` implementation needs."
  []
  (boolean
   (and (linux?)
        (fs/which "systemd-run")
        (fs/which "systemctl")
        (some-> (systemd-version) (>= minimum-systemd-version))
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
  "Returns the name of the systemd slice for `identity`, or for `group` of `identity`. A '-' in a slice
  name separates a parent slice from its child, so each '-' of the identity and of the group is encoded,
  and the slice of a group is a child of the slice of its identity."
  [identity group]
  (let [encode (fn [s] (-> s (str/replace "_" "_5f") (str/replace "-" "_2d")))]
    (str "mbdevinstance-" (encode identity) (when group (str "-" (encode group))) ".slice")))

(defn- systemd-run-argv
  "Returns the start of an argv that runs the rest of the argv in a new scope of the slice of `identity`
  and `group`."
  [identity group]
  ["systemd-run" "--user" "--scope" "--quiet" "--collect"
   ;; Without this option, systemd-run replaces `$NAME` and `${NAME}` in the arguments of the command.
   "--expand-environment=no"
   (str "--slice=" (slice-name identity group))
   "-p" (str "TimeoutStopSec=" (quot stop-grace-period-ms 1000))
   "--"])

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
  - `:unset-env`: names of environment variables of the calling process that the command must not
    inherit. A name that is also in `:env` has the value from `:env`.
  - `:group`: the group of the containment that the command belongs to. Default: no group.
  - `:implementation`: see [[implementation]].

  Throws if the containment could not be set up. Does not throw if the command itself cannot be run or
  fails: the reason is then in the log file."
  [identity {:keys [argv dir env unset-env group log-file] :as opts}]
  (check-identity! identity group)
  (let [systemd? (= :systemd (implementation opts))
        command  (concat (when systemd? (systemd-run-argv identity group))
                         (detach-argv)
                         (map str argv))]
    (when-let [parent (fs/parent log-file)]
      (fs/create-dirs parent))
    (let [process (p/process {:cmd      command
                              :dir      (str dir)
                              ;; The tags go in last, so that no option can remove or replace them.
                              :env      (cond-> (merge (apply dissoc (into {} (System/getenv))
                                                              tag-variable group-tag-variable unset-env)
                                                       env
                                                       {tag-variable identity})
                                          group (assoc group-tag-variable group))
                              :out      :append
                              :out-file (fs/file log-file)
                              :err      :out})]
      ;; The command must not wait for input from the mage process.
      (.close ^java.io.OutputStream (:in process))
      (when-not (zero? (:exit @process))
        (throw (ex-info (str "Could not start a process in the containment of " identity
                             ". The reason is at the end of " log-file)
                        {:identity identity, :argv argv, :log-file (str log-file)})))
      nil)))

;;; Limiting memory

(defn limit-memory!
  "Sets the most memory that the processes in the containment of `identity` may use together, groups
  included. `memory-limit` is a number of bytes, or a string of digits followed by K, M, G or T for
  powers of 1024, such as \"6G\". A nil `memory-limit` removes the limit.

  Returns true if the containment now has this limit, and false if the implementation cannot limit
  memory, in which case nothing has changed. Only the `:systemd` implementation can. Under it the limit
  holds for the members that are running and for those started later, until it is set again or removed,
  or the user's systemd session ends. When the members together use more, the kernel kills one of them,
  and systemd then stops what is left of the command that the killed member belonged to: the command
  given to one [[start!]], and its descendants. The members cannot avoid the limit by using swap space:
  under a limit they get none. Setting a limit that the running members already exceed kills none of them
  at that moment.

  `opts` may hold `:implementation`: see [[implementation]]. Throws if systemd refuses the limit."
  ([identity memory-limit] (limit-memory! identity memory-limit nil))
  ([identity memory-limit opts]
   (check-identity! identity)
   (if-not (= :systemd (implementation opts))
     false
     (let [slice              (slice-name identity nil)
           limited?           (fn []
                                (not= "infinity"
                                      (str/trim (:out (p/sh "systemctl" "--user" "show" slice
                                                            "--property=MemoryMax" "--value")))))
           {:keys [exit err]} (cond
                                memory-limit
                                (p/sh "systemctl" "--user" "set-property" "--runtime" slice
                                      (str "MemoryMax=" memory-limit)
                                      ;; Without this the kernel moves the members' memory to swap space at
                                      ;; the limit, and kills nothing until the swap space is full.
                                      "MemorySwapMax=0")

                                ;; Removes the two settings above, which are all that is ever set on the
                                ;; slice. It makes systemd reload its units, so it runs only when needed.
                                (limited?)
                                (p/sh "systemctl" "--user" "revert" slice)

                                :else
                                {:exit 0})]
       (when-not (zero? exit)
         (throw (ex-info (str "systemd did not " (if memory-limit "set" "remove") " the memory limit of "
                              identity ": " (str/trim err))
                         {:identity identity, :memory-limit memory-limit})))
       true))))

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

(defn- systemd-pids [identity group]
  (let [cgroup (str/trim (:out (p/sh "systemctl" "--user" "show" (slice-name identity group)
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
  "Returns the pids whose environment, as /proc reports it, holds every one of `tags`."
  [tags]
  (for [^java.io.File dir (.listFiles (fs/file "/proc"))
        :when (re-matches #"\d+" (.getName dir))
        ;; Another user's process cannot be read, and any process can exit before the read.
        :when (try (every? (set (str/split (slurp (fs/file dir "environ") :encoding "ISO-8859-1") #"\u0000"))
                           tags)
                   (catch java.io.IOException _ false))]
    (parse-long (.getName dir))))

(defn- tagged-pids-from-ps
  "Returns the pids for which `ps` prints every one of `tags` as one word after the command line. `ps`
  prints the environment there only for processes that the calling user may inspect."
  [tags]
  (let [argv    (if (mac?)
                  ["ps" "-A" "-E" "-ww" "-o" "pid=" "-o" "command="]
                  ["ps" "-A" "e" "-ww" "-o" "pid=" "-o" "command="])
        tagged? (fn [text] (every? (set (str/split text #"\s+")) tags))]
    (for [[pid text] (parse-pid-lines (:out (apply p/sh argv)))
          :when (tagged? text)]
      pid)))

(defn- tagged-pids [identity group]
  (let [tags (cond-> [(str tag-variable "=" identity)]
               group (conj (str group-tag-variable "=" group)))]
    (if (proc-environ-readable?)
      (tagged-pids-from-proc tags)
      (tagged-pids-from-ps tags))))

(defn- member-pids [identity group]
  (distinct (concat (when (systemd-available?)
                      (systemd-pids identity group))
                    (tagged-pids identity group))))

(defn members
  "Returns the processes that are in the containment of `identity` now, as a sequence of maps with `:pid`
  (a number) and `:command` (the command line, a string), ordered by pid. Returns an empty sequence if
  nothing was ever started under `identity`.

  Finds the processes from `identity` alone: no pid or file from [[start!]] is needed.
  `opts` may hold `:group`, to return the members of that group only."
  ([identity] (members identity nil))
  ([identity {:keys [group]}]
   (check-identity! identity group)
   (let [pids     (member-pids identity group)
         commands (when (seq pids) (commands-by-pid))]
     ;; A pid with no command exited between the two readings.
     (for [pid   (sort pids)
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

(defn- stop-members! [identity group]
  (signal! "TERM" (member-pids identity group))
  (let [deadline (+ (System/nanoTime) (* stop-grace-period-ms 1000000))]
    (while (and (seq (member-pids identity group)) (< (System/nanoTime) deadline))
      (Thread/sleep (long poll-interval-ms))))
  (loop [rounds kill-rounds]
    (when-let [pids (and (pos? rounds) (seq (member-pids identity group)))]
      (signal! "KILL" pids)
      (Thread/sleep (long poll-interval-ms))
      (recur (dec rounds)))))

(defn stop!
  "Kills every process in the containment of `identity`, and returns nil once they have exited. Each
  process is sent SIGTERM first, and SIGKILL if it has not exited 10 seconds later. Does nothing if the
  containment has no members.

  Finds the processes from `identity` alone: no pid or file from [[start!]] is needed.
  `opts` may hold `:group`, to kill the members of that group only.

  Throws if a member is still running afterwards. The exception data holds the survivors under `:members`."
  ([identity] (stop! identity nil))
  ([identity {:keys [group] :as opts}]
   (check-identity! identity group)
   (when (systemd-available?)
     ;; The exit status is ignored: systemctl fails when the slice does not exist, which means no members.
     (p/sh "systemctl" "--user" "stop" (slice-name identity group)))
   ;; The slice does not hold what was started while the systemd user session could not be reached.
   (stop-members! identity group)
   (when-let [survivors (seq (members identity opts))]
     (throw (ex-info (str "Processes of " identity " are still running after the stop: "
                          (str/join ", " (map :pid survivors)))
                     {:identity identity, :members (vec survivors)})))
   nil))
