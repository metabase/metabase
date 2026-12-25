(ns metabase.util.memoize-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.generators :as gen]
   [metabase.util.memoize :as memo]))

(defn- call-count-harness [memoizer inner-fn]
  (let [misses        (atom 0)
        calls         (atom 0)
        wrapped-inner (fn [x]
                        (swap! misses inc)
                        (inner-fn x))
        memoized      (memoizer wrapped-inner)
        wrapped-memo  (fn [x]
                        (swap! calls inc)
                        (memoized x))]
    {:misses misses
     :calls  calls
     :f      wrapped-memo
     :reset  (fn []
               (reset! misses 0)
               (reset! calls  0))}))

(defn- round-robin [times keyspace f exp-fn]
  (let [exp-map (into {} (map (juxt identity exp-fn)) keyspace)]
    (dotimes [_ times]
      (doseq [k keyspace]
        (is (= (get exp-map k ::not-found)
               (f k)))))))

(defn- gen-keyspace [n]
  (-> (gen/set (gen/such-that seq gen/string) {:num-elements n})
      (gen/sample 1)
      first
      vec))

(defn- never-evicts [memoizer]
  (let [keyspace                 (gen-keyspace 100)
        {:keys [f calls misses]} (call-count-harness memoizer str/reverse)]
    ;; Now we deliberately call f for each entry in keyspace, ten times around.
    (round-robin 10 keyspace f str/reverse)
    (is (= 100 @misses)
        "should be as many misses as unique inputs")
    (is (= 1000 @calls)
        "and 10 calls for each unique input")))

#?(:clj
   (deftest ^:parallel memoize-never-evicts-test
     (never-evicts memo/memo)))

(deftest ^:parallel fast-memoize-never-evicts-test
  (never-evicts memo/fast-memo))

#?(:clj
   (deftest ^:parallel bounded-never-evicts-if-large-enough-test
     (never-evicts #(memo/bounded % :bounded/threshold 100))))

(deftest ^:parallel fast-bounded-never-evicts-if-large-enough-test
  (never-evicts #(memo/fast-bounded % :bounded/threshold 101)))

(deftest ^:parallel fast-interner-test
  (testing "equal-but-distinct inputs collapse to one identical canonical object,
            which is the canonicalized form (sorted-map), not the lookup argument"
    (let [interner (memo/fast-interner #(into (sorted-map) %))
          in1      {:b 2 :a 1}                          ; hash-map
          in2      {:a 1 :b 2}]                         ; = in1, distinct object
      (is (not (identical? in1 in2)))                   ; genuinely distinct inputs
      (is (= in1 (interner in1)))                       ; value equality preserved
      (is (sorted? (interner in1)))                     ; canonical form returned, not the input hash-map
      (is (identical? (interner in1) (interner in2))))) ; equal inputs share the one canonical object
  (testing "the zero-arg arity interns values as-is"
    (let [interner (memo/fast-interner)]
      (is (= :kw (interner :kw)))
      (is (identical? (interner :kw) (interner :kw)))))
  (testing "nil is returned unchanged without calling the canonicalizer"
    (let [calls    (atom 0)
          interner (memo/fast-interner (fn [x]
                                         (swap! calls inc)
                                         x))]
      (is (nil? (interner nil)))
      (is (zero? @calls))))
  (testing "a cached false counts as a hit, not a miss"
    (let [calls    (atom 0)
          interner (memo/fast-interner (fn [x]
                                         (swap! calls inc)
                                         x))]
      (is (false? (interner false)))
      (is (false? (interner false)))
      (is (= 1 @calls)))))

(deftest ^:parallel fast-memo-falsey-results-test
  (testing "a cached `false` counts as a hit"
    (let [{:keys [f misses]} (call-count-harness memo/fast-memo (constantly false))]
      (is (false? (f :a)))
      (is (false? (f :a)))
      (is (= 1 @misses))))
  (testing "a missing key isn't mistaken for a hit"
    (let [{:keys [f misses]} (call-count-harness memo/fast-memo str/reverse)]
      (is (= "cba" (f "abc")))
      (is (= "fed" (f "def")))
      (is (= 2 @misses))))
  (testing "a `nil` result is returned"
    (let [{:keys [f misses]} (call-count-harness memo/fast-memo (constantly nil))]
      (is (nil? (f :a)))
      (is (nil? (f :a)))
      ;; CLJ's `ConcurrentHashMap` can't hold `nil` values, so a `nil` result isn't cached there.
      (is (= #?(:clj 2 :cljs 1) @misses)))))

(deftest ^:parallel fast-memo-equality-keys-test
  (testing "keys are compared by value, not identity"
    (let [{:keys [f misses]} (call-count-harness memo/fast-memo count)]
      (is (= 2 (f {:a 1 :b 2})))
      (is (= 2 (f (assoc {:a 1} :b 2))))
      (is (= 1 @misses)))))

(deftest ^:parallel fast-bounded-recursive-test
  (testing "the memoized function may call itself, even when that empties the cache"
    (doseq [threshold [1000 3]]
      (let [calls (atom 0)
            fib   (atom nil)]
        (reset! fib (memo/fast-bounded (fn [n]
                                         (swap! calls inc)
                                         (if (< n 2)
                                           n
                                           (+ (@fib (dec n)) (@fib (- n 2)))))
                                       :bounded/threshold threshold))
        (is (= 6765 (@fib 20)))
        (when (= threshold 1000)
          (is (= 21 @calls)))))))

#?(:clj
   (deftest ^:parallel bounded-evicts-when-keyspace-overflows-test
     (let [keyspace                       (gen-keyspace 100)
           {:keys [f calls misses reset]} (call-count-harness #(memo/bounded % :bounded/threshold 50)
                                                              str/reverse)]
       ;; 10 round-robin calls will expect to evict twice per lap, and never hit!
       (testing "10 round-robin calls will never hit"
         (round-robin 10 keyspace f str/reverse)
         (is (= 1000 @misses))
         (is (= 1000 @calls)))
       (testing "10000 randomly sampled calls will hit sometimes"
         ;; This hits 25-30% of the time, empirically.
         (reset)
         (doseq [k (gen/sample (gen/elements keyspace) 10000)]
           (is (= (str/reverse k)
                  (f k))))
         (is (= 10000 @calls))
         (is (< @misses 10000))))))

(deftest ^:parallel fast-bounded-evicts-when-keyspace-overflows-test
  (let [keyspace                       (gen-keyspace 100)
        {:keys [f calls misses reset]} (call-count-harness #(memo/fast-bounded % :bounded/threshold 50)
                                                           str/reverse)]
    ;; 10 round-robin calls will expect to evict twice per lap, and never hit!
    (testing "10 round-robin calls will never hit"
      (round-robin 10 keyspace f str/reverse)
      (is (= 1000 @misses))
      (is (= 1000 @calls)))
    (testing "10000 randomly sampled calls will hit sometimes"
      ;; This hits 25-30% of the time, empirically.
      (reset)
      (doseq [k (gen/sample (gen/elements keyspace) 10000)]
        (is (= (str/reverse k)
               (f k))))
      (is (= 10000 @calls))
      (is (< @misses 10000)))))
