(ns mage.dev-instance.edition
  "The options that decide what the backend of a dev instance runs: the edition, the licence token, and a
  Metabase config file that preseeds users and settings.

  The engine applies them around the configure steps of the components. [[configure]] runs before the first
  step, so every component can read the `:edition` key of the settings. [[resolve-token]] runs after the last
  step, so any component can supply the token's secret with [[supply-token]], whatever its place in the order."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]))

(set! *warn-on-reflection* true)

(def token-variables
  "For each token kind that `--token` accepts, other than `none`, the environment variable that holds its secret."
  (array-map "all-features"    "MBDEV_ALL_FEATURES_TOKEN"
             "starter-cloud"   "MBDEV_STARTER_CLOUD_TOKEN"
             "pro-cloud"       "MBDEV_PRO_CLOUD_TOKEN"
             "pro-self-hosted" "MBDEV_PRO_SELF_HOSTED_TOKEN"))

(def ^:private token-kinds
  (into ["none"] (keys token-variables)))

(def ^:private backend-token-variable
  "The variable in which a Metabase backend reads its licence token."
  "MB_PREMIUM_EMBEDDING_TOKEN")

(def option-specs
  "The `clojure.tools.cli` specs of the options. All of them are saved."
  [[nil "--edition EDITION" "up: the edition the backend and frontend run: oss or ee. Default: oss. Saved"
    :validate [#{"oss" "ee"} "must be oss or ee"]]
   [nil "--token KIND" (str "up: the licence token of an ee instance: " (str/join ", " token-kinds) ". The secret"
                            " of a kind is read from an environment variable: MBDEV_ALL_FEATURES_TOKEN for"
                            " all-features, and so on. Default: none. Saved")
    :validate [(set token-kinds) (str "must be one of " (str/join ", " token-kinds))]]
   [nil "--config-file PATH" (str "up: preseed users and settings from this Metabase config file. Only an ee"
                                  " backend whose licence token has the config-text-file feature reads it. A"
                                  " relative path is relative to the worktree. `none` stops using a saved one."
                                  " Saved")]])

(defn- config-file
  "The canonical path of the file that `--config-file` names, or nil when there is none. Throws when the path is
  not a file."
  [settings]
  (let [path (get-in settings [:options :config-file])]
    (when-not (contains? #{nil "none"} path)
      (let [file (fs/path (:root settings) path)]
        (when-not (and (not (str/blank? path)) (fs/regular-file? file))
          (throw (ex-info (str "--config-file: no file at " file ". Give the path of a Metabase config file, or"
                               " `none` to start without one.")
                          {})))
        (str (fs/canonicalize file))))))

(defn configure
  "Returns `settings` with the `:edition` key, \"oss\" or \"ee\", and with the instance's environment extended:
  `MB_EDITION`, and `MB_CONFIG_FILE_PATH` when the options name a config file. Throws, with a message for the
  user, when that file does not exist."
  [settings]
  (let [edition (get-in settings [:options :edition] "oss")
        file    (config-file settings)]
    (-> settings
        (assoc :edition edition)
        (update :env merge {"MB_EDITION" edition} (when file {"MB_CONFIG_FILE_PATH" file})))))

(defn token-kind
  "The kind of licence token the instance with `settings` needs: a key of [[token-variables]]. Nil when it needs
  none, because it runs OSS or because `--token` is `none` or not set."
  [settings]
  (let [kind (get-in settings [:options :token] "none")]
    (when (and (= "ee" (:edition settings)) (not= "none" kind))
      kind)))

(defn supply-token
  "Returns `settings` with `secret` as the secret of the instance's licence token. For the configure step of a
  component that finds the secret somewhere other than the environment. Call it only when [[token-kind]] is not
  nil; a secret supplied when the instance needs no token is dropped."
  [settings secret]
  (assoc-in settings [:secret-env backend-token-variable] secret))

(defn resolve-token
  "Returns `settings` with the secret of the licence token that the instance needs. A secret that a configure
  step supplied is kept. Otherwise the secret is the value, in `caller-env`, of the variable that
  [[token-variables]] gives for the token kind; throws, with a message for the user that names the variable,
  when it is unset or blank. Returns `settings` with no token secret when the instance needs none."
  [settings caller-env]
  (let [kind     (token-kind settings)
        supplied (get-in settings [:secret-env backend-token-variable])
        variable (get token-variables kind)
        secret   (when kind
                   (or (when-not (str/blank? supplied) supplied)
                       (when-not (str/blank? (get caller-env variable)) (get caller-env variable))))]
    (cond
      (nil? kind) (let [secrets (dissoc (:secret-env settings) backend-token-variable)]
                    (if (seq secrets)
                      (assoc settings :secret-env secrets)
                      (dissoc settings :secret-env)))
      secret      (supply-token settings secret)
      :else       (throw (ex-info (str "--token " kind " needs the licence token in the environment variable "
                                       variable ", which is not set. Set it, or run ee without a licence with"
                                       " --token none.")
                                  {})))))
