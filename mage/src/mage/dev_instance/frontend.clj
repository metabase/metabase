(ns mage.dev-instance.frontend
  "The frontend component of a dev instance: the frontend build, kept up to date while the instance runs.

  It has two modes. In `:hot` mode a dev server on a port of the instance serves the bundles and reloads the
  page after an edit; the page that the backend serves loads its scripts from `localhost`, so only a browser on
  this machine can use it. In `:disk` mode the bundles are written to disk and rebuilt after an edit, the backend
  serves them, and a page refresh picks up the edit.

  The mode is the `:frontend-mode` key of the settings. A component chooses the mode by setting that key in its
  configure step, which must run before this component's. When no component has set the key, the mode is the
  `--frontend-mode` option."
  (:require
   [babashka.fs :as fs]
   [mage.dev-instance.ports :as ports]
   [mage.dev-instance.process :as process]))

(set! *warn-on-reflection* true)

(def ^:private component-name "frontend")

(def ^:private modes #{:hot :disk})

(def variables-read
  "The variables of the instance's environment that the frontend build reads."
  #{"MB_EDITION" "MB_FRONTEND_DEV_PORT" "MB_FRONTEND_DEV_HOST" "MB_TEST_CUSTOM_DOMAINS"})

(defn- configure
  "Settles the mode. In hot mode, claims the dev server's port and puts it in the instance's environment, where
  the backend also reads it."
  [settings]
  (let [mode (or (:frontend-mode settings)
                 (keyword (get-in settings [:options :frontend-mode])))
        _    (when-not (modes mode)
               (throw (ex-info (str "the frontend mode is " (pr-str mode) ", and must be :hot or :disk") {})))
        port (ports/port settings :frontend-dev)]
    (cond-> (assoc settings :frontend-mode mode)
      (= :hot mode) (-> (ports/claim component-name {:dev-server port})
                        (assoc-in [:env "MB_FRONTEND_DEV_PORT"] (str port))))))

(defn- argv
  "The build command for the mode. The build-to-disk command is written out here, and not a script of
  `package.json`, so that it is the same on every branch."
  [settings]
  (case (:frontend-mode settings)
    :hot  ["bun" "run" "build-hot"]
    :disk ["bash" "-c" (str "rm -f target/cljs_dev/cljs.core.js && bun run build:cljs"
                            " && NODE_OPTIONS=--max-old-space-size=8192 WEBPACK_BUNDLE=development"
                            " bun x rspack --watch")]))

(defn- index-file
  "The page that the build writes and the backend serves."
  [settings]
  (fs/path (:root settings) "resources" "frontend_client" "index.html"))

(defn- dev-server-port [settings]
  (:dev-server (ports/claimed settings component-name)))

(defn- ready?
  "Whether the first build since the start has written the page, and in hot mode whether the dev server also
  listens on its port. Throws when the frontend has no process left, because it cannot become ready then."
  [{:keys [settings]}]
  (when (empty? (process/members settings component-name))
    (throw (ex-info (str "its process has exited. The reason is in " (process/log-file settings component-name))
                    {})))
  (boolean (and (fs/exists? (index-file settings))
                (if-let [port (dev-server-port settings)]
                  ;; The dev server listens on the address in MB_FRONTEND_DEV_HOST, so look for a listener
                  ;; on any address.
                  (not (ports/free? port))
                  true))))

(defn component
  "The frontend component. `overrides` replaces keys of the component; a test passes `:argv`, a function of the
  settings that returns a command to run in place of the build."
  ([] (component nil))
  ([overrides]
   (let [base (process/component
               (merge {:name       component-name
                       :argv       argv
                       :reads-env? variables-read
                       :configure  configure
                       :ready?     ready?
                       :options    [[nil "--frontend-mode MODE"
                                     (str "up: how the frontend is built: hot (a dev server that reloads the page;"
                                          " works only in a browser on this machine) or disk (the backend serves"
                                          " the built files; refresh the page after an edit). Saved")
                                     :default "hot"
                                     :validate [#{"hot" "disk"} "must be hot or disk"]]
                                    [nil "--no-frontend" "up: skip the frontend for this run. The same as --without frontend"
                                     :id :without
                                     :update-fn #(conj (or % []) component-name)]]}
                      overrides))]
     (assoc base
            ;; The page of an earlier build is removed, so that the page exists only once this build has
            ;; written it.
            :start  (fn [{:keys [settings] :as ctx}]
                      (fs/delete-if-exists (index-file settings))
                      ((:start base) ctx))
            :status (fn [{:keys [settings] :as ctx}]
                      (let [mode (:frontend-mode settings)
                            port (dev-server-port settings)]
                        (cond-> ((:status base) ctx)
                          mode (assoc :mode (name mode))
                          port (assoc :port port))))))))
