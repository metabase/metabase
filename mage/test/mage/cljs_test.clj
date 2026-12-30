(ns mage.cljs-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [mage.cljs :as cljs]))

(deftest platform-test
  (testing "maps supported OS and CPU architectures to cljs_ts release asset suffixes"
    (is (= "darwin-arm64" (cljs/platform "Mac OS X" "aarch64")))
    (is (= "darwin-arm64" (cljs/platform "Mac OS X" "arm64")))
    (is (= "linux-x86_64" (cljs/platform "Linux" "amd64")))
    (is (= "linux-x86_64" (cljs/platform "Linux" "x86_64")))
    (is (= "linux-arm64" (cljs/platform "Linux" "aarch64")))
    (is (= "linux-arm64" (cljs/platform "Linux" "arm64"))))
  (testing "rejects unsupported platforms with an actionable error"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unsupported platform"
                          (cljs/platform "Mac OS X" "x86_64")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unsupported platform"
                          (cljs/platform "Windows 11" "amd64")))))

(deftest parse-sha256sums-test
  (let [hex-a  (apply str (repeat 64 \a))
        hex-b  (apply str (repeat 64 \b))
        sample (str hex-a "  cljs-ts-v0.1.0-darwin-arm64.tar.gz\n"
                    hex-b "  cljs-ts-v0.1.0-linux-x86_64.tar.gz\n")]
    (is (= {"cljs-ts-v0.1.0-darwin-arm64.tar.gz" hex-a
            "cljs-ts-v0.1.0-linux-x86_64.tar.gz" hex-b}
           (cljs/parse-sha256sums sample)))))

(deftest parse-version-test
  (is (= "0.1.0" (cljs/parse-version "cljs_ts 0.1.0\n")))
  (is (= "0.2.3-rc1" (cljs/parse-version "cljs_ts 0.2.3-rc1")))
  (is (nil? (cljs/parse-version "not a version"))))

(deftest cli-args-test
  (testing "compile defaults to dev mode, target/cljs_dev, source-map enabled, and .d.ts enabled"
    (is (= ["compile" "--project" "/repo" "--build" "app" "--mode" "dev"
            "--out" "/repo/target/cljs_dev" "--source-map"]
           (cljs/cli-args "compile" {:project-dir "/repo"}))))
  (testing "release defaults to release mode, target/cljs_release, source-map enabled, and .d.ts enabled"
    (is (= ["compile" "--project" "/repo" "--build" "app" "--mode" "release"
            "--out" "/repo/target/cljs_release" "--source-map"]
           (cljs/cli-args "release" {:project-dir "/repo"}))))
  (testing "watch uses watch subcommand, dev mode, and forwards watch-only options"
    (is (= ["watch" "--project" "/repo" "--build" "app" "--mode" "dev"
            "--out" "/repo/target/cljs_dev" "--source-map" "--no-dts"
            "--poll-ms" "100" "--debounce-ms" "25" "--max-cycles" "2"]
           (cljs/cli-args "watch" {:project-dir "/repo"
                                   :no-dts      true
                                   :poll-ms     100
                                   :debounce-ms 25
                                   :max-cycles  2}))))
  (testing "test defaults to test build, dev mode, target/cljs_test, --no-source-map, and --no-dts"
    (is (= ["compile" "--project" "/repo" "--build" "test" "--mode" "dev"
            "--out" "/repo/target/cljs_test" "--no-source-map" "--no-dts"]
           (cljs/cli-args "test" {:project-dir "/repo"}))))
  (testing "supports --no-dts, --dts-out, --no-source-map, --out, --build, and --timings"
    (is (= ["compile" "--project" "/repo" "--build" "custom" "--mode" "dev"
            "--out" "/tmp/out" "--no-source-map" "--dts-out" "/tmp/types" "--timings"]
           (cljs/cli-args "compile" {:project-dir   "/repo"
                                     :build         "custom"
                                     :out           "/tmp/out"
                                     :no-source-map true
                                     :dts-out       "/tmp/types"
                                     :timings       true}))))
  (testing "rejects watch-only flags on compile/release, negative watch flags, and unknown actions"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only valid with"
                          (cljs/cli-args "compile" {:project-dir "/repo" :poll-ms 100})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"non-negative"
                          (cljs/cli-args "watch" {:project-dir "/repo" :max-cycles -1})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown action"
                          (cljs/cli-args "bogus" {:project-dir "/repo"})))))

