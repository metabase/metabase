(ns metabase.util.malli.registry-test
  (:require
   #?@(:clj
       ([metabase.util.i18n :as i18n]))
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

(mr/def ::icon
  [:enum "star" "bell"])

(mr/def ::nilable-note
  [:maybe :string])

(mr/def ::defaulted-count
  [:int {:default 0}])

(mr/def ::row
  [:map {:closed true}
   [:id   :int]
   [:name [:string {:default "x"}]]
   [:icon [:and {:default "star"} ::icon]]
   [:tags [:maybe {:default []} [:sequential :string]]]
   [:size {:default 1} :int]
   [:note [:maybe :string]]])

(defn- derived-form
  "The form of the map that the lazy map schema `schema` stands for."
  [schema]
  (mc/form (mc/deref (mc/schema schema))))

(deftest ^:parallel require-only-test
  (testing "only the listed keys are required, and each key keeps its value schema and its default"
    (is (= [:map {:closed true}
            [:id :int]
            [:name {:optional true} [:string {:default "x"}]]
            [:icon {:optional true} [:and {:default "star"} ::icon]]
            [:tags {:optional true} [:maybe {:default []} [:sequential :string]]]
            [:size {:default 1, :optional true} :int]
            [:note {:optional true} [:maybe :string]]]
           (derived-form [:require-only ::row [:id]]))))
  (testing "a key that was optional becomes required when listed"
    (is (= [:map [:a :int] [:b {:optional true} :int]]
           (derived-form [:require-only [:map [:a {:optional true} :int] [:b :int]] [:a]]))))
  (testing "validation"
    (are [value valid?] (= valid? (mr/validate [:require-only ::row [:id]] value))
      {:id 1}            true
      {:id 1, :name "a"} true
      {}                 false
      {:id 1, :name nil} false
      {:id 1, :other 1}  false)))

(deftest ^:parallel partial-test
  (testing "the required keys can't be nil, the others can be missing or nil, and no key keeps a default"
    (is (= [:map {:closed true}
            [:id :int]
            [:name {:optional true} [:maybe :string]]
            [:icon {:optional true} [:maybe ::icon]]
            [:tags {:optional true} [:maybe [:sequential :string]]]
            [:size {:optional true} [:maybe :int]]
            [:note {:optional true} [:maybe :string]]]
           (derived-form [:partial ::row [:id]]))))
  (testing "a key listed as non-nil can be missing but not nil"
    (is (= [:map {:closed true}
            [:id :int]
            [:name {:optional true} :string]
            [:icon {:optional true} ::icon]
            [:tags [:sequential :string]]
            [:size {:optional true} [:maybe :int]]
            [:note {:optional true} :string]]
           (derived-form [:partial ::row [:id :tags] [:name :icon :note]]))))
  (testing "a `:maybe` that a non-nil key loses leaves its other properties on a `:schema`"
    (is (= [:map [:a [:schema {:description "d"} :int]]]
           (derived-form [:partial [:map [:a [:maybe {:default 1, :description "d"} :int]]] [:a]]))))
  (testing "an `:and` keeps its other properties and children when it loses its default"
    (is (= [:map [:a {:optional true} [:maybe [:and {:description "d"} :int]]]
            [:b {:optional true} [:maybe [:and :int [:fn pos?]]]]]
           (derived-form [:partial
                          [:map
                           [:a [:and {:default 1, :description "d"} :int]]
                           [:b [:and {:default 1} :int [:fn pos?]]]]
                          []]))))
  (testing "validation"
    (are [value valid?] (= valid? (mr/validate [:partial ::row [:id] [:name]] value))
      {:id 1}            true
      {:id 1, :icon nil} true
      {:id 1, :name "a"} true
      {}                 false
      {:id nil}          false
      {:id 1, :name nil} false
      {:id 1, :icon "x"} false
      {:id 1, :other 1}  false)))

(deftest ^:parallel derived-map-schemas-check-their-keys-test
  (are [schema message] (thrown-with-msg? #?(:clj Exception :cljs js/Error) message (derived-form schema))
    [:require-only ::row [:id :nope]]
    #"No such keys in the schema: :nope"

    [:partial ::row [:nope]]
    #"No such keys in the schema: :nope"

    [:partial ::row [:id] [:name :nope]]
    #"No such keys in the schema: :nope"

    [:partial [:map [:note ::nilable-note]] [:note]]
    #":note can't be made non-nil"

    [:partial [:map [:note ::nilable-note]] [] [:note]]
    #":note can't be made non-nil"

    [:partial [:map [:count ::defaulted-count]] []]
    #"The default of :count is behind a ref"))

(mr/def ::swappable-id
  :int)

(mr/def ::row-with-swappable-id
  [:map {:closed true}
   [:id   ::swappable-id]
   [:name :string]])

(deftest ^:parallel derived-map-schemas-resolve-in-local-registry-test
  (let [local (fn [schema] [:schema {:registry {::swappable-id :string}} schema])]
    (are [schema value valid?] (= valid? (mr/validate schema value))
      [:require-only ::row-with-swappable-id [:id]]                          {:id 1}   true
      (local [:require-only ::row-with-swappable-id [:id]])                  {:id "a"} true
      (local [:require-only ::row-with-swappable-id [:id]])                  {:id 1}   false
      (local [:partial [:select-keys ::row-with-swappable-id [:id]] [:id]]) {:id "a"} true
      (local [:partial [:select-keys ::row-with-swappable-id [:id]] [:id]]) {:id 1}   false
      (local [:partial ::row-with-swappable-id []])                          {:id nil} true)))

(deftest ^:parallel resolve-derived-map-schemas-test
  (testing "resolving a schema that takes children other than schemas, like a list of keys, keeps them"
    (are [schema form] (= form (mc/form (mr/resolve-schema schema)))
      [:select-keys [:map [:a :int] [:b :string]] [:a]]  [:map [:a :int]]
      [:require-only [:map [:a :int] [:b :string]] [:a]] [:map [:a :int] [:b {:optional true} :string]]
      [:partial [:map [:a :int] [:b :string]] [:a]]      [:map [:a :int] [:b {:optional true} [:maybe :string]]]
      [:require-only ::row-with-swappable-id [:id]]      [:map {:closed true}
                                                          [:id :int]
                                                          [:name {:optional true} :string]])))
