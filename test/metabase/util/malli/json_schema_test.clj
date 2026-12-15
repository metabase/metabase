(ns metabase.util.malli.json-schema-test
  (:require
   [clojure.test :refer :all]
   [metabase.util.malli :as mu]
   [metabase.util.malli.json-schema :as mu.json-schema]
   [metabase.util.malli.registry :as mr]))

(mr/def ::two-or-more-strings
  [:repeat {:min 2} :string])

(deftest ^:parallel sequence-schema-test
  (testing "fixed items become required prefix items"
    (is (= {:type "array" :prefixItems [{:type "integer"} {:type "string"}] :items false :minItems 2 :maxItems 2}
           (mu.json-schema/transform [:cat :int :string]))))
  (testing "trailing repetition becomes items with its minimum count"
    (is (= {:type "array" :prefixItems [{:type "integer"}] :items {:type "string"} :minItems 3}
           (mu.json-schema/transform [:catn [:n :int] [:names [:repeat {:min 2} :string]]]))))
  (testing "optional trailing items are allowed but not required"
    (is (= {:type "array" :prefixItems [{:type "integer"} {:type "string"}] :items false :minItems 1 :maxItems 2}
           (mu.json-schema/transform [:cat :int [:? :string]]))))
  (testing "sequences registered by keyword are spliced in, as malli does"
    (is (= {:type "array" :prefixItems [{:type "integer"}] :items {:type "string"} :minItems 3}
           (dissoc (mu.json-schema/transform [:cat :int ::two-or-more-strings]) :definitions))))
  (testing "sequences wrapped in :schema stay nested"
    (is (= {:type "array" :prefixItems [{:type "integer"} {:type "array" :items {:type "string"} :minItems 0}]
            :items false :minItems 2 :maxItems 2}
           (mu.json-schema/transform [:cat :int [:schema [:* :string]]]))))
  (testing "repeated sequences cannot be spelled, so only the leading items are checked"
    (is (= {:type "array" :prefixItems [{:type "integer"}] :minItems 1}
           (mu.json-schema/transform [:cat :int [:+ [:cat :string :int]]]))))
  (testing "several optional items cannot be spelled by position, so only the leading items are checked"
    (is (= {:type "array" :minItems 0}
           (mu.json-schema/transform [:cat [:? :string] [:? :int]]))))
  (testing "unexpressible sequences check only their leading items"
    (is (= {:type "array" :prefixItems [{:type "integer"}] :minItems 1}
           (mu.json-schema/transform [:cat :int [:* :string] :int])))))

(deftest ^:parallel any-of-test
  (testing "overlapping branches pass when any of them does, like malli's"
    (is (= {:anyOf [{:type "string" :format "uuid"} {:type "string" :minLength 1}]}
           (mu.json-schema/transform [:multi {:dispatch uuid?} [true :uuid] [false [:string {:min 1}]]]))))
  (testing "a sibling `anyOf` must hold as well, so the branches join it rather than merging into it"
    (is (= {:anyOf [{:type "string"} {:type "integer"}]
            :allOf [{:anyOf [{:minLength 1} {:maxLength 0}]}]}
           (mu.json-schema/transform
            [:any {:json-schema {:anyOf [{:type "string"} {:type "integer"}]
                                 :oneOf [{:minLength 1} {:maxLength 0}]}}]))))
  (testing "an empty `oneOf` accepts nothing"
    (is (= {:not {}}
           (mu.json-schema/transform [:any {:json-schema {:oneOf []}}])))))

(deftest ^:parallel collapse-branches-merge-test
  (testing "one branch left merges into the node"
    (is (= {:type "string", :minLength 1}
           (mu.json-schema/transform [:any {:json-schema {:type "string", :allOf [{:minLength 1}]}}])))
    ;; a key with the same value on both sides merges without losing anything
    (is (= {:type "string", :minLength 1}
           (mu.json-schema/transform [:any {:json-schema {:type "string", :allOf [{:type "string", :minLength 1}]}}])))))

(deftest ^:parallel collapse-branches-clash-test
  (testing "one branch left sharing a constraining key with the node stays, as merging would drop a constraint"
    (is (= {:type "string", :allOf [{:type "integer"}]}
           (mu.json-schema/transform [:any {:json-schema {:type "string", :allOf [{:type "integer"}]}}])))
    ;; and so does an `anyOf` with one alternative left
    (is (= {:type "string", :anyOf [{:type "integer"}]}
           (mu.json-schema/transform [:any {:json-schema {:type "string", :anyOf [{:type "integer"}]}}])))))

