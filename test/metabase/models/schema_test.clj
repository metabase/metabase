(ns metabase.models.schema-test
  (:require
   [clojure.test :refer :all]
   [metabase.models.schema :as models.schema]))

(set! *warn-on-reflection* true)

(deftest ^:parallel map-of-test
  (let [properties {:id :int, :name :string, :archived [:boolean {:default false}]}]
    (testing "required keys keep their schema, and optional keys can be missing or nil"
      (is (= [:map {:closed true}
              [:id :int]
              [:archived {:optional true} [:maybe [:boolean {:default false}]]]]
             (models.schema/map-of properties {:required [:id], :optional [:archived]}))))
    (testing "non-nil keys can be missing but not nil"
      (is (= [:map {:closed true} [:name {:optional true} :string]]
             (models.schema/map-of properties {:non-nil [:name]}))))
    (testing "a key without a property is refused"
      (is (thrown-with-msg? Exception #"No such property: :nam"
                            (models.schema/map-of properties {:required [:nam]}))))))
