(ns dev.app-db-sharding
  (:require
   [mb.hawk.partition :as hawk.partition]
   [metabase.test-runner :as runner]))

(defn strided-partition
  "Partition `tests` into `total` shards by round-robin across sorted namespaces, preserving var order per namespace."
  [tests total index]
  (assert (and (pos-int? total) (int? index) (<= 0 index (dec total))))
  (let [by-ns    (reduce (fn [m test-var]
                           (update m (namespace (symbol test-var)) (fnil conj []) test-var))
                         (sorted-map)
                         tests)
        selected (vec (keep-indexed (fn [i [_ vars]]
                                      (when (= (mod i total) index)
                                        vars))
                                    by-ns))
        part     (into [] cat selected)]
    (printf "Running strided partition %d of %d (%d namespaces, %d tests of %d)...\n"
            (inc index) total (count selected) (count part) (count tests))
    (flush)
    part))

(defn trial
  "Run a full MySQL app-DB shard with strided namespace partitioning."
  [{:keys [total index]}]
  (let [orig hawk.partition/partition-tests
        opts {:only            "test"
              :partition/total total
              :partition/index index
              :exclude-tags    [:mb/driver-tests :mb/transforms-python-test
                                :mb/old-migrations-test :mb/app-db-migrations-test]}]
    (with-redefs [hawk.partition/partition-tests
                  (fn [tests options]
                    (if (= (select-keys options (keys opts)) opts)
                      (strided-partition tests total index)
                      (orig tests options)))]
      (runner/find-and-run-tests-cli opts))))
