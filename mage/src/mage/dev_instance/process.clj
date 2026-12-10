(ns mage.dev-instance.process
  "What the components that run a command share: the instance's environment and its sourceable file, one log
  file per component, and starting, stopping and listing a component's processes in the instance's containment.

  The containment of an instance is keyed by the instance identity, and each component's processes are one group
  of it, named after the component.

  The instance's environment is the `:env` key of the settings: a map of variable name to value, both strings,
  that configure steps add to. Every process started here gets all of it. The `:secret-env` key is a second map
  of the same form, for the variables whose values are secrets, such as a licence token. A process gets them too,
  and they are in the sourceable file, but the engine keeps them out of every other file and out of what it
  prints: see [[redact]]. The `:containment` key of the settings, when set, is a map of options passed on to
  `mage.dev-instance.containment`, such as `:implementation`. Its `:memory-limit` is the memory limit of the
  instance, which [[limit-memory!]] applies."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [mage.dev-instance.containment :as containment])
  (:import
   (java.security MessageDigest)))

(set! *warn-on-reflection* true)

;;; Environment

(defn instance-variable?
  "Whether the environment variable named `variable` configures a Metabase instance. A process of the instance
  does not inherit such a variable from the shell that runs the task: it has only the values in the settings."
  [variable]
  (boolean (or (str/starts-with? variable "MB_")
               (#{"NREPL_PORT" "METASTORE_DEV_SERVER_URL"} variable))))

(defn sha-256-hex
  "The SHA-256 hash of the string `s`, as 64 hexadecimal digits."
  [^String s]
  (apply str (map #(format "%02x" %) (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))))

(defn- fingerprint
  "A short value that is the same for the same `secret`, and from which the secret cannot be found."
  [secret]
  (str "sha256:" (subs (sha-256-hex secret) 0 16)))

(defn redact
  "Returns `settings` with each value of `:secret-env` replaced by a fingerprint of it. The fingerprint changes
  when the secret changes, so redacted settings still show that a secret is new."
  [settings]
  (cond-> settings
    (:secret-env settings) (update :secret-env update-vals fingerprint)))

(defn hide-secrets
  "Returns `text` with each value of the `:secret-env` of `settings` replaced by `<secret>`."
  [settings text]
  (reduce (fn [text secret]
            (cond-> text
              (not (str/blank? secret)) (str/replace secret "<secret>")))
          text
          (vals (:secret-env settings))))

(defn full-env
  "Every variable of the instance's environment, the secret ones included: a map of name to value."
  [settings]
  (merge (:env settings) (:secret-env settings)))

(defn env-file
  "The path of the file that holds the instance's environment in a form that a shell can source."
  [settings]
  (str (fs/path (:dir settings) "env.sh")))

(defn- shell-quote [value]
  (str "'" (str/replace value "'" "'\\''") "'"))

(defn write-env-file!
  "Writes the instance's environment, the `:env` and the `:secret-env` of `settings`, to [[env-file]]. Only the
  owner can read the file, because the environment can hold a licence token."
  [settings]
  (let [file (env-file settings)]
    (fs/create-dirs (fs/parent file))
    (spit file "")
    (fs/set-posix-file-permissions file "rw-------")
    (spit file (str "# The environment of this worktree's dev instance. Written by ./bin/mage dev-instance up.\n"
                    "# Use it for one command: (. local/dev-instance/env.sh && <command>)\n"
                    (str/join (for [[variable value] (sort (full-env settings))]
                                (str "export " variable "=" (shell-quote value) "\n")))))))

;;; Logs

(defn log-file
  "The path of the file that receives the output of the component named `component-name`."
  [settings component-name]
  (str (fs/path (:dir settings) (str component-name ".log"))))

(defn print-log!
  "Prints the last `line-count` lines of the log of the component named `component-name`. With `follow?`, goes on
  printing what is added to the log until the user interrupts, and goes over to the new log when the component
  restarts. Throws when the component has no log file."
  [settings component-name {:keys [line-count follow?]}]
  (let [file (log-file settings component-name)]
    (when-not (fs/exists? file)
      (throw (ex-info (str component-name " has no log file. It is written to " file " when " component-name
                           " starts.")
                      {:file file})))
    (if follow?
      ;; -F and not -f: a restart replaces the log file.
      (p/shell {:continue true} "tail" "-n" (str line-count) "-F" file)
      (run! println (take-last line-count (fs/read-all-lines file))))
    nil))

;;; Processes

(defn- containment-opts [settings component-name]
  (cond-> (into {} (:containment settings))
    component-name (assoc :group component-name)))

(defn memory-limit
  "The memory limit of the instance: a number of bytes, or a string of digits followed by K, M, G or T, such as
  \"6G\". Nil when the instance has no limit."
  [settings]
  (get-in settings [:containment :memory-limit]))

(defn- containment-limits-memory? [settings]
  (= :systemd (containment/implementation (:containment settings))))

(defn limit-memory!
  "Makes the [[memory-limit]] of `settings` the limit of all processes of the instance together, those running
  and those started later. Removes the limit when `settings` have none. Returns `:instance` when the limit is
  now in force for the whole instance, `:jvm-heap` when the containment cannot limit memory, so that only a
  JVM started with [[jvm-heap-option]] is limited, and nil when `settings` have no limit."
  [settings]
  (let [limit    (memory-limit settings)
        limited? (containment/limit-memory! (:identity settings) limit (:containment settings))]
    (when limit
      (if limited? :instance :jvm-heap))))

(defn jvm-heap-option
  "The JVM option that makes the [[memory-limit]] of `settings` the greatest size of the heap, such as
  \"-Xmx6G\". Nil when there is no limit, and when the containment limits the memory of the whole instance, so
  that a JVM needs no limit of its own."
  [settings]
  (when-let [limit (memory-limit settings)]
    (when-not (containment-limits-memory? settings)
      (str "-Xmx" limit))))

(defn start!
  "Starts the command `argv` in the worktree, as a process of the component named `component-name`, and returns
  nil without waiting for it. The process gets the instance's environment, and inherits the rest of its
  environment from the calling process, except the variables for which [[instance-variable?]] is true. Its
  output replaces the content of the component's [[log-file]]."
  [settings component-name argv]
  (let [file (log-file settings component-name)]
    (fs/delete-if-exists file)
    (containment/start! (:identity settings)
                        (assoc (containment-opts settings component-name)
                               :argv      argv
                               :dir       (:root settings)
                               :log-file  file
                               :env       (full-env settings)
                               :unset-env (filter instance-variable? (keys (System/getenv)))))))

(defn members
  "The running processes of the component named `component-name`, or of the whole instance when no name is given:
  a sequence of maps with `:pid` and `:command`. Needs only the `:identity` of `settings`."
  ([settings] (members settings nil))
  ([settings component-name]
   (containment/members (:identity settings) (containment-opts settings component-name))))

(defn stop!
  "Kills the processes of the component named `component-name`, or of the whole instance when no name is given,
  and returns once they have exited. Does nothing when there are none. Needs only the `:identity` of `settings`."
  ([settings] (stop! settings nil))
  ([settings component-name]
   (containment/stop! (:identity settings) (containment-opts settings component-name))))

(defn ensure-running
  "Throws when the component named `component-name` has no process left, because it cannot become ready then.
  For the `:ready?` of a component that runs a command."
  [settings component-name]
  (when (empty? (members settings component-name))
    (throw (ex-info (str "its process has exited. The reason is in " (log-file settings component-name)) {}))))

(defn skip-option
  "The `clojure.tools.cli` spec of the option `--no-NAME`, which is `--without NAME`, for the component named
  `component-name`."
  [component-name]
  [nil (str "--no-" component-name)
   (str "up: skip the " component-name " for this run. The same as --without " component-name)
   :id :without
   :update-fn #(conj (or % []) component-name)])

(defn component
  "A component that runs one command in the background. `spec` is a component map, as `mage.dev-instance.core`
  describes it, with two more keys: `:argv`, a function of the settings that returns the command and its
  arguments, and optionally `:reads-env?`, a function of a variable's name that returns whether the command reads
  that variable of the instance's environment. This function supplies `:start`, `:stop`, `:status` and
  `:restart-on`, and a key of `spec` replaces the one supplied here. The component restarts when its command
  changes, or when a variable of the instance's environment that it reads changes, a secret variable included.
  Without `:reads-env?` it reads every variable."
  [{:keys [argv reads-env?] component-name :name :or {reads-env? (constantly true)} :as spec}]
  (merge {:start      (fn [{:keys [settings]}]
                        (start! settings component-name (argv settings)))
          :stop       (fn [{:keys [settings]}]
                        (stop! settings component-name))
          :status     (fn [{:keys [settings]}]
                        {:state (if (seq (members settings component-name)) :running :stopped)
                         :log   (log-file settings component-name)})
          :restart-on (fn [settings]
                        (let [read-by    #(into {} (filter (comp reads-env? key)) %)
                              secret-env (read-by (:secret-env settings))]
                          (cond-> {:argv (argv settings) :env (read-by (:env settings))}
                            (seq secret-env) (assoc :secret-env secret-env))))}
         (dissoc spec :argv :reads-env?)))
