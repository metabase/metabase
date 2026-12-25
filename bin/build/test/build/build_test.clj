(ns build.build-test
  (:require
   [build :as build]
   [build.uberjar :as uberjar]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [clojure.tools.build.api :as b]
   [flatland.ordered.map :as ordered-map]
   [metabuild-common.files :as files]
   [metabuild-common.input :as input]
   [metabuild-common.misc :as misc])
  (:import
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(set! *warn-on-reflection* true)

(defn- plain-text [s]
  (str/replace s #"\u001b\[[0-9;]*m" ""))

(defn- fake-clock []
  (let [now-ms (atom 10000)]
    {:advance!    (fn [ms] (swap! now-ms + ms))
     :start-timer (fn [] @now-ms)
     :since-ms    (fn [started] (- @now-ms started))}))

(deftest step-durations-test
  (testing "each build step reports its own duration instead of cumulative elapsed time"
    (let [{:keys [advance! start-timer since-ms]} (fake-clock)
          steps  (ordered-map/ordered-map
                  :version      (fn [_] (advance! 10))
                  :translations (fn [_] (advance! 500))
                  :licenses     (fn [_] (advance! 0))
                  :python       (fn [_] (advance! 25)))
          output (with-out-str
                   (with-redefs-fn {#'build/all-steps    steps
                                    #'input/interactive? (constantly false)
                                    #'misc/start-timer   start-timer
                                    #'misc/since-ms      since-ms}
                     #(build/build! {:edition :ee
                                     :version "v1.0.0"
                                     :steps   [:version :translations :licenses :python]})))
          lines  (mapv str/trim (str/split-lines (plain-text output)))]
      (is (some #{"Did :version in 10 ms."} lines))
      (is (some #{"Did :translations in 500 ms."} lines))
      (is (some #{"Did :licenses in 0 ms."} lines))
      (is (some #{"Did :python in 25 ms."} lines))
      (is (some #{"All build steps finished in 535 ms."} lines)))))

(deftest background-compile-and-uberjar-durations-test
  (testing "background compile reports its duration and :uberjar times only packaging, not the compile wait"
    (let [{:keys [advance! start-timer since-ms]} (fake-clock)
          compile-started  (promise)
          awaiting-compile (promise)
          received-basis   (atom nil)
          orig-await       @#'build/await-background-compile!
          root             (str (Files/createTempDirectory "build-test-" (make-array FileAttribute 0)))
          steps            (ordered-map/ordered-map
                            :version  (fn [_] (advance! 50))
                            :frontend (fn [_]
                                        (is (true? (deref compile-started 5000 :timeout)))
                                        (advance! 1000))
                            :uberjar  (fn [{:keys [basis]}]
                                        (reset! received-basis basis)
                                        (advance! 200)))]
      (try
        (let [compile-fn (fn [_edition _logs]
                           (deliver compile-started true)
                           (is (true? (deref awaiting-compile 5000 :timeout)))
                           (advance! 400)
                           :compiled-basis)
              await-fn   (fn [bg-compile]
                           (orig-await
                            (update bg-compile :result
                                    (fn [fut]
                                      (delay
                                        (deliver awaiting-compile true)
                                        @fut)))))
              output     (with-out-str
                           (with-redefs-fn {#'build/all-steps                 steps
                                            #'build/github-actions?           (constantly true)
                                            #'build/await-background-compile! await-fn
                                            #'uberjar/compile!                compile-fn
                                            #'files/project-root-directory    root
                                            #'input/interactive?              (constantly false)
                                            #'misc/start-timer                start-timer
                                            #'misc/since-ms                   since-ms}
                             #(build/build! {:edition :ee
                                             :version "v1.0.0"
                                             :steps   [:version :frontend :uberjar]})))
              lines      (mapv str/trim (str/split-lines (plain-text output)))]
          (is (= :compiled-basis @received-basis))
          (is (some #{"Did :version in 50 ms."} lines))
          (is (some #{"Did :frontend in 1000 ms."} lines))
          (is (some #{"::group::compile (ran in the background in 1400 ms; uberjar waited 400 ms for it)"}
                    lines))
          (is (some #{"Did :uberjar in 200 ms."} lines))
          (is (some #{"All build steps finished in 1650 ms."} lines)))
        (finally
          (b/delete {:path root}))))))

(deftest background-compile-finishes-early-test
  (testing "background compile reports its duration when it finishes before :uberjar needs it"
    (let [{:keys [advance! start-timer since-ms]} (fake-clock)
          compile-started (promise)
          release-compile (promise)
          started-compile (atom nil)
          orig-start      @#'build/start-background-compile!
          root            (str (Files/createTempDirectory "build-test-" (make-array FileAttribute 0)))
          steps           (ordered-map/ordered-map
                           :version  (fn [_] (advance! 50))
                           :frontend (fn [_]
                                       (is (true? (deref compile-started 5000 :timeout)))
                                       (advance! 300)
                                       (deliver release-compile true)
                                       (is (not= :timeout (deref (:result @started-compile) 5000 :timeout)))
                                       (advance! 700))
                           :uberjar  (fn [_]
                                       (advance! 200)))]
      (try
        (let [compile-fn (fn [_edition _logs]
                           (deliver compile-started true)
                           (is (true? (deref release-compile 5000 :timeout)))
                           :compiled-basis)
              start-fn   (fn [edition]
                           (let [bg (orig-start edition)]
                             (reset! started-compile bg)
                             bg))
              output     (with-out-str
                           (with-redefs-fn {#'build/all-steps                 steps
                                            #'build/github-actions?           (constantly true)
                                            #'build/start-background-compile! start-fn
                                            #'uberjar/compile!                compile-fn
                                            #'files/project-root-directory    root
                                            #'input/interactive?              (constantly false)
                                            #'misc/start-timer                start-timer
                                            #'misc/since-ms                   since-ms}
                             #(build/build! {:edition :ee
                                             :version "v1.0.0"
                                             :steps   [:version :frontend :uberjar]})))
              lines      (mapv str/trim (str/split-lines (plain-text output)))]
          (is (some #{"Did :version in 50 ms."} lines))
          (is (some #{"Did :frontend in 1000 ms."} lines))
          (is (some #{"::group::compile (ran in the background in 300 ms; finished 700 ms before uberjar needed it)"}
                    lines))
          (is (some #{"Did :uberjar in 200 ms."} lines))
          (is (some #{"All build steps finished in 1250 ms."} lines)))
        (finally
          (b/delete {:path root}))))))
