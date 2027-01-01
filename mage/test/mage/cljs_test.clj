(ns mage.cljs-test
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [mage.cljs :as cljs]
   [mage.util :as u]))

(defn- write-executable! [file content]
  (spit file content)
  (fs/set-posix-file-permissions file "rwxr-xr-x")
  file)

(defn- sha256-of-file [path]
  (let [{:keys [out exit]} (p/sh "shasum" "-a" "256" (str path))]
    (assert (zero? exit))
    (first (str/split (str/trim out) #"\s+"))))

(deftest platform-supported-test
  (is (= "darwin-arm64" (cljs/platform "Mac OS X" "aarch64")))
  (is (= "darwin-arm64" (cljs/platform "Mac OS X" "arm64")))
  (is (= "darwin-x86_64" (cljs/platform "Mac OS X" "x86_64")))
  (is (= "darwin-x86_64" (cljs/platform "Mac OS X" "amd64")))
  (is (= "linux-x86_64" (cljs/platform "Linux" "amd64")))
  (is (= "linux-x86_64" (cljs/platform "Linux" "x86_64")))
  (is (= "linux-arm64" (cljs/platform "Linux" "aarch64")))
  (is (= "linux-arm64" (cljs/platform "Linux" "arm64"))))

(deftest platform-unsupported-test
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unsupported platform"
                        (cljs/platform "FreeBSD" "amd64")))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unsupported platform"
                        (cljs/platform "Windows 11" "amd64"))))

(deftest sha256sums-test
  (let [hex-a  (apply str (repeat 64 \a))
        hex-b  (apply str (repeat 64 \b))
        sample (str hex-a "  cljs-ts-v0.1.6-darwin-arm64.tar.gz\n"
                    "malformed line\n"
                    hex-b " *cljs-ts-v0.1.6-linux-x86_64.tar.gz\n")]
    (is (= {"cljs-ts-v0.1.6-darwin-arm64.tar.gz" hex-a
            "cljs-ts-v0.1.6-linux-x86_64.tar.gz" hex-b}
           (cljs/sha256sums sample)))
    (is (= {} (cljs/sha256sums nil)))))

(deftest version-from-output-test
  (is (= "0.1.6" (cljs/version-from-output "cljs_ts 0.1.6\n")))
  (is (= "0.2.3-rc1" (cljs/version-from-output "cljs_ts 0.2.3-rc1")))
  (is (nil? (cljs/version-from-output "not a version"))))

(deftest cli-args-compile-defaults-test
  (is (= ["compile" "--project" "/repo" "--build" "app" "--mode" "dev"
          "--out" "/repo/target/cljs_dev" "--source-map"]
         (cljs/cli-args "compile" {:project-dir "/repo"}))))

(deftest cli-args-release-defaults-test
  (is (= ["compile" "--project" "/repo" "--build" "app" "--mode" "release"
          "--out" "/repo/target/cljs_release" "--source-map"]
         (cljs/cli-args "release" {:project-dir "/repo"}))))

(deftest cli-args-watch-options-test
  (is (= ["watch" "--project" "/repo" "--build" "app" "--mode" "dev"
          "--out" "/repo/target/cljs_dev" "--source-map" "--no-dts"
          "--poll-ms" "100" "--debounce-ms" "25" "--max-cycles" "2"]
         (cljs/cli-args "watch" {:project-dir "/repo"
                                 :no-dts      true
                                 :poll-ms     100
                                 :debounce-ms 25
                                 :max-cycles  2}))))

(deftest cli-args-test-defaults-test
  (is (= ["compile" "--project" "/repo" "--build" "test" "--mode" "dev"
          "--out" "/repo/target/cljs_test" "--no-source-map" "--no-dts"]
         (cljs/cli-args "test" {:project-dir "/repo"}))))

(deftest cli-args-overrides-test
  (is (= ["compile" "--project" "/repo" "--build" "custom" "--mode" "dev"
          "--out" "/nonexistent-custom-out" "--no-source-map" "--dts-out" "/tmp/types" "--timings"]
         (cljs/cli-args "compile" {:project-dir   "/repo"
                                   :build         "custom"
                                   :out           "/nonexistent-custom-out"
                                   :no-source-map true
                                   :dts-out       "/tmp/types"
                                   :timings       true}))))