(deftest ^:parallel collapse-branches-neighbor-test
  (testing "one branch left with a keyword that reads a keyword of the node stays, as merging would change it"
    ;; `additionalProperties` would start allowing the node's `properties`, in either direction
    (is (= {:properties {"a" {}}, :allOf [{:additionalProperties false}]}
           (mu.json-schema/transform
            [:any {:json-schema {:properties {:a {}}, :allOf [{:additionalProperties false}]}}])))
    (is (= {:additionalProperties false, :allOf [{:properties {"a" {}}}]}
           (mu.json-schema/transform
            [:any {:json-schema {:additionalProperties false, :allOf [{:properties {:a {}}}]}}])))
    ;; `unevaluatedProperties` would start seeing what the node's `anyOf` evaluated
    (is (= {:anyOf [{:required ["a"]} {:required ["b"]}], :allOf [{:unevaluatedProperties false}]}
           (mu.json-schema/transform
            [:any {:json-schema {:anyOf [{:required ["a"]} {:required ["b"]}]
                                 :allOf [{:unevaluatedProperties false}]}}])))
    ;; and so would it with a `$dynamicRef`, which evaluates like a `$ref`
    (is (= {:$dynamicRef "#node", :allOf [{:unevaluatedProperties false}]}
           (mu.json-schema/transform
            [:any {:json-schema {:$dynamicRef "#node", :allOf [{:unevaluatedProperties false}]}}]))))
  (testing "one branch left whose neighbor-reading keyword accepts anything merges, as nothing it reads changes"
    (is (= {:properties {"a" {}}, :additionalProperties {}}
           (mu.json-schema/transform
            [:any {:json-schema {:properties {:a {}}, :allOf [{:additionalProperties {}}]}}])))))

(deftest ^:parallel collapse-branches-resource-test
  (testing "one branch with its own `$id` stays, as the `$id` would rebase every `$ref` in the node"
    (is (= {:$ref "kind", :allOf [{:$id "nested/base", :type "string"}]}
           (mu.json-schema/transform
            [:any {:json-schema {:$ref "kind", :allOf [{:$id "nested/base", :type "string"}]}}])))
    ;; including a `$ref` nested under a property
    (is (= {:properties {"x" {:$ref "kind"}}, :allOf [{:$id "nested/base", :type "object"}]}
           (mu.json-schema/transform
            [:any {:json-schema {:properties {:x {:$ref "kind"}}, :allOf [{:$id "nested/base", :type "object"}]}}])))
    ;; an anchor would come to name the whole node, constraints and all
    (is (= {:required ["a"], :allOf [{:$anchor "foo", :type "object"}]}
           (mu.json-schema/transform
            [:any {:json-schema {:required [:a], :allOf [{:$anchor "foo", :type "object"}]}}])))))

(deftest ^:parallel collapse-branches-discriminator-test
  (testing "a `discriminator` stays beside the alternatives it tells apart"
    (is (= {:discriminator {:propertyName "op"}, :anyOf [{:type "object"}]}
           (mu.json-schema/transform
            [:any {:json-schema {:discriminator {:propertyName "op"}, :anyOf [{:type "object"}]}}])))
    ;; also when they arrive as a `oneOf`
    (is (= {:discriminator {:propertyName "op"}, :anyOf [{:type "object"} {:type "array"}]}
           (mu.json-schema/transform
            [:any {:json-schema {:discriminator {:propertyName "op"}, :oneOf [{:type "object"} {:type "array"}]}}])))
    ;; and beside other assertions, since an `anyOf` means the same there as under an `allOf`
    (is (= {:type "object", :discriminator {:propertyName "op"}, :anyOf [{:required ["a"]} {:required ["b"]}]}
           (mu.json-schema/transform
            [:any {:json-schema {:type          "object"
                                 :discriminator {:propertyName "op"}
                                 :oneOf         [{:required [:a]} {:required [:b]}]}}])))))

