(ns build.frontend-test
  (:require
   [build]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing]]
   [clojure.tools.build.api :as b]
   [environ.core :as env]
   [metabuild-common.core :as u])
  (:import
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(set! *warn-on-reflection* true)

(defn- temp-dir []
  (.toFile (Files/createTempDirectory "build-frontend-test" (make-array FileAttribute 0))))

(deftest build-frontend-skip-cljs-test
  (testing "SKIP_CLJS_BUILD=true asserts prebuilt CLJS exists and runs build-release:js"
    (let [root  (temp-dir)
          calls (atom [])]
      (try
        (spit (doto (io/file root "target" "cljs_release" "cljs.core.js") io/make-parents) "// ok\n")
        (with-redefs [env/env                  {:ci "true", :skip-cljs-build "true", :path "/usr/bin", :user-home "/tmp"}
                      u/project-root-directory (str root)
                      u/sh                     (fn [& args] (swap! calls conj args))]
          (#'build/build-frontend! :ee))
        (is (= [["bun" "run" "build-release:js"]
                ["bun" "run" "build-release:static-viz"]]
               (mapv rest @calls)))
        (finally
          (b/delete {:path (str root)})))))
  (testing "SKIP_CLJS_BUILD=true fails loudly when target/cljs_release/cljs.core.js is missing"
    (let [root  (temp-dir)
          calls (atom [])]
      (try
        (with-redefs [env/env                  {:ci "true", :skip-cljs-build "true", :path "/usr/bin", :user-home "/tmp"}
                      u/project-root-directory (str root)
                      u/sh                     (fn [& args] (swap! calls conj args))]
          (let [ex (try
                     (#'build/build-frontend! :ee)
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
            (is (some? ex))
            (is (re-find #"does not exist" (or (some-> ex ex-cause ex-message) ""))))
          (is (empty? @calls)))
        (finally
          (b/delete {:path (str root)})))))
  (testing "Default build-frontend! runs build-release without skipping CLJS"
    (let [root  (temp-dir)
          calls (atom [])]
      (try
        (with-redefs [env/env                  {:ci "true", :path "/usr/bin", :user-home "/tmp"}
                      u/project-root-directory (str root)
                      u/sh                     (fn [& args] (swap! calls conj args))]
          (#'build/build-frontend! :oss))
        (is (= [["bun" "run" "build-release"]
                ["bun" "run" "build-release:static-viz"]]
               (mapv rest @calls)))
        (finally
          (b/delete {:path (str root)}))))))
