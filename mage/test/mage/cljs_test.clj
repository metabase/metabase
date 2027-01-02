(ns mage.cljs-test
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [mage.cljs :as cljs]
   [mage.util :as u])
  (:import
   (java.io FileInputStream)
   (java.security MessageDigest)))

(set! *warn-on-reflection* true)

(defn- write-executable! [file content]
  (spit file content)
  (fs/set-posix-file-permissions file "rwxr-xr-x")
  file)

(defn- sha256-of-file [path]
  (let [digest (MessageDigest/getInstance "SHA-256")
        buffer (byte-array 65536)]
    (with-open [in (FileInputStream. (fs/file path))]
      (loop []
        (let [n (.read in buffer)]
          (when (pos? n)
            (.update digest buffer 0 n)
            (recur)))))
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest digest)))))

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
  (doseq [[os arch] [["FreeBSD" "amd64"] ["Windows 11" "amd64"]]]
    (let [ex (try
               (cljs/platform os arch)
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (re-find #"Unsupported platform" (ex-message ex)))
      (is (str/includes? (:mage/error (ex-data ex)) "CLJS_TS_BIN"))
      (is (not (str/includes? (:mage/error (ex-data ex)) "PATH"))
          "unsupported platform error must not suggest unreachable PATH fallback"))))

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
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--dts-out must not be blank"
                        (cljs/cli-args "test" {:project-dir "/repo" :dts-out ""})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--dts-out must not be blank"
                        (cljs/cli-args "compile" {:project-dir "/repo" :dts-out "   "})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--build must not be blank"
                        (cljs/cli-args "compile" {:project-dir "/repo" :build ""})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--build must not be blank"
                        (cljs/cli-args "test" {:project-dir "/repo" :build "   "})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown action"
                        (cljs/cli-args "bogus" {:project-dir "/repo"}))))

(deftest cli-args-rejects-non-test-build-for-test-action-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-build-target-"})]
    (try
      (spit (fs/file tmp "shadow-cljs.edn")
            "{:nrepl {:port #shadow/env [\"NREPL_PORT\" 9000]}
              :builds {:app {:target :npm-module} :test {:target :node-test}}}")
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
      (let [non-exec (fs/file tmp "not-executable")]
        (spit non-exec "#!/bin/sh\necho hi\n")
        (fs/set-posix-file-permissions non-exec "rw-r--r--")
        (doseq [bad-val ["" "   " (str (fs/file tmp "nope")) (str non-exec)]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"CLJS_TS_BIN"
                                (cljs/resolve-binary!
                                 {:env         {"CLJS_TS_BIN" bad-val}
                                  :which-fn    (constantly "/usr/local/bin/cljs_ts")
                                  :local-bin   (str (fs/file tmp "local"))
                                  :download-fn (fn [& _]
                                                 (throw (ex-info "should not download" {})))})))))
      (finally
        (fs/delete-tree tmp)))))

(deftest resolve-binary-unpinned-requires-explicit-sha256-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-unpinned-sha-"})]
    (try
      (let [marker     (fs/file tmp "unpinned-executed.marker")
            fake-ext   (write-executable! (fs/file tmp "fake-ext")
                                          (str "#!/bin/sh\ntouch " marker "\necho 'cljs_ts 99.0.1'\n"))
            good-ext   (write-executable! (fs/file tmp "good-ext") "#!/bin/sh\necho 'cljs_ts 99.0.1'\n")
            good-sha   (sha256-of-file good-ext)
            other-sha  (apply str (repeat 64 \c))
            local-bin  (fs/file tmp "local-cljs-ts")
            downloaded (atom nil)]
        (testing "missing or malformed CLJS_TS_SHA256 fails closed without executing PATH binary"
          (doseq [env-map [{} {"CLJS_TS_SHA256" "not-hex"}]]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"requires explicit SHA-256"
                                  (cljs/resolve-binary! {:env         env-map
                                                         :version     "99.0.1"
                                                         :which-fn    (constantly (str fake-ext))
                                                         :local-bin   (str local-bin)
                                                         :download-fn (fn [& _] (reset! downloaded true))}))))
          (is (not (fs/exists? marker)))
          (is (nil? @downloaded)))
        (testing "matching unpinned external PATH binary is accepted by SHA-256"
          (is (= (str good-ext)
                 (cljs/resolve-binary! {:env         {"CLJS_TS_SHA256" good-sha}
                                        :version     "99.0.1"
                                        :which-fn    (constantly (str good-ext))
                                        :local-bin   (str local-bin)
                                        :download-fn (fn [& _] (reset! downloaded true))})))
          (is (nil? @downloaded)))
        (testing "mismatched external PATH binary is never executed and falls back to download"
          (is (= (str local-bin)
                 (cljs/resolve-binary! {:env         {"CLJS_TS_SHA256" other-sha}
                                        :version     "99.0.1"
                                        :which-fn    (constantly (str fake-ext))
                                        :local-bin   (str local-bin)
                                        :download-fn (fn [dest ver]
                                                       (reset! downloaded [dest ver])
                                                       dest)})))
          (is (= [(str local-bin) "99.0.1"] @downloaded))
          (is (not (fs/exists? marker)))))
      (finally
        (fs/delete-tree tmp)))))