(deftest cli-args-validation-errors-test
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only valid with"
                        (cljs/cli-args "compile" {:project-dir "/repo" :poll-ms 100})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"non-negative"
                        (cljs/cli-args "watch" {:project-dir "/repo" :max-cycles -1})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cannot be used together"
                        (cljs/cli-args "compile" {:project-dir "/repo" :no-dts true :dts-out "/tmp/dts"})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--out must not be blank"
                        (cljs/cli-args "release" {:project-dir "/repo" :out ""})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--out must not be blank"
                        (cljs/cli-args "release" {:project-dir "/repo" :out "   "})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown action"
                        (cljs/cli-args "bogus" {:project-dir "/repo"}))))

(deftest cli-args-rejects-non-test-build-for-test-action-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-build-target-"})]
    (try
      (spit (fs/file tmp "shadow-cljs.edn")
            "{:builds {:app {:target :npm-module} :test {:target :node-test}}}")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not a :node-test target"
                            (cljs/cli-args "test" {:project-dir (str tmp) :build "app"})))
      (is (= "test" (nth (cljs/cli-args "test" {:project-dir (str tmp) :build "test"}) 4)))
      (finally
        (fs/delete-tree tmp)))))

(deftest resolve-binary-env-override-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-override-"})]
    (try
      (let [override-bin (write-executable! (fs/file tmp "override-cljs-ts") "#!/bin/sh\necho 'cljs_ts 9.9.9'\n")
            downloaded   (atom false)]
        (is (= (str override-bin)
               (cljs/resolve-binary! {:env         {"CLJS_TS_BIN" (str override-bin)}
                                      :which-fn    (constantly "/usr/local/bin/cljs_ts")
                                      :local-bin   (str (fs/file tmp "local"))
                                      :download-fn (fn [& _] (reset! downloaded true))})))
        (is (false? @downloaded)))
      (finally
        (fs/delete-tree tmp)))))

(deftest resolve-binary-invalid-env-override-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-bad-override-"})]
    (try
      (doseq [bad-val ["" "   " (str (fs/file tmp "nope"))]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"CLJS_TS_BIN"
                              (cljs/resolve-binary!
                               {:env         {"CLJS_TS_BIN" bad-val}
                                :which-fn    (constantly "/usr/local/bin/cljs_ts")
                                :local-bin   (str (fs/file tmp "local"))
                                :download-fn (fn [& _]
                                               (throw (ex-info "should not download" {})))}))))
      (finally
        (fs/delete-tree tmp)))))

(deftest resolve-binary-external-path-version-check-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-ext-path-"})]
    (try
      (let [ext-v2     (write-executable! (fs/file tmp "ext-v2") "#!/bin/sh\necho 'cljs_ts 0.2.0'\n")
            local-bin  (fs/file tmp "local-cljs-ts")
            downloaded (atom nil)]
        (testing "matching unpinned external PATH binary is accepted"
          (is (= (str ext-v2)
                 (cljs/resolve-binary! {:env         {}
                                        :version     "0.2.0"
                                        :which-fn    (constantly (str ext-v2))
                                        :local-bin   (str local-bin)
                                        :download-fn (fn [& _] (reset! downloaded true))})))
          (is (nil? @downloaded)))
        (testing "mismatched external PATH binary falls back to managed download for target version"
          (is (= (str local-bin)
                 (cljs/resolve-binary! {:env         {}
                                        :version     "0.3.0"
                                        :which-fn    (constantly (str ext-v2))
                                        :local-bin   (str local-bin)
                                        :download-fn (fn [dest ver]
                                                       (reset! downloaded [dest ver])
                                                       dest)})))
          (is (= [(str local-bin) "0.3.0"] @downloaded))))
      (finally
        (fs/delete-tree tmp)))))

