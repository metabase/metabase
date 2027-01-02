(ns mage.cljs
  "Compile, watch, or test ClojureScript with `cljs_ts`."
  (:refer-clojure :exclude [run!])
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [mage.color :as c]
   [mage.util :as u])
  (:import
   (java.io FileInputStream IOException)
   (java.security MessageDigest)))

(set! *warn-on-reflection* true)

(def ^:private default-release-version
  "Pinned `cljs_ts` release version used when auto-downloading managed binaries."
  "0.1.6")

(def ^:private release-repo "stasgavrylov/cljs-ts")

(def ^:private semver-pattern
  #"^[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9._-]+)?$")

(def ^:private sha256-pattern
  #"^[0-9a-fA-F]{64}$")

(def ^:private pinned-release-digests
  "Committed per-platform SHA-256 digests for pinned `cljs_ts` releases."
  {"0.1.6"
   {"darwin-arm64"  {::tarball "90873a30785a4fd487190ff8a68dc704da64a7fe51845c0a7f9d187651aa29c6"
                     ::binary  "a4b82bcab453b4b92db72dc71170627052d7a765602d1d02d785047c21d5da84"}
    "darwin-x86_64" {::tarball "5a34c17928aa6e1b0ffb448a8972116c69431c3846889b29bb74118b9bfec754"
                     ::binary  "24c7206fc70e563c6ac571d8cd3fc005e4fae2625506d05067ff46cd5ad28091"}
    "linux-x86_64"  {::tarball "28c2624517bb883b96036af7be86d8bdde01b3955cc9909fb2ef5684b0a9bffb"
                     ::binary  "abb2c346ba886c5fbf068ed558fb6a52dee9115ff079e816cff4e0717788e4cc"}
    "linux-arm64"   {::tarball "877b4bc93b224d9c53361ec637b01a5dd1a0822dbf872258384864f858aa7211"
                     ::binary  "9aceef7cb8b9fdcf1794a2c677e8f0b28d0ed14ca506ff50c64f8ca4c561bca2"}}})

(defn- unsupported-platform-error [os-name os-arch]
  (ex-info (str "Unsupported platform for prebuilt cljs_ts binary: " os-name " / " os-arch)
           {::os-name      os-name
            ::os-arch      os-arch
            :mage/error    (str "No prebuilt cljs_ts binary for " os-name " (" os-arch
                                "). Set CLJS_TS_BIN=/path/to/cljs_ts.")
            :babashka/exit 1}))

(defn platform
  "Returns the `cljs_ts` GitHub Release asset suffix string for `os-name` and `os-arch`.
  Throws `ExceptionInfo` (`:babashka/exit 1`) on unsupported OS/architecture pairs."
  [os-name os-arch]
  (let [os   (str/lower-case (or os-name ""))
        arch (str/lower-case (or os-arch ""))]
    (cond
      (and (str/includes? os "mac") (#{"aarch64" "arm64"} arch))   "darwin-arm64"
      (and (str/includes? os "mac") (#{"amd64" "x86_64"} arch))    "darwin-x86_64"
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
    (with-open [in (FileInputStream. (fs/file path))]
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

(defn- validate-version [version]
  (when-not (and (string? version) (re-matches semver-pattern version))
    (throw (ex-info (str "Invalid cljs_ts version: " (pr-str version))
                    {::version      version
                     :mage/error    (str "Invalid CLJS_TS_VERSION " (pr-str version)
                                         ". Expected semantic version such as 0.1.6.")
                     :babashka/exit 1})))
  version)

(defn- validate-expected-sha256 [raw-sha version]
  (let [trimmed (some-> raw-sha str str/trim not-empty)]
    (when-not (and trimmed (re-matches sha256-pattern trimmed))
      (throw (ex-info (str "Unpinned cljs_ts version requires explicit SHA-256: " version)
                      {::version      version
                       ::sha256       raw-sha
                       :mage/error    (str "Unpinned CLJS_TS_VERSION " (pr-str version)
                                           " requires CLJS_TS_SHA256=<64-hex-sha256-of-cljs_ts-binary>"
                                           " (or set CLJS_TS_BIN=/path/to/cljs_ts).")
                       :babashka/exit 1})))
    (str/lower-case trimmed)))

(defn- curl-download! [url destination]
  (let [{:keys [exit err]} (p/sh {:continue true}
                                 "curl" "-fsSL"
                                 "--proto" "=https"
                                 "--proto-redir" "=https"
                                 "--tlsv1.2"
                                 "--connect-timeout" "15"
                                 "--max-time" "120"
                                 "--retry" "3"
                                 "--retry-delay" "1"
                                 "-o" (str destination)
                                 "--" url)]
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
  (let [{:keys [exit err]} (p/sh {:continue true}
                                 "tar" "-xzf" (str tarball)
                                 "--no-same-owner" "--no-same-permissions"
                                 "-C" (str tmp-dir)
                                 "cljs_ts")
        extracted          (fs/file tmp-dir "cljs_ts")]
    (when-not (zero? exit)
      (throw (ex-info (str "Failed to extract " asset)
                      {::asset        asset
                       ::exit         exit
                       ::stderr       err
                       :mage/error    (str "tar extraction failed for " asset ": " (str/trim (str err)))
                       :babashka/exit 1})))
    (when-not (and (not (fs/sym-link? extracted))
                   (fs/regular-file? extracted {:nofollow-links true}))
      (throw (ex-info "Archive did not contain regular cljs_ts binary"
                      {::asset        asset
                       :mage/error    (str "Expected regular file `cljs_ts` inside " asset
                                           ", but it was missing or a symlink.")
                       :babashka/exit 1})))
    extracted))

(defn- install-executable! [source destination]
  (let [dest-path (fs/absolutize destination)
        parent    (fs/parent dest-path)]
    (when parent
      (fs/create-dirs parent))
    (let [staged (fs/create-temp-file {:dir parent :prefix ".cljs_ts.tmp."})]
      (try
        (fs/copy source staged {:replace-existing true})
        (fs/set-posix-file-permissions staged "rwxr-xr-x")
        (try
          (fs/move staged dest-path {:replace-existing true :atomic-move true})
          (catch IOException e
            ;; Babashka does not expose `AtomicMoveNotSupportedException` as a compile-time class symbol,
            ;; so match the runtime class name and rethrow all other I/O errors.
            (if (= "java.nio.file.AtomicMoveNotSupportedException" (.getName (class e)))
              (fs/move staged dest-path {:replace-existing true})
              (throw e)))
          (catch UnsupportedOperationException _
            (fs/move staged dest-path {:replace-existing true})))
        (str destination)
        (finally
          (fs/delete-if-exists staged))))))

(defn- release-asset-spec [version platform-suffix pinned-digests expected-sha256]
  (let [version         (validate-version version)
        platform-suffix (or platform-suffix
                            (platform (System/getProperty "os.name") (System/getProperty "os.arch")))
        tag             (str "v" version)
        pinned          (get-in pinned-digests [version platform-suffix])
        expected-binary (if (contains? pinned-digests version)
                          (or (::binary pinned)
                              (throw (unsupported-platform-error (System/getProperty "os.name") platform-suffix)))
                          (validate-expected-sha256 expected-sha256 version))]
    {::version         version
     ::platform-suffix platform-suffix
     ::tag             tag
     ::asset           (str "cljs-ts-" tag "-" platform-suffix ".tar.gz")
     ::base-url        (str "https://github.com/" release-repo "/releases/download/" tag)
     ::pinned          pinned
     ::expected-binary expected-binary}))

(defn- verify-downloaded-archive! [tarball {::keys [asset tag base-url pinned]} tmp-dir download-file-fn]
  (if-let [expected-tarball (::tarball pinned)]
    (assert-sha256 tarball expected-tarball asset)
    (let [sums-file (fs/file tmp-dir "SHA256SUMS.txt")]
      (download-file-fn (str base-url "/SHA256SUMS.txt") sums-file)
      (verify-sha256 tarball sums-file asset tag))))

(defn download-release!
  "Downloads, verifies, extracts, and replaces `dest-path` with `cljs_ts` `version` (atomic rename when supported,
  falling back to non-atomic move otherwise). Uses committed SHA-256 digests when `version` is pinned; for unpinned
  versions, requires an explicit `:expected-sha256` (or `CLJS_TS_SHA256`) matching the extracted `cljs_ts` binary
  in addition to verifying the archive against `SHA256SUMS.txt`.

  Optional map keys: `:platform-suffix`, `:download-file-fn`, `:pinned-digests`, and `:expected-sha256`.
  Returns `dest-path` as a string. Throws `ExceptionInfo` (`:babashka/exit 1`) on validation, download, digest,
  or extraction failure; raw filesystem I/O exceptions from temp-dir or install steps may also propagate."
  ([dest-path version] (download-release! dest-path version {}))
  ([dest-path version {:keys [platform-suffix download-file-fn pinned-digests expected-sha256]
                       :or   {download-file-fn curl-download!
                              pinned-digests   pinned-release-digests}}]
   (let [{::keys [platform-suffix tag asset base-url expected-binary] :as spec}
         (release-asset-spec version platform-suffix pinned-digests expected-sha256)
         tmp-dir (fs/create-temp-dir {:prefix "cljs-ts-download-"})]
     (try
       (let [tarball (fs/file tmp-dir asset)]
         (println (c/blue (str "Downloading cljs_ts " tag " (" platform-suffix ") into " dest-path "...")))
         (download-file-fn (str base-url "/" asset) tarball)
         (verify-downloaded-archive! tarball spec tmp-dir download-file-fn)
         (let [extracted (extract-binary! tarball tmp-dir asset)]
           (assert-sha256 extracted expected-binary (str asset " (cljs_ts)"))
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

(defn- expected-binary-digest [target-version platform-suffix pinned-digests expected-sha256]
  (if (contains? pinned-digests target-version)
    (or (get-in pinned-digests [target-version platform-suffix ::binary])
        (throw (unsupported-platform-error (System/getProperty "os.name")
                                           (or platform-suffix (System/getProperty "os.arch")))))
    (validate-expected-sha256 expected-sha256 target-version)))

(defn- executable-matches-target? [bin-path expected-binary]
  (and (some? expected-binary)
       (fs/regular-file? bin-path)
       (fs/executable? bin-path)
       (try
         (= expected-binary (sha256-file bin-path))
         (catch IOException _
           false))))

(defn- matching-external-binary [which-fn local-bin expected-binary]
  (when-let [on-path (some-> (which-fn "cljs_ts") str)]
    (when (and (not (same-file? on-path local-bin))
               (executable-matches-target? on-path expected-binary))
      on-path)))

(defn- managed-cache-path [local-bin target-version platform-suffix]
  (or local-bin
      (str (fs/path u/project-root-directory
                    "bin"
                    ".cljs_ts-cache"
                    (str "cljs_ts-" target-version "-" (or platform-suffix "unknown"))))))

(defn- platform-for-version [target-version platform-suffix pinned-digests]
  (or platform-suffix
      (if (contains? pinned-digests target-version)
        (platform (System/getProperty "os.name") (System/getProperty "os.arch"))
        (try
          (platform (System/getProperty "os.name") (System/getProperty "os.arch"))
          (catch Exception _
            nil)))))

(defn resolve-binary!
  "Resolves and returns the `cljs_ts` executable path string in precedence order:
  1. `CLJS_TS_BIN` environment variable (explicit unpinned override).
  2. External `cljs_ts` on `PATH` verified by SHA-256 digest before execution (committed digest for pinned releases,
     or explicit `CLJS_TS_SHA256` / `:expected-sha256` for unpinned versions).
  3. Version- and platform-qualified managed binary under `./bin/.cljs_ts-cache/`, verified by SHA-256 digest
     before execution and auto-downloaded when missing or mismatched.

  Optional map keys: `:env`, `:which-fn`, `:local-bin`, `:version`, `:platform-suffix`, `:pinned-digests`,
  `:expected-sha256`, and `:download-fn`. Throws `ExceptionInfo` (`:babashka/exit 1`) on invalid `CLJS_TS_BIN`,
  version, missing `CLJS_TS_SHA256` for an unpinned version, unsupported platform, or download verification failure."
  ([] (resolve-binary! {}))
  ([{:keys [env which-fn local-bin version platform-suffix pinned-digests expected-sha256 download-fn]
     :or   {env            (u/env)
            which-fn       fs/which
            pinned-digests pinned-release-digests}}]
   (if (contains? env "CLJS_TS_BIN")
     (check-env-bin (get env "CLJS_TS_BIN"))
     (let [target-version  (validate-version (or version
                                                 (some-> (get env "CLJS_TS_VERSION") str/trim not-empty)
                                                 default-release-version))
           platform-suffix (platform-for-version target-version platform-suffix pinned-digests)
           explicit-sha    (or expected-sha256 (get env "CLJS_TS_SHA256"))
           expected-binary (expected-binary-digest target-version platform-suffix pinned-digests explicit-sha)
           managed-bin     (managed-cache-path local-bin target-version platform-suffix)]
       (or (matching-external-binary which-fn managed-bin expected-binary)
           (if (executable-matches-target? managed-bin expected-binary)
             (str managed-bin)
             (if download-fn
               (download-fn (str managed-bin) target-version)
               (download-release! (str managed-bin) target-version
                                  {:platform-suffix platform-suffix
                                   :pinned-digests  pinned-digests
                                   :expected-sha256 expected-binary}))))))))

(defn- path-component-step [current segment]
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

(defn- destination-path [path]
  (let [absolute-path (fs/absolutize path)
        root          (fs/root absolute-path)
        start         (if (fs/exists? root) (fs/canonicalize root) root)]
    (reduce path-component-step start (map str (seq absolute-path)))))

(defn- project-destination-path [project-dir destination]
  (destination-path (if (fs/absolute? destination)
                      destination
                      (fs/path project-dir destination))))

(defn- raw-out-dir [action out-opt]
  (if (some? out-opt)
    (str out-opt)
    (case action
      "release" "target/cljs_release"
      "test"    "target/cljs_test"
      "target/cljs_dev")))

(defn- out-dir [project-dir action out-opt]
  (str (project-destination-path project-dir (raw-out-dir action out-opt))))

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

(defn- validate-args [action {:keys [build out no-dts dts-out] :as opts}]
  (when-not (#{"compile" "release" "watch" "test"} action)
    (throw (ex-info (str "Unknown action: " action)
                    {::action       action
                     :mage/error    (str "Unknown action '" action "'. Expected one of: compile, release, watch, test.")
                     :babashka/exit 1})))
  (when (and (some? out) (str/blank? (str out)))
    (throw (ex-info "--out must not be blank"
                    {::out-dir      out
                     :mage/error    "--out must be a non-empty path."
                     :babashka/exit 1})))
  (when (and (some? dts-out) (str/blank? (str dts-out)))
    (throw (ex-info "--dts-out must not be blank"
                    {::dts-out      dts-out
                     :mage/error    "--dts-out must be a non-empty path."
                     :babashka/exit 1})))
  (when (and (some? build) (str/blank? (str build)))
    (throw (ex-info "--build must not be blank"
                    {::build        build
                     :mage/error    "--build must be a non-empty build ID."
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
        (let [builds (try
                       (:builds (edn/read-string {:default (fn [_ v] v)} (slurp manifest)))
                       (catch Exception _ nil))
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
  and `options` (`:project-dir`, `:build`, `:out`, `:no-dts`, `:dts-out`, `:no-source-map`, `:timings`,
  `:poll-ms`, `:debounce-ms`, `:max-cycles`). Resolves `--out` consistently with [[clean-out-dir!]].
  When `action` is `\"test\"` and `<project-dir>/shadow-cljs.edn` is readable with a declared target for `:build`,
  rejects non-`:node-test` targets; unreadable manifests are ignored here and validated by `cljs_ts`.
  Throws `ExceptionInfo` (`:babashka/exit 1`) on invalid actions, blank `--out`/`--dts-out`/`--build`,
  incompatible flags, or bad target."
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

(defn- unfollowed-leaf-and-target-traversal
  "Walks `destination` relative to `canon-root`, returning:
  - `:leaf-path`: path with parent canonicalized and final component unfollowed (so `fs/sym-link?` detects leaf links),
  - `:traverses-symlink-target?`: true when any component hits `raw-target` while `raw-target` is a symlink."
  [canon-root raw-target target-symlink destination]
  (let [raw-path   (fs/path destination)
        [start segs] (if (fs/absolute? raw-path)
                       (let [root (fs/root raw-path)]
                         [(if (fs/exists? root) (fs/canonicalize root) root)
                          (vec (map str (seq raw-path)))])
                       [canon-root (vec (map str (seq raw-path)))])
        step-count (count segs)]
    (loop [idx       0
           curr      start
           hit-sym?  false]
      (if (= idx step-count)
        {:leaf-path                 curr
         :traverses-symlink-target? hit-sym?}
        (let [seg    (nth segs idx)
              last?  (= idx (dec step-count))]
          (cond
            (= seg ".")
            (recur (inc idx) curr hit-sym?)

            (= seg "..")
            (let [resolved (if (fs/exists? curr) (fs/canonicalize curr) curr)
                  parent   (or (fs/parent resolved) resolved)]
              (recur (inc idx) parent hit-sym?))

            :else
            (let [next-raw  (fs/path curr seg)
                  hits-now? (and target-symlink (= next-raw raw-target))
                  next-curr (if (and (not last?) (fs/exists? next-raw))
                              (fs/canonicalize next-raw)
                              next-raw)]
              (recur (inc idx) next-curr (or hit-sym? hits-now?)))))))))

(defn- validated-manifest-entries
  "Parses `.cljs-ts-manifest.txt` in `resolved-out`, validating that every listed relative path stays strictly
  inside `resolved-out` without `..` traversal or symlink escapes. Returns a vector of `java.nio.file.Path`."
  [manifest-path resolved-out]
  (let [canon-out (fs/canonicalize resolved-out)]
    (into []
          (keep (fn [raw-line]
                  (let [line (str/trim raw-line)]
                    (when-not (str/blank? line)
                      (let [[_ rel] (or (re-matches #"^(?:js|dts|map):(.+)$" line)
                                        (throw (ex-info (str "Malformed entry in .cljs-ts-manifest.txt: " (pr-str line))
                                                        {::manifest-path (str manifest-path)
                                                         ::entry         line
                                                         :mage/error     (str "Refusing to --clean: invalid entry in "
                                                                              manifest-path ": " (pr-str line))
                                                         :babashka/exit  1})))
                            rel-path (fs/path rel)
                            raw-segs (vec (map str (seq rel-path)))]
                        (when (or (str/blank? rel)
                                  (fs/absolute? rel-path)
                                  (some #{".."} raw-segs))
                          (throw (ex-info (str "Unsafe relative path in .cljs-ts-manifest.txt: " (pr-str rel))
                                          {::manifest-path (str manifest-path)
                                           ::entry         rel
                                           :mage/error     (str "Refusing to --clean: manifest entry escapes output dir: "
                                                                (pr-str rel))
                                           :babashka/exit  1})))
                        (let [segments (vec (remove #{"."} raw-segs))]
                          (when (empty? segments)
                            (throw (ex-info (str "Unsafe relative path in .cljs-ts-manifest.txt: " (pr-str rel))
                                            {::manifest-path (str manifest-path)
                                             ::entry         rel
                                             :mage/error     (str "Refusing to --clean: manifest entry points to output root: "
                                                                  (pr-str rel))
                                             :babashka/exit  1})))
                          (let [parent-segs (pop segments)
                                leaf-seg    (peek segments)
                                resolved-parent
                                (reduce (fn [curr seg]
                                          (let [next-p (fs/path curr seg)]
                                            (when (fs/sym-link? next-p)
                                              (throw (ex-info (str "Symlink in manifest path: " (pr-str rel))
                                                              {::manifest-path (str manifest-path)
                                                               ::entry         rel
                                                               :mage/error     (str "Refusing to --clean: manifest entry traverses symlink: "
                                                                                    (pr-str rel))
                                                               :babashka/exit  1})))
                                            next-p))
                                        canon-out
                                        parent-segs)
                                entry-path (fs/path resolved-parent leaf-seg)]
                            (when (fs/sym-link? entry-path)
                              (throw (ex-info (str "Symlink target in manifest: " (pr-str rel))
                                              {::manifest-path (str manifest-path)
                                               ::entry         rel
                                               :mage/error     (str "Refusing to --clean: manifest entry is a symlink: "
                                                                    (pr-str rel))
                                               :babashka/exit  1})))
                            (when-not (and (fs/starts-with? entry-path canon-out)
                                           (not= entry-path canon-out))
                              (throw (ex-info (str "Manifest entry escapes output dir: " (pr-str rel))
                                              {::manifest-path (str manifest-path)
                                               ::entry         rel
                                               :mage/error     (str "Refusing to --clean: manifest entry escapes output dir: "
                                                                    (pr-str rel))
                                               :babashka/exit  1})))
                            entry-path)))))))
          (str/split-lines (slurp (fs/file manifest-path))))))

(defn- validate-clean-target [project-dir destination]
  (let [canon-root     (fs/canonicalize project-dir)
        raw-target     (fs/path canon-root "target")
        target-symlink (fs/sym-link? raw-target)
        {:keys [leaf-path traverses-symlink-target?]}
        (unfollowed-leaf-and-target-traversal canon-root raw-target target-symlink destination)
        leaf-symlink?  (fs/sym-link? leaf-path)
        live-symlink?  (and leaf-symlink? (fs/exists? leaf-path))
        resolved-out   (project-destination-path project-dir destination)
        protected?     (or (fs/starts-with? canon-root resolved-out) (= resolved-out raw-target))
        in-target?     (and (not target-symlink)
                            (not traverses-symlink-target?)
                            (fs/starts-with? resolved-out raw-target)
                            (not= resolved-out raw-target))
        live-symlink-outside-target? (and live-symlink? (not in-target?))
        manifest-path  (fs/path resolved-out ".cljs-ts-manifest.txt")
        owned?         (and (not traverses-symlink-target?)
                            (not live-symlink-outside-target?)
                            (not leaf-symlink?)
                            (fs/regular-file? manifest-path {:nofollow-links true}))]
    (when (or protected?
              traverses-symlink-target?
              live-symlink-outside-target?
              (not (or in-target? owned?)))
      (throw (ex-info (str "Refusing to clean unverified output directory: " destination)
                      {::out-dir      destination
                       ::resolved-out (str resolved-out)
                       :mage/error    (str "Refusing to --clean '" destination
                                           "': only non-symlink target/* or manifest-owned custom dirs may be cleaned.")
                       :babashka/exit 1})))
    (if in-target?
      {:mode         :target-tree
       :resolved-out resolved-out
       :leaf-path    leaf-path}
      {:mode          :manifest
       :resolved-out  (fs/canonicalize resolved-out)
       :manifest-path manifest-path
       :entries       (validated-manifest-entries manifest-path resolved-out)})))

(defn- prune-empty-parents! [dir stop-dir]
  (loop [curr dir]
    (when (and curr
               (not= curr stop-dir)
               (fs/starts-with? curr stop-dir)
               (not (fs/sym-link? curr))
               (fs/directory? curr {:nofollow-links true})
               (empty? (fs/list-dir curr)))
      (fs/delete curr)
      (recur (fs/parent curr)))))

(defn clean-out-dir!
  "Safely cleans `destination` (relative paths resolve against `project-dir`):
  - For subdirectories strictly inside a non-symlink `<project-dir>/target/`, deletes and recreates the directory
    (or replaces a dangling symlink inside `target/` with an empty directory).
  - For manifest-owned custom directories outside `target/` (containing a non-symlink `.cljs-ts-manifest.txt`),
    deletes only the validated files listed in `.cljs-ts-manifest.txt`, empty subdirectories left inside, and the
    manifest file itself, preserving all unlisted sibling files.
  Refuses protected paths (repo root, ancestors, `target/`), paths traversing a symlinked `target/`, live symlinks
  pointing outside `target/`, and symlinked or escaping manifest entries.
  Returns the resolved path string. Throws `ExceptionInfo` if unsafe."
  [project-dir destination]
  (let [{:keys [mode resolved-out leaf-path manifest-path entries]}
        (validate-clean-target project-dir destination)]
    (case mode
      :target-tree
      (do
        (when (fs/exists? leaf-path {:nofollow-links true})
          (if (fs/sym-link? leaf-path)
            (fs/delete leaf-path)
            (fs/delete-tree resolved-out)))
        (fs/create-dirs resolved-out)
        (str resolved-out))

      :manifest
      (do
        (doseq [entry entries]
          (when (fs/regular-file? entry {:nofollow-links true})
            (fs/delete entry)
            (prune-empty-parents! (fs/parent entry) resolved-out)))
        (when (fs/regular-file? manifest-path {:nofollow-links true})
          (fs/delete manifest-path))
        (str resolved-out)))))

(defn- m2-repo-dir [env]
  (or (some-> (get env "M2_REPO") str/trim not-empty)
      (str (fs/path (or (get env "HOME") (System/getProperty "user.home"))
                    ".m2" "repository"))))

(defn- maven-jar-path [m2-repo lib-sym version]
  (let [group    (or (namespace lib-sym) (name lib-sym))
        artifact (name lib-sym)]
    (apply fs/path
           m2-repo
           (concat (str/split group #"\.")
                   [artifact version (str artifact "-" version ".jar")]))))

(defn missing-cljs-deps
  "Returns a vector of missing Maven JAR paths declared under `:aliases :cljs :extra-deps` in
  `<project-dir>/deps.edn` (checked against `M2_REPO` or `$HOME/.m2/repository`)."
  ([project-dir] (missing-cljs-deps project-dir (u/env)))
  ([project-dir env]
   (let [deps-file (fs/file project-dir "deps.edn")]
     (if-not (fs/regular-file? deps-file)
       []
       (let [deps-edn   (try
                          (edn/read-string {:default (fn [_ v] v)} (slurp deps-file))
                          (catch Exception _ nil))
             extra-deps (get-in deps-edn [:aliases :cljs :extra-deps])
             m2-repo    (m2-repo-dir env)]
         (into []
               (keep (fn [[lib-sym coord]]
                       (when-let [version (:mvn/version coord)]
                         (let [jar (maven-jar-path m2-repo lib-sym version)]
                           (when-not (fs/regular-file? jar)
                             (str jar))))))
               extra-deps))))))

(defn- ensure-cljs-deps! [project-dir env]
  (when (seq (missing-cljs-deps project-dir env))
    (println (c/blue "Preparing :cljs Maven dependencies via `clojure -P -A:cljs`..."))
    (let [m2-override (some-> (get env "M2_REPO") str/trim not-empty)
          cmd         (cond-> ["clojure" "-P"]
                        m2-override (conj "-Sdeps" (pr-str {:mvn/local-repo m2-override}))
                        true        (conj "-A:cljs"))
          {:keys [exit]} (apply p/shell {:dir project-dir :continue true} cmd)]
      (when-not (zero? exit)
        (throw (ex-info "Failed to prepare :cljs Maven dependencies"
                        {::exit         exit
                         :mage/error    (str "`clojure -P -A:cljs` failed with exit code " exit ".")
                         :babashka/exit exit}))))))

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
  `{:keys [arguments options]}` (optional `:project-dir`, `:bin`, `:resolve-binary-fn`, and
  `:prepare-deps-fn` overrides for testing).
  Validates arguments and optional `--clean` target before resolving `cljs_ts`, ensures `:cljs` Maven deps
  are cached, cleans only after binary resolution succeeds, compiles, and runs `node-test-runner.js` for `test`.
  Returns `nil` on success, exits via [[mage.util/exit]] on non-zero child status, or throws `ExceptionInfo`."
  [{:keys [arguments options project-dir bin resolve-binary-fn prepare-deps-fn]
    :or   {project-dir       u/project-root-directory
           resolve-binary-fn resolve-binary!
           prepare-deps-fn   ensure-cljs-deps!}}]
  (let [action      (first arguments)
        opts        (assoc options :project-dir project-dir)
        args        (cli-args action opts)
        raw-dest    (raw-out-dir action (:out options))
        destination (out-dir project-dir action (:out options))]
    (when (:clean options)
      (validate-clean-target project-dir raw-dest))
    (let [binary (or bin (resolve-binary-fn))]
      (prepare-deps-fn project-dir (u/env))
      (when (:clean options)
        (clean-out-dir! project-dir raw-dest))
      ;; Use `p/shell` directly instead of `mage.shell/sh*` so long-running `watch` sessions
      ;; inherit stdio without buffering output or hitting `mage.shell`'s 15-minute timeout.
      (let [{:keys [exit]} (apply p/shell {:dir project-dir :continue true} binary args)]
        (when-not (zero? exit)
          (u/exit exit))))
    (when (= action "test")
      (run-node-tests! project-dir destination))))