(deftest resolve-binary-pinned-external-path-and-cache-hit-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-ext-pin-"})]
    (try
      (let [marker     (fs/file tmp "ext-executed.marker")
            fake-ext   (write-executable! (fs/file tmp "fake-ext")
                                          (str "#!/bin/sh\ntouch " marker "\necho 'cljs_ts 99.1.0'\n"))
            good-ext   (write-executable! (fs/file tmp "good-ext") "#!/bin/sh\necho 'good'\n")
            good-sha   (sha256-of-file good-ext)
            pins       {"99.1.0" {"darwin-arm64" {:mage.cljs/binary good-sha}}}
            local-bin  (fs/file tmp "local-bin")
            downloaded (atom nil)]
        (testing "tampered external PATH binary is not executed and triggers download"
          (is (= (str local-bin)
                 (cljs/resolve-binary! {:env             {}
                                        :version         "99.1.0"
                                        :platform-suffix "darwin-arm64"
                                        :pinned-digests  pins
                                        :which-fn        (constantly (str fake-ext))
                                        :local-bin       (str local-bin)
                                        :download-fn     (fn [dest ver] (reset! downloaded [dest ver]) dest)})))
          (is (= [(str local-bin) "99.1.0"] @downloaded))
          (is (not (fs/exists? marker))))
        (testing "matching external PATH binary is accepted"
          (reset! downloaded nil)
          (is (= (str good-ext)
                 (cljs/resolve-binary! {:env             {}
                                        :version         "99.1.0"
                                        :platform-suffix "darwin-arm64"
                                        :pinned-digests  pins
                                        :which-fn        (constantly (str good-ext))
                                        :local-bin       (str local-bin)
                                        :download-fn     (fn [& _] (reset! downloaded true))})))
          (is (nil? @downloaded)))
        (testing "valid managed cache hit skips download"
          (fs/copy good-ext local-bin {:replace-existing true})
          (fs/set-posix-file-permissions local-bin "rwxr-xr-x")
          (reset! downloaded nil)
          (is (= (str local-bin)
                 (cljs/resolve-binary! {:env             {}
                                        :version         "99.1.0"
                                        :platform-suffix "darwin-arm64"
                                        :pinned-digests  pins
                                        :which-fn        (constantly nil)
                                        :local-bin       (str local-bin)
                                        :download-fn     (fn [& _] (reset! downloaded true))})))
          (is (nil? @downloaded)))
        (testing "unreadable execute-only PATH binary falls back cleanly to managed cache"
          (let [exec-only (write-executable! (fs/file tmp "exec-only") "#!/bin/sh\necho x\n")]
            (try
              (fs/set-posix-file-permissions exec-only "--x--x--x")
              (is (= (str local-bin)
                     (cljs/resolve-binary! {:env             {}
                                            :version         "99.1.0"
                                            :platform-suffix "darwin-arm64"
                                            :pinned-digests  pins
                                            :which-fn        (constantly (str exec-only))
                                            :local-bin       (str local-bin)
                                            :download-fn     (fn [& _] (throw (ex-info "should use cache" {})))})))
              (finally
                (fs/set-posix-file-permissions exec-only "rwxr-xr-x"))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest resolve-binary-unsupported-platform-fails-closed-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-unsup-"})]
    (try
      (let [marker    (fs/file tmp "unsup-executed.marker")
            local-bin (write-executable! (fs/file tmp "local-cljs-ts")
                                         (str "#!/bin/sh\ntouch " marker "\necho 'cljs_ts 99.1.0'\n"))
            pins      {"99.1.0" {"darwin-arm64" {:mage.cljs/binary (apply str (repeat 64 \a))}}}]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unsupported platform"
                              (cljs/resolve-binary! {:env             {}
                                                     :version         "99.1.0"
                                                     :platform-suffix "windows-x86_64"
                                                     :pinned-digests  pins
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
                                          (str "#!/bin/sh\ntouch " marker "\necho 'cljs_ts 99.1.0'\n"))
            pins       {"99.1.0" {"darwin-arm64" {:mage.cljs/binary (apply str (repeat 64 \b))}}}
            downloaded (atom nil)]
        (is (= (str local-bin)
               (cljs/resolve-binary! {:env             {}
                                      :version         "99.1.0"
                                      :platform-suffix "darwin-arm64"
                                      :pinned-digests  pins
                                      :which-fn        (constantly (str local-bin))
                                      :local-bin       (str local-bin)
                                      :download-fn     (fn [dest ver]
                                                         (reset! downloaded [dest ver])
                                                         dest)})))
        (is (= [(str local-bin) "99.1.0"] @downloaded))
        (is (not (fs/exists? marker)) "tampered cached binary must not be executed"))
      (finally
        (fs/delete-tree tmp)))))

(deftest resolve-binary-versioned-cache-paths-test
  (let [seen     (atom [])
        fake-sha (apply str (repeat 64 \d))]
    (doseq [ver ["99.0.1" "99.0.2"]]
      (cljs/resolve-binary! {:env             {}
                             :version         ver
                             :expected-sha256 fake-sha
                             :platform-suffix "linux-x86_64"
                             :which-fn        (constantly nil)
                             :download-fn     (fn [dest _] (swap! seen conj dest) dest)}))
    (is (= 2 (count (set @seen))))
    (is (str/includes? (first @seen) "cljs_ts-99.0.1-linux-x86_64"))
    (is (str/includes? (second @seen) "cljs_ts-99.0.2-linux-x86_64"))))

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

(deftest download-release-unpinned-requires-explicit-sha256-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-dl-"})]
    (try
      (let [src-dir    (fs/create-dirs (fs/path tmp "src"))
            bin-src    (write-executable! (fs/file src-dir "cljs_ts") "#!/bin/sh\necho 'cljs_ts 99.9.9'\n")
            archive    (fs/file tmp "cljs-ts-v99.9.9-linux-x86_64.tar.gz")
            dest       (fs/file tmp "bin" "cljs_ts")
            prior-text "#!/bin/sh\necho 'prior-unpinned'\n"]
        (assert (zero? (:exit (p/sh "tar" "-C" (str src-dir) "-czf" (str archive) "cljs_ts"))))
        (fs/create-dirs (fs/parent dest))
        (write-executable! dest prior-text)
        (let [good-tar (sha256-of-file archive)
              good-bin (sha256-of-file bin-src)
              bad-sha  (apply str (repeat 64 \0))
              stub-dl  (fn [sums-text]
                         (fn [url target]
                           (if (str/ends-with? url "SHA256SUMS.txt")
                             (spit target sums-text)
                             (fs/copy archive target {:replace-existing true}))))]
          (testing "fails closed without explicit expected-sha256"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"requires explicit SHA-256"
                                  (cljs/download-release!
                                   (str dest) "99.9.9"
                                   {:platform-suffix  "linux-x86_64"
                                    :download-file-fn (stub-dl (str good-tar "  cljs-ts-v99.9.9-linux-x86_64.tar.gz\n"))})))
            (is (= prior-text (slurp dest))))
          (testing "fails closed when asset is absent from SHA256SUMS.txt"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Asset not found in SHA256SUMS.txt"
                                  (cljs/download-release!
                                   (str dest) "99.9.9"
                                   {:platform-suffix  "linux-x86_64"
                                    :expected-sha256  good-bin
                                    :download-file-fn (stub-dl (str good-tar "  other-asset.tar.gz\n"))})))
            (is (= prior-text (slurp dest))))
          (testing "fails closed on archive digest mismatch"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"SHA-256 mismatch"
                                  (cljs/download-release!
                                   (str dest) "99.9.9"
                                   {:platform-suffix  "linux-x86_64"
                                    :expected-sha256  good-bin
                                    :download-file-fn (stub-dl (str bad-sha "  cljs-ts-v99.9.9-linux-x86_64.tar.gz\n"))})))
            (is (= prior-text (slurp dest))))
          (testing "fails closed on extracted binary digest mismatch"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"SHA-256 mismatch"
                                  (cljs/download-release!
                                   (str dest) "99.9.9"
                                   {:platform-suffix  "linux-x86_64"
                                    :expected-sha256  bad-sha
                                    :download-file-fn (stub-dl (str good-tar "  cljs-ts-v99.9.9-linux-x86_64.tar.gz\n"))})))
            (is (= prior-text (slurp dest))))
          (testing "accepts matching SHA256SUMS.txt and explicit binary SHA-256"
            (is (= (str dest)
                   (cljs/download-release!
                    (str dest) "99.9.9"
                    {:platform-suffix  "linux-x86_64"
                     :expected-sha256  good-bin
                     :download-file-fn (stub-dl (str good-tar "  cljs-ts-v99.9.9-linux-x86_64.tar.gz\n"))})))
            (is (fs/executable? dest))
            (is (= (slurp bin-src) (slurp dest))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest download-release-rejects-corrupt-missing-and-symlink-tarballs-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-bad-tar-"})]
    (try
      (let [dest       (fs/file tmp "bin" "cljs_ts")
            prior-text "#!/bin/sh\necho 'keep'\n"
            fake-bin   (apply str (repeat 64 \e))]
        (fs/create-dirs (fs/parent dest))
        (write-executable! dest prior-text)
        (testing "corrupt tarball fails extraction"
          (let [corrupt (fs/file tmp "corrupt.tar.gz")]
            (spit corrupt "not a gzip archive")
            (let [tar-sha (sha256-of-file corrupt)]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to extract"
                                    (cljs/download-release!
                                     (str dest) "99.2.0"
                                     {:platform-suffix  "linux-x86_64"
                                      :pinned-digests   {"99.2.0" {"linux-x86_64" {:mage.cljs/tarball tar-sha
                                                                                   :mage.cljs/binary  fake-bin}}}
                                      :download-file-fn (fn [_ target] (fs/copy corrupt target {:replace-existing true}))})))
              (is (= prior-text (slurp dest))))))
        (testing "tarball missing cljs_ts member fails extraction"
          (let [src-dir (fs/create-dirs (fs/path tmp "missing-src"))
                archive (fs/file tmp "missing.tar.gz")]
            (spit (fs/file src-dir "other.txt") "hello")
            (assert (zero? (:exit (p/sh "tar" "-C" (str src-dir) "-czf" (str archive) "other.txt"))))
            (let [tar-sha (sha256-of-file archive)]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to extract"
                                    (cljs/download-release!
                                     (str dest) "99.2.1"
                                     {:platform-suffix  "linux-x86_64"
                                      :pinned-digests   {"99.2.1" {"linux-x86_64" {:mage.cljs/tarball tar-sha
                                                                                   :mage.cljs/binary  fake-bin}}}
                                      :download-file-fn (fn [_ target] (fs/copy archive target {:replace-existing true}))})))
              (is (= prior-text (slurp dest))))))
        (testing "tarball containing symlinked cljs_ts member is rejected"
          (let [src-dir (fs/create-dirs (fs/path tmp "sym-src"))
                archive (fs/file tmp "sym.tar.gz")]
            (fs/create-sym-link (fs/path src-dir "cljs_ts") "/bin/sh")
            (assert (zero? (:exit (p/sh "tar" "-C" (str src-dir) "-czf" (str archive) "cljs_ts"))))
            (let [tar-sha (sha256-of-file archive)]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Archive did not contain regular cljs_ts binary"
                                    (cljs/download-release!
                                     (str dest) "99.2.2"
                                     {:platform-suffix  "linux-x86_64"
                                      :pinned-digests   {"99.2.2" {"linux-x86_64" {:mage.cljs/tarball tar-sha
                                                                                   :mage.cljs/binary  fake-bin}}}
                                      :download-file-fn (fn [_ target] (fs/copy archive target {:replace-existing true}))})))
              (is (= prior-text (slurp dest)))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest clean-out-dir-allowed-paths-and-preserves-unlisted-siblings-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-clean-ok-"})]
    (try
      (let [repo          (fs/create-dirs (fs/path tmp "repo"))
            target-cljs   (fs/create-dirs (fs/path repo "target" "cljs_dev"))
            custom-owned  (fs/create-dirs (fs/path tmp "custom-owned"))
            nested-empty  (fs/create-dirs (fs/path custom-owned "nested" "sub"))
            nested-shared (fs/create-dirs (fs/path custom-owned "shared"))
            notes         (fs/file custom-owned "notes.txt")
            shared-keep   (fs/file nested-shared "fixture.json")]
        (spit (fs/file target-cljs "old.js") "old")
        (spit (fs/file custom-owned ".cljs-ts-manifest.txt")
              "js:old.js\ndts:nested/sub/old.d.ts\nmap:shared/old.js.map\n")
        (spit (fs/file custom-owned "old.js") "old")
        (spit (fs/file nested-empty "old.d.ts") "export {};")
        (spit (fs/file nested-shared "old.js.map") "{}")
        (spit notes "do-not-delete")
        (spit shared-keep "{\"keep\":true}")
        (cljs/clean-out-dir! (str repo) "target/cljs_dev")
        (is (fs/directory? target-cljs))
        (is (not (fs/exists? (fs/file target-cljs "old.js"))))
        (cljs/clean-out-dir! (str repo) (str custom-owned))
        (is (fs/directory? custom-owned))
        (is (not (fs/exists? (fs/file custom-owned "old.js"))))
        (is (not (fs/exists? (fs/file nested-empty "old.d.ts"))))
        (is (not (fs/exists? (fs/file nested-shared "old.js.map"))))
        (is (not (fs/exists? (fs/file custom-owned ".cljs-ts-manifest.txt"))))
        (is (not (fs/exists? nested-empty)) "empty manifest subdirs are pruned")
        (is (fs/exists? notes) "unlisted sibling file notes.txt must survive --clean")
        (is (= "do-not-delete" (slurp notes)))
        (is (fs/exists? shared-keep) "unlisted file in shared subdir must survive --clean"))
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

(deftest clean-out-dir-refuses-symlink-bypasses-and-malicious-manifests-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-sym-bypass-"})]
    (try
      (let [repo          (fs/create-dirs (fs/path tmp "repo"))
            repo-b        (fs/create-dirs (fs/path tmp "repo-b"))
            shared        (fs/create-dirs (fs/path tmp "shared" "cljs_dev"))
            ext-keep      (fs/file shared "keep.txt")
            sym-manifest  (fs/create-dirs (fs/path tmp "sym-manifest-dir"))
            real-manifest (fs/file tmp "real-manifest.txt")
            owned-dir     (fs/create-dirs (fs/path tmp "owned-dir"))
            live-link-in  (fs/path repo "target" "live-link")
            live-link-out (fs/path tmp "live-link-out")
            escape-dir    (fs/create-dirs (fs/path tmp "escape-dir"))
            escape-target (fs/file tmp "victim.txt")]
        (fs/create-dirs (fs/path repo "target"))
        (spit ext-keep "shared-data")
        (spit (fs/file shared ".cljs-ts-manifest.txt") "js:old.js\n")
        (spit (fs/file shared "old.js") "old")
        (fs/create-sym-link (fs/path repo-b "target") (fs/path tmp "shared"))
        (testing "symlinked target/ is refused even when .cljs-ts-manifest.txt exists at destination"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refusing to clean"
                                (cljs/clean-out-dir! (str repo-b) "target/cljs_dev")))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refusing to clean"
                                (cljs/clean-out-dir! (str repo-b) (str (fs/path repo-b "target" "cljs_dev")))))
          (is (fs/exists? ext-keep))
          (is (fs/exists? (fs/file shared "old.js"))))
        (testing "symlinked .cljs-ts-manifest.txt is refused"
          (spit real-manifest "js:old.js\n")
          (spit (fs/file sym-manifest "old.js") "old")
          (fs/create-sym-link (fs/path sym-manifest ".cljs-ts-manifest.txt") real-manifest)
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refusing to clean"
                                (cljs/clean-out-dir! (str repo) (str sym-manifest))))
          (is (fs/exists? (fs/file sym-manifest "old.js"))))
        (testing "live symlinks pointing outside target/ are refused even when target has manifest"
          (spit (fs/file owned-dir ".cljs-ts-manifest.txt") "js:old.js\n")
          (spit (fs/file owned-dir "old.js") "old")
          (fs/create-sym-link live-link-in owned-dir)
          (fs/create-sym-link live-link-out owned-dir)
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refusing to clean"
                                (cljs/clean-out-dir! (str repo) "target/live-link")))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refusing to clean"
                                (cljs/clean-out-dir! (str repo) (str live-link-out))))
          (is (fs/exists? (fs/file owned-dir "old.js"))))
        (testing "manifest entries with .. or symlinks or invalid prefixes are refused without deleting"
          (spit escape-target "must-survive")
          (spit (fs/file escape-dir "ok.js") "ok")
          (doseq [bad-manifest ["js:../victim.txt\njs:ok.js\n"
                                (str "js:" escape-target "\n")
                                "bogus-line\n"]]
            (spit (fs/file escape-dir ".cljs-ts-manifest.txt") bad-manifest)
            (is (thrown? clojure.lang.ExceptionInfo
                         (cljs/clean-out-dir! (str repo) (str escape-dir))))
            (is (fs/exists? escape-target))
            (is (fs/exists? (fs/file escape-dir "ok.js"))))
          (fs/create-sym-link (fs/path escape-dir "link.js") escape-target)
          (spit (fs/file escape-dir ".cljs-ts-manifest.txt") "js:link.js\n")
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Symlink target in manifest"
                                (cljs/clean-out-dir! (str repo) (str escape-dir))))
          (is (fs/exists? escape-target))))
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