(deftest ^:parallel collapse-branches-annotation-test
  (testing "a conjunct that constrains nothing goes, but its annotation stays on the node"
    (is (= {:type "integer", :deprecated true}
           (mu.json-schema/transform [:and :int [:any {:json-schema {:deprecated true}}]]))))
  (testing "conjuncts that each say they accept anything leave a node that says so too"
    (is (= {:deprecated true, :readOnly true}
           (mu.json-schema/transform [:and
                                      [:any {:json-schema {:deprecated true}}]
                                      [:any {:json-schema {:readOnly true}}]])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"accepts anything"
                          (mu.json-schema/transform [:and [:fn odd?] [:any {:json-schema {:deprecated true}}]]))))
  (testing "an alternative that accepts anything keeps its annotations on the node it widens"
    (is (= {:deprecated true}
           (mu.json-schema/transform [:or [:any {:json-schema {:deprecated true}}] :int])))
    ;; also where the alternatives sit inside a hand-written `:json-schema`, which marks none of them declared
    (is (= {:deprecated true}
           (mu.json-schema/transform [:any {:json-schema {:anyOf [{:deprecated true}]}}])))))

(deftest ^:parallel tuple-test
  (testing "every tuple item is required"
    (is (= {:type "array" :prefixItems [{:type "integer"} {:type "string"}] :items false :minItems 2 :maxItems 2}
           (mu.json-schema/transform [:tuple :int :string])))))

(deftest ^:parallel property-names-test
  (testing "properties named like JSON Schema keywords keep their schemas"
    (is (= {:type "object"
            :properties {"pattern" {:type "string"} "required" {:type "integer"}}
            :required ["pattern" "required"]}
           (mu.json-schema/transform [:map [:pattern :string] [:required :int]])))))

(deftest ^:parallel definition-name-test
  (testing "definition names hold only characters JSON Pointers allow"
    (mr/def ::<=> :int)
    (let [schema (mu.json-schema/transform [:ref ::<=>])]
      (is (= {:$ref "#/definitions/metabase.util.malli.json-schema-test._LT__EQ__GT_"} (dissoc schema :definitions)))
      (is (= {"metabase.util.malli.json-schema-test._LT__EQ__GT_" {:type "integer"}} (:definitions schema))))))

(deftest ^:parallel dispatch-on-tag-test
  (let [schema (mu.json-schema/dispatch-on-tag
                (mu.json-schema/transform [:or [:tuple [:= "a"] :int] [:tuple [:= "b"] :string]]))]
    (testing "tagged branches are checked only for their own tag"
      (is (= {:allOf [{:type "array" :minItems 1 :prefixItems [{:enum ["a" "b"]}]}
                      {:if {:type "array" :prefixItems [{:const "a"}]} :then {:type "array" :prefixItems [{:const "a"} {:type "integer"}] :items false :minItems 2 :maxItems 2}}
                      {:if {:type "array" :prefixItems [{:const "b"}]} :then {:type "array" :prefixItems [{:const "b"} {:type "string"}] :items false :minItems 2 :maxItems 2}}]}
             schema)))))

(deftest ^:parallel empty-schema-test
  (testing "schemas that compile to a JSON Schema accepting anything must say so"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"accepts anything"
                          (mu.json-schema/transform [:fn odd?])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"accepts anything"
                          (mu.json-schema/transform [:or :int [:fn odd?]])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"accepts anything"
                          (mu.json-schema/transform [:map [:n [:fn odd?]]]))))
  (testing "a :json-schema property says what the schema accepts"
    (is (= {:type "integer"} (mu.json-schema/transform [:fn {:json-schema {:type "integer"}} odd?]))))
  (testing "a :json-schema property keeps the schema's description"
    (is (= {:type "integer" :description "an odd number"}
           (mu.json-schema/transform [:fn {:json-schema {:type "integer"} :description "an odd number"} odd?]))))
  (testing "refinements of a schema with a shape only narrow it"
    (is (= {:type "integer"} (mu.json-schema/transform [:and :int [:fn odd?]]))))
  (testing ":any accepts anything on purpose"
    (is (= {} (mu.json-schema/transform :any)))
    (is (= {:type "array" :items {}} (mu.json-schema/transform [:sequential :any]))))
  (testing ":some accepts anything but null"
    (is (= {:not {:type "null"}} (mu.json-schema/transform :some)))))

