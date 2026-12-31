(ns metabase.util.malli.registry-test
  (:require
   #?@(:clj
       ([metabase.util.i18n :as i18n]))
   [clojure.test :refer [are deftest is testing]]
   [malli.core :as mc]
   [malli.error :as me]
   [malli.util :as mut]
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
      (mr/redefine! k :string)
      (is (not (identical? state (mr/definitions-state)))))))

(mr/def ::int
  :int)

(mr/def ::id
  :int)

(mr/def ::exported-id
  :string)

(defn- compiled-id-schema
  "`[:maybe ::id]`, compiled anew with `definitions` as its local registry."
  [definitions]
  (first (mc/children (mc/schema [:schema {:registry definitions} [:maybe ::id]]))))

(deftest ^:parallel validator-compiled-schema-test
  (testing "a compiled schema is validated by the definitions of the registry it was compiled with"
    (are [expected schema] (= expected (map (mr/validator schema) [1 "a" :a nil]))
      [true  false false true] (mc/schema [:maybe ::id])
      [false true  false true] (compiled-id-schema {::id ::exported-id})
      [false false true  true] (compiled-id-schema {::id :keyword})
      [false true  false true] (mc/schema [:maybe ::id] {:registry (assoc (mc/default-schemas) ::id :string)})
      [true  false false true] [:maybe ::id])))

(deftest ^:parallel validator-compiled-schema-cache-test
  (testing "compiling the same schema again adds nothing to the validator cache (#91531)"
    (doseq [compile-schema [#(mc/schema [:maybe ::id])
                            #(compiled-id-schema {::id ::exported-id})
                            #(mc/schema [:map [:type [:= "a"]] [:id [:>= 1]]])]]
      (mr/validator (compile-schema))
      (let [schema (compile-schema)]
        (is (= 0 (with-returning-cache-miss-count
                   (mr/validator schema))))))))

#?(:clj
   (deftest register-another-definition-test
     (let [k (keyword (str `registered) (str (gensym)))]
       (mr/register! k :int)
       (with-redefs-fn {#'mr/redefining-forbidden? (atom true)}
         (fn []
           (testing "in a test run, registering another definition throws and keeps the first one"
             (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is already registered with another definition"
                                   (mr/register! k :string)))
             (is (= :int (mr/registered-schema k))))
           (testing "the same definition is fine"
             (is (nil? (mr/register! k :int))))))
       (with-redefs-fn {#'mr/redefining-forbidden? (atom false)}
         (fn []
           (testing "otherwise, such as when a namespace is loaded again at the REPL, it replaces the first one"
             (mr/register! k :string)
             (is (= :string (mr/registered-schema k)))))))))

(deftest validator-redefined-schema-test
  (testing "a schema that was compiled before a definition changed is validated by the new definition"
    (doseq [compile-schema [#(mc/schema [:maybe ::redefined])
                            #(compiled-id-schema {::id [:ref ::redefined]})]]
      (mr/redefine! ::redefined :int)
      (let [schema (compile-schema)]
        (is (= [true false] (map (mr/validator schema) [1 "a"])))
        (mr/redefine! ::redefined :string)
        (is (= [false true] (map (mr/validator schema) [1 "a"])))
        (is (= [false true] (map (mr/validator [:maybe ::redefined]) [1 "a"])))))))

(deftest validator-redefined-default-definition-test
  (testing "a local definition that the default registry had too, until that one changed"
    (letfn [(compile-schema [definition]
              (first (mc/children (mc/schema [:schema {:registry {::repeated definition, ::other :boolean}}
                                              [:maybe ::repeated]]))))]
      (mr/redefine! ::repeated :int)
      (let [old-schema (compile-schema :int)]
        (mr/validator old-schema)
        (mr/redefine! ::repeated :string)
        (is (= [true false] (map (mr/validator old-schema) [1 "a"])))
        (is (= [false true] (map (mr/validator (compile-schema :string)) [1 "a"])))))))

(deftest ^:parallel validator-unregistered-type-test
  (testing "a schema of a type that the registry doesn't have"
    (testing "the value of a map entry"
      (let [schema (val (first (mc/entries (mc/schema [:map [:id ::id]]))))]
        (is (= [true false] (map (mr/validator schema) [1 "a"])))))
    (testing "two types with one name"
      (are [pred expected] (= expected (map (mr/validator (mc/schema (mc/-simple-schema {:type ::custom, :pred pred})))
                                            [1 "a"]))
        int?    [true false]
        string? [false true]))))

(deftest ^:parallel validator-mixed-registries-test
  (let [part (compiled-id-schema {::id ::exported-id})]
    (testing "a schema with a part that was compiled with another registry"
      (are [form valid invalid] (let [schema (mc/schema form)]
                                  (and (= [true false] (map (mr/validator schema) [valid invalid]))
                                       (identical? (mr/validator schema) (mr/validator schema))))
        [:vector part]                              ["a"]    [1]
        [:map [:id part]]                           {:id "a"} {:id 1}
        [:schema {:registry {::part part}} ::part]  "a"      1
        (mut/optional-keys
         (mc/schema [:map {:registry {::id ::exported-id}} [:id ::id]]))
        {:id "a"}
        {:id 1}))
    (testing "doesn't change the validator of its form"
      (is (= [true false] (map (mr/validator [:vector [:maybe ::id]]) [[1] ["a"]]))))
    (testing "a part whose form gives its registry"
      (is (= [false true]
             (map (mr/validator (mc/schema [:vector [:schema {:registry {::id ::exported-id}} [:maybe ::id]]]))
                  [[1] ["a"]]))))
    (testing "a nil registry is the default one"
      (is (= [true false] (map (mr/validator (mc/schema [:maybe ::id] {:registry nil})) [1 "a"]))))))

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
