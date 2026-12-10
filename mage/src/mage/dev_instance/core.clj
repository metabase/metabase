(ns mage.dev-instance.core
  "The `dev-instance` task: one dev instance per worktree, built from components."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.tools.cli :as tools.cli]
   [mage.color :as c]
   [mage.dev-instance.backend :as backend]
   [mage.dev-instance.component-keys :as component-keys]
   [mage.dev-instance.containers :as containers]
   [mage.dev-instance.edition :as edition]
   [mage.dev-instance.frontend :as frontend]
   [mage.dev-instance.mise :as mise]
   [mage.dev-instance.ports :as ports]
   [mage.dev-instance.process :as process]
   [mage.dev-instance.user :as user]
   [mage.util :as u]
   [medley.core :as m]))

(set! *warn-on-reflection* true)

(defn built-in-components
  "The components every instance can use. `container-opts` is passed to [[containers/app-db]] and
  [[containers/services]]."
  ([] (built-in-components nil))
  ([container-opts]
   (vec (concat [(containers/app-db container-opts)
                 (assoc (backend/component) :after ["app-db"])
                 (frontend/component)
                 mise/component]
                (containers/services container-opts)))))

(defn- fail
  [message]
  (throw (ex-info message {::error true})))

(defn- instance-identity
  "The worktree directory's name plus a short hash of its full path, so that two worktrees that share a directory
  name are two instances. Each character of the name other than a letter, a digit, '.', '_' and '-' is replaced
  by '_', so that the identity can name a containment."
  [root]
  (let [path      (str (fs/absolutize root))
        safe-name (str/replace (or (not-empty (fs/file-name path)) "root") #"[^A-Za-z0-9._-]" "_")]
    (str safe-name "-" (subs (process/sha-256-hex path) 0 8))))

(defn- read-edn
  [file]
  (when (fs/exists? file)
    (try
      (edn/read-string (slurp (str file)))
      (catch Exception _
        (binding [*out* *err*]
          (println (c/yellow (str "Ignoring " file ": it is not readable EDN."))))
        nil))))

(defn- write-edn! [file value]
  (fs/create-dirs (fs/parent file))
  (spit (str file) (pr-str value)))

(defn- options-file [dir] (fs/path dir "options.edn"))
(defn- settings-file [dir] (fs/path dir "settings.edn"))
(defn- state-file [dir] (fs/path dir "state.edn"))

(def ^:private core-option-specs
  [[nil "--wait" "up, restart: return only when every started component is ready"]
   [nil "--timeout SECONDS" "Longest wait for one component to become ready. Default: 300"
    :parse-fn parse-double
    :validate [some? "must be a number"]]
   [nil "--with NAME[:VERSION]" (str "up: also run a component that is off by default, at VERSION if the component"
                                     " has versions. Repeatable. Saved, and added to the saved ones; a value for a"
                                     " saved NAME replaces it. --with none drops the saved ones")
    :multi true
    :update-fn (fnil conj [])]
   [nil "--remove NAME" "up: drop NAME from the saved --with values, which stops its component. Repeatable. Saved"
    :multi true
    :update-fn (fnil conj [])]
   [nil "--without NAME" "up: skip a component for this run. Repeatable. Not saved"
    :multi true
    :update-fn (fnil conj [])]
   [nil "--memory-limit SIZE" (str "up: the most memory the instance may use, as bytes or with K, M, G or T, such"
                                   " as 6G. 'none' removes a saved limit. Default: no limit. Saved")
    :parse-fn str/upper-case
    :validate [#(re-matches #"[1-9][0-9]*[KMGT]?|NONE" %)
               "must be a number of bytes, a number with K, M, G or T, or none"]]
   [nil "--json" "status: print JSON"]
   [nil "--tail LINES" "logs: print this many of the last lines. Default: 200"
    :parse-fn parse-long
    :validate [#(and (some? %) (not (neg? %))) "must be a whole number, 0 or more"]]
   ["-f" "--follow" "logs: go on printing what is added to the log"]
   ["-h" "--help" "Print this help"]])

(def ^:private one-run-options
  #{:wait :timeout :without :json :tail :follow :help})

(def ^:private default-timeout-seconds 300)

(def ^:private default-log-lines 200)

(defn- option-specs [components]
  (-> core-option-specs
      (into edition/option-specs)
      (into (mapcat :options) components)))

(defn- parse-args
  [components args]
  (let [specs                              (option-specs components)
        {:keys [options arguments errors]} (tools.cli/parse-opts args specs :no-defaults true)]
    (when (seq errors)
      (fail (str/join "\n" errors)))
    {:subcommand (first arguments)
     :arguments  (vec (rest arguments))
     :given      options
     :defaults   (tools.cli/get-default-options specs)}))

(defn- parse-user-options
  [components config-file args]
  (let [{:keys [options arguments errors]} (tools.cli/parse-opts args (option-specs components) :no-defaults true)
        problem                            (cond
                                             (seq errors)
                                             (str/join "\n" errors)

                                             (seq arguments)
                                             (str (str/join ", " (map pr-str arguments)) " is not an option.")

                                             (some one-run-options (keys options))
                                             (str (str/join ", " (map #(str "--" (name %))
                                                                      (filter one-run-options (keys options))))
                                                  " applies to one run, so it cannot be a default. A flag that"
                                                  " skips a component, such as --no-frontend, is --without.")

                                             (:remove options)
                                             (str "--remove changes the saved options of one instance, so it"
                                                  " cannot be a default."))]
    (when problem
      (fail (str "In the :options of " config-file ": " problem)))
    options))

(defn- option-text [[option value]]
  (let [flag (str "--" (name option))]
    (cond
      (true? value)       flag
      (sequential? value) (str/join " " (map #(str flag " " %) value))
      :else               (str flag " " value))))

(defn- options-text
  [options]
  (not-empty (str/join " " (keep (comp not-empty option-text) (sort-by key options)))))

(defn- with-name
  [value]
  (first (str/split value #":" 2)))

(defn- named?
  [values value]
  (boolean (some #(= (with-name value) (with-name %)) values)))

(defn- combine-with
  [values added]
  (reduce (fn [values value]
            (if (named? values value)
              (mapv #(if (named? [value] %) value %) values)
              (conj values value)))
          (vec values)
          added))

(defn- effective-options
  "The options an instance runs with: the saved options `saved`, over the default options of the user directory
  `user-options`, over the declared defaults `defaults`. The `--with` values are those of the user directory
  that `--remove` has not taken off this instance, combined with the saved ones."
  [defaults user-options saved]
  (let [removed (set (:remove saved))
        values  (combine-with (remove (comp removed with-name) (:with user-options)) (:with saved))]
    (cond-> (dissoc (merge defaults user-options saved) :with :remove)
      (seq values) (assoc :with values))))

(defn- check-with-and-remove
  [user-options saved given]
  (let [added     (remove #{"none"} (:with given))
        repeated  (first (filter next (vals (group-by with-name added))))
        both      (filter (set (:remove given)) (map with-name added))
        in-effect (map with-name (:with (effective-options nil user-options saved)))
        absent    (first (remove (set in-effect) (:remove given)))]
    (cond
      repeated    (fail (str "--with names " (with-name (first repeated)) " twice: " (str/join ", " repeated)
                             ". Give one value for each component."))
      (seq both)  (fail (str "--with and --remove both name " (str/join ", " both) "."))
      absent      (fail (str "--remove " absent ": " absent " is not among the saved --with values"
                             (if (seq in-effect)
                               (str ", which are: " (str/join ", " in-effect) ".")
                               ". There are none."))))))

(defn- options-to-save
  "The saved options `saved` as the options `given` on the command line of an `up` change them. A `--with`
  value is added to the saved ones, `--remove` takes one off, and `--with none` drops them all. A name taken off
  that the user directory `user-options` turns on is kept under `:remove`, so that it stays off."
  [user-options saved given]
  (check-with-and-remove user-options saved given)
  (let [added      (remove #{"none"} (:with given))
        clear?     (some #{"none"} (:with given))
        user-names (set (map with-name (:with user-options)))
        removed    (apply disj
                          (into (if clear? user-names (set (:remove saved)))
                                (filter user-names)
                                (:remove given))
                          (map with-name added))
        values     (combine-with (remove (comp (set (:remove given)) with-name)
                                         (when-not clear? (:with saved)))
                                 added)]
    (cond-> (dissoc (merge saved (apply dissoc given :with one-run-options)) :remove)
      (or (seq values) (:with saved) (:with given)) (assoc :with values)
      (seq removed)                                 (assoc :remove (vec (sort removed))))))

(defn- unknown-names-message
  [components source names]
  (let [known   (set (map :name components))
        unknown (remove known names)]
    (when (seq unknown)
      (str "Unknown component " (str/join ", " (map pr-str unknown)) " in " source
           ". The components are: " (str/join ", " (sort known)) "."))))

(defn- check-names
  [components source names]
  (some-> (unknown-names-message components source names) fail))

(defn- fold-before
  [components]
  (let [earlier (reduce (fn [earlier {:keys [before] component-name :name}]
                          (reduce #(update %1 %2 (fnil conj []) component-name) earlier before))
                        {}
                        components)]
    (mapv (fn [component]
            (if-let [names (get earlier (:name component))]
              (update component :after #(vec (distinct (concat % names))))
              component))
          components)))

(defn- load-repository-components
  [dir]
  (-> (user/load-component-files (when (and dir (fs/directory? dir))
                                   (map str (sort (fs/glob dir "*.clj")))))
      (update :components (partial mapv #(assoc % :default? false)))))

(defn- with-file-components
  [loaded file-components]
  (reduce (fn [loaded component]
            (if (some #(= (:name component) (:name %)) (:components loaded))
              (update loaded :problems conj
                      (str "The component file " (:file (meta component)) " yields a component named "
                           (pr-str (:name component)) ", and another component has that name."))
              (update loaded :components conj component)))
          loaded
          file-components))

(defn- load-all-components
  [built-in repository-dir user-dir]
  (let [user       (user/load-config user-dir)
        repository (load-repository-components repository-dir)
        loaded     (-> {:components (vec (remove component-keys/problem built-in))
                        :problems   (-> (into [] (keep #(some->> (component-keys/problem %)
                                                                 (format "A built-in component is faulty: %s.")))
                                              built-in)
                                        (into (:problems user))
                                        (into (:problems repository)))}
                       (with-file-components (:components repository))
                       (with-file-components (:components user)))
        all        (:components loaded)]
    (-> loaded
        (assoc :args (:args user))
        (update :problems into (for [component all
                                     k         [:after :before]
                                     :let      [message (unknown-names-message
                                                         all (str "the " k " of " (:name component))
                                                         (get component k))]
                                     :when     message]
                                 message)))))

(defn- dependency-order
  [components]
  (let [present (set (map :name components))]
    (loop [remaining components
           ordered   []
           placed    #{}]
      (if (empty? remaining)
        ordered
        (if-let [component (m/find-first #(every? placed (filter present (:after %))) remaining)]
          (recur (remove #{component} remaining) (conj ordered component) (conj placed (:name component)))
          (fail (str "Dependency cycle: each of these components comes after another of them: "
                     (str/join ", " (map :name remaining)) ".")))))))

(defn- with-names
  [options]
  (map with-name (:with options)))

(defn- selected?
  "Whether `component` runs under `options`: on unless `:default?` is false or `--without` names it; `--with`
  turns on a component that is off by default. A component with `:on?` is on when that says so, unless
  `--without` names it."
  [options component]
  (and (if-let [on? (:on? component)]
         (on? options)
         (or (:default? component true)
             (some #{(:name component)} (with-names options))))
       (not (some #{(:name component)} (:without options)))))

(defn- context [component settings state]
  {:settings settings
   :state    (get-in state [(:name component) :state])})

(defn- runs?
  [component]
  (boolean (some component [:start :stop :status])))

(defn- status
  [component settings state]
  (if-let [status-step (:status component)]
    (try
      (status-step (context component settings state))
      (catch Exception e
        (throw (ex-info (str "Could not read the status of " (:name component) ": " (ex-message e))
                        {::error true}
                        e))))
    {:state (if (contains? state (:name component)) :running :stopped)}))

(defn- running? [component settings state]
  (= :running (:state (status component settings state))))

(defn- ready? [component ctx]
  (if-let [check (:ready? component)]
    (boolean (check ctx))
    true))

(defn- wait-until-ready!
  [{:keys [poll-ms]} component ctx timeout-seconds]
  (let [deadline (+ (System/nanoTime) (long (* timeout-seconds 1e9)))]
    (loop []
      (let [ready (try
                    (ready? component ctx)
                    (catch Exception e
                      (fail (str (:name component) " failed its ready check: " (ex-message e)))))]
        (cond
          ready
          nil

          (>= (System/nanoTime) deadline)
          (fail (str "Timed out after " timeout-seconds " seconds waiting for " (:name component)
                     " to be ready. It is still running; `status` shows its state."))

          :else
          (do (Thread/sleep (long poll-ms))
              (recur)))))))

(defn- restart-on
  "The value that decides whether `component` restarts: it restarts when this value differs from the one saved at
  its last start. Read back from its printed form, so that it compares equal to a saved one. It is saved in a
  file, so it is made from the settings with their secrets redacted."
  [component settings]
  (edn/read-string (pr-str ((:restart-on component identity) (process/redact settings)))))

(defn- initial-settings
  [{:keys [root dir] instance-id :identity} options]
  (cond-> {:root root :dir dir :identity instance-id :options options}
    (not (contains? #{nil "NONE"} (:memory-limit options)))
    (assoc :containment {:memory-limit (:memory-limit options)})))

(defn- configure-component
  [settings {:keys [configure] component-name :name}]
  (if-not configure
    settings
    (let [extended (try
                     (configure (ports/asking settings component-name))
                     (catch Exception e
                       (fail (str "Could not configure " component-name ": "
                                  (process/hide-secrets settings (ex-message e))))))]
      (when-not (map? extended)
        (fail (str "The configure step of " component-name " must return the settings map.")))
      extended)))

(defn- stored-settings
  [{:keys [root dir] instance-id :identity}]
  (or (read-edn (settings-file dir))
      {:root root :dir dir :identity instance-id :options {}}))

(defn- pins
  [components settings]
  (vec (for [{pin :ports component-name :name} components
             :when                             pin]
         [component-name (try
                           (pin settings)
                           (catch Exception e
                             (fail (str "Could not read the pinned ports of " component-name ": "
                                        (ex-message e)))))])))

(defn- configure
  "The settings of a run in which the components `components` are on: each one's `:ports` function is called,
  and then each one's configure step."
  [{:keys [caller-env configured port-opts] all-components :components :as env} components options]
  (let [user-error #(try (%) (catch clojure.lang.ExceptionInfo e (fail (ex-message e))))
        initial    (user-error #(edition/configure (initial-settings env options)))
        opened     (user-error #(ports/open initial (assoc port-opts
                                                           :pins            (pins components initial)
                                                           :saved           (ports/saved (stored-settings env))
                                                           :component-names (map :name all-components))))
        settings   (user-error #(ports/close (reduce configure-component opened components)
                                             (map :name components)))]
    (reset! configured (user-error #(edition/resolve-token settings caller-env)))))

(defn- limit-memory!
  [settings]
  (when (= :jvm-heap (try
                       (process/limit-memory! settings)
                       (catch clojure.lang.ExceptionInfo e
                         (fail (ex-message e)))))
    (println (c/yellow (str "The memory limit of " (process/memory-limit settings) " applies only to the heap of the"
                            " backend's JVM (-Xmx). Limiting the whole instance needs Linux with a systemd user"
                            " session. The rest of that JVM's memory and the other processes of the instance have"
                            " no limit.")))))

(defn- apply-settings!
  [dir settings]
  (write-edn! (settings-file dir) (process/redact settings))
  (process/write-env-file! settings)
  (limit-memory! settings))

(defn- stop-component! [component ctx]
  (try
    (when-let [stop (:stop component)]
      (stop ctx))
    (catch Exception e
      (fail (str "Could not stop " (:name component) ": " (ex-message e))))))

(defn- start-component!
  [{:keys [dir] :as env} running component settings state timeout]
  (doseq [dependency running
          :when      (some #{(:name dependency)} (:after component))]
    (wait-until-ready! env dependency (context dependency settings state) timeout))
  (let [component-state (try
                          (when-let [start (:start component)]
                            (start (context component settings state)))
                          (catch Exception e
                            (fail (str "Could not start " (:name component) ": " (ex-message e)))))
        state           (assoc state (:name component) {:state      component-state
                                                        :restart-on (restart-on component settings)})]
    (write-edn! (state-file dir) state)
    state))

(defn- ports-to-check
  [{:keys [to-start was-running]} old-settings settings]
  (for [{component-name :name} to-start
        :let                   [held (when (was-running component-name)
                                       (set (vals (ports/in-use old-settings component-name))))]
        [label port]           (sort-by val (ports/in-use settings component-name))
        :when                  (not (contains? held port))]
    {:component component-name :label label :port port}))

(defn- print-inherited-options
  [{:keys [user-options user-config-file]} saved given to-save options]
  (let [from-saved (-> (apply dissoc saved (keys given))
                       (merge (select-keys saved [:with :remove]))
                       (update :with (partial filterv #(and (some #{%} (:with to-save))
                                                            (not (some #{%} (:with given))))))
                       (update :remove (partial filterv (set (:remove to-save)))))
        from-user  (-> (apply dissoc user-options (keys to-save))
                       (assoc :with (filterv #(and (some #{%} (:with options))
                                                   (not (some #{%} (:with to-save))))
                                             (:with user-options))))]
    (some->> (options-text from-saved) (println "Options from the last run:"))
    (some->> (options-text from-user) (println (str "Options from " user-config-file ":")))))

(defn- plan
  "What an `up` does with the components that run, given `selected`, those that are on for this run, and the
  settings and state before and after it. `:was-running` and `:stopped` are sets of names. `:to-stop` are the
  running components that are now off or whose restart value changed, in the order to stop them. `:to-run` are
  the selected components, and `:to-start` those of them that are not left running."
  [components selected old-settings old-state settings]
  (let [on?         (set (map :name selected))
        was-running (set (map :name (filter #(running? % old-settings old-state) components)))
        changed?    (fn [component]
                      (not= (get-in old-state [(:name component) :restart-on] ::none)
                            (restart-on component settings)))
        to-stop     (filter #(and (was-running (:name %))
                                  (or (not (on? (:name %))) (changed? %)))
                            (reverse components))
        stopped     (set (map :name to-stop))
        to-run      (filter runs? selected)]
    {:was-running was-running
     :to-stop     to-stop
     :stopped     stopped
     :to-run      to-run
     :to-start    (remove #(and (was-running (:name %)) (not (stopped (:name %)))) to-run)}))

(defn- stop-planned!
  [{:keys [to-stop to-run]} old-settings old-state]
  (doseq [component to-stop]
    (stop-component! component (context component old-settings old-state))
    (when-not (some #{component} to-run)
      (println (str (:name component) ": stopped")))))

(defn- start-planned!
  [env selected {:keys [was-running stopped to-run]} settings old-state timeout]
  (reduce (fn [state {component-name :name :as component}]
            (if (and (was-running component-name) (not (stopped component-name)))
              (do (println (str component-name ": unchanged"))
                  state)
              (let [state (start-component! env selected component settings state timeout)]
                (println (str component-name ": " (if (stopped component-name) "restarted" "started")))
                state)))
          (apply dissoc old-state stopped)
          to-run))

(defn- up!
  [{:keys [dir components user-options port-opts] :as env} {:keys [given defaults]}]
  (let [saved        (or (read-edn (options-file dir)) {})
        to-save      (options-to-save user-options saved given)
        options      (effective-options defaults user-options to-save)
        timeout      (:timeout given default-timeout-seconds)
        selected     (filter (partial selected? (assoc options :without (:without given))) components)
        old-settings (stored-settings env)
        old-state    (or (read-edn (state-file dir)) {})
        settings     (configure env selected options)
        planned      (plan (filter runs? components) selected old-settings old-state settings)]
    (print-inherited-options env saved given to-save options)
    (some-> (ports/clash-message (ports-to-check planned old-settings settings) (:free? port-opts ports/free?))
            fail)
    (write-edn! (options-file dir) to-save)
    (apply-settings! dir settings)
    (stop-planned! planned old-settings old-state)
    (let [state (start-planned! env selected planned settings old-state timeout)]
      (write-edn! (state-file dir) state)
      (when (:wait given)
        (run! #(wait-until-ready! env % (context % settings state) timeout) selected)
        (println "Every component is ready.")))))

(defn- off-message
  [{:keys [on? off-message] component-name :name}]
  (cond
    off-message off-message
    on?         (str component-name " is off under the instance's saved options, so it cannot be restarted.")
    :else       (str component-name " is off. Turn it on with up --with " component-name ".")))

(defn- component-to-restart
  [components selected arguments given]
  (when-not (= 1 (count arguments))
    (fail "restart takes one component name: restart <component>."))
  (check-names components "restart" arguments)
  (when-let [saved-kind (seq (remove one-run-options (keys given)))]
    (fail (str "restart uses the saved options. Change " (str/join ", " (map #(str "--" (name %)) saved-kind))
               " with up.")))
  (let [wanted?   #(= (first arguments) (:name %))
        component (or (m/find-first wanted? selected)
                      (fail (off-message (m/find-first wanted? components))))]
    (when-not (runs? component)
      (fail (str (:name component) " only configures the instance, so it cannot be restarted.")))
    component))

(defn- restart!
  [{:keys [dir components user-options] :as env} {:keys [given defaults arguments]}]
  (let [options   (effective-options defaults user-options (read-edn (options-file dir)))
        selected  (filter (partial selected? options) components)
        component (component-to-restart components selected arguments given)
        timeout   (:timeout given default-timeout-seconds)
        old-ctx   (context component (stored-settings env) (read-edn (state-file dir)))
        settings  (configure env selected options)]
    (apply-settings! dir settings)
    (stop-component! component old-ctx)
    (let [state (start-component! env selected component settings (read-edn (state-file dir)) timeout)]
      (println (str (:name component) ": restarted"))
      (when (:wait given)
        (wait-until-ready! env component (context component settings state) timeout)
        (println (str (:name component) " is ready."))))))

(defn- stop-components!
  [components settings state down?]
  (into []
        (keep (fn [component]
                (try
                  (stop-component! component (assoc (context component settings state) :down? down?))
                  (println (str (:name component) ": stopped"))
                  nil
                  (catch clojure.lang.ExceptionInfo e
                    (ex-message e)))))
        (reverse (filter runs? components))))

(defn- stop!
  [{:keys [dir components] :as env} down?]
  (let [settings (stored-settings env)
        failures (stop-components! components settings (read-edn (state-file dir)) down?)
        failures (try
                   (process/stop! settings)
                   failures
                   (catch clojure.lang.ExceptionInfo e
                     (conj failures (ex-message e))))]
    (when (seq failures)
      (fail (str/join "\n" failures)))
    (if down?
      (do (limit-memory! (update settings :containment dissoc :memory-limit))
          (fs/delete-tree dir)
          (println "Removed local/dev-instance/."))
      (fs/delete-if-exists (state-file dir)))))

(defn- component-status
  [component settings state]
  (let [reported (try
                   (status component settings state)
                   (catch clojure.lang.ExceptionInfo e
                     {:state :unknown :error (ex-message (or (ex-cause e) e))}))]
    (merge {:name  (:name component)
            :state (name (:state reported))
            :ready (boolean (and (= :running (:state reported))
                                 (try
                                   (ready? component (context component settings state))
                                   (catch Exception _ false))))}
           (dissoc reported :state))))

(defn- status-line [name-width {:keys [state ready] component-name :name :as reported}]
  (str/join "  " (concat [(format (str "%-" name-width "s") component-name) state]
                         (when (= "running" state)
                           [(if ready "ready" "not ready")])
                         (for [[k v] (dissoc reported :name :state :ready)]
                           (str (name k) "=" v)))))

(def ^:private command-width
  120)

(defn- shorten [s width]
  (if (> (count s) width)
    (str (subs s 0 (- width 3)) "...")
    s))

(defn- print-status [statuses port-sources processes]
  (let [name-width (inc (apply max 0 (map (comp count :name) statuses)))]
    (doseq [reported statuses]
      (println (str/trimr (status-line name-width reported))))
    (when (seq port-sources)
      (println "Ports:")
      (let [use-text  #(str (:component %) " " (name (:label %)))
            use-width (apply max (map (comp count use-text) port-sources))]
        (doseq [{:keys [port pinned-by] :as source} port-sources]
          (println (format (str "  %-5d  %-" use-width "s  %s")
                           port
                           (use-text source)
                           (if pinned-by (str "pinned by " pinned-by) "assigned"))))))
    (if (empty? processes)
      (println "No process of the instance is running.")
      (do (println "Processes of the instance:")
          (doseq [{:keys [pid command]} processes]
            (println (str "  " pid "  " (shorten command command-width))))))))

(defn- status!
  [{:keys [dir components] instance-id :identity :as env} {:keys [given]}]
  (let [settings  (stored-settings env)
        state     (read-edn (state-file dir))
        statuses  (mapv #(component-status % settings state) (filter runs? components))
        sources   (vec (ports/sources settings))
        processes (vec (process/members settings))]
    (if (:json given)
      (println (json/generate-string {:identity   instance-id
                                      :components statuses
                                      :ports      sources
                                      :processes  processes}))
      (print-status statuses sources processes))))

(defn- logs!
  [{:keys [components] :as env} {:keys [given arguments]}]
  (when-not (= 1 (count arguments))
    (fail (str "logs takes one component name: logs <component>. The components are: "
               (str/join ", " (sort (map :name components))) ".")))
  (check-names components "logs" arguments)
  (let [component (m/find-first #(= (first arguments) (:name %)) components)
        settings  (stored-settings env)
        opts      {:line-count (:tail given default-log-lines)
                   :follow?    (:follow given)}]
    (try
      (if-let [print-logs! (:logs component)]
        (print-logs! (context component settings (read-edn (state-file (:dir env)))) opts)
        (process/print-log! settings (:name component) opts))
      (catch clojure.lang.ExceptionInfo e
        (fail (ex-message e))))))

(def ^:private subcommands
  "  up                   Start the instance in the background. A rerun restarts only what changed
  stop                 Stop the instance. Keeps its data and the saved options
  down                 Stop the instance, and remove its containers and local/dev-instance/
  status               Show each component and its state, and the processes of the instance
  logs <component>     Print the end of one component's log
  restart <component>  Restart one component from the saved options")

(defn- print-help [{:keys [doc examples]} components user-dir]
  (println "Task Name: dev-instance")
  (when doc
    (println (str "  " (c/green doc))))
  (println "\nUsage:\n  dev-instance <subcommand> [OPTIONS]")
  (println "\nSubcommands:")
  (println subcommands)
  (println "\nComponents:")
  (println (str "  " (if (seq components) (str/join ", " (map :name components)) "(none)")))
  (when user-dir
    (println (str "\nYour own components and default options:\n  " (user/config-file user-dir)
                  (when-not (fs/exists? (user/config-file user-dir)) " (it does not exist)"))))
  (println "\nOptions:")
  (println (:summary (tools.cli/parse-opts [] (option-specs components))))
  (when (seq examples)
    (println "\nExamples:")
    (doseq [[cmd effect] examples]
      (println "\n" cmd "\n -" (c/magenta effect)))))

(defn- run-subcommand [env {:keys [subcommand] :as parsed}]
  (case subcommand
    "up"      (up! env parsed)
    "stop"    (stop! env false)
    "down"    (stop! env true)
    "status"  (status! env parsed)
    "logs"    (logs! env parsed)
    "restart" (restart! env parsed)
    (fail (str (if subcommand
                 (str "Unknown subcommand " (pr-str subcommand) ".")
                 "No subcommand given.")
               " Use one of: up, stop, down, status, logs <component>, restart <component>."))))

(defn- instance-env
  [{:keys [root components] :as env} user-dir user-args]
  (assoc env
         :root             (str root)
         :dir              (str (fs/path root "local" "dev-instance"))
         :identity         (instance-identity root)
         :user-options     (when user-dir
                             (parse-user-options components (user/config-file user-dir) user-args))
         :user-config-file (some-> user-dir user/config-file)
         :configured       (atom nil)))

(defn- run-checked
  [{:keys [components configured] :as env} parsed]
  (check-names components "--with" (remove #{"none"} (with-names (:given parsed))))
  (check-names components "--without" (:without (:given parsed)))
  (check-names components "--remove" (:remove (:given parsed)))
  (try
    (run-subcommand (update env :components (comp dependency-order fold-before)) parsed)
    (catch clojure.lang.ExceptionInfo e
      ;; A component's error can quote its settings.
      (throw (ex-info (process/hide-secrets @configured (ex-message e)) (ex-data e))))))

(defn- run-past-problems
  [problems env parsed]
  (let [failure (try
                  (run-checked env parsed)
                  nil
                  (catch clojure.lang.ExceptionInfo e
                    (ex-message e)))]
    (fail (str/join "\n" (concat problems
                                 (when failure [failure])
                                 [(str (:subcommand parsed) " went on with the components that loaded. What a"
                                       " component that did not load started outside the instance's processes"
                                       " and containers is still there.")])))))

(defn dev-instance!
  "Runs one `dev-instance` command, prints its output, and never prompts. Throws an `ExceptionInfo` whose
  message is for the user when the command fails. docs/developers-guide/dev-instance-components.md describes
  a component map and the settings.

  `args` is the command line after the task name, `root` the worktree, `components` the built-in components,
  and `task` the bb.edn task map, which `--help` prints. `env` is the caller's environment, from which only the
  secret of a licence token is read. `repository-dir` and `user-dir` are the directories of the repository's
  component files and of the user's; nothing is read from one that is nil. `poll-ms` is the time between two
  readiness checks. `port-opts` has the `:random-start` and `:free?` of [[ports/open]]."
  [{:keys [args root components poll-ms task env user-dir repository-dir port-opts]
    :or   {root       u/project-root-directory
           components (built-in-components)
           poll-ms    500
           env        (into {} (System/getenv))}}]
  (let [{:keys [components problems] user-args :args} (load-all-components components repository-dir user-dir)
        parsed   (try
                   (parse-args components args)
                   (catch clojure.lang.ExceptionInfo e
                     ;; An option on the command line can be one that a file that did not load declares.
                     (fail (or (first problems) (ex-message e)))))
        help?    (:help (:given parsed))
        go-on?   (and (seq problems) (not help?) (contains? #{"stop" "down"} (:subcommand parsed)))
        instance #(instance-env {:root       root
                                 :components components
                                 :caller-env env
                                 :poll-ms    poll-ms
                                 :port-opts  port-opts}
                                (when-not go-on? user-dir)
                                user-args)]
    (cond
      go-on?         (run-past-problems problems (instance) parsed)
      help?          (do (print-help task components user-dir)
                         (when (seq problems)
                           (println (c/yellow (str "\nThe components above are those that loaded:\n"
                                                   (str/join "\n" problems))))))
      (seq problems) (fail (first problems))
      :else          (run-checked (instance) parsed))))

(def ^:private repository-component-directory
  (str (fs/path u/project-root-directory "mage" "src" "mage" "dev_instance" "components")))

(defn- root-and-args
  "Returns the worktree to act on and the rest of `args`. The worktree is the path after a leading `--root`,
  made canonical so that it gives the instance identity that the worktree's own task gives. Without the
  option it is this worktree."
  [args]
  (if (= "--root" (first args))
    (let [root (second args)]
      (when-not (and root (fs/directory? root))
        (fail (str "--root needs the path of a worktree, and got " (pr-str root) ".")))
      [(str (fs/canonicalize root)) (vec (drop 2 args))])
    [u/project-root-directory (vec args)]))

(defn main!
  "The bb.edn task: runs [[dev-instance!]] for this worktree, or for the worktree that a leading `--root PATH`
  names, and exits with status 1 on an error. The task and the built-in components are this worktree's in both
  cases, so `--root` works for a worktree whose branch does not have the task."
  [task args]
  (try
    (let [[root args] (root-and-args args)]
      (dev-instance! {:args           args
                      :root           root
                      :task           task
                      :repository-dir repository-component-directory
                      :user-dir       (user/directory (into {} (System/getenv)) (System/getProperty "user.home"))}))
    (catch clojure.lang.ExceptionInfo e
      (when-not (::error (ex-data e))
        (throw e))
      (binding [*out* *err*]
        (println (c/red (ex-message e))))
      (u/exit 1))))
