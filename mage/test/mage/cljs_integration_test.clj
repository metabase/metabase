(ns mage.cljs-integration-test
  "Integration tests for `mage.cljs` that execute the real `cljs_ts` binary and `node`.

  These tests are NOT run by `./bin/mage -test` because backend-only `mage-tests` may run offline or without `node`.
  Run via `./bin/mage -cljs-integration-test` (wired into `.github/workflows/cljs.yml`)."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [mage.cljs :as cljs]
   [mage.util :as u]))

(set! *warn-on-reflection* true)

(deftest generated-node-test-runner-rejects-zero-tests-test
  (let [tmp (fs/create-temp-dir {:prefix "mage-cljs-zero-tests-"})]
    (try
      ;; Reuse an already-cached verified binary if present, otherwise download into the temp directory
      ;; so running this test never mutates `<repo>/bin/.cljs_ts-cache`.
      (let [cached-candidates (when (fs/directory? (fs/path u/project-root-directory "bin" ".cljs_ts-cache"))
                                (fs/glob (fs/path u/project-root-directory "bin" ".cljs_ts-cache") "cljs_ts-*"))
            bin               (cljs/resolve-binary!
                               {:which-fn  (fn [_]
                                             (or (first cached-candidates)
                                                 (fs/which "cljs_ts")))
                                :local-bin (str (fs/path tmp "cljs_ts"))})]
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
