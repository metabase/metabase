(ns hooks.clojure.core.reify-test
  (:require
   [clj-kondo.hooks-api :as hooks]
   [clj-kondo.impl.utils]
   [clojure.test :refer :all]
   [hooks.clojure.core.reify]))

(defn- lint-reify [form]
  (binding [clj-kondo.impl.utils/*ctx* {:config     {:linters {:metabase/discourage-thread-factory {:level :warning}}}
                                        :ignores    (atom nil)
                                        :findings   (atom [])
                                        :namespaces (atom {})}]
    (hooks.clojure.core.reify/lint-reify {:node (hooks/parse-string (pr-str form))})
    @(:findings clj-kondo.impl.utils/*ctx*)))

(deftest ^:parallel reify-thread-factory-test
  (are [form] (=? [{:type :metabase/discourage-thread-factory}]
                  (lint-reify form))
    '(reify ThreadFactory (newThread [_ r] (Thread. r)))
    '(reify java.util.concurrent.ThreadFactory (newThread [_ r] (Thread. r))))
  (is (= [] (lint-reify '(reify Runnable (run [_] nil))))))
