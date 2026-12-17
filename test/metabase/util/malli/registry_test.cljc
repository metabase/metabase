(ns metabase.util.malli.registry-test
  (:require
   #?@(:clj
       ([malli.registry]
        [malli.transform :as mtx]
        [metabase.util.i18n :as i18n]))
   [clojure.test :refer [are deftest is testing]]
   [malli.core :as mc]
   [malli.error :as me]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.registry-test-macro :refer [with-returning-cache-miss-count]]))

(deftest ^:parallel cache-handle-regexes-test
  (testing (str "For things that aren't ever equal when you re-evaluate them (like Regex literals) maybe sure we do"
                " something smart to avoid creating infinite cache entries")
    (let [unique-schema [:re {:id (rand)} #"\d{4}"]]
      ;; 2 misses as we cache both the Schema and validator.
      (is (= 2 (with-returning-cache-miss-count
                 (mr/validate unique-schema "1234"))))
      (is (= 0 (with-returning-cache-miss-count
                 (mr/validate unique-schema "1234")
                 (mr/validate unique-schema "1234")))
          "Calling validate with a previously cached schema does not miss cache"))))

(deftest ^:parallel cache-handle-composed-regexes-test
  (testing (str "For things that aren't ever equal when you re-evaluate them (like Regex literals) maybe sure we do"
                " something smart to avoid creating infinite cache entries")
    (let [unique-id (rand)]
      ;; 2 misses as we cache both the Schema and validator.
      (is (= 2 (with-returning-cache-miss-count
                 (mr/validate [:and {:id unique-id} :string [:re #"\d{4}"]] "1234"))))
      (let [validator-key-set (set (keys (:validator @@#'mr/cache)))]
        (is (contains? validator-key-set
                       (#'mr/schema-cache-key [:and {:id unique-id} :string [:re #"\d{4}"]])))
        (is (not (contains? validator-key-set
                            [:and {:id unique-id} :string [:re #"\d{4}"]]))))
      (is (= 0
             (with-returning-cache-miss-count
               (mr/validate [:and {:id unique-id} :string [:re #"\d{4}"]] "1234")
               (mr/validate [:and {:id unique-id} :string [:re #"\d{4}"]] "1234")))
          "Calling validate with a previously cached schema does not miss cache")
      (is (= 6
             (with-returning-cache-miss-count
               ;; one
               (mr/validate [:and {:id unique-id} [:re #"\d{1}"] :string] "1234")
               (mr/validate [:and {:id unique-id} [:re #"\d{1}"] :string] "1234")
               ;; two
               (mr/validate [:and {:id unique-id} [:re #"\d{2}"] :string] "1234")
               (mr/validate [:and {:id unique-id} [:re #"\d{2}"] :string] "1234")
               ;; three
               (mr/validate [:and {:id unique-id} [:re #"\d{3}"] :string] "1234")
               (mr/validate [:and {:id unique-id} [:re #"\d{3}"] :string] "1234")))
          "Calling validate multiple times with the 'same' schema does not miss cache"))))

(defn- regex-schema-cache-key-entry [schema]
  #?(:clj  (.getIfPresent ^com.google.common.cache.Cache @#'mr/regex-schema-cache-keys schema)
     :cljs (.get @#'mr/regex-schema-cache-keys schema)))

(deftest ^:parallel regex-schema-cache-key-is-walked-once-test
  (testing "a schema with a regex gets its cache key from the weak map after the first lookup, not from a new walk"
    (let [schema [:re {:id (rand)} #"\d{4}"]
          k      (#'mr/memoized-schema-cache-key schema)]
      (is (= (#'mr/schema-cache-key schema) k))
      (is (identical? k (#'mr/memoized-schema-cache-key schema)))
      (is (identical? k (regex-schema-cache-key-entry schema)))))
  (testing "a schema without a regex is its own cache key and gets no weak-map entry, which would hold its own key"
    (let [schema [:map {:id (rand)} [:x :int]]]
      (is (= schema (#'mr/memoized-schema-cache-key schema)))
      (is (nil? (regex-schema-cache-key-entry schema))))))

(deftest definitions-state-test
  (let [k     (keyword "metabase.util.malli.registry-test" (str (gensym "definitions-state-")))
        state (mr/definitions-state)]
    (testing "the first definition of a schema keeps the state"
      (mr/register! k :int)
      (is (identical? state (mr/definitions-state))))
    (testing "the same definition again keeps the state"
      (mr/register! k :int)
      (is (identical? state (mr/definitions-state))))
    (testing "a different definition replaces the state"
      (mr/register! k :string)
      (is (not (identical? state (mr/definitions-state)))))))

(mr/def ::int
  :int)

(deftest ^:parallel explainer-test
  (is (= ["should be an integer"]
         (me/humanize (mr/explain ::int "1"))
         (me/humanize ((mr/explainer ::int) "1"))))
  (testing "cache explainers"
    (is (identical? (mr/explainer ::int)
                    (mr/explainer ::int)))))

(deftest ^:parallel resolve-test
  (is (mc/schema? (mr/resolve-schema :int)))
  (is (mc/schema? (mr/resolve-schema ::int)))
  #?(:clj
     (is (= ":int"
            (pr-str (mr/resolve-schema ::int))
            (pr-str (mr/resolve-schema [:ref ::int]))))))

#?(:clj
   (deftest ^:parallel resolve-should-not-realize-i18n-strings-test
     (testing "resolving a schema should not cause deferred i18n strings to get realized."
       (let [schema [:int {:min 0, :description (i18n/deferred-tru "value must be an integer greater than zero.")}]]
         (letfn [(description [schema]
                   (-> schema mc/properties :description))]
           (is (i18n/localized-string?
                (description schema)))
           (is (i18n/localized-string?
                (description (mr/resolve-schema schema)))))))))

(deftest ^:parallel preserve-schemas-with-properties-test
  (testing "Preserve properties attached to a `:schema` when unwrapping it"
    (is (= [:int {:description "value must be an integer greater than zero.", :min 1}]
           (mc/form (mr/resolve-schema [:schema
                                        {:description "value must be an integer greater than zero."}
                                        [:int {:min 1}]]))))))

(mr/def ::positive-int
  [:int {:min 1}])

(deftest ^:parallel resolve-ref-with-properties-test
  (testing "We should preserve properties attached to a `:ref` when resolving it"
    (is (= [:int {:description "wow", :min 1}]
           (mc/form (mr/resolve-schema [:ref {:description "wow"} ::positive-int]))))))

(mr/def ::positive-int-2
  [:schema {:some-key "neat"} [:int {:min 1}]])

(deftest ^:parallel recursive-ref-and-schema-resolution-test
  (testing "recursive resolution of refs and schemas with properties -- merge higher-level properties"
    (is (= [:int {:some-key "wow", :min 1}]
           (mc/form (mr/resolve-schema [:ref {:some-key "wow"} ::positive-int-2]))))
    (is (= [:int {:some-key "neat", :min 1}]
           (mc/form (mr/resolve-schema ::positive-int-2))))))

(deftest ^:parallel ok-to-unwrap-schemas-without-properties-test
  (testing "It's ok to unwrap :schema or :ref if properties are empty"
    (are [schema] (= [:int {:min 1}]
                     (mc/form (mr/resolve-schema schema)))
      [:schema [:int {:min 1}]]
      [:ref ::positive-int])))

(mr/def ::location
  [:map
   [:parent {:optional true} [:ref ::location]]
   [:name :string]
   [:id ::positive-int]
   [:id-2 [:schema {:some-key "another ID"} ::positive-int]]])

(deftest ^:parallel deref-circular-refs-test
  (testing "Don't resolve circular refs"
    (are [schema] (= [:map
                      [:parent {:optional true} [:ref ::location]]
                      [:name :string]
                      [:id [:int {:min 1}]]
                      [:id-2 [:int {:some-key "another ID", :min 1}]]]
                     (mc/form (mr/resolve-schema schema)))
      ::location
      [:ref ::location])))

#?(:clj
   (deftest ^:parallel composite-registry-caching-test
     (testing "reuses identical merged map and preserves identity across nested identical composites"
       (let [base (malli.registry/simple-registry (into {} (map (fn [i] [(keyword (str "k" i)) :int])) (range 50)))
             ext  {::ext :string}
             r1   (malli.registry/composite-registry ext base)
             r2   (malli.registry/composite-registry ext r1)
             m1   (malli.registry/-schemas r1)
             m2   (malli.registry/-schemas r2)]
         (is (identical? m1 (malli.registry/-schemas r1)))
         (is (= m1 m2))
         (is (identical? m1 m2))))
     (testing "invalidates cache when a mutable component registry changes"
       (let [a    (atom {::mutable :int})
             opts {:registry (malli.registry/composite-registry (mc/default-schemas)
                                                                (malli.registry/mutable-registry a))}
             old  (mc/schema [:ref ::mutable] opts)]
         (is (mr/validate old 1))
         (is (= :int (get (malli.registry/-schemas (:registry opts)) ::mutable)))
         (reset! a {::mutable :boolean})
         (is (= :boolean (get (malli.registry/-schemas (:registry opts)) ::mutable)))
         (let [fresh (mc/schema [:ref ::mutable] opts)]
           (is (mr/validate fresh true))
           (is (not (mr/validate fresh 1)))
           (is (mr/validate old 1)))))
     (testing "handles var-registry nil schemas"
       (let [r (malli.registry/composite-registry (malli.registry/var-registry)
                                                  (malli.registry/simple-registry {::x :int}))]
         (is (= {::x :int} (malli.registry/-schemas r)))
         (is (identical? (malli.registry/-schemas r) (malli.registry/-schemas r)))))
     (testing "does not cache mutable java.util.Map results"
       (let [jm  (doto (java.util.HashMap.) (.put ::dyn :int))
             reg (reify malli.registry/Registry
                   (-schema [_ k] (.get jm k))
                   (-schemas [_] jm))
             r   (malli.registry/composite-registry reg (malli.registry/simple-registry {::base :string}))]
         (is (= :int (get (malli.registry/-schemas r) ::dyn)))
         (.put jm ::dyn :boolean)
         (is (= :boolean (get (malli.registry/-schemas r) ::dyn)))))))

#?(:clj
   (deftest ^:parallel ref-schema-shadowing-and-deep-recursion-test
     (testing "preserves local registry shadowing for validate, decode, parse, and explain"
       (let [k  ::item
             sc (mc/schema [:schema {:registry {k [:tuple :int [:schema {:registry {k :boolean}} [:ref k]]]}}
                            [:ref k]])]
         (is (mr/validate sc [1 true]))
         (is (not (mr/validate sc [1 2])))
         (is (= [1 true] (mc/decode sc ["1" "true"] (mtx/string-transformer))))
         (is (= [1 true] (mc/parse sc [1 true])))
         (is (= ::mc/invalid (mc/parse sc [1 2])))
         (is (seq (:errors (mr/explain sc [1 2]))))))
     (testing "handles deep (>8) recursive ref chains"
       (let [ns-name (namespace ::r0)
             reg     (into {::r10 [:or :int [:tuple :keyword [:ref ::r0]]]}
                           (for [i (range 10)]
                             [(keyword ns-name (str "r" i))
                              [:or :int [:tuple :keyword [:ref (keyword ns-name (str "r" (inc i)))]]]]))
             sc      (mc/schema [:schema {:registry reg} [:ref ::r0]])]
         (is (mr/validate sc [:a [:b [:c [:d [:e [:f [:g [:h [:i [:j [:k 1]]]]]]]]]]]))
         (is (not (mr/validate sc [:a [:b [:c [:d [:e [:f [:g [:h [:i [:j [:k "bad"]]]]]]]]]]])))))))
