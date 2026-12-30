(ns mage.cljs
  "Compile or watch ClojureScript with `cljs_ts`."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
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
  "0.1.0")

(def ^:private release-repo "stasgavrylov/cljs-ts")

(defn platform
  "Returns the `cljs_ts` GitHub Release asset suffix for `os-name` and `os-arch`.
  Throws `ExceptionInfo` on unsupported platforms."
  [os-name os-arch]
  (let [os   (str/lower-case (or os-name ""))
        arch (str/lower-case (or os-arch ""))]
    (cond
      (and (str/includes? os "mac") (#{"aarch64" "arm64"} arch))
      "darwin-arm64"

      (and (str/includes? os "linux") (#{"amd64" "x86_64"} arch))
      "linux-x86_64"

      (and (str/includes? os "linux") (#{"aarch64" "arm64"} arch))
      "linux-arm64"

      :else
      (throw (ex-info (str "Unsupported platform for prebuilt cljs_ts binary: " os-name " / " os-arch)
                      {:os-name       os-name
                       :os-arch       os-arch
                       :mage/error    (str "No prebuilt cljs_ts binary for " os-name " (" os-arch
                                           "). Install cljs_ts on PATH or set CLJS_TS_BIN=/path/to/cljs_ts.")
                       :babashka/exit 1})))))

(defn parse-sha256sums
  "Parses a `SHA256SUMS.txt` file into a map of `{filename sha256-hex}`."
  [content]
  (into {}
        (keep (fn [line]
                (when-let [[_ digest filename] (re-matches #"^\s*([0-9a-fA-F]{64})\s+\*?(\S+)\s*$" line)]
                  [filename (str/lower-case digest)])))
        (str/split-lines (or content ""))))

(defn- sha256-file [path]
  (let [md  (MessageDigest/getInstance "SHA-256")
        buf (byte-array 65536)]
    (with-open [in (FileInputStream. (io/file path))]
      (loop []
        (let [n (.read in buf)]
          (when (pos? n)
            (.update md buf 0 n)
            (recur)))))
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest md)))))

(defn parse-version
  "Extracts the semantic version from `cljs_ts --version` output, or `nil` if unrecognized."
  [output]
  (second (re-find #"cljs_ts\s+([0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9._-]+)?)" (or output ""))))

(defn- installed-version [bin-path]
  (try
    (let [{:keys [exit out]} (p/sh {:continue true} (str bin-path) "--version")]
      (when (zero? exit)
        (parse-version out)))
    (catch Exception _
      nil)))

(defn- curl-download! [url dest]
  (let [{:keys [exit err]} (p/sh {:continue true} "curl" "-fsSL" url "-o" (str dest))]
    (when-not (zero? exit)
      (throw (ex-info (str "Failed to download " url)
                      {:url           url
                       :exit          exit
                       :stderr        err
                       :mage/error    (str "Failed to download " url " (curl exit " exit "): "
                                           (str/trim (str err)))
                       :babashka/exit 1})))))

(defn- verify-sha256! [tarball sums-file asset tag]
  (let [sums     (parse-sha256sums (slurp sums-file))
        expected (get sums asset)
        actual   (sha256-file tarball)]
    (when-not expected
      (throw (ex-info (str "Asset not found in SHA256SUMS.txt: " asset)
                      {:asset         asset
                       :mage/error    (str "SHA256SUMS.txt for " tag " did not list " asset ".")
                       :babashka/exit 1})))
    (when-not (= expected actual)
      (throw (ex-info (str "SHA-256 mismatch for " asset)
                      {:asset         asset
                       :expected      expected
                       :actual        actual
                       :mage/error    (str "SHA-256 verification failed for " asset
                                           " (expected " expected ", got " actual ").")
                       :babashka/exit 1})))))

(defn- extract-binary! [tarball tmp-dir asset]
  (let [{:keys [exit err]} (p/sh {:continue true} "tar" "-xzf" (str tarball) "-C" (str tmp-dir) "cljs_ts")
        extracted          (fs/file tmp-dir "cljs_ts")]
    (when-not (zero? exit)
      (throw (ex-info (str "Failed to extract " asset)
                      {:asset         asset
                       :exit          exit
                       :stderr        err
                       :mage/error    (str "tar extraction failed for " asset ": " (str/trim (str err)))
                       :babashka/exit 1})))
    (when-not (fs/regular-file? extracted)
      (throw (ex-info "Archive did not contain cljs_ts binary"
                      {:asset         asset
                       :mage/error    (str "Expected `cljs_ts` inside " asset ", but it was missing.")
                       :babashka/exit 1})))
    extracted))

(defn- move-executable! [src dest]
  (io/make-parents (io/file dest))
  (try
    (fs/move src dest {:replace-existing true :atomic-move true})
    (catch Exception _
      (fs/move src dest {:replace-existing true})))
  (fs/set-posix-file-permissions dest "rwxr-xr-x")
  (str dest))

(defn- download-release! [dest-path version]
  (let [plat     (platform (System/getProperty "os.name") (System/getProperty "os.arch"))
        tag      (str "v" version)
        asset    (str "cljs-ts-" tag "-" plat ".tar.gz")
        base-url (str "https://github.com/" release-repo "/releases/download/" tag)
        tmp-dir  (fs/create-temp-dir {:prefix "cljs-ts-download-"})]
    (try
      (let [tarball   (fs/file tmp-dir asset)
            sums-file (fs/file tmp-dir "SHA256SUMS.txt")]
        (println (c/blue (str "Downloading cljs_ts " tag " (" plat ") into " dest-path "...")))
        (curl-download! (str base-url "/" asset) tarball)
        (curl-download! (str base-url "/SHA256SUMS.txt") sums-file)
        (verify-sha256! tarball sums-file asset tag)
        (-> (extract-binary! tarball tmp-dir asset)
            (move-executable! dest-path)))
      (finally
        (fs/delete-tree tmp-dir)))))

(defn- check-env-bin [raw-bin]
  (let [env-bin (str/trim (str raw-bin))]
    (if (and (seq env-bin) (fs/regular-file? env-bin) (fs/executable? env-bin))
      env-bin
      (throw (ex-info (str "CLJS_TS_BIN is not an executable file: " (pr-str raw-bin))
                      {:cljs-ts-bin   raw-bin
                       :mage/error    (str "CLJS_TS_BIN points to " (pr-str raw-bin)
                                           ", which does not exist or is not executable.")
                       :babashka/exit 1})))))

(defn- canonical-path-str [p]
  (try
    (str (fs/canonicalize p))
    (catch Exception _
      (str (fs/normalize (fs/absolutize p))))))

(defn- same-file? [a b]
  (= (canonical-path-str a) (canonical-path-str b)))

(defn resolve-binary!
  "Resolves the `cljs_ts` executable path in precedence order:
  1. `CLJS_TS_BIN` environment variable (fails fast if set and empty or not executable).
  2. External `cljs_ts` on `PATH` (picks up `mise`-installed binaries automatically; excludes managed `./bin/cljs_ts`).
  3. Local `./bin/cljs_ts` cache, auto-downloaded and SHA-256 verified from GitHub Releases when missing or mismatched."
  ([] (resolve-binary! {}))
  ([{:keys [env which-fn local-bin version download-fn]
     :or   {env         (u/env)
            which-fn    fs/which
            local-bin   (str (fs/path u/project-root-directory "bin" "cljs_ts"))
            download-fn download-release!}}]
   (if (contains? env "CLJS_TS_BIN")
     (check-env-bin (get env "CLJS_TS_BIN"))
     (let [target-ver  (or version
                           (some-> (get env "CLJS_TS_VERSION") str/trim not-empty)
                           default-release-version)
           on-path     (some-> (which-fn "cljs_ts") str)
           external?   (and on-path (not (same-file? on-path local-bin)))]
       (if external?
         on-path
         (if (and (fs/regular-file? local-bin)
                  (fs/executable? local-bin)
                  (= target-ver (installed-version local-bin)))
           (str local-bin)
           (download-fn (str local-bin) target-ver)))))))

(defn- out-dir [project-dir action out-opt]
  (let [raw (or (some-> out-opt str/trim not-empty)
                (case action
                  "release" "target/cljs_release"
                  "test"    "target/cljs_test"
                  "target/cljs_dev"))]
    (if (fs/absolute? raw)
      raw
      (str (fs/path project-dir raw)))))

(defn- validate-args! [action {:keys [no-dts dts-out poll-ms debounce-ms max-cycles]}]
  (when-not (#{"compile" "release" "watch" "test"} action)
    (throw (ex-info (str "Unknown action: " action)
                    {:action        action
                     :mage/error    (str "Unknown action '" action "'. Expected one of: compile, release, watch, test.")
                     :babashka/exit 1})))
  (when (and no-dts dts-out)
    (throw (ex-info "--no-dts and --dts-out cannot be used together"
                    {:mage/error    "--no-dts and --dts-out cannot be used together."
                     :babashka/exit 1})))
  (when (and (not= action "watch")
             (or (some? poll-ms) (some? debounce-ms) (some? max-cycles)))
    (throw (ex-info "--poll-ms, --debounce-ms, and --max-cycles are only valid with `watch`"
                    {:action        action
                     :mage/error    (str "--poll-ms, --debounce-ms, and --max-cycles are only valid with "
                                         "`./bin/mage cljs watch`.")
                     :babashka/exit 1})))
  (doseq [[flag v] [["--poll-ms" poll-ms] ["--debounce-ms" debounce-ms] ["--max-cycles" max-cycles]]
          :when (and (some? v) (neg? (long v)))]
    (throw (ex-info (str flag " must be non-negative")
                    {:flag          flag
                     :value         v
                     :mage/error    (str flag " must be a non-negative integer, got: " v)
                     :babashka/exit 1}))))

(defn cli-args
  "Returns the CLI argument vector for `cljs_ts` from a `mage cljs` `action` (`compile`, `release`, `watch`, or `test`)
  and parsed `options`. Throws `ExceptionInfo` on invalid actions or incompatible flags."
  [action {:keys [project-dir build out no-dts dts-out no-source-map timings poll-ms debounce-ms max-cycles]
           :or   {project-dir u/project-root-directory}
           :as   opts}]
  (validate-args! action opts)
  (let [test?      (= action "test")
        subcmd     (if (= action "watch") "watch" "compile")
        build-id   (or (some-> build str/trim not-empty)
                       (if test? "test" "app"))
        mode       (if (= action "release") "release" "dev")
        dest       (out-dir project-dir action out)
        skip-dts?  (or no-dts (and test? (nil? dts-out)))
        skip-maps? (or no-source-map test?)]
    (cond-> [subcmd
             "--project" (str project-dir)
             "--build"   (str build-id)
             "--mode"    mode
             "--out"     dest
             (if skip-maps? "--no-source-map" "--source-map")]
      skip-dts?           (conj "--no-dts")
      dts-out             (conj "--dts-out" (str dts-out))
      timings             (conj "--timings")
      (some? poll-ms)     (conj "--poll-ms" (str poll-ms))
      (some? debounce-ms) (conj "--debounce-ms" (str debounce-ms))
      (some? max-cycles)  (conj "--max-cycles" (str max-cycles)))))

(defn- resolve-for-clean [p]
  (let [abs (fs/normalize (fs/absolutize p))]
    (if (fs/exists? abs)
      (fs/canonicalize abs)
      (if-let [parent (fs/parent abs)]
        (if (fs/exists? parent)
          (fs/path (fs/canonicalize parent) (fs/file-name abs))
          abs)
        abs))))

(defn clean-out-dir!
  "Safely clears `dest` only when it is not a protected directory (repository root, any of its ancestors, or `target/`)
  and either resolves to a subdirectory inside `<project-dir>/target/` or already contains `.cljs-ts-manifest.txt`.
  Throws `ExceptionInfo` otherwise."
  [project-dir dest]
  (let [canon-root   (fs/canonicalize project-dir)
        target-dir   (fs/path canon-root "target")
        resolved-out (resolve-for-clean dest)
        protected?   (or (fs/starts-with? canon-root resolved-out)
                         (= resolved-out target-dir))
        in-target?   (and (fs/starts-with? resolved-out target-dir)
                          (not= resolved-out target-dir))
        owned?       (fs/regular-file? (fs/path resolved-out ".cljs-ts-manifest.txt"))]
    (when-not (and (not protected?) (or in-target? owned?))
      (throw (ex-info (str "Refusing to clean unverified output directory: " dest)
                      {:out-dir       dest
                       :resolved-out  (str resolved-out)
                       :mage/error    (str "Refusing to --clean '" dest
                                           "': only target/* or manifest-owned custom dirs may be cleaned.")
                       :babashka/exit 1})))
    (when (fs/exists? resolved-out)
      (fs/delete-tree resolved-out))
    (fs/create-dirs resolved-out)))

(defn- run-node-tests! [project-dir dest]
  (let [runner            (str (fs/path dest "node-test-runner.js"))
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
  "Runs `./bin/mage cljs <compile|release|watch|test> [options]`."
  [{:keys [arguments options]}]
  (let [action      (first arguments)
        project-dir u/project-root-directory
        opts        (assoc options :project-dir project-dir)
        args        (cli-args action opts)
        dest        (out-dir project-dir action (:out options))
        bin         (resolve-binary!)]
    (when (:clean options)
      (clean-out-dir! project-dir dest))
    ;; Use `p/shell` directly instead of `mage.shell/sh*` so long-running `watch` sessions
    ;; inherit stdio without buffering output or hitting `mage.shell`'s 15-minute timeout.
    (let [{:keys [exit]} (apply p/shell {:dir project-dir :continue true} bin args)]
      (when-not (zero? exit)
        (u/exit exit)))
    (when (= action "test")
      (run-node-tests! project-dir dest))))
