(ns metabase.util.malli.closed-schemas-test
  (:require
   [clojure.test :refer :all]
   [metabase.util.malli :as mu]
   [metabase.util.malli.closed-schemas :as mu.closed-schemas]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(deftest ^:parallel findings-test
  (are [schema kinds] (= kinds (mapv :kind (mu.closed-schemas/findings schema)))
    [:map [:a :int]]                        []
    [:map-of :keyword :int]                 []
    [:maybe map?]                           []
    [:and any? [:fn map?]]                  []
    [:map {:closed false} [:a :int]]        [:open-map]
    [:map [:a :any]]                        [:any]
    [:map-of :string :some]                 [:any]
    [:map [:a [:sequential [:maybe any?]]]] [:any]))

(mr/def ::cycle.head
  [:map [:tail {:optional true} [:ref ::cycle.tail]] [:bag :any]])

(mr/def ::cycle.tail
  [:map [:head {:optional true} [:ref ::cycle.head]]])

(mr/def ::cycle.user
  [:map [:tail ::cycle.tail]])

(mr/def ::redefined.child
  [:map [:a :int]])

(mr/def ::redefined.parent
  [:map [:child ::redefined.child]])

(defn- kinds [schema]
  (mapv :kind (mu.closed-schemas/findings schema)))

(deftest findings-do-not-depend-on-earlier-walks-test
  (testing "a schema reached after a cycle was cut short"
    (mu.closed-schemas/forget-results!)
    (is (= [:any] (kinds [:map [:head ::cycle.head] [:user ::cycle.user]])))
    (is (= [:any] (kinds ::cycle.user))))
  (testing "a schema whose child is registered again"
    (is (= [] (kinds ::redefined.parent)))
    (try
      (mr/redefine! ::redefined.child [:map [:a :any]])
      (is (= [:any] (kinds ::redefined.parent)))
      (finally
        (mr/redefine! ::redefined.child [:map [:a :int]])))))

(deftest check-args-test
  (binding [mu.closed-schemas/*enabled* true]
    (is (nil? (mu.closed-schemas/check-args `f [[:cat :int [:map [:a :int]]]])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"The arguments of metabase.util.malli.closed-schemas-test/f reach schemas that accept anything"
                          (mu.closed-schemas/check-args `f [[:cat :int] [:cat [:map [:a :any]]]])))))

(deftest check-args-sees-later-definitions-test
  (binding [mu.closed-schemas/*enabled* true]
    (let [parent (keyword (str `parent) (str (gensym)))
          child  (keyword (str `child) (str (gensym)))
          args   [[:cat :int parent]]
          error  #"reach schemas that accept anything"]
      (mr/register! parent [:map [:child [:ref child]]])
      (testing "an argument schema that reaches an unregistered schema passes"
        (is (nil? (mu.closed-schemas/check-args `f args))))
      (testing "and is walked again after that schema is registered"
        (mr/register! child [:map [:a :any]])
        (is (thrown-with-msg? clojure.lang.ExceptionInfo error (mu.closed-schemas/check-args `f args))))
      (testing "an argument schema that passed is walked again after a schema gets a different definition"
        (mr/redefine! child [:map [:a :int]])
        (is (nil? (mu.closed-schemas/check-args `f args)))
        (is (nil? (mu.closed-schemas/check-args `f args)))
        (mr/redefine! child [:map [:a :any]])
        (is (thrown-with-msg? clojure.lang.ExceptionInfo error (mu.closed-schemas/check-args `f args)))))))

(mr/def ::cycle.typed.head
  [:map [:tail {:optional true} [:ref ::cycle.typed.tail]]])

(mr/def ::cycle.typed.tail
  [:map [:head {:optional true} [:ref ::cycle.typed.head]]])

(deftest first-key-of-a-walk-is-cached-test
  (mu.closed-schemas/forget-results!)
  (is (= [] (kinds ::cycle.typed.head)))
  (let [cached (set (map second (keys (:by-key @@#'mu.closed-schemas/results))))]
    (testing "a cycle does not cut short the key the walk starts from"
      (is (contains? cached ::cycle.typed.head)))
    (testing "it does cut short a key inside the cycle"
      (is (not (contains? cached ::cycle.typed.tail))))))

(defn- eval-error-message [form]
  (try
    (eval form)
    nil
    (catch Throwable e
      (ex-message (or (ex-cause e) e)))))

(deftest mu-defn-checks-its-args-test
  (binding [mu.closed-schemas/*enabled* true]
    (testing "an :any argument fails when the function is defined"
      (is (re-find #"reach schemas that accept anything"
                   (str (eval-error-message `(mu/defn ~'any-arg [~'x :- :any] ~'x))))))
    (testing "and so does an argument without a schema"
      (is (re-find #"reach schemas that accept anything"
                   (str (eval-error-message `(mu/defn ~'unannotated [~'x] ~'x))))))
    (testing "a map argument passes, open or not"
      (is (nil? (eval-error-message `(mu/defn ~'map-arg [~'m :- [:map [:a :int]]] ~'m)))))
    (testing "a return schema is not checked"
      (is (nil? (eval-error-message `(mu/defn ~'open-return :- :any
                                       [~'m :- [:map [:a :int]]]
                                       ~'m)))))))
