(ns metabase.util.malli-test
  "Tests for [[metabase.util.malli/defn]] live in [[metabase.util.malli.defn-test]].

  I know these tests are (currently) clj-only, but the parent file is `.cljc` so this is a `.cljc` file as well."
  #?(:clj
     (:require
      [clojure.test :refer [deftest is testing]]
      [malli.error :as me]
      [metabase.test :as mt]
      [metabase.util.i18n :refer [deferred-tru]]
      [metabase.util.malli :as mu]
      [metabase.util.malli.describe :as umd]
      [metabase.util.malli.registry :as mr])))

#?(:clj
   (deftest with-api-error-message
     (let [less-than-four-fxn (fn [x] (< x 4))]
       (testing "outer schema"
         (let [special-lt-4-schema (mu/with-api-error-message
                                    [:fn less-than-four-fxn]
                                    (deferred-tru "Special Number that has to be less than four description")
                                    (deferred-tru "Special Number that has to be less than four error"))]
           (is (= [(deferred-tru "Special Number that has to be less than four error")]
                  (me/humanize (mr/explain special-lt-4-schema 8))))
           (is (= ["Special Number that has to be less than four error, received: 8"]
                  (me/humanize (mr/explain special-lt-4-schema 8) {:wrap #'mu/humanize-include-value})))
           (testing "should be user-localized"
             (is (= "Special Number that has to be less than four description"
                    (umd/describe special-lt-4-schema)))
             (mt/with-mock-i18n-bundles! {"es" {:messages {"Special Number that has to be less than four description"
                                                           "Número especial que tiene que ser menos de cuatro descripción"

                                                           "Special Number that has to be less than four error"
                                                           "Número especial que tiene que ser menos de cuatro errores"
                                                           "received" "recibió"}}}
               (mt/with-user-locale "es"
                 (is (= "Número especial que tiene que ser menos de cuatro descripción"
                        (umd/describe special-lt-4-schema)))
                 (is (= ["Número especial que tiene que ser menos de cuatro errores, recibió: 8"]
                        (me/humanize (mr/explain special-lt-4-schema 8) {:wrap #'mu/humanize-include-value}))))))))
       (testing "inner schema"
         (let [special-lt-4-schema [:map [:ltf-key (mu/with-api-error-message
                                                    [:fn less-than-four-fxn]
                                                    (deferred-tru "Special Number that has to be less than four"))]]]
           (is (= {:ltf-key ["missing required key"]}
                  (me/humanize (mr/explain special-lt-4-schema {}))))
           (is (= {:ltf-key [(deferred-tru "Special Number that has to be less than four")]}
                  (me/humanize (mr/explain special-lt-4-schema {:ltf-key 8}))))
           (is (= "map where {:ltf-key -> <Special Number that has to be less than four>}"
                  (umd/describe special-lt-4-schema))))))))

#?(:clj
   (deftest validate-throw-test
     (testing "with a schema"
       (is (= {:a 1 :b "b"} (mu/validate-throw [:map [:a :int] [:b :string]] {:a 1 :b "b"})))
       (is (thrown-with-msg? Exception #"Value does not match schema" (mu/validate-throw [:map [:a :int] [:b :string]] "1"))))
     (let [map-validator (mr/validator [:map [:a :int] [:b :string]])]
       (testing "with a schema"
         (is (= {:a 1 :b "b"} (mu/validate-throw map-validator {:a 1 :b "b"}))
             (is (thrown-with-msg? Exception #"Value does not match schema" (mu/validate-throw map-validator "1"))))))))

#?(:clj
   (deftest ^:parallel macroexpand-defmethod-cljs-test
     (is (= '(clojure.core/defmethod x :wow
               ([a b]
                (+ a b))
               ([a b & more]
                (reduce + (list* a b more))))
            (macroexpand-1
             '(metabase.util.malli/-defmethod-cljs
               x :wow :- :int
               ([a b]
                (+ a b))
               ([a :- :int
                 b :- :int
                 & more]
                (reduce + (list* a b more)))))))))

#?(:clj
   (deftest ^:parallel map-of-test
     (let [properties {:id :int, :name :string, :archived [:boolean {:default false}]}]
       (testing "required keys keep their schema, and optional keys can be missing or nil"
         (is (= [:map {:closed true}
                 [:id :int]
                 [:archived {:optional true} [:maybe [:boolean {:default false}]]]]
                (mu/map-of properties {:required [:id], :optional [:archived]}))))
       (testing "optional-not-nil keys can be missing but not nil"
         (is (= [:map {:closed true} [:name {:optional true} :string]]
                (mu/map-of properties {:optional-not-nil [:name]}))))
       (testing "a key without a property is refused"
         (is (thrown-with-msg? Exception #"No such property: :nam"
                               (mu/map-of properties {:required [:nam]})))))))