(deftest ^:parallel never-test
  (testing "never accepts nothing"
    (is (= {:type "object" :properties {"n" {:not {}}} :required ["n"]}
           (mu.json-schema/transform [:map [:n (mu/never)]]))))
  (testing "alternatives that accept nothing are dropped"
    (is (= {:type "integer"} (mu.json-schema/transform [:or :int (mu/never)])))))

(defn- rewrite
  "The JSON Schema `json-schema` with its `oneOf`s rewritten by [[mu.json-schema/without-one-of]]."
  [json-schema]
  (mu.json-schema/without-one-of json-schema))

(deftest ^:parallel property-named-one-of-test
  (testing "a property named `oneOf` is a property, not branches to rewrite"
    (let [schema {:type       "object"
                  :properties {:oneOf {:type "integer"}}
                  :required   [:oneOf]}]
      (is (= schema (rewrite schema))))))

(deftest ^:parallel one-of-in-a-value-test
  (testing "a `oneOf` key inside a constant is data, so it publishes unchanged"
    (is (= {:const {:oneOf ["a" "b"]}}
           (rewrite {:const {:oneOf ["a" "b"]}})))))

(deftest ^:parallel hand-written-one-of-test
  (testing "a `oneOf` under any subschema keyword of a hand-written `:json-schema` publishes as `anyOf`"
    (let [branches [{:type "integer"} {:type "boolean"}]]
      (is (= {:else          {:anyOf branches}
              :contains      {:anyOf branches}
              :contentSchema {:anyOf branches}
              ;; draft-07 `dependencies` mixes schemas with lists of property names, which stay as they are
              :dependencies  {:a {:anyOf branches}
                              :b ["c"]}}
             (rewrite {:else          {:oneOf branches}
                       :contains      {:oneOf branches}
                       :contentSchema {:oneOf branches}
                       :dependencies  {:a {:oneOf branches}
                                       :b ["c"]}}))))))

(deftest ^:parallel nullable-type-array-test
  (testing "a nullable `oneOf` becomes a type array only when nothing else in X could reject `null`"
    ;; a keyword that may reject `null` keeps the branches apart
    (is (= {:anyOf [{:type "string", :not {:type "null"}} {:type "null"}]}
           (rewrite {:oneOf [{:type "string", :not {:type "null"}} {:type "null"}]})))
    ;; a `null` type, or a type array that already has `null`, names `null` once
    (is (= {:type ["null"]}
           (rewrite {:oneOf [{:type "null"} {:type "null"}]})))
    (is (= {:type ["boolean" "null"]}
           (rewrite {:oneOf [{:type ["boolean" "null"]} {:type "null"}]})))
    ;; an enum that already lists `null` lists it once
    (is (= {:type ["string" "null"], :enum ["a" nil]}
           (rewrite {:oneOf [{:type "string", :enum ["a" nil]} {:type "null"}]})))
    ;; an empty `oneOf` accepts nothing, and JSON Schema has no empty `anyOf`
    (is (= {:not {}}
           (rewrite {:oneOf []})))
    ;; an empty `anyOf` names no types to put in an array
    (is (= {:anyOf [{:anyOf []} {:type "null"}]}
           (rewrite {:oneOf [{:anyOf []} {:type "null"}]})))))

(deftest ^:parallel nullable-union-test
  (testing "a nullable union of distinct types becomes one type array, where a coercing client keeps `null`"
    ;; the shape of the write tools' optional ids: a numeric id or an entity_id
    (is (= {:type        ["integer" "string" "null"]
            :minimum     1
            :minLength   21
            :description "Numeric id. Entity id."}
           (rewrite {:oneOf [{:anyOf [{:type "integer", :minimum 1, :description "Numeric id."}
                                      {:type "string", :minLength 21, :description "Entity id."}]}
                             {:type "null"}]}))))
  (testing "a union a type array cannot say stays an `anyOf`"
    ;; two branches of one type
    (is (= {:anyOf [{:anyOf [{:type "string", :minLength 21} {:type "string", :maxLength 4}]} {:type "null"}]}
           (rewrite {:oneOf [{:anyOf [{:type "string", :minLength 21} {:type "string", :maxLength 4}]}
                             {:type "null"}]})))
    ;; an enum, which would apply to every type in the array
    (is (= {:anyOf [{:anyOf [{:type "integer"} {:type "string", :enum ["root"]}]} {:type "null"}]}
           (rewrite {:oneOf [{:anyOf [{:type "integer"} {:type "string", :enum ["root"]}]} {:type "null"}]})))
    ;; overlapping types, since every integer is a number, so the `minimum` would reach the number branch
    (is (= {:anyOf [{:anyOf [{:type "integer", :minimum 1} {:type "number"}]} {:type "null"}]}
           (rewrite {:oneOf [{:anyOf [{:type "integer", :minimum 1} {:type "number"}]} {:type "null"}]})))
    ;; a keyword for another type, which does nothing in its branch but would constrain the other branch's values
    (is (= {:anyOf [{:anyOf [{:type "integer", :minLength 3} {:type "string"}]} {:type "null"}]}
           (rewrite {:oneOf [{:anyOf [{:type "integer", :minLength 3} {:type "string"}]} {:type "null"}]})))
    ;; an annotation other than a description, which a type array has nowhere to keep per branch
    (is (= {:anyOf [{:anyOf [{:type "integer", :example 5} {:type "string"}]} {:type "null"}]}
           (rewrite {:oneOf [{:anyOf [{:type "integer", :example 5} {:type "string"}]} {:type "null"}]})))))