(deftest resolve-binary-pinned-external-path-requires-digest-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-ext-pin-"})]
    (try
      (let [marker     (fs/file tmp "ext-executed.marker")
            fake-ext   (write-executable! (fs/file tmp "fake-ext")
                                          (str "#!/bin/sh\ntouch " marker "\necho 'cljs_ts 0.1.6'\n"))
            good-ext   (write-executable! (fs/file tmp "good-ext") "#!/bin/sh\necho 'good'\n")
            good-sha   (sha256-of-file good-ext)
            pins       {"0.1.6" {"darwin-arm64" {:mage.cljs/binary good-sha}}}
            local-bin  (fs/file tmp "local-bin")
            downloaded (atom nil)]
        (is (= (str local-bin)
               (cljs/resolve-binary! {:env             {}
                                      :version         "0.1.6"
                                      :platform-suffix "darwin-arm64"
                                      :pinned-digests  pins
                                      :which-fn        (constantly (str fake-ext))
                                      :local-bin       (str local-bin)
                                      :download-fn     (fn [dest ver] (reset! downloaded [dest ver]) dest)})))
        (is (= [(str local-bin) "0.1.6"] @downloaded))
        (is (not (fs/exists? marker)) "tampered external PATH binary must not be executed")
        (reset! downloaded nil)
        (is (= (str good-ext)
               (cljs/resolve-binary! {:env             {}
                                      :version         "0.1.6"
                                      :platform-suffix "darwin-arm64"
                                      :pinned-digests  pins
                                      :which-fn        (constantly (str good-ext))
                                      :local-bin       (str local-bin)
                                      :download-fn     (fn [& _] (reset! downloaded true))})))
        (is (nil? @downloaded)))
      (finally
        (fs/delete-tree tmp)))))

(deftest resolve-binary-unsupported-platform-fails-closed-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-unsup-"})]
    (try
      (let [marker    (fs/file tmp "unsup-executed.marker")
            local-bin (write-executable! (fs/file tmp "local-cljs-ts")
                                         (str "#!/bin/sh\ntouch " marker "\necho 'cljs_ts 0.1.6'\n"))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unsupported platform"
                              (cljs/resolve-binary! {:env             {}
                                                     :version         "0.1.6"
                                                     :platform-suffix "windows-x86_64"
                                                     :which-fn        (constantly nil)
                                                     :local-bin       (str local-bin)})))
        (is (not (fs/exists? marker)) "cached binary must not execute on unsupported platform"))
      (finally
        (fs/delete-tree tmp)))))

(deftest resolve-binary-tampered-pinned-cache-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-tampered-"})]
    (try
      (let [marker     (fs/file tmp "executed.marker")
            local-bin  (write-executable! (fs/file tmp "local-cljs-ts")
                                          (str "#!/bin/sh\ntouch " marker "\necho 'cljs_ts 0.1.6'\n"))
            downloaded (atom nil)]
        (is (= (str local-bin)
               (cljs/resolve-binary! {:env             {}
                                      :version         "0.1.6"
                                      :platform-suffix "darwin-arm64"
                                      :which-fn        (constantly (str local-bin))
                                      :local-bin       (str local-bin)
                                      :download-fn     (fn [dest ver]
                                                         (reset! downloaded [dest ver])
                                                         dest)})))
        (is (= [(str local-bin) "0.1.6"] @downloaded))
        (is (not (fs/exists? marker)) "tampered cached binary must not be executed"))
      (finally
        (fs/delete-tree tmp)))))

(deftest resolve-binary-versioned-cache-paths-test
  (let [seen (atom [])]
    (doseq [ver ["0.2.0" "0.3.0"]]
      (cljs/resolve-binary! {:env             {}
                             :version         ver
                             :platform-suffix "linux-x86_64"
                             :which-fn        (constantly nil)
                             :download-fn     (fn [dest _] (swap! seen conj dest) dest)}))
    (is (= 2 (count (set @seen))))
    (is (str/includes? (first @seen) "cljs_ts-0.2.0-linux-x86_64"))
    (is (str/includes? (second @seen) "cljs_ts-0.3.0-linux-x86_64"))))

(deftest resolve-binary-invalid-version-test
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid cljs_ts version"
                        (cljs/resolve-binary! {:env {"CLJS_TS_VERSION" "../evil"}}))))

