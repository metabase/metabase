(ns metabase-crac.shares
  "Divides the tests of a job between the copies of one JVM.
  Load nothing here that needs a JDK with CRaC, since ordinary test runs load this."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]))

(set! *warn-on-reflection* true)

(defn recorded-seconds
  "Read `file`, a map of test namespace symbol to seconds. Empty if there is no such file, or nothing in it."
  [file]
  (or (when (.exists (io/file file))
        (edn/read-string (slurp file)))
      {}))

(defn- median [xs]
  (when (seq xs)
    (nth (sort xs) (quot (count xs) 2))))

(defn shares
  "Divide `test-vars` between `copy-count` copies, and return a map for each, with its `:tests` and how many `:seconds`
  they are expected to take. `recorded` maps namespace symbols to seconds.

  Tests of one namespace stay together, in their order, since they share fixtures. A copy runs its namespaces one after
  another, so their times add up. The longest go out first, each to the copy with the least time so far.
  A namespace with no recorded time counts as the median of the others."
  [test-vars copy-count recorded]
  (let [tests-by-ns (group-by (comp ns-name :ns meta) test-vars)
        typical     (or (median (keep #(get recorded %) (keys tests-by-ns))) 1)
        seconds     #(get recorded % typical)]
    (reduce (fn [shares ns-symbol]
              ;; the count settles a tie, so that no copy stays empty while namespaces take no time
              (let [index (first (sort-by #(let [{:keys [seconds tests]} (shares %)]
                                             [seconds (count tests)])
                                          (range copy-count)))]
                (-> shares
                    (update-in [index :tests] into (tests-by-ns ns-symbol))
                    (update-in [index :seconds] + (seconds ns-symbol)))))
            (vec (repeat copy-count {:tests [], :seconds 0}))
            (sort-by (juxt (comp - seconds) str) (keys tests-by-ns)))))
