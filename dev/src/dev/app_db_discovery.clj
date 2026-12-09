(ns dev.app-db-discovery
  (:require
   [clojure.java.io :as io]
   [clojure.tools.namespace.find :as ns.find]
   [mb.hawk.core :as hawk]
   [metabase.test-runner :as runner]))

(defn trial
  "Run a full MySQL app-DB shard with its namespaces selected before discovery."
  [{:keys [part]}]
  (assert (#{2 3} part))
  (let [discover hawk/find-tests-with-options
        opts     {:only            "test"
                  :partition/total 2
                  :partition/index (- part 2)
                  :exclude-tags    [:mb/driver-tests :mb/transforms-python-test
                                    :mb/old-migrations-test :mb/app-db-migrations-test]}]
    (with-redefs [hawk/find-tests-with-options
                  (fn [options]
                    (if-not (= (select-keys options (keys opts)) opts)
                      (discover options)
                      (let [start (System/nanoTime)
                            names (for [n (ns.find/find-namespaces-in-dir (io/file "test"))
                                        :when (re-matches (:namespace-pattern options) (str n))
                                        ;; The first namespace of stock Part 3 at c3cdf2c.
                                        :when (= (= part 2) (neg? (compare (str n) "metabase.metabot.self.google.models-test")))]
                                    n)
                            vars  (vec (sort-by (comp namespace symbol) (hawk/find-tests names options)))]
                        (println "Early discovery:" (count vars) "tests in"
                                 (long (/ (- (System/nanoTime) start) 1e6)) "ms")
                        vars)))]
      (runner/find-and-run-tests-cli opts))))