(deftest download-release-pinned-digests-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-dl-pin-"})]
    (try
      (let [src-dir    (fs/create-dirs (fs/path tmp "src"))
            bin-src    (write-executable! (fs/file src-dir "cljs_ts") "#!/bin/sh\necho 'new-binary'\n")
            archive    (fs/file tmp "cljs-ts-v0.8.0-linux-x86_64.tar.gz")
            dest       (fs/file tmp "bin" "cljs_ts")
            prior-text "#!/bin/sh\necho 'old-binary'\n"]
        (assert (zero? (:exit (p/sh "tar" "-C" (str src-dir) "-czf" (str archive) "cljs_ts"))))
        (fs/create-dirs (fs/parent dest))
        (write-executable! dest prior-text)
        (let [good-tar (sha256-of-file archive)
              good-bin (sha256-of-file bin-src)
              bad-sha  (apply str (repeat 64 \0))
              stub-dl  (fn [url target]
                         (when (str/ends-with? url "SHA256SUMS.txt")
                           (throw (ex-info "pinned download must not fetch SHA256SUMS.txt" {})))
                         (fs/copy archive target {:replace-existing true}))]
          (testing "rejects archive digest mismatch and preserves prior distinct binary"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"SHA-256 mismatch"
                                  (cljs/download-release!
                                   (str dest) "0.8.0"
                                   {:platform-suffix  "linux-x86_64"
                                    :pinned-digests   {"0.8.0" {"linux-x86_64" {:mage.cljs/tarball bad-sha
                                                                                :mage.cljs/binary  good-bin}}}
                                    :download-file-fn stub-dl})))
            (is (= prior-text (slurp dest))))
          (testing "rejects extracted binary digest mismatch and preserves prior distinct binary"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"SHA-256 mismatch"
                                  (cljs/download-release!
                                   (str dest) "0.8.0"
                                   {:platform-suffix  "linux-x86_64"
                                    :pinned-digests   {"0.8.0" {"linux-x86_64" {:mage.cljs/tarball good-tar
                                                                                :mage.cljs/binary  bad-sha}}}
                                    :download-file-fn stub-dl})))
            (is (= prior-text (slurp dest))))
          (testing "accepts matching pinned archive and binary digests without fetching SHA256SUMS.txt"
            (is (= (str dest)
                   (cljs/download-release!
                    (str dest) "0.8.0"
                    {:platform-suffix  "linux-x86_64"
                     :pinned-digests   {"0.8.0" {"linux-x86_64" {:mage.cljs/tarball good-tar
                                                                 :mage.cljs/binary  good-bin}}}
                     :download-file-fn stub-dl})))
            (is (fs/executable? dest))
            (is (= (slurp bin-src) (slurp dest))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest download-release-unpinned-sha256sums-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-dl-"})]
    (try
      (let [src-dir    (fs/create-dirs (fs/path tmp "src"))
            bin-src    (write-executable! (fs/file src-dir "cljs_ts") "#!/bin/sh\necho 'cljs_ts 0.9.9'\n")
            archive    (fs/file tmp "cljs-ts-v0.9.9-linux-x86_64.tar.gz")
            dest       (fs/file tmp "bin" "cljs_ts")
            prior-text "#!/bin/sh\necho 'prior-unpinned'\n"]
        (assert (zero? (:exit (p/sh "tar" "-C" (str src-dir) "-czf" (str archive) "cljs_ts"))))
        (fs/create-dirs (fs/parent dest))
        (write-executable! dest prior-text)
        (let [good-sha (sha256-of-file archive)
              bad-sha  (apply str (repeat 64 \0))
              stub-dl  (fn [sha]
                         (fn [url target]
                           (if (str/ends-with? url "SHA256SUMS.txt")
                             (spit target (str sha "  cljs-ts-v0.9.9-linux-x86_64.tar.gz\n"))
                             (fs/copy archive target {:replace-existing true}))))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"SHA-256 mismatch"
                                (cljs/download-release! (str dest) "0.9.9"
                                                        {:platform-suffix  "linux-x86_64"
                                                         :download-file-fn (stub-dl bad-sha)})))
          (is (= prior-text (slurp dest)))
          (is (= (str dest)
                 (cljs/download-release! (str dest) "0.9.9"
                                         {:platform-suffix  "linux-x86_64"
                                          :download-file-fn (stub-dl good-sha)})))
          (is (fs/executable? dest))
          (is (= (slurp bin-src) (slurp dest)))))
      (finally
        (fs/delete-tree tmp)))))

