(ns hooks.metabase.util.timing-test
  (:require
   [clj-kondo.core :as kondo]
   [clj-kondo.hooks-api :as api]
   [clj-kondo.impl.utils]
   [clojure.test :refer [are deftest is]]
   [hooks.metabase.util.timing]))

(defn- messages
  "The messages the hook for `form`'s operator reports for `form`."
  [form]
  (binding [clj-kondo.impl.utils/*ctx* {:config     {:linters {:metabase/discourage-wall-clock-arithmetic {:level :warning}}}
                                        :ignores    (atom nil)
                                        :findings   (atom [])
                                        :namespaces (atom {})}]
    (let [hook (if (= '+ (first form))
                 hooks.metabase.util.timing/discourage-wall-clock-addition
                 hooks.metabase.util.timing/discourage-wall-clock-subtraction)]
      (hook {:node (api/parse-string (pr-str form))}))
    (mapv :message @(:findings clj-kondo.impl.utils/*ctx*))))

(deftest ^:parallel discourage-wall-clock-arithmetic-flags-arithmetic-test
  (are [form expected] (=? [expected] (messages (quote form)))
    ;; a duration, or an earlier timestamp
    (- (metabase.util/now-epoch-ms) start) #"Don't subtract .*u/since-ms-wall-clock.*\(u/wallclock-ms-in \(- ms\)\).*"
    (- (metabase.util/now-epoch-ms) 3600)  #"Don't subtract .*"
    ;; an expiry, with the reading in either place
    (+ (metabase.util/now-epoch-ms) ttl-ms) #"Don't add .*u/deadline-in.*u/wallclock-ms-in.*"
    (+ 60000 (metabase.util/now-epoch-ms))  #"Don't add .*"))

(deftest ^:parallel discourage-wall-clock-arithmetic-allows-other-forms-test
  (are [form] (= [] (messages (quote form)))
    ;; the time left until a wall-clock time, and a negation
    (- expires-at (metabase.util/now-epoch-ms))
    (- (metabase.util/now-epoch-ms))
    ;; whole seconds, as JWT claims use
    (+ (metabase.util/now-epoch-seconds) ttl-seconds)
    ;; another function that happens to share the name
    (+ (other.ns/now-epoch-ms) 60000)))

(deftest discourage-wall-clock-arithmetic-catches-a-qualified-operator-test
  (is (= [:metabase/discourage-wall-clock-arithmetic :metabase/discourage-wall-clock-arithmetic]
         (->> (with-in-str (str "(ns example (:require [metabase.util :as u]))\n"
                                "(clojure.core/+ (u/now-epoch-ms) 1000)\n"
                                "(clojure.core/- (u/now-epoch-ms) 1000)\n")
                (kondo/run! {:lint       ["-"]
                             :config-dir ".clj-kondo"
                             :lang       :clj}))
              :findings
              (filter #(= :metabase/discourage-wall-clock-arithmetic (:type %)))
              (mapv :type)))))
