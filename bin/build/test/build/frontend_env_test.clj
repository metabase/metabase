(ns build.frontend-env-test
  (:require
   [build]
   [clojure.test :refer [deftest is]]))

(set! *warn-on-reflection* true)

(deftest forwarded-frontend-env-vars-test
  (let [forwarded (set @(resolve 'build/forwarded-frontend-env-vars))]
    (is (contains? forwarded "M2_REPO")
        "M2_REPO must be forwarded so cljs_ts finds cached :cljs Maven JARs")
    (is (not (contains? forwarded "CLJS_TS_BIN"))
        "Release builds must not forward unpinned CLJS_TS_BIN overrides")
    (is (not (contains? forwarded "CLJS_TS_VERSION"))
        "Release builds must not forward unpinned CLJS_TS_VERSION overrides")))