(deftest run-validates-clean-before-resolve-and-cleans-only-after-resolve-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-run-clean-order-"})]
    (try
      (let [repo          (fs/create-dirs (fs/path tmp "repo"))
            out-dir       (fs/create-dirs (fs/path repo "target" "cljs_dev"))
            existing-js   (fs/file out-dir "working.js")
            unrelated-dir (fs/create-dirs (fs/path tmp "unrelated"))
            resolve-calls (atom 0)
            deps-calls    (atom 0)]
        (spit existing-js "console.log('keep');")
        (testing "invalid --clean target fails BEFORE resolve-binary! is called"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refusing to clean"
                                (cljs/run! {:arguments         ["compile"]
                                            :options           {:clean true :out (str unrelated-dir)}
                                            :project-dir       (str repo)
                                            :resolve-binary-fn (fn [] (swap! resolve-calls inc) "/bin/true")
                                            :prepare-deps-fn   (fn [& _] (swap! deps-calls inc))})))
          (is (zero? @resolve-calls))
          (is (zero? @deps-calls)))
        (testing "when resolve-binary! fails, existing output is NOT destroyed"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"offline failure"
                                (cljs/run! {:arguments         ["compile"]
                                            :options           {:clean true}
                                            :project-dir       (str repo)
                                            :resolve-binary-fn (fn [] (throw (ex-info "offline failure" {})))
                                            :prepare-deps-fn   (fn [& _] (swap! deps-calls inc))})))
          (is (fs/exists? existing-js) "working compiled output must survive failed binary resolution"))
        (testing "run! refuses --clean through symlinked target/ even with manifest"
          (let [repo-sym (fs/create-dirs (fs/path tmp "repo-sym"))
                shared   (fs/create-dirs (fs/path tmp "shared-run" "cljs_dev"))]
            (spit (fs/file shared ".cljs-ts-manifest.txt") "js:old.js\n")
            (spit (fs/file shared "old.js") "old")
            (fs/create-sym-link (fs/path repo-sym "target") (fs/path tmp "shared-run"))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refusing to clean"
                                  (cljs/run! {:arguments         ["compile"]
                                              :options           {:clean true}
                                              :project-dir       (str repo-sym)
                                              :resolve-binary-fn (fn [] (throw (ex-info "must not resolve" {})))
                                              :prepare-deps-fn   (fn [& _])})))
            (is (fs/exists? (fs/file shared "old.js"))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest missing-cljs-deps-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-m2-"})]
    (try
      (let [repo (fs/create-dirs (fs/path tmp "repo"))
            m2   (fs/create-dirs (fs/path tmp "m2"))
            jar  (fs/path m2 "com" "lambdaisland" "glogi" "1.3.169" "glogi-1.3.169.jar")]
        (spit (fs/file repo "deps.edn")
              "{:aliases {:cljs {:extra-deps {com.lambdaisland/glogi {:mvn/version \"1.3.169\"}}}}}\n")
        (is (= [(str jar)] (cljs/missing-cljs-deps (str repo) {"M2_REPO" (str m2)})))
        (fs/create-dirs (fs/parent jar))
        (spit (fs/file jar) "jar-bytes")
        (is (= [] (cljs/missing-cljs-deps (str repo) {"M2_REPO" (str m2)}))))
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
                     (cljs/run! {:arguments       ["test"]
                                 :options         {}
                                 :project-dir     (str tmp)
                                 :bin             (str fail-bin)
                                 :prepare-deps-fn (fn [& _])})
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
            (is (= 17 (:babashka/exit (ex-data ex))))
            (is (not (fs/exists? marker)))))
        (testing "non-zero Node runner exit propagates to caller"
          (let [ex (try
                     (cljs/run! {:arguments       ["test"]
                                 :options         {}
                                 :project-dir     (str tmp)
                                 :bin             (str ok-bin)
                                 :prepare-deps-fn (fn [& _])})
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

(deftest log-capture-shim-test
  (load-file (str (fs/path u/project-root-directory
                           "cljs" "macro-shims" "metabase" "util" "log" "capture.cljc")))
  (testing "rejects invalid forms including capture-logf"
    (doseq [form ['(metabase.util.log.capture/with-log-messages-for-level [msgs :debig] (msgs))
                  '(metabase.util.log.capture/with-log-messages-for-level [msgs] (msgs))
                  '(metabase.util.log.capture/with-log-messages-for-level [] :body)
                  '(metabase.util.log.capture/with-log-messages-for-level [msgs :info])
                  '(metabase.util.log.capture/with-log-messages-for-level [msgs 'metabase.foo] (msgs))
                  '(metabase.util.log.capture/with-log-messages-for-level ["not-sym" :info] :body)
                  '(metabase.util.log.capture/capture-logp "metabase.foo" :debig "hi")
                  '(metabase.util.log.capture/capture-logf "metabase.foo" :debig "hi %s" 1)]]
      (is (thrown? clojure.lang.ExceptionInfo (macroexpand-1 form))
          (str "Expected ExceptionInfo for " (pr-str form)))))
  (testing "positive macroexpansion for :explode, list bindings, and multi-binding nesting order"
    (is (= '(metabase.util.log.capture/do-with-log-messages-for-level
             "metabase" 0 (clojure.core/fn [msgs] (do (msgs))))
           (macroexpand-1 '(metabase.util.log.capture/with-log-messages-for-level [msgs :explode] (msgs)))))
    (is (= '(metabase.util.log.capture/do-with-log-messages-for-level
             "metabase.foo" 6 (clojure.core/fn [msgs] (do (msgs))))
           (macroexpand-1 '(metabase.util.log.capture/with-log-messages-for-level (msgs metabase.foo) (msgs)))))
    (is (= '(metabase.util.log.capture/do-with-log-messages-for-level
             "metabase.b" 5
             (clojure.core/fn [b]
               (metabase.util.log.capture/do-with-log-messages-for-level
                "metabase.a" 4
                (clojure.core/fn [a] (do (a) (b))))))
           (macroexpand-1 '(metabase.util.log.capture/with-log-messages-for-level
                             [a ["metabase.a" :info]
                              b [metabase.b :debug]]
                             (a)
                             (b))))))
  (testing "positive macroexpansion for capture-logp and capture-logf including :explode"
    (let [exp-p (macroexpand-1 '(metabase.util.log.capture/capture-logp "metabase.x" :explode "boom"))
          exp-f (macroexpand-1 '(metabase.util.log.capture/capture-logf "metabase.x" :warn "hi %s" 1))]
      (is (= 'clojure.core/when-let (first exp-p)))
      (is (= '(metabase.util.log.capture/*capture-logs-fn* "metabase.x" 0) (second (second exp-p))))
      (is (= 'metabase.util.log.capture/capture-logp! (first (nth exp-p 2))))
      (is (= 'clojure.core/when-let (first exp-f)))
      (is (= '(metabase.util.log.capture/*capture-logs-fn* "metabase.x" 3) (second (second exp-f))))
      (is (= 'metabase.util.log.capture/capture-logf! (first (nth exp-f 2)))))))

(defrecord ^:private PerfTestRecord [a b])

(deftest performance-shim-parity-test
  (load-file (str (fs/path u/project-root-directory
                           "cljs" "macro-shims" "metabase" "util" "performance.cljc")))
  (let [p-reduce        (resolve 'metabase.util.performance/reduce)
        p-update-vals   (resolve 'metabase.util.performance/update-vals)
        p-update-keys   (resolve 'metabase.util.performance/update-keys)
        p-walk          (resolve 'metabase.util.performance/walk)
        p-prewalk       (resolve 'metabase.util.performance/prewalk)
        p-postwalk      (resolve 'metabase.util.performance/postwalk)
        p-keywordize    (resolve 'metabase.util.performance/keywordize-keys)
        p-add-meta      (resolve 'metabase.util.performance/add-original-meta)
        p-kv-reduce     (resolve 'metabase.util.performance/kv-reduce)
        p-remove-idx    (resolve 'metabase.util.performance/remove-by-index)
        p-juxt*         (resolve 'metabase.util.performance/juxt*)
        p-insert        (resolve 'metabase.util.performance/insert)
        p-transpose     (resolve 'metabase.util.performance/transpose)
        p-dropv         (resolve 'metabase.util.performance/dropv)
        p-mapv-unch     (resolve 'metabase.util.performance/mapv-mostly-unchanged)]
    (testing "reduce 2/3/4/5/6-arity and reduced"
      (is (= 6 (p-reduce + [1 2 3])))
      (is (= 10 (p-reduce + 0 [1 2 3 4])))
      (is (= 0 (p-reduce + 0 nil)))
      (is (= 20 (p-reduce + 0 [1 2 3 4] [1 2 3 4])))
      (is (= 30 (p-reduce + 0 [1 2 3 4] [1 2 3 4] [1 2 3 4])))
      (is (= 40 (p-reduce + 0 [1 2 3 4] [1 2 3 4] [1 2 3 4] [1 2 3 4])))
      (is (= 3 (p-reduce (fn [acc x y] (if (= x 2) (reduced acc) (+ acc x y))) 0 [1 2 3] [2 4 6]))))
    (testing "update-vals preserves vectors, maps, nil, metadata, and identity"
      (let [v (with-meta [1 2 3] {:tag :vec})
            m (with-meta {:a 1 :b 2} {:tag :map})]
        (is (= [2 3 4] (p-update-vals v inc)))
        (is (vector? (p-update-vals v inc)))
        (is (= {:tag :vec} (meta (p-update-vals v inc))))
        (is (identical? v (p-update-vals v identity)))
        (is (= {:a 2 :b 3} (p-update-vals m inc)))
        (is (= {:tag :map} (meta (p-update-vals m inc))))
        (is (identical? m (p-update-vals m identity)))
        (is (= {} (p-update-vals nil inc)))))
    (testing "update-keys preserves metadata and identity"
      (let [m (with-meta {:a 1 :b 2} {:tag :k})]
        (is (= {"a" 1 "b" 2} (p-update-keys m name)))
        (is (= {:tag :k} (meta (p-update-keys m name))))
        (is (identical? m (p-update-keys m identity)))
        (is (= {} (p-update-keys nil name)))))
    (testing "walk 3-arity and 4-arity walk map keys and values separately (not MapEntry pairs)"
      (let [seen (atom [])]
        (is (= {:a 2 :b 3}
               (p-postwalk (fn [x]
                             (swap! seen conj x)
                             (if (number? x) (inc x) x))
                           {:a 1 :b 2})))
        (is (not-any? map-entry? @seen) "postwalk must never visit MapEntry pairs"))
      (is (= {2 "1" 3 "2" 4 "3"}
             (p-postwalk #(cond-> % (number? %) inc) {1 "1" 2 "2" 3 "3"})))
      (is (= {2 "1" 3 "2" 4 "3"}
             (p-postwalk #(cond-> % (number? %) inc) {3 "3" 2 "2" 1 "1"})))
      (is (= {:a 11 :b 2}
             (p-walk identity
                     (fn [k v] (if (= k :a) (+ v 10) v))
                     identity
                     {:a 1 :b 2})))
      (let [s (with-meta (sorted-set-by > 1 2 3) {:x 1})
            walked (p-walk #(if (= % 2) 20 %) identity s)]
        (is (= [20 3 1] (seq walked)))
        (is (= {:x 1} (meta walked))))
      (let [rec (->PerfTestRecord 1 2)]
        (is (= (->PerfTestRecord 2 3) (p-postwalk #(cond-> % (number? %) inc) rec))))
      (is (= {:a 2} (p-prewalk #(if (number? %) (inc %) %) {:a 1}))))
    (testing "keywordize-keys preserves metadata on nested maps"
      (let [inner  (with-meta {"b" 2} {:inner true})
            outer  (with-meta {"a" inner} {:outer true})
            result (p-keywordize outer)]
        (is (= {:a {:b 2}} result))
        (is (= {:outer true} (meta result)))
        (is (= {:inner true} (meta (:a result))))))
    (testing "pure helper parity (add-original-meta, kv-reduce, remove-by-index, juxt*, insert, transpose, dropv, mapv-mostly-unchanged)"
      (is (= {:m 1} (meta (p-add-meta [1] (with-meta [2] {:m 1})))))
      (is (nil? (p-add-meta nil (with-meta [2] {:m 1}))))
      (is (= {:a 1 :b 2} (p-kv-reduce assoc {} (->PerfTestRecord 1 2))))
      (is (= [10 30] (p-remove-idx [10 20 30] 1)))
      (is (= [2 0] ((p-juxt* [inc dec]) 1)))
      (is (= [1 99 2 3] (p-insert [1 2 3] 1 99)))
      (is (thrown? clojure.lang.ExceptionInfo (p-insert [1 2] 5 99)))
      (is (= [[1 3] [2 4]] (p-transpose [[1 2] [3 4]])))
      (is (= [3 4] (p-dropv 2 [1 2 3 4])))
      (is (= [] (p-dropv 2 nil)))
      (let [v [1 2 3]]
        (is (identical? v (p-mapv-unch identity v)))
        (is (= [9 2 3] (p-mapv-unch #(if (= % 1) 9 %) (subvec [0 1 2 3] 1))))
        (is (= [:k 2] (p-mapv-unch #(if (= % 1) 2 %) (first {:k 1}))))))
    (testing "for and doseq validate vector bindings and modifiers"
      (is (= [2 3 4] (eval '(metabase.util.performance/for [x [1 2 3]] (inc x)))))
      (is (= [[1 10] [3 10]]
             (eval '(metabase.util.performance/for [x [1 2 3] :when (odd? x) y [10]] [x y]))))
      (is (= "1\n2\n"
             (with-out-str (eval '(metabase.util.performance/doseq [x [1 2]] (println x))))))
      (doseq [bad ['(metabase.util.performance/for (x [1 2]) x)
                   '(metabase.util.performance/for [x] x)
                   '(metabase.util.performance/for [x [1 2] :bogus true] x)
                   '(metabase.util.performance/for [:when true] 1)
                   '(metabase.util.performance/doseq (x [1 2]) x)
                   '(metabase.util.performance/doseq [x] x)
                   '(metabase.util.performance/doseq [x [1 2] :bogus true] x)
                   '(metabase.util.performance/doseq [:let [x 1]] x)]]
        (is (thrown? clojure.lang.ExceptionInfo (macroexpand-1 bad))
            (str "Expected ExceptionInfo for " (pr-str bad)))))))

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
            (str config " must not use broad /node_modules|cljs/ regex"))))))