(deftest clean-out-dir-allowed-paths-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-clean-ok-"})]
    (try
      (let [repo         (fs/create-dirs (fs/path tmp "repo"))
            target-cljs  (fs/create-dirs (fs/path repo "target" "cljs_dev"))
            custom-owned (fs/create-dirs (fs/path tmp "custom-owned"))]
        (spit (fs/file target-cljs "old.js") "old")
        (spit (fs/file custom-owned ".cljs-ts-manifest.txt") "js:old.js\n")
        (spit (fs/file custom-owned "old.js") "old")
        (cljs/clean-out-dir! (str repo) "target/cljs_dev")
        (is (fs/directory? target-cljs))
        (is (not (fs/exists? (fs/file target-cljs "old.js"))))
        (cljs/clean-out-dir! (str repo) (str custom-owned))
        (is (fs/directory? custom-owned))
        (is (not (fs/exists? (fs/file custom-owned "old.js")))))
      (finally
        (fs/delete-tree tmp)))))

(deftest clean-out-dir-refuses-protected-paths-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-clean-deny-"})]
    (try
      (let [repo          (fs/create-dirs (fs/path tmp "repo"))
            unrelated-dir (fs/create-dirs (fs/path tmp "unrelated"))
            keep-file     (fs/file unrelated-dir "important.txt")
            parent-keep   (fs/file tmp "sibling.txt")]
        (fs/create-dirs (fs/path repo "target"))
        (spit keep-file "do-not-delete")
        (spit parent-keep "do-not-delete")
        (doseq [dir [repo (fs/path repo "target") tmp]]
          (spit (fs/file dir ".cljs-ts-manifest.txt") "js:decoy.js\n"))
        (doseq [unsafe [(str repo)
                        (str (fs/path repo "target"))
                        (str (fs/path repo ".."))
                        (str unrelated-dir)]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refusing to clean"
                                (cljs/clean-out-dir! (str repo) unsafe))))
        (is (fs/exists? keep-file))
        (is (fs/exists? parent-keep)))
      (finally
        (fs/delete-tree tmp)))))

(deftest clean-out-dir-symlink-target-root-refused-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-symtarget-"})]
    (try
      (let [repo-a    (fs/create-dirs (fs/path tmp "repo-a"))
            src-dir   (fs/create-dirs (fs/path repo-a "src"))
            src-keep  (fs/file src-dir "core.clj")
            repo-b    (fs/create-dirs (fs/path tmp "repo-b"))
            shared    (fs/create-dirs (fs/path tmp "shared" "cljs_dev"))
            ext-keep  (fs/file shared "keep.txt")]
        (spit src-keep "(ns core)")
        (spit ext-keep "shared-data")
        (fs/create-sym-link (fs/path repo-a "target") repo-a)
        (fs/create-sym-link (fs/path repo-b "target") (fs/path tmp "shared"))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refusing to clean"
                              (cljs/clean-out-dir! (str repo-a) (str (fs/path repo-a "target" "src")))))
        (is (fs/exists? src-keep))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refusing to clean"
                              (cljs/clean-out-dir! (str repo-b) (str (fs/path repo-b "target" "cljs_dev")))))
        (is (fs/exists? ext-keep)))
      (finally
        (fs/delete-tree tmp)))))