(deftest ^:parallel non-nullable-test
  (let [nullable #'mu.json-schema/nullable]
    (testing "takes back out the `null` that `nullable` adds"
      (doseq [schema [;; a type array
                      {:type "integer", :minimum 1, :description "An id."}
                      ;; an enum, which `null` joins
                      {:type "string", :enum ["a" "b"]}
                      ;; a `const`, which `nullable` wraps in an `anyOf`, moving the description up
                      {:type "string", :const "x", :description "Pick."}]]
        (is (= schema (mu.json-schema/non-nullable (nullable schema))))))
    (testing "a union `nullable` flattened into a type array stays one"
      (is (= {:type ["integer" "string"]}
             (mu.json-schema/non-nullable (nullable {:anyOf [{:type "integer"} {:type "string"}]})))))
    (testing "a schema that doesn't accept `null` is returned unchanged"
      (is (= {:type "integer"}
             (mu.json-schema/non-nullable {:type "integer"}))))))

(deftest ^:parallel one-of-siblings-test
  (testing "keywords beside a rewritten `oneOf` accept what they accepted beside the `oneOf`"
    ;; a sibling `anyOf` must hold as well, so the rewrite joins it rather than merging into it
    (is (= {:anyOf [{:type "string"}]
            :allOf [{:anyOf [{:minLength 1} {:maxLength 0}]}]}
           (rewrite {:anyOf [{:type "string"}], :oneOf [{:minLength 1} {:maxLength 0}]})))
    ;; and so must a sibling `type`
    (is (= {:type  "string"
            :allOf [{:type ["integer" "null"]}]}
           (rewrite {:type "string", :oneOf [{:type "integer"} {:type "null"}]})))
    ;; a branch's `additionalProperties` must not start reading the sibling `properties`
    (is (= {:properties {:a {}}
            :allOf      [{:type                 ["object" "null"]
                          :additionalProperties false}]}
           (rewrite {:properties {:a {}}
                     :oneOf      [{:type "object", :additionalProperties false} {:type "null"}]})))
    ;; under `allOf`, the replacement's description stays on the property, unless the property has its own
    (is (= {:type        "string"
            :description "An id."
            :allOf       [{:type ["integer" "null"]}]}
           (rewrite {:type "string", :oneOf [{:type "integer", :description "An id."} {:type "null"}]})))
    (is (= {:type        "string"
            :description "Outer."
            :allOf       [{:type ["integer" "null"], :description "An id."}]}
           (rewrite {:type        "string"
                     :description "Outer."
                     :oneOf       [{:type "integer", :description "An id."} {:type "null"}]})))))

(deftest ^:parallel derived-map-schemas-test
  (let [properties [:map {:closed true} [:a [:int {:default 1}]] [:b :string]]]
    (testing "`:require-only` keeps the defaults"
      (is (=? {:properties {"a" {:type "integer", :default 1}, "b" {:type "string"}}, :required ["a"]}
              (mu.json-schema/transform [:require-only properties [:a]]))))
    (testing "`:partial` drops them, and lets the other keys be nil"
      (is (=? {:properties {"a" {:type "integer"}
                            "b" {:anyOf [{:type "string"} {:type "null"}]}}
               :required   ["a"]}
              (mu.json-schema/transform [:partial properties [:a]]))))))
