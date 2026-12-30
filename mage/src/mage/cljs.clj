(ns mage.cljs
  "Compile, watch, or test ClojureScript with `cljs_ts`."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [mage.color :as c]
   [mage.util :as u])
  (:import
   (java.io FileInputStream)
   (java.security MessageDigest)))

(set! *warn-on-reflection* true)

(def ^:private default-release-version
  "Pinned `cljs_ts` release version used when auto-downloading into `./bin/cljs_ts`."
  "0.1.1")

(def ^:private release-repo "stasgavrylov/cljs-ts")

(def ^:private semver-pattern
  #"^[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9._-]+)?$")

(def ^:private pinned-release-digests
  "Committed per-platform SHA-256 digests for pinned `cljs_ts` releases."
  {"0.1.1"
   {"darwin-arm64" {:tarball "e0df24aafa09a82ff1e213b111589b4d95c1e1ef7d62a4c67a3f06ffffe72d93"
                    :binary  "09730930df0ed4b738ad41400e27a88fbc4bc17b2451bbe1b935e71524d13065"}
    "linux-x86_64" {:tarball "faa62ac04758121f621c36efc7994e6e1db741d73b123d7689a5debeec5f63a8"
                    :binary  "8fe2f1898b56b28b8636e6dcccd92f6f6131850af101831605dc6911286f5fa3"}
    "linux-arm64"  {:tarball "edeb6f712a9fbb079b8fdf90e713f8cebf20ea285bb639ae1ea6c0ac6adb0044"
                    :binary  "923a1c8ccbab9e79e25a4149d024168f21cfadf627e2b3043eb4c9fb97297928"}}})

(defn- unsupported-platform-error [os-name os-arch]
  (ex-info (str "Unsupported platform for prebuilt cljs_ts binary: " os-name " / " os-arch)
           {::os-name      os-name
            ::os-arch      os-arch
            :mage/error    (str "No prebuilt cljs_ts binary for " os-name " (" os-arch
                                "). Install cljs_ts on PATH or set CLJS_TS_BIN=/path/to/cljs_ts.")
            :babashka/exit 1}))

(defn platform
  "Returns the `cljs_ts` GitHub Release asset suffix string for `os-name` and `os-arch`.
  Throws `ExceptionInfo` (`:babashka/exit 1`) on unsupported OS/architecture pairs."
  [os-name os-arch]
  (let [os   (str/lower-case (or os-name ""))
        arch (str/lower-case (or os-arch ""))]
    (cond
      (and (str/includes? os "mac") (#{"aarch64" "arm64"} arch))   "darwin-arm64"
      (and (str/includes? os "linux") (#{"amd64" "x86_64"} arch))  "linux-x86_64"
      (and (str/includes? os "linux") (#{"aarch64" "arm64"} arch)) "linux-arm64"
      :else (throw (unsupported-platform-error os-name os-arch)))))

(defn sha256sums
  "Returns a `{filename lowercase-sha256-hex}` map parsed from `content` (a `SHA256SUMS.txt` string).
  Treats `nil` as empty and ignores blank or malformed lines."
  [content]
  (into {}
        (keep (fn [line]
                (when-let [[_ digest filename] (re-matches #"^\s*([0-9a-fA-F]{64})\s+\*?(\S+)\s*$" line)]
                  [filename (str/lower-case digest)])))
        (str/split-lines (or content ""))))

(defn- sha256-file [path]
  (let [message-digest (MessageDigest/getInstance "SHA-256")
        buffer         (byte-array 65536)]
    (with-open [in (FileInputStream. (io/file path))]
      (loop []
        (let [n (.read in buffer)]
          (when (pos? n)
            (.update message-digest buffer 0 n)
            (recur)))))
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest message-digest)))))

(defn version-from-output
  "Returns the semantic version string from `cljs_ts --version` `output`, or `nil` if unrecognized."
  [output]
  (second (re-find #"cljs_ts\s+([0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9._-]+)?)" (or output ""))))

(defn- installed-version [bin-path]
  (try
    (let [{:keys [exit out]} (p/sh {:continue true} (str bin-path) "--version")]
      (when (zero? exit)
        (version-from-output out)))
    (catch Exception _
      nil)))

(defn- validate-version [version]
  (when-not (and (string? version) (re-matches semver-pattern version))
    (throw (ex-info (str "Invalid cljs_ts version: " (pr-str version))
                    {::version      version
                     :mage/error    (str "Invalid CLJS_TS_VERSION " (pr-str version)
                                         ". Expected semantic version such as 0.1.0.")
                     :babashka/exit 1})))
  version)

(defn- curl-download! [url destination]
  (let [{:keys [exit err]} (p/sh {:continue true}
                                 "curl" "-fsSL"
                                 "--connect-timeout" "15"
                                 "--max-time" "120"
                                 "--retry" "3"
                                 "--retry-delay" "1"
                                 url "-o" (str destination))]
    (when-not (zero? exit)
      (throw (ex-info (str "Failed to download " url)
                      {::url          url
                       ::exit         exit
                       ::stderr       err
                       :mage/error    (str "Failed to download " url " (curl exit " exit "): "
                                           (str/trim (str err)))
                       :babashka/exit 1})))))

(defn- assert-sha256 [path expected label]
  (let [actual (sha256-file path)]
    (when-not (= expected actual)
      (throw (ex-info (str "SHA-256 mismatch for " label)
                      {::asset        label
                       ::expected     expected
                       ::actual       actual
                       :mage/error    (str "SHA-256 verification failed for " label
                                           " (expected " expected ", got " actual ").")
                       :babashka/exit 1})))))

(defn- verify-sha256 [tarball sums-file asset tag]
  (let [expected (get (sha256sums (slurp sums-file)) asset)]
    (when-not expected
      (throw (ex-info (str "Asset not found in SHA256SUMS.txt: " asset)
                      {::asset        asset
                       :mage/error    (str "SHA256SUMS.txt for " tag " did not list " asset ".")
                       :babashka/exit 1})))
    (assert-sha256 tarball expected asset)))

(defn- extract-binary! [tarball tmp-dir asset]
  (let [{:keys [exit err]} (p/sh {:continue true} "tar" "-xzf" (str tarball) "-C" (str tmp-dir) "cljs_ts")
        extracted          (fs/file tmp-dir "cljs_ts")]
    (when-not (zero? exit)
      (throw (ex-info (str "Failed to extract " asset)
                      {::asset        asset
                       ::exit         exit
                       ::stderr       err
                       :mage/error    (str "tar extraction failed for " asset ": " (str/trim (str err)))
                       :babashka/exit 1})))
    (when-not (fs/regular-file? extracted)
      (throw (ex-info "Archive did not contain cljs_ts binary"
                      {::asset        asset
                       :mage/error    (str "Expected `cljs_ts` inside " asset ", but it was missing.")
                       :babashka/exit 1})))
    extracted))

(defn- install-executable! [source destination]
  (io/make-parents (io/file destination))
  (let [parent (fs/parent (fs/absolutize destination))
        staged (fs/create-temp-file {:dir parent :prefix ".cljs_ts.tmp."})]
    (try
      (fs/copy source staged {:replace-existing true})
      (fs/set-posix-file-permissions staged "rwxr-xr-x")
      (try
        (fs/move staged destination {:replace-existing true :atomic-move true})
        (catch Exception _
          (fs/move staged destination {:replace-existing true})))
      (str destination)
      (finally
        (fs/delete-if-exists staged)))))

(defn- verify-downloaded-archive [tarball asset tag base-url tmp-dir pinned download-file-fn]
  (if-let [expected-tarball (:tarball pinned)]
    (assert-sha256 tarball expected-tarball asset)
    (let [sums-file (fs/file tmp-dir "SHA256SUMS.txt")]
      (download-file-fn (str base-url "/SHA256SUMS.txt") sums-file)
      (verify-sha256 tarball sums-file asset tag))))

(defn download-release!
  "Downloads, verifies, extracts, and atomically installs `cljs_ts` `version` into `dest-path`.
  Uses committed SHA-256 digests when `version` is pinned, otherwise verifies against release `SHA256SUMS.txt`.
  Returns `dest-path` as a string or throws `ExceptionInfo` (`:babashka/exit 1`) on failure."
  ([dest-path version] (download-release! dest-path version {}))
  ([dest-path version {:keys [platform-suffix download-file-fn]
                       :or   {download-file-fn curl-download!}}]
   (let [version         (validate-version version)
         platform-suffix (or platform-suffix
                             (platform (System/getProperty "os.name") (System/getProperty "os.arch")))
         tag             (str "v" version)
         asset           (str "cljs-ts-" tag "-" platform-suffix ".tar.gz")
         base-url        (str "https://github.com/" release-repo "/releases/download/" tag)
         pinned          (get-in pinned-release-digests [version platform-suffix])
         tmp-dir         (fs/create-temp-dir {:prefix "cljs-ts-download-"})]
     (try
       (let [tarball (fs/file tmp-dir asset)]
         (println (c/blue (str "Downloading cljs_ts " tag " (" platform-suffix ") into " dest-path "...")))
         (download-file-fn (str base-url "/" asset) tarball)
         (verify-downloaded-archive tarball asset tag base-url tmp-dir pinned download-file-fn)
         (let [extracted (extract-binary! tarball tmp-dir asset)]
           (when-let [expected-binary (:binary pinned)]
             (assert-sha256 extracted expected-binary (str asset " (cljs_ts)")))
           (install-executable! extracted dest-path)))
       (finally
         (fs/delete-tree tmp-dir))))))

(defn- check-env-bin [raw-bin]
  (let [env-bin (str/trim (str raw-bin))]
    (if (and (seq env-bin) (fs/regular-file? env-bin) (fs/executable? env-bin))
      env-bin
      (throw (ex-info (str "CLJS_TS_BIN is not an executable file: " (pr-str raw-bin))
                      {::cljs-ts-bin  raw-bin
                       :mage/error    (str "CLJS_TS_BIN points to " (pr-str raw-bin)
                                           ", which does not exist or is not executable.")
                       :babashka/exit 1})))))

(defn- canonical-path-str [path]
  (try
    (str (fs/canonicalize path))
    (catch Exception _
      (str (fs/normalize (fs/absolutize path))))))

(defn- same-file? [a b]
  (= (canonical-path-str a) (canonical-path-str b)))

(defn- current-platform-or-nil []
  (try
    (platform (System/getProperty "os.name") (System/getProperty "os.arch"))
    (catch Exception _
      nil)))

(defn- valid-managed-binary? [local-bin target-version platform-suffix]
  (and (fs/regular-file? local-bin)
       (fs/executable? local-bin)
       (if-let [expected-binary (get-in pinned-release-digests [target-version platform-suffix :binary])]
         (= expected-binary (sha256-file local-bin))
         (= target-version (installed-version local-bin)))))

(defn- matching-external-binary [which-fn local-bin target-version]
  (when-let [on-path (some-> (which-fn "cljs_ts") str)]
    (when (and (not (same-file? on-path local-bin))
               (= target-version (installed-version on-path)))
      on-path)))

(defn resolve-binary!
  "Resolves and returns the `cljs_ts` executable path string in precedence order:
  1. `CLJS_TS_BIN` environment variable (explicit override; throws `ExceptionInfo` if invalid).
  2. External `cljs_ts` on `PATH` whose `--version` matches target version (`:version`, `CLJS_TS_VERSION`, or `0.1.1`).
  3. Managed `./bin/cljs_ts` verified by committed SHA-256 digest (or `--version` for unpinned overrides),
     auto-downloaded when missing or mismatched.

  Accepts optional map keys `:env`, `:which-fn`, `:local-bin`, `:version`, `:platform-suffix`, and `:download-fn`.
  Throws `ExceptionInfo` (`:babashka/exit 1`) when `CLJS_TS_BIN`, version, platform, or download verification fails."
  ([] (resolve-binary! {}))
  ([{:keys [env which-fn local-bin version platform-suffix download-fn]
     :or   {env         (u/env)
            which-fn    fs/which
            local-bin   (str (fs/path u/project-root-directory "bin" "cljs_ts"))
            download-fn download-release!}}]
   (if (contains? env "CLJS_TS_BIN")
     (check-env-bin (get env "CLJS_TS_BIN"))
     (let [target-version  (validate-version (or version
                                                 (some-> (get env "CLJS_TS_VERSION") str/trim not-empty)
                                                 default-release-version))
           platform-suffix (or platform-suffix (current-platform-or-nil))]
       (or (matching-external-binary which-fn local-bin target-version)
           (if (valid-managed-binary? local-bin target-version platform-suffix)
             (str local-bin)
             (download-fn (str local-bin) target-version)))))))

(defn- step-path-component [current segment]
  (cond
    (= segment ".")
    current

    (= segment "..")
    (let [resolved (if (fs/exists? current) (fs/canonicalize current) current)]
      (or (fs/parent resolved) resolved))

    :else
    (let [next-path (fs/path current segment)]
      (if (fs/exists? next-path)
        (fs/canonicalize next-path)
        next-path))))

(defn- resolve-destination-path [path]
  (let [absolute-path (fs/absolutize path)
        root          (fs/root absolute-path)
        start         (if (fs/exists? root) (fs/canonicalize root) root)]
    (reduce step-path-component start (map str (seq absolute-path)))))

(defn- out-dir [project-dir action out-opt]
  (let [raw (or (some-> out-opt str/trim not-empty)
                (case action
                  "release" "target/cljs_release"
                  "test"    "target/cljs_test"
                  "target/cljs_dev"))]
    (str (resolve-destination-path (if (fs/absolute? raw)
                                     raw
                                     (fs/path project-dir raw))))))

(defn- validate-watch-options [action {:keys [poll-ms debounce-ms max-cycles]}]
  (when (and (not= action "watch")
             (or (some? poll-ms) (some? debounce-ms) (some? max-cycles)))
    (throw (ex-info "--poll-ms, --debounce-ms, and --max-cycles are only valid with `watch`"
                    {::action       action
                     :mage/error    (str "--poll-ms, --debounce-ms, and --max-cycles are only valid with "
                                         "`./bin/mage cljs watch`.")
                     :babashka/exit 1})))
  (doseq [[flag value] [["--poll-ms" poll-ms] ["--debounce-ms" debounce-ms] ["--max-cycles" max-cycles]]
          :when (and (some? value) (neg? (long value)))]
    (throw (ex-info (str flag " must be non-negative")
                    {::flag         flag
                     ::value        value
                     :mage/error    (str flag " must be a non-negative integer, got: " value)
                     :babashka/exit 1}))))

(defn- validate-args [action {:keys [no-dts dts-out] :as opts}]
  (when-not (#{"compile" "release" "watch" "test"} action)
    (throw (ex-info (str "Unknown action: " action)
                    {::action       action
                     :mage/error    (str "Unknown action '" action "'. Expected one of: compile, release, watch, test.")
                     :babashka/exit 1})))
  (when (and no-dts dts-out)
    (throw (ex-info "--no-dts and --dts-out cannot be used together"
                    {:mage/error    "--no-dts and --dts-out cannot be used together."
                     :babashka/exit 1})))
  (validate-watch-options action opts))

(defn- validate-test-build [project-dir action build-id]
  (when (= action "test")
    (let [manifest (fs/file project-dir "shadow-cljs.edn")]
      (when (fs/regular-file? manifest)
        (let [builds (try (:builds (edn/read-string (slurp manifest))) (catch Exception _ nil))
              target (get-in builds [(keyword build-id) :target])]
          (when (and (some? target) (not= :node-test target))
            (throw (ex-info (str "Build :" build-id " is not a :node-test target")
                            {::build        build-id
                             ::target       target
                             :mage/error    (str "Build :" build-id " has target " target
                                                 ", not :node-test; cannot run with `./bin/mage cljs test`.")
                             :babashka/exit 1}))))))))

(defn- optional-cli-flags [{:keys [dts-out timings poll-ms debounce-ms max-cycles]} skip-dts?]
  (cond-> []
    skip-dts?           (conj "--no-dts")
    dts-out             (conj "--dts-out" (str dts-out))
    timings             (conj "--timings")
    (some? poll-ms)     (conj "--poll-ms" (str poll-ms))
    (some? debounce-ms) (conj "--debounce-ms" (str debounce-ms))
    (some? max-cycles)  (conj "--max-cycles" (str max-cycles))))

(defn cli-args
  "Returns the CLI argument vector for `cljs_ts` from `action` (`compile`, `release`, `watch`, or `test`)
  and parsed `options`. Resolves `--out` consistently with [[clean-out-dir!]].
  Throws `ExceptionInfo` (`:babashka/exit 1`) on invalid actions, incompatible flags, or non-test builds."
  [action {:keys [project-dir build out no-dts dts-out no-source-map]
           :or   {project-dir u/project-root-directory}
           :as   opts}]
  (validate-args action opts)
  (let [test?      (= action "test")
        subcommand (if (= action "watch") "watch" "compile")
        build-id   (or (some-> build str/trim not-empty) (if test? "test" "app"))
        mode       (if (= action "release") "release" "dev")
        dest       (out-dir project-dir action out)
        skip-dts?  (or no-dts (and test? (nil? dts-out)))
        skip-maps? (or no-source-map test?)]
    (validate-test-build project-dir action build-id)
    (into [subcommand "--project" (str project-dir) "--build" (str build-id)
           "--mode" mode "--out" dest (if skip-maps? "--no-source-map" "--source-map")]
          (optional-cli-flags opts skip-dts?))))

(defn- canonical-target-dir [canon-root]
  (let [raw-target (fs/path canon-root "target")]
    (if (fs/exists? raw-target)
      (fs/canonicalize raw-target)
      raw-target)))

(defn- validate-clean-target [project-dir destination]
  (let [canon-root   (fs/canonicalize project-dir)
        target-dir   (canonical-target-dir canon-root)
        resolved-out (resolve-destination-path destination)
        protected?   (or (fs/starts-with? canon-root resolved-out) (= resolved-out target-dir))
        in-target?   (and (fs/starts-with? resolved-out target-dir) (not= resolved-out target-dir))
        owned?       (fs/regular-file? (fs/path resolved-out ".cljs-ts-manifest.txt"))]
    (when-not (and (not protected?) (or in-target? owned?))
      (throw (ex-info (str "Refusing to clean unverified output directory: " destination)
                      {::out-dir      destination
                       ::resolved-out (str resolved-out)
                       :mage/error    (str "Refusing to --clean '" destination
                                           "': only target/* or manifest-owned custom dirs may be cleaned.")
                       :babashka/exit 1})))
    resolved-out))

(defn clean-out-dir!
  "Safely deletes and recreates `destination` only when it resolves to a subdirectory inside `<project-dir>/target/`
  or a directory containing `.cljs-ts-manifest.txt`, and is never the repository root, an ancestor, or `target/`.
  Creates `destination` if absent and returns the resolved path string. Throws `ExceptionInfo` if unsafe."
  [project-dir destination]
  (let [resolved-out (validate-clean-target project-dir destination)]
    (when (fs/exists? resolved-out {:nofollow-links true})
      (if (fs/sym-link? resolved-out)
        (fs/delete resolved-out)
        (fs/delete-tree resolved-out)))
    (fs/create-dirs resolved-out)
    (str resolved-out)))

(defn- run-node-tests! [project-dir destination]
  (let [runner            (str (fs/path destination "node-test-runner.js"))
        node-modules      (str (fs/path project-dir "node_modules"))
        current-node-path (get (u/env) "NODE_PATH")
        node-path         (if (seq current-node-path)
                            (str node-modules java.io.File/pathSeparator current-node-path)
                            node-modules)
        {:keys [exit]}    (p/shell {:dir       project-dir
                                    :extra-env {"NODE_PATH" node-path}
                                    :continue  true}
                                   "node" runner)]
    (when-not (zero? exit)
      (u/exit exit))))

(defn run!
  "Executes `./bin/mage cljs <compile|release|watch|test> [options]` from a parsed Mage task map
  `{:keys [arguments options]}` (optional `:project-dir` and `:bin` overrides for testing).
  Optionally cleans the validated output directory, runs `cljs_ts`, and runs `node-test-runner.js` for `test`.
  Returns `nil` on success, exits via [[mage.util/exit]] on non-zero child status, or throws `ExceptionInfo`."
  [{:keys [arguments options project-dir bin]
    :or   {project-dir u/project-root-directory}}]
  (let [action      (first arguments)
        opts        (assoc options :project-dir project-dir)
        args        (cli-args action opts)
        destination (out-dir project-dir action (:out options))
        binary      (or bin (resolve-binary!))]
    (when (:clean options)
      (clean-out-dir! project-dir destination))
    ;; Use `p/shell` directly instead of `mage.shell/sh*` so long-running `watch` sessions
    ;; inherit stdio without buffering output or hitting `mage.shell`'s 15-minute timeout.
    (let [{:keys [exit]} (apply p/shell {:dir project-dir :continue true} binary args)]
      (when-not (zero? exit)
        (u/exit exit)))
    (when (= action "test")
      (run-node-tests! project-dir destination))))