(deftest resolve-binary-precedence-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-test-"})]
    (try
      (let [override-bin (fs/file tmp "override-cljs-ts")
            local-bin    (fs/file tmp "local-cljs-ts")
            downloaded   (atom nil)]
        (spit override-bin "#!/bin/sh\necho 'cljs_ts 0.1.0'\n")
        (fs/set-posix-file-permissions override-bin "rwxr-xr-x")
        (spit local-bin "#!/bin/sh\necho 'cljs_ts 0.1.0'\n")
        (fs/set-posix-file-permissions local-bin "rwxr-xr-x")
        (testing "CLJS_TS_BIN override wins over PATH and local bin"
          (is (= (str override-bin)
                 (cljs/resolve-binary! {:env         {"CLJS_TS_BIN" (str override-bin)}
                                        :which-fn    (constantly "/usr/local/bin/cljs_ts")
                                        :local-bin   (str local-bin)
                                        :download-fn (fn [& _] (reset! downloaded :called))})))
          (is (nil? @downloaded)))
        (testing "empty, whitespace, or missing CLJS_TS_BIN fails fast without falling through"
          (doseq [bad-val ["" "   " (str (fs/file tmp "nope"))]]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"CLJS_TS_BIN"
                                  (cljs/resolve-binary! {:env         {"CLJS_TS_BIN" bad-val}
                                                         :which-fn    (constantly "/usr/local/bin/cljs_ts")
                                                         :local-bin   (str local-bin)
                                                         :download-fn (fn [& _] (reset! downloaded :called))})))))
        (testing "external PATH binary wins over local fallback download"
          (is (= "/opt/mise/cljs_ts"
                 (cljs/resolve-binary! {:env         {}
                                        :which-fn    (constantly "/opt/mise/cljs_ts")
                                        :local-bin   (str local-bin)
                                        :download-fn (fn [& _] (reset! downloaded :called))}))))
        (testing "PATH resolving to managed local bin still validates version and upgrades on mismatch"
          (reset! downloaded nil)
          (is (= (str local-bin)
                 (cljs/resolve-binary! {:env         {}
                                        :which-fn    (constantly (str local-bin))
                                        :local-bin   (str local-bin)
                                        :version     "0.1.0"
                                        :download-fn (fn [& _] (reset! downloaded :called))})))
          (is (nil? @downloaded))
          (is (= (str local-bin)
                 (cljs/resolve-binary! {:env         {}
                                        :which-fn    (constantly (str local-bin))
                                        :local-bin   (str local-bin)
                                        :version     "0.2.0"
                                        :download-fn (fn [dest ver]
                                                       (reset! downloaded [dest ver])
                                                       dest)})))
          (is (= [(str local-bin) "0.2.0"] @downloaded))))
      (finally
        (fs/delete-tree tmp)))))

(deftest clean-out-dir-safety-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-clean-"})]
    (try
      (let [repo          (fs/create-dirs (fs/path tmp "repo"))
            target-cljs   (fs/create-dirs (fs/path repo "target" "cljs_dev"))
            custom-owned  (fs/create-dirs (fs/path tmp "custom-owned"))
            unrelated-dir (fs/create-dirs (fs/path tmp "unrelated"))
            keep-file     (fs/file unrelated-dir "important.txt")
            parent-keep   (fs/file tmp "sibling.txt")]
        (spit (fs/file target-cljs "old.js") "old")
        (spit (fs/file custom-owned ".cljs-ts-manifest.txt") "js:old.js\n")
        (spit (fs/file custom-owned "old.js") "old")
        (spit keep-file "do-not-delete")
        (spit parent-keep "do-not-delete")
        (testing "allows cleaning subdirectories under target/ and compiler-owned custom dirs"
          (cljs/clean-out-dir! (str repo) (str target-cljs))
          (is (fs/directory? target-cljs))
          (is (not (fs/exists? (fs/file target-cljs "old.js"))))
          (cljs/clean-out-dir! (str repo) (str custom-owned))
          (is (fs/directory? custom-owned))
          (is (not (fs/exists? (fs/file custom-owned "old.js")))))
        (testing "refuses cleaning repo root, target root, ancestors (..), or unrelated directories even with manifests"
          (doseq [dir [repo (fs/path repo "target") tmp]]
            (spit (fs/file dir ".cljs-ts-manifest.txt") "js:decoy.js\n"))
          (doseq [unsafe [(str repo)
                          (str (fs/path repo "target"))
                          (str (fs/path repo ".."))
                          (str unrelated-dir)]]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refusing to clean"
                                  (cljs/clean-out-dir! (str repo) unsafe))))
          (is (fs/exists? keep-file))
          (is (fs/exists? parent-keep))))
      (finally
        (fs/delete-tree tmp)))))
