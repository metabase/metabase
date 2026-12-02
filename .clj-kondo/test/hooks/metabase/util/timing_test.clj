(ns hooks.metabase.util.timing-test
  (:require
   [clj-kondo.hooks-api :as api]
   [clj-kondo.impl.utils]
   [clojure.test :refer [are deftest]]
   [hooks.metabase.util.timing]))

(defn- warnings
  "The messages `discourage-wall-clock-duration` reports for `form` in the namespace `ns-name`."
  ([form]
   (warnings form 'example.ns))
  ([form ns-name]
   (binding [clj-kondo.impl.utils/*ctx* {:config     {:linters {:metabase/discourage-wall-clock-duration {:level :warning}}}
                                         :ignores    (atom nil)
                                         :findings   (atom [])
                                         :namespaces (atom {})}]
     (hooks.metabase.util.timing/discourage-wall-clock-duration {:node (api/parse-string (pr-str form)), :ns ns-name})
     (count @(:findings clj-kondo.impl.utils/*ctx*)))))

(deftest ^:parallel discourage-wall-clock-duration-flags-durations-test
  (are [form] (= 1 (warnings (quote form)))
    (- (metabase.util/now-epoch-ms) start)
    (- (metabase.util/now-epoch-seconds) issued-at)
    (- (metabase.util/now-epoch-ms) (long ts))
    (- (metabase.util/now-epoch-ms) ttl-ms)))

(deftest ^:parallel discourage-wall-clock-duration-allows-timestamps-test
  (are [form] (= 0 (warnings (quote form)))
    ;; an earlier timestamp
    (- (metabase.util/now-epoch-seconds) 3600)
    (- (metabase.util/now-epoch-ms) (* 31 60 1000))
    ;; a time remaining until a timestamp, or a negation
    (- expires-at (metabase.util/now-epoch-ms))
    (- (metabase.util/now-epoch-ms))
    ;; another function that happens to share the name
    (- (other.ns/now-epoch-ms) start)))

(deftest ^:parallel discourage-wall-clock-duration-skips-metabase-util-test
  (are [form] (= 0 (warnings (quote form) 'metabase.util))
    (- (metabase.util/now-epoch-ms) start-ms)))
