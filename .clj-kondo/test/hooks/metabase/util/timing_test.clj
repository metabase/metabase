(ns hooks.metabase.util.timing-test
  (:require
   [clj-kondo.hooks-api :as api]
   [clj-kondo.impl.utils]
   [clojure.test :refer [are deftest]]
   [hooks.metabase.util.timing]))

(defn- findings
  "The number of findings `discourage-wall-clock-arithmetic` reports for `form`."
  [form]
  (binding [clj-kondo.impl.utils/*ctx* {:config     {:linters {:metabase/discourage-wall-clock-arithmetic {:level :warning}}}
                                        :ignores    (atom nil)
                                        :findings   (atom [])
                                        :namespaces (atom {})}]
    (hooks.metabase.util.timing/discourage-wall-clock-arithmetic {:node (api/parse-string (pr-str form))})
    (count @(:findings clj-kondo.impl.utils/*ctx*))))

(deftest ^:parallel discourage-wall-clock-arithmetic-flags-arithmetic-test
  (are [form] (= 1 (findings (quote form)))
    ;; a duration
    (- (metabase.util/now-epoch-ms) start)
    (- (metabase.util/now-epoch-ms) 3600)
    ;; an expiry, with the reading in either place
    (+ (metabase.util/now-epoch-ms) ttl-ms)
    (+ 60000 (metabase.util/now-epoch-ms))))

(deftest ^:parallel discourage-wall-clock-arithmetic-allows-other-forms-test
  (are [form] (= 0 (findings (quote form)))
    ;; the time left until a wall-clock time, and a negation
    (- expires-at (metabase.util/now-epoch-ms))
    (- (metabase.util/now-epoch-ms))
    ;; whole seconds, as JWT claims use
    (+ (metabase.util/now-epoch-seconds) ttl-seconds)
    ;; another function that happens to share the name
    (+ (other.ns/now-epoch-ms) 60000)))
