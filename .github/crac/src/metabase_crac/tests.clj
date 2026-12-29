(ns metabase-crac.tests
  "Loads a job's tests, makes an image before the first one runs, and runs a share of them in each copy.
  .github/scripts/run-backend-test-copies.sh starts this."
  (:require
   [clojure.java.io :as io]
   [clojure.math :as math]
   [clojure.string :as str]
   [mb.hawk.core :as hawk]
   [mb.hawk.junit.write]
   [metabase-crac.launcher :as launcher]
   [metabase-crac.shares :as shares]
   [metabase.test-runner :as test-runner])
  (:import
   (java.lang.management ManagementFactory)))

(set! *warn-on-reflection* true)

(def ^:private recorded-seconds-file ".github/crac/test-seconds.edn")

(defn run
  "Entrypoint for `clojure -X`. Takes the options of [[test-runner/find-and-run-tests-cli]], and:

  - `:crac/copies` is how many copies the tests are for.
  - `:crac/loaded-file` is a file to create when everything is loaded, just before the checkpoint. Its first line is
    the time at which this JVM started, in milliseconds since the epoch. A line for each copy follows, with the seconds
    that its tests took when their times were recorded.

  The settings of each copy (see [[metabase-crac.launcher]]) have two more keys. `:junit-dir` is where the copy writes
  its test reports, and `:running-file` is a file that it creates once it has resumed. Both paths must be absolute."
  [{:crac/keys [copies loaded-file], :as options}]
  (test-runner/initialize-all-fixtures)
  (let [options (dissoc options :crac/copies :crac/loaded-file)
        shares  (shares/shares (test-runner/find-tests options)
                               copies
                               (shares/recorded-seconds recorded-seconds-file))]
    (when-let [idle (seq (filter #(empty? (:tests (nth shares %))) (range copies)))]
      (throw (ex-info "There are fewer namespaces than copies" {:copies-without-tests (map inc idle)})))
    (spit loaded-file (str/join "\n" (cons (.getStartTime (ManagementFactory/getRuntimeMXBean))
                                           (map (comp math/round :seconds) shares))))
    (launcher/checkpoint!)
    (let [{:keys [number junit-dir running-file]} (launcher/copy-settings)]
      ;; the root value, because Hawk writes reports on threads of its own
      (alter-var-root #'mb.hawk.junit.write/*output-dir* (constantly junit-dir))
      (io/make-parents junit-dir)
      (spit running-file "")
      (hawk/find-and-run-tests-cli
       (-> (test-runner/parse-options options)
           (dissoc :partition/total :partition/index)
           (assoc :only (mapv symbol (:tests (nth shares (dec number))))))))))