(deftest clean-out-dir-symlink-parent-traversal-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-symlink-"})]
    (try
      (let [repo        (fs/create-dirs (fs/path tmp "repo"))
            target-dir  (fs/create-dirs (fs/path repo "target"))
            other-build (fs/create-dirs (fs/path target-dir "other_build"))
            keep-file   (fs/file other-build "keep.txt")
            ext-nested  (fs/create-dirs (fs/path tmp "ext" "nested"))
            link-path   (fs/path target-dir "link")
            dangling    (fs/path target-dir "dangling")]
        (spit keep-file "must-survive")
        (fs/create-sym-link link-path ext-nested)
        (fs/create-sym-link dangling (fs/path tmp "missing-target"))
        (testing "symlink followed by .. resolves via symlink target, refusing escape outside target/"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refusing to clean"
                                (cljs/clean-out-dir! (str repo)
                                                     (str (fs/path target-dir "link" ".." "other_build")))))
          (is (fs/exists? keep-file)))
        (testing "dangling symlink inside target/ is replaced with an empty directory"
          (cljs/clean-out-dir! (str repo) (str dangling))
          (is (fs/directory? dangling))
          (is (not (fs/sym-link? dangling)))))
      (finally
        (fs/delete-tree tmp)))))

(deftest run-propagates-compiler-and-node-exit-codes-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-run-exit-"})]
    (try
      (let [out-dir   (fs/create-dirs (fs/path tmp "target" "cljs_test"))
            marker    (fs/file tmp "node-ran.marker")
            fail-bin  (write-executable! (fs/file tmp "fail-compiler") "#!/bin/sh\nexit 17\n")
            ok-bin    (write-executable! (fs/file tmp "ok-compiler") "#!/bin/sh\nexit 0\n")
            runner-js (fs/file out-dir "node-test-runner.js")]
        (spit runner-js (str "const fs = require('fs');\n"
                             "fs.writeFileSync(" (pr-str (str marker)) ", 'ran');\n"
                             "process.exit(23);\n"))
        (testing "non-zero compiler exit propagates and prevents running stale node-test-runner.js"
          (let [ex (try
                     (cljs/run! {:arguments ["test"] :options {} :project-dir (str tmp) :bin (str fail-bin)})
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
            (is (= 17 (:babashka/exit (ex-data ex))))
            (is (not (fs/exists? marker)))))
        (testing "non-zero Node runner exit propagates to caller"
          (let [ex (try
                     (cljs/run! {:arguments ["test"] :options {} :project-dir (str tmp) :bin (str ok-bin)})
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
            (is (= 23 (:babashka/exit (ex-data ex))))
            (is (fs/exists? marker)))))
      (finally
        (fs/delete-tree tmp)))))

(deftest cli-subprocess-exit-codes-test
  (testing "invalid action prints Invalid Argument and exits 1"
    (let [{:keys [exit out]} (p/sh {:dir u/project-root-directory :continue true}
                                   "./bin/mage" "cljs" "releas")]
      (is (= 1 exit))
      (is (str/includes? out "Invalid Argument"))))
  (testing "malformed numeric option exits 1"
    (let [{:keys [exit out]} (p/sh {:dir u/project-root-directory :continue true}
                                   "./bin/mage" "cljs" "watch" "--poll-ms" "invalid")]
      (is (= 1 exit))
      (is (str/includes? out "Error while parsing option"))))
  (testing "unknown option on strict cljs task exits 1"
    (let [{:keys [exit out]} (p/sh {:dir u/project-root-directory :continue true}
                                   "./bin/mage" "cljs" "compile" "--out-dir=/tmp/nope")]
      (is (= 1 exit))
      (is (str/includes? out "Unknown option"))))
  (testing "zero-argument mage alias succeeds"
    (let [{:keys [exit]} (p/sh {:dir u/project-root-directory :continue true}
                               "./bin/mage" "alias")]
      (is (zero? exit)))))

(deftest log-capture-shim-rejects-invalid-forms-test
  (load-file (str (fs/path u/project-root-directory
                           "cljs" "macro-shims" "metabase" "util" "log" "capture.cljc")))
  (doseq [form ['(metabase.util.log.capture/with-log-messages-for-level [msgs :debig] (msgs))
                '(metabase.util.log.capture/with-log-messages-for-level [msgs] (msgs))
                '(metabase.util.log.capture/with-log-messages-for-level [] :body)
                '(metabase.util.log.capture/with-log-messages-for-level [msgs :info])
                '(metabase.util.log.capture/with-log-messages-for-level [msgs 'metabase.foo] (msgs))
                '(metabase.util.log.capture/with-log-messages-for-level ["not-sym" :info] :body)
                '(metabase.util.log.capture/capture-logp "metabase.foo" :debig "hi")]]
    (is (thrown? clojure.lang.ExceptionInfo (macroexpand-1 form))
        (str "Expected ExceptionInfo for " (pr-str form)))))

(deftest rspack-configs-share-cljs-output-excludes-test
  (let [aliases-file (fs/file u/project-root-directory
                              "frontend" "build" "shared" "rspack" "resolve-aliases.js")
        aliases-src  (slurp aliases-file)
        configs      ["rspack.main.config.js"
                      "rspack.static-viz.config.js"
                      "rspack.embedding-sdk-bundle.config.js"
                      "rspack.embedding-sdk-package.config.js"]]
    (is (str/includes? aliases-src "const CLJS_OUTPUT_PATHS = [CLJS_SRC_PATH, CLJS_SRC_PATH_DEV];"))
    (doseq [config configs]
      (let [src (slurp (fs/file u/project-root-directory config))]
        (is (str/includes? src "CLJS_OUTPUT_PATHS") (str config " must import CLJS_OUTPUT_PATHS"))
        (is (str/includes? src "...CLJS_OUTPUT_PATHS") (str config " must spread CLJS_OUTPUT_PATHS in exclude"))
        (is (not (str/includes? src "/node_modules|cljs/"))
            (str config " must not use broad /node_modules|cljs/ regex"))))
    (when (fs/directory? (fs/file u/project-root-directory "node_modules" "@rspack" "core"))
      (let [script (str "const assert = require('node:assert/strict');\n"
                        "const { CLJS_OUTPUT_PATHS } = require('./frontend/build/shared/rspack/resolve-aliases');\n"
                        "assert.equal(CLJS_OUTPUT_PATHS.length, 2);\n"
                        "for (const f of ['./rspack.main.config.js', './rspack.static-viz.config.js',\n"
                        "  './rspack.embedding-sdk-bundle.config.js', './rspack.embedding-sdk-package.config.js']) {\n"
                        "  const mod = require(f);\n"
                        "  const cfg = typeof mod === 'function' ? mod() : (Array.isArray(mod) ? mod[0] : mod);\n"
                        "  const rule = cfg.module.rules.find((r) =>\n"
                        "    r && r.exclude && r.test && String(r.test).includes('tsx'));\n"
                        "  assert.ok(rule && Array.isArray(rule.exclude), f);\n"
                        "  for (const p of CLJS_OUTPUT_PATHS) assert.ok(rule.exclude.includes(p), f);\n"
                        "  assert.ok(!rule.exclude.some((e) =>\n"
                        "    e instanceof RegExp && e.test('/cljs-ts-mage/src/a.ts')), f);\n"
                        "}\n")
            {:keys [exit err]} (p/sh {:dir u/project-root-directory :continue true} "node" "-e" script)]
        (is (zero? exit) err)))))

(deftest generated-node-test-runner-rejects-zero-tests-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-zero-tests-"})]
    (try
      (let [bin (cljs/resolve-binary!)]
        (fs/create-dirs (fs/path tmp "src" "demo"))
        (fs/create-dirs (fs/path tmp "test" "demo"))
        (spit (fs/file tmp "deps.edn") "{:paths [\"src\" \"test\"]}\n")
        (spit (fs/file tmp "shadow-cljs.edn")
              "{:builds {:test {:target :node-test :ns-regexp \"^demo\\\\..*-test$\"}}}\n")
        (spit (fs/file tmp "test" "demo" "empty_test.cljs")
              "(ns demo.empty-test (:require [cljs.test]))\n")
        (let [out-dir (str (fs/path tmp "out"))
              comp    (p/sh {:dir (str tmp) :continue true}
                            bin "compile" "--project" (str tmp) "--build" "test"
                            "--mode" "dev" "--no-source-map" "--no-dts" "--out" out-dir)
              run     (p/sh {:dir (str tmp) :continue true}
                            "node" (str (fs/path out-dir "node-test-runner.js")))]
          (is (zero? (:exit comp)) (:err comp))
          (is (= 1 (:exit run)))
          (is (str/includes? (:err run) "cljs.test ran 0 tests"))))
      (finally
        (fs/delete-tree tmp)))))
