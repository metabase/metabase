(ns metabase.util-test
  "Tests for functions in `metabase.util`."
  (:require
   #?@(:clj [[metabase.test :as mt]
             [malli.generator :as mg]])
   [clojure.string :as str]
   [clojure.test :refer [are deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [flatland.ordered.map :refer [ordered-map]]
   [metabase.util :as u]
   [metabase.util.number :as u.number])
  #?(:clj (:import (java.time DayOfWeek Month))))

#?(:clj (set! *warn-on-reflection* true))

(deftest ^:parallel url?-test
  (are [s expected] (= expected
                       (u/url? s))
    "http://google.com"                                                                      true
    "https://google.com"                                                                     true
    "https://amazon.co.uk"                                                                   true
    "http://google.com?q=my-query&etc"                                                       true
    "http://www.cool.com"                                                                    true
    "http://localhost/"                                                                      true
    "http://localhost:3000"                                                                  true
    "https://www.mapbox.com/help/data/stations.geojson"                                      true
    "http://www.cool.com:3000"                                                               true
    "http://localhost:3000/auth/reset_password/144_f98987de-53ca-4335-81da-31bb0de8ea2b#new" true
    "http://192.168.1.10/"                                                                   true
    "http://metabase.intranet/"                                                              true
    "http://under_score.ca/"                                                                 true
    "http://under__score.ca/"                                                                true
    "http://_under_score.ca/"                                                                true
    "http://__under_score.ca/"                                                               true
    "http://hy-phen.ca/"                                                                     true
    "http://hy--phen.ca/"                                                                    true
    "http://two..dots.ca"                                                                    false
    ;; missing protocol
    "google.com"                                                                             false
    ;; protocol isn't HTTP/HTTPS
    "ftp://metabase.com"                                                                     false
    ;; no domain
    "http://.com"                                                                            false
    ;; no TLD
    "http://google."                                                                         false
    ;; no domain or tld
    "http://"                                                                                false
    ;; nil .getAuthority needs to be handled or NullPointerException
    "http:/"                                                                                 false))

#?(:clj
   (deftest ^:parallel domain?-test
     ;; expected in the are table is literal true/false; the expansion inlines it into (=)
     #_{:clj-kondo/ignore [:equals-true]}
     (are [s expected] (= expected (u/domain? s))
       "metabase.com"         true
       "metabase.co.uk"       true
       "sub.metabase.com"     true
       "https://metabase.com" false
       "email@metabase.com"   false)))

(deftest ^:parallel uuid-string?-test
  (are [s expected] (= expected
                       (u/uuid-string? s))
    ;; the canonical form, in either case
    "12345678-9abc-def0-1234-56789abcdef0"  true
    "12345678-9ABC-DEF0-1234-56789ABCDEF0"  true
    ;; short forms that `UUID/fromString` accepts on the JVM
    "1-2-3-4-5"                             false
    "157-bad-cafe-dead-beef"                false
    ;; malformed strings
    ""                                      false
    "not-a-uuid"                            false
    "123456789abcdef0123456789abcdef0"      false
    " 12345678-9abc-def0-1234-56789abcdef0" false
    ;; values that are not strings
    nil                                     false
    (random-uuid)                           false
    12345678                                false))

(defspec uuid-string?-accepts-generated-uuids-test 100
  (prop/for-all [id gen/uuid]
    (and (u/uuid-string? (str id))
         (u/uuid-string? (u/upper-case-en (str id))))))

(deftest ^:parallel state?-test
  (are [x expected] (= expected
                       (u/state? x))
    "louisiana"            true
    "north carolina"       true
    "WASHINGTON"           true
    "CA"                   true
    "NY"                   true
    "random"               false
    nil                    false
    3                      false
    #?(:clj  (Object.)
       :cljs (js/Object.)) false))

(deftest ^:parallel qualified-name-test
  (are [k expected] (= expected
                       (u/qualified-name k))
    :keyword                          "keyword"
    :namespace/keyword                "namespace/keyword"
    ;; `qualified-name` should return strings as-is
    "some string"                     "some string"
    ;; `qualified-name` should work on anything that implements `clojure.lang.Named`
    #?(:clj  (reify clojure.lang.Named
               (getName [_] "name")
               (getNamespace [_] "namespace"))
       :cljs (reify INamed
               (-name [_] "name")
               (-namespace [_] "namespace")))  "namespace/name"
    ;; `qualified-name` shouldn't throw an NPE (unlike `name`)
    nil                               nil)
  (testing "we shouldn't ignore non-nil values -- `u/qualified-name` should throw an Exception if `name` would"
    (is (thrown? #?(:clj ClassCastException :cljs js/Error)
                 (u/qualified-name false)))))

(deftest ^:parallel remove-diacritical-marks-test
  (doseq [[s expected] {"üuuü" "uuuu"
                        "åéîü" "aeiu"
                        "åçñx" "acnx"
                        ""     nil
                        nil    nil}]
    (testing (list 'u/remove-diacritical-marks s)
      (is (= expected
             (u/remove-diacritical-marks s))))))

(deftest ^:parallel slugify-test
  (doseq [[group s->expected]
          {nil
           {"ToucanFest 2017"               "toucanfest_2017"
            "Cam's awesome toucan emporium" "cam_s_awesome_toucan_emporium"
            "Frequently-Used Cards"         "frequently_used_cards"}

           "check that diactrics get removed"
           {"Cam Saul's Toucannery"      "cam_saul_s_toucannery"
            "toucans dislike piñatas :(" "toucans_dislike_pinatas___"}

           "check that non-ASCII characters get URL-encoded (so we can support non-Latin alphabet languages; see #3818)"
           {"勇士" "%E5%8B%87%E5%A3%AB"}}]
    (testing group
      (doseq [[s expected] s->expected]
        (testing (list 'u/slugify s)
          (is (= expected
                 (u/slugify s)))))))
  (testing "non-ASCII characters are not truncated in the middle"
    (is (= "%E5%8B%87" (u/slugify "勇士" {:max-length 10})))))

(deftest ^:parallel slugify-unicode-test
  (doseq [[group s->expected]
          {nil
           {"ToucanFest 2017"               "toucanfest_2017"
            "Cam's awesome toucan emporium" "cam_s_awesome_toucan_emporium"
            "Frequently-Used Cards"         "frequently_used_cards"}

           "check that diactrics get removed"
           {"Cam Saul's Toucannery"      "cam_saul_s_toucannery"
            "toucans dislike piñatas :(" "toucans_dislike_pinatas___"}

           "check that non-ASCII characters are preserved"
           {"勇士" "勇士"}}]
    (testing group
      (doseq [[s expected] s->expected]
        (testing (list 'u/slugify s {:unicode? true})
          (is (= expected
                 (u/slugify s {:unicode? true}))))))))

(deftest ^:parallel select-nested-keys-test
  (are [m keyseq expected] (= expected
                              (u/select-nested-keys m keyseq))
    {:a 100, :b {:c 200, :d 300}}              [:a [:b :d] :c]   {:a 100, :b {:d 300}}
    {:a 100, :b {:c 200, :d 300}}              [:b]              {:b {:c 200, :d 300}}
    {:a 100, :b {:c 200, :d 300}}              [[:b :c :d]]      {:b {:c 200, :d 300}}
    {:a 100, :b {:c 200, :d {:e 300}}}         [[:b [:d :e]]]    {:b {:d {:e 300}}}
    {:a 100, :b {:c 200, :d {:e 300}}}         [[:b :d]]         {:b {:d {:e 300}}}
    {:a {:b 100, :c 200}, :d {:e 300, :f 400}} [[:a :b] [:d :e]] {:a {:b 100}, :d {:e 300}}
    {:a 100, :b {:c 200, :d 300}}              [[:a]]            {:a 100}
    {:a 100, :b {:c 200, :d 300}}              [:c]              {}
    nil                                        [:c]              {}
    {}                                         nil               {}
    {:a 100, :b {:c 200, :d 300}}              []                {}
    {}                                         [:c]              {}))

(deftest ^:parallel base64-string?-test
  (are [s expected]    (= expected
                          (u/base64-string? s))
    "ABc="         true
    "ABc/+asdasd=" true
    100            false
    "<<>>"         false
    "{\"a\": 10}"  false
    ;; must be at least 2 characters...
    "/"            false
    ;; and end with padding if needed
    "QQ"           false
    "QQ="          false
    "QQ=="         true
    ;; line breaks and spaces should be OK
    "Q\rQ\n=\r\n=" true
    " Q Q = = "    true
    ;; padding has to go at the end
    "==QQ"         false))

(deftest ^:parallel select-keys-test
  (testing "select-non-nil-keys"
    (is (= {:a 100}
           (u/select-non-nil-keys {:a 100, :b nil} #{:a :b :c}))))
  (testing "select-keys-when"
    (is (= {:a 100, :b nil, :d 200}
           (u/select-keys-when {:a 100, :b nil, :d 200, :e nil}
                               :present #{:a :b :c}
                               :non-nil #{:d :e :f})))))

(deftest ^:parallel order-of-magnitude-test
  (are [n expected] (= expected
                       (u/order-of-magnitude n))
    0.01  -2
    0.5   -1
    4     0
    12    1
    444   2
    1023  3
    0     0
    -1444 3))

(deftest ^:parallel index-of-test
  (are [input expected] (= expected
                           (u/index-of pos? input))
    [-1 0 2 3]   2
    [-1 0 -2 -3] nil
    nil          nil
    []           nil))

(deftest ^:parallel index-of-lazy-test
  (testing "index-of should be lazy"
    (let [evaluated? (atom false)]
      (is (= 3
             (u/index-of string? (lazy-cat [1 2 3 "STRING"]
                                           (reset! evaluated? true)
                                           [4]))))
      (is (false? @evaluated?)))))

(deftest ^:parallel snake-key-test
  (is (= {:num_cans 2, :lisp_case? {:nested_maps? true}}
         (u/deep-snake-keys {:num-cans 2, :lisp-case? {:nested-maps? true}}))))

(deftest ^:parallel kebab->snake-test
  (testing "kebab->snake converts kebab-case to snake_case"
    (are [input expected] (= expected (u/kebab->snake input))
      ;; Keywords
      :kebab-case          :kebab_case
      :multi-word-example  :multi_word_example
      :already_snake       :already_snake

      ;; Namespaced keywords
      :namespace/kebab-key :namespace/kebab_key

      ;; Strings
      "kebab-case"         "kebab_case"
      "multi-word-example" "multi_word_example"

      ;; Preserves camelCase and mixed case
      :camelCase           :camelCase
      :PascalCase          :PascalCase
      :mixedCase-with-kebab :mixedCase_with_kebab

      ;; Edge cases
      :simple              :simple
      ""                   ""
      nil                  nil
      123                  123)))

(deftest ^:parallel kebab->snake-keys-test
  (testing "kebab->snake-keys converts top-level keys only"
    (is (= {:user_id 1
            :profile_id "abc"
            :nested {:still-kebab-case true}}
           (u/kebab->snake-keys {:user-id 1
                                 :profile-id "abc"
                                 :nested {:still-kebab-case true}})))
    (testing "preserves camelCase keys"
      (is (= {:userId 1
              :profileId "abc"
              :conversation_id "def"}
             (u/kebab->snake-keys {:userId 1
                                   :profileId "abc"
                                   :conversation-id "def"}))))))

(deftest ^:parallel deep-kebab->snake-keys-test
  (testing "deep-kebab->snake-keys recursively converts all keys"
    (is (= {:user_id 1
            :profile_id "abc"
            :nested {:inner_key {:deeply_nested true}}}
           (u/deep-kebab->snake-keys {:user-id 1
                                      :profile-id "abc"
                                      :nested {:inner-key {:deeply-nested true}}}))))
  (testing "preserves camelCase throughout the structure"
    (is (= {:userId 1
            :nested {:innerKey {:deeplyNested true
                                :kebab_converted "yes"}}}
           (u/deep-kebab->snake-keys {:userId 1
                                      :nested {:innerKey {:deeplyNested true
                                                          :kebab-converted "yes"}}}))))
  (testing "works with vectors and other collections"
    (is (= [{:user_id 1} {:user_id 2}]
           (u/deep-kebab->snake-keys [{:user-id 1} {:user-id 2}])))
    (is (= {:items [{:item_id 1 :item_name "test"}]}
           (u/deep-kebab->snake-keys {:items [{:item-id 1 :item-name "test"}]})))))

(deftest ^:parallel one-or-many-test
  (are [input expected] (= expected
                           (u/one-or-many input))
    nil   nil
    [nil] [nil]
    42    [42]
    [42]  [42]))

(deftest ^:parallel topological-sort-test
  (are [input expected] (= expected
                           (u/topological-sort identity input))
    {:b []
     :c [:a]
     :e [:d]
     :d [:a :b :c]
     :a []}
    (ordered-map :a [] :b [] :c [:a] :d [:a :b :c] :e [:d])

    {}  nil
    nil nil))

(deftest ^:parallel lower-case-en-test
  (is (= "id"
         (u/lower-case-en "ID"))))

#?(:clj
   (deftest lower-case-en-turkish-test
     ;; TODO Can we achieve something like with-locale in CLJS?
     (mt/with-locale! "tr"
       (is (= "id"
              (u/lower-case-en "ID"))))))

(deftest ^:parallel upper-case-en-test
  (is (= "ID"
         (u/upper-case-en "id"))))

#?(:clj
   (deftest upper-case-en-turkish-test
     (mt/with-locale! "tr"
       (is (= "ID"
              (u/upper-case-en "id"))))))

(deftest ^:parallel capitalize-en-test
  (are [s expected] (= expected
                       (u/capitalize-en s))
    nil    nil
    ""     ""
    "ibis" "Ibis"
    "IBIS" "Ibis"
    "Ibis" "Ibis"))

(deftest ^:parallel truncate-test
  (are [s n expected] (= expected
                         (u/truncate s n))
    "string" 10 "string"
    "string" 3  "str"
    "string" 0  ""))

(deftest ^:parallel strip-bom-test
  (are [s expected] (= expected
                       (u/strip-bom s))
    nil                          nil
    ""                           ""
    "ID,Name"                    "ID,Name"
    (str u/utf8-bom "ID,Name")   "ID,Name"
    (str u/utf8-bom)             ""
    ;; only a *leading* BOM is stripped
    (str "ID" u/utf8-bom "Name") (str "ID" u/utf8-bom "Name")))

#?(:clj
   (deftest capitalize-en-turkish-test
     (mt/with-locale! "tr"
       (is (= "Ibis"
              (u/capitalize-en "ibis")
              (u/capitalize-en "IBIS")
              (u/capitalize-en "Ibis"))))))

(deftest ^:parallel email->domain-test
  (are [domain email] (= domain
                         (u/email->domain email))
    nil              nil
    "metabase.com"   "cam@metabase.com"
    "metabase.co.uk" "cam@metabase.co.uk"
    "metabase.com"   "cam.saul+1@metabase.com"))

(deftest ^:parallel email-in-domain-test
  (are [in-domain? email domain] (= in-domain?
                                    (u/email-in-domain? email domain))
    true  "cam@metabase.com"          "metabase.com"
    false "cam.saul+1@metabase.co.uk" "metabase.com"
    true  "cam.saul+1@metabase.com"   "metabase.com"))

(defspec pick-first-test 100
  (prop/for-all [coll (gen/list gen/small-integer)]
    (let [result (u/pick-first pos? coll)]
      (or (and (nil? result)
               (every? (complement pos?) coll))
          (let [[x ys] result
                [non-pos [m & rest]] (split-with (complement pos?) coll)]
            (and (vector? result)
                 (= (count result) 2)
                 (pos? x)
                 (= x m)
                 (= ys (concat non-pos rest))))))))

(deftest ^:parallel normalize-map-test
  (testing "nil and empty maps return empty maps"
    (is (= {} (u/normalize-map nil)))
    (is (= {} (u/normalize-map {}))))
  (let [exp {:kebab-key 1
             :snake-key 2
             :camel-key 3}]
    (testing "Clojure maps have their keys normalized"
      (is (= exp (u/normalize-map {:kebab-key  1 :snake_key  2 :camelKey  3})))
      (is (= exp (u/normalize-map {"kebab-key" 1 "snake_key" 2 "camelKey" 3}))))
    #?(:cljs
       (testing "JS objects get turned into Clojure maps"
         (is (= exp (u/normalize-map #js {"kebab-key" 1 "snake_key" 2 "camelKey" 3})))))))

#?(:clj
   (deftest normalize-map-turkish-test
     (mt/with-locale! "tr"
       (is (= {:bird "Toucan"}
              (u/normalize-map {:BIRD "Toucan"}))))))

(deftest ^:parallel or-with-test
  (testing "empty case"
    (is (= nil (u/or-with identity))))
  (testing "short-circuiting"
    (let [counter (atom [])
          expensive-fn (fn [x] (swap! counter conj x) x)
          result (u/or-with even?
                   (expensive-fn 1)
                   (expensive-fn 2)
                   (expensive-fn 3))]
      (is (= [2 [1 2]]
             [result @counter]))))
  (testing "failure"
    (is (nil? (u/or-with even? 1 3 5)))))

(deftest ^:parallel dispatch-type-test
  (are [x expected] (= expected
                       (u/dispatch-type-keyword x))
    nil                                   :dispatch-type/nil
    "x"                                   :dispatch-type/string
    :x                                    :dispatch-type/keyword
    1                                     :dispatch-type/integer
    (u.number/bigint "10")                :dispatch-type/integer
    1.1                                   :dispatch-type/number
    {:a 1}                                :dispatch-type/map
    [1]                                   :dispatch-type/sequential
    #{:a}                                 :dispatch-type/set
    'str                                  :dispatch-type/symbol
    #"\d+"                                :dispatch-type/regex
    str                                   :dispatch-type/fn
    #?(:clj (Object.) :cljs (js/Object.)) :dispatch-type/unknown))

(deftest ^:parallel assoc-dissoc-test
  (testing `lib.options/with-option-value
    (is (= {:foo "baz"}
           (u/assoc-dissoc {:foo "bar"} :foo "baz")))
    (is (= {}
           (u/assoc-dissoc {:foo "bar"} :foo nil)))
    (is (= {:foo false}
           (u/assoc-dissoc {:foo "bar"} :foo false))
        "false should be assoc'd")))

(deftest ^:parallel assoc-default-test
  (testing "nil map"
    (is (= {:x 0}
           (u/assoc-default nil :x 0))))
  (testing "empty map"
    (is (= {0 :x}
           (u/assoc-default {} 0 :x))))
  (testing "existing key"
    (is (= {:x 0}
           (u/assoc-default {:x 0} :x 1))))
  (testing "nil value"
    (is (= {:x 0}
           (u/assoc-default {:x 0} :y nil))))
  (testing "multiple defaults"
    (is (= {:x nil, :z 1}
           (u/assoc-default {:x nil} :x 0 :y nil :z 1))))
  (testing "multiple defaults for the same key"
    (is (= {:x nil, :y 1, :z 2}
           (u/assoc-default {:x nil} :x 0, :y nil, :y 1, :z 2, :x 3, :z 4))))
  (testing "preserves metadata"
    (is (= {:m true}
           (meta (u/assoc-default ^:m {:x 0} :y 1 :z 2 :a nil))))))

(deftest ^:parallel row-diff-test
  (testing "classify correctly"
    (is (= {:to-update [{:id 2 :name "c3"}]
            :to-delete [{:id 1 :name "c1"} {:id 3 :name "c3"}]
            :to-create [{:name "c5"} {:id -1 :name "-c1"}]
            :to-skip   [{:id 4 :name "c4"}]}
           (u/row-diff
            [{:id 1 :name "c1"}   {:id 2 :name "c2"} {:id 3 :name "c3"} {:id 4 :name "c4"}]
            [{:id -1 :name "-c1"} {:id 2 :name "c3"} {:id 4 :name "c4"} {:name "c5"}])))
    (is (= {:to-skip   [{:god_id 10, :name "Zeus", :job "God of Thunder"}]
            :to-delete [{:id 2, :god_id 20, :name "Odin", :job "God of Thunder"}]
            :to-update [{:god_id 30, :name "Osiris", :job "God of Afterlife"}]
            :to-create [{:god_id 40, :name "Perun", :job "God of Thunder"}]}
           (u/row-diff [{:id 1 :god_id 10 :name "Zeus" :job "God of Thunder"}
                        {:id 2 :god_id 20 :name "Odin" :job "God of Thunder"}
                        {:id 3 :god_id 30 :name "Osiris" :job "God of Fertility"}]
                       [{:god_id 10 :name "Zeus" :job "God of Thunder"}
                        {:god_id 30 :name "Osiris" :job "God of Afterlife"}
                        {:god_id 40 :name "Perun" :job "God of Thunder"}]
                       {:id-fn   :god_id
                        :to-compare #(dissoc % :id :god_id)})))))

(deftest ^:parallel empty-or-distinct?-test
  (are [xs expected] (= expected
                        (u/empty-or-distinct? xs))
    nil     true
    []      true
    '()     true
    #{}     true
    {}      true
    [1]     true
    [1 1]   false
    '(1 1)  false
    #{1}    true
    [1 2]   true
    [1 2 1] false))

(deftest ^:parallel traverse-test
  (testing "u/traverse tracks deps correctly"
    (let [graph {:a [:b :d]
                 :b [:c :d]
                 :c nil
                 :d [:e]
                 :e nil}
          neighbors-fn #(zipmap (get graph %) (repeat #{%}))]
      (is (= {:a nil
              :b #{:a}
              :c #{:b}
              :d #{:a :b}
              :e #{:d}}
             (u/traverse [:a] neighbors-fn)))
      (is (= {} (u/traverse [] neighbors-fn))))))

(deftest ^:parallel round-to-decimals-test
  (are [decimal-place expected] (= expected
                                   (u/round-to-decimals decimal-place 1250.04253))
    5 1250.04253
    4 1250.0425
    3 1250.043
    2 1250.04
    1 1250.0
    0 1250.0))

(deftest conflicting-keys-test
  (testing "non intersecting maps should not return any conflicts"
    (is (= [] (u/conflicting-keys {:a 1 :b 2}
                                  {:c 3 :d 4}))))
  (testing "consistent maps should not return any conflicts"
    (is (= [] (u/conflicting-keys {:a 1 :b 2}
                                  {:b 2 :c 3}))))
  (testing "conflicting maps should return the correct conflicts"
    (is (= [:c :e] (u/conflicting-keys {:a 1 :b 2 :c 3 :e nil}
                                       {:b 2 :c 4 :d 5 :e 6})))))

(deftest map-all-test
  (testing "map-all with 1 collection is just map"
    (is (= [[0] [1] [2] [3] [4]] (u/map-all vector (range 5)))))
  (testing "map-all works with 3 collections"
    (is (=  [[0 0] [1 1] [2 2] [3 nil] [4 nil]] (u/map-all vector (range 5) (range 3)))))
  (testing "map-all works with higher arity"
    (is (= [[0 0 0] [1 1 1] [2 2 2] [3 nil 3] [nil nil 4]] (u/map-all vector (range 4) (range 3) (range 5))))))

#?(:clj
   (defspec map-all-returns-max-coll-input-size-test 1000
     (prop/for-all [xs (mg/generator [:sequential :int])
                    ys (mg/generator [:sequential :int])
                    zs (mg/generator [:sequential :int])]
       (let [total-result-count (count (u/map-all vector xs ys zs))]
         (= total-result-count (max (count xs) (count ys) (count zs)))))))

#?(:clj
   (defspec map-all-consumes-all-lengths-of-inputs-test 1000
     (prop/for-all [xs (mg/generator [:sequential [:int {:min -1000 :max 1000}]])
                    ys (mg/generator [:sequential [:int {:min -1000 :max 1000}]])
                    zs (mg/generator [:sequential [:int {:min -1000 :max 1000}]])]
       (let [expected (reduce + (u/map-all (fnil + 0 0 0) xs ys zs))
             sum (+ (reduce + 0 xs) (reduce + 0 ys) (reduce + 0 zs))]
         (= expected sum)))))

#?(:clj
   (deftest ^:parallel case-enum-test
     (testing "case does not work"
       ;; deliberately exercises the broken case-on-enums behavior that case-enum exists to fix
       #_{:clj-kondo/ignore [:case-symbol-test]}
       (is (= 3 (case Month/MAY
                  Month/APRIL 1
                  Month/MAY   2
                  3))))
     (testing "case-enum works"
       (is (= 2 (u/case-enum Month/MAY
                  Month/APRIL 1
                  Month/MAY   2
                  3))))
     (testing "checks for type of cases"
       (is (thrown-with-msg? Exception #"`case-enum` only works.*"
                             (u/case-enum Month/JANUARY
                               Month/JANUARY    1
                               DayOfWeek/SUNDAY 2))))))

(deftest ^:parallel truncate-string-to-byte-count-test
  (letfn [(truncate-string-to-byte-count [s byte-length]
            (let [truncated (#'u/truncate-string-to-byte-count s byte-length)]
              (is (<= (#'u/string-byte-count truncated) byte-length))
              (is (str/starts-with? s truncated))
              truncated))]
    (doseq [[s max-length->expected] {"12345"
                                      {1  "1"
                                       2  "12"
                                       3  "123"
                                       4  "1234"
                                       5  "12345"
                                       6  "12345"
                                       10 "12345"}

                                      "가나다라"
                                      {1  ""
                                       2  ""
                                       3  "가"
                                       4  "가"
                                       5  "가"
                                       6  "가나"
                                       7  "가나"
                                       8  "가나"
                                       9  "가나다"
                                       10 "가나다"
                                       11 "가나다"
                                       12 "가나다라"
                                       13 "가나다라"
                                       15 "가나다라"
                                       20 "가나다라"}

                                      ;; an emoji is 4 bytes in UTF-8 and two chars in a string
                                      "😀a😀"
                                      {1  ""
                                       2  ""
                                       3  ""
                                       4  "😀"
                                       5  "😀a"
                                       6  "😀a"
                                       8  "😀a"
                                       9  "😀a😀"
                                       10 "😀a😀"}}
            [max-length expected] max-length->expected]
      (testing (pr-str (list `lib.util/truncate-string-to-byte-count s max-length))
        (is (= expected
               (truncate-string-to-byte-count s max-length)))))))

(deftest ^:parallel index-by-test
  (is (= {:a :a, :b :b, :c :c}
         (into {}
               (u/index-by identity)
               [:a :b :c])
         (u/index-by identity [:a :b :c])))
  (is (= {1 {:id 1, :name "A"}
          2 {:id 2, :name "B"}}
         (into {}
               (u/index-by :id)
               [{:id 1, :name "A"}, {:id 2, :name "B"}])
         (u/index-by :id [{:id 1, :name "A"}, {:id 2, :name "B"}])))
  (is (= {1 4, 2 5}
         (u/index-by first second [[1 3] [1 4] [2 5]]))))

(deftest ^:parallel rconcat-test
  (is (= [2 4 6 18 16 14 12 10 8 6 4 2 0 50]
         (transduce
          (map (partial * 2))
          conj
          []
          (u/rconcat
           (u/rconcat
            (eduction (map inc) (range 3))
            (eduction (map dec) (range 10 0 -1)))
           [25])))))

(deftest ^:parallel run-count!-test
  (testing "counts the things"
    (is (zero? (u/run-count! inc nil)))
    (is (zero? (u/run-count! inc [])))
    (is (= 3 (u/run-count! inc (range 3))))
    (is (= 3 (u/run-count! inc (eduction (map inc) (range 3))))))
  (testing "does the stuff"
    (let [acc (volatile! [])]
      (u/run-count! #(vswap! acc conj %) (eduction (map inc) (range 3)))
      (is (= [1 2 3] @acc)))))

(deftest ^:parallel reduce!-test
  (testing "each step gets the value of the step before, and the result is nil"
    (let [seen (volatile! [])]
      (is (nil? (u/reduce! (fn [acc x] (vswap! seen conj acc) (+ acc x)) 0 [1 2 3])))
      (is (= [0 1 3] @seen))))
  (testing "stops at `reduced`"
    (let [seen (volatile! [])]
      (u/reduce! (fn [_ x] (vswap! seen conj x) (when (= 2 x) (reduced nil))) nil (range 5))
      (is (= [0 1 2] @seen)))))

(deftest ^:parallel safe-min-test
  (testing "safe min behaves like clojure.core/min"
    (is (= nil (u/safe-min nil)))
    (is (= 2 (u/safe-min nil 2 nil 3)))))

(deftest ^:parallel find-first-map-indexed-test
  (testing "find-first-map-indexed"
    (let [test-maps [{:a {:b 1}} {:a {:b 2}} {:a {:b 3}}]]
      (is (nil? (u/find-first-map-indexed nil [:a :b] 1)))
      (is (= [1 {:a {:b 2}}]
             (u/find-first-map-indexed test-maps [:a :b] 2)))
      (is (nil? (u/find-first-map-indexed test-maps [:a :b] 5))))))

(deftest ^:parallel find-first-map-test
  (testing "find-first-map"
    (let [test-maps [{:a {:b 1}} {:a {:b 2}} {:a {:b 2}} {:a {:b 3}}]]
      (is (nil? (u/find-first-map nil [:a :b] 1)))
      (is (nil? (u/find-first-map test-maps [:a :b] 5)))
      (is (= {:a {:b 2}}
             (u/find-first-map test-maps [:a :b] 2))))))

(deftest ^:parallel last-test
  (testing "u/last works"
    (are [res src] (= res (u/last src))
      9      (range 10)
      3      '(1 2 3)
      nil    '()
      3      [1 2 3]
      nil    []
      \c     "abc"
      [:b 2] {:a 1 :b 2})))

#?(:clj
   (deftest https-state-test
     (testing "a proxy that states the scheme decides it"
       (is (= :https (u/https-state {:scheme :http :headers {"x-forwarded-proto" "https"}})))
       (is (= :http  (u/https-state {:scheme :https :headers {"x-forwarded-proto" "http"}})))
       (is (= :https (u/https-state {:scheme :http :headers {"x-forwarded-ssl" "on"}}))))
     (testing "otherwise the connection we answered decides it"
       (is (= :https (u/https-state {:scheme :https :headers {}})))
       (testing "even when the client sends a plain-HTTP Origin"
         (is (= :https (u/https-state {:scheme :https :headers {"origin" "http://example.com"}})))))
     (testing "a plaintext request claiming an https Origin is unknown, not https"
       (is (= :unknown (u/https-state {:scheme :http :headers {"origin" "https://example.com"}}))))
     (testing "nothing to go on reads as plain HTTP"
       (is (= :http (u/https-state {:scheme :http :headers {}})))
       (is (= :http (u/https-state {:headers {}}))))
     (testing "the states a caller adding protection accepts, and the one it does not"
       (is (#{:https :unknown} (u/https-state {:scheme :http :headers {"origin" "https://example.com"}})))
       (is (nil? (#{:https :unknown} (u/https-state {:scheme :http :headers {}})))))))

(deftest run-each!-test
  (testing "every step runs whatever the earlier ones did, and the ones that threw come back in order"
    (let [ran      (atom [])
          failures (u/run-each! [[:a #(swap! ran conj :a)]
                                 [:b #(throw (ex-info "b failed" {}))]
                                 [:c #(swap! ran conj :c)]
                                 [:d #(throw (ex-info "d failed" {}))]])]
      (is (= {:ran [:a :c], :failures [[:b "b failed"] [:d "d failed"]]}
             {:ran @ran, :failures (mapv (fn [[label e]] [label (ex-message e)]) failures)}))))
  (testing "with no failures it returns an empty vector"
    (is (= [] (u/run-each! [[:a (constantly :ok)]])))))

(deftest map-by-key-set-test
  (testing "each group of rows with the same keys goes to one call, and the results keep the order of the rows"
    (let [calls (atom [])]
      (is (= [:a :c :b]
             (u/map-by-key-set (fn [group]
                                 (swap! calls conj (count group))
                                 (mapv #(if (contains? % :x) (if (= 1 (:x %)) :a :b) :c) group))
                               [{:x 1} {:y 1} {:x 2}])))
      (is (= [1 2] (sort @calls)))))
  (testing "rows with the same keys in a different order are one group"
    (let [calls (atom 0)]
      (u/map-by-key-set (fn [group] (swap! calls inc) group) [{:a 1 :b 2} {:b 3 :a 4}])
      (is (= 1 @calls))))
  (testing "no rows, no calls"
    (is (= [] (u/map-by-key-set (fn [_] (throw (ex-info "called" {}))) [])))))

#?(:clj
   (deftest ^:parallel deadline-test
     (testing "a nil deadline was never set, so it is due"
       (is (true? (u/deadline-passed? nil))))
     (testing "a deadline in the future has not passed, and one at or before now has"
       (is (= {:future false, :now true, :past true}
              {:future (u/deadline-passed? (u/deadline-in 60000))
               :now    (u/deadline-passed? (u/deadline-in 0))
               :past   (u/deadline-passed? (u/deadline-in -1000))})))
     (testing "a deadline passes once its time has gone by"
       (let [d (u/deadline-in 20)]
         (Thread/sleep 30)
         (is (true? (u/deadline-passed? d)))))
     (testing "a huge negative span or negative infinity has already passed"
       (is (= [true true true]
              (mapv (comp u/deadline-passed? u/deadline-in) [Long/MIN_VALUE -1e300 ##-Inf]))))
     (testing "a huge span or positive infinity is capped and never passes"
       (is (= [false false false]
              (mapv (comp u/deadline-passed? u/deadline-in) [Long/MAX_VALUE 1e300 ##Inf]))))
     (testing "a NaN span is rejected"
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not NaN" (u/deadline-in ##NaN))))
     (testing "a nil span is rejected"
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not nil" (u/deadline-in nil))))
     (testing "the time left counts down to 0 and stays there"
       (is (= {:nil 0, :past 0, :soon true}
              {:nil  (u/deadline-remaining-ms nil)
               :past (u/deadline-remaining-ms (u/deadline-in -1000))
               :soon (<= 59000 (u/deadline-remaining-ms (u/deadline-in 60000)) 60000)})))))

#?(:clj
   (deftest wall-clock-helpers-can-be-redefined-test
     (testing "a test can pin the wall clock, and the helpers built on now-epoch-ms see it"
       (mt/with-dynamic-fn-redefs [u/now-epoch-ms (constantly 1000000)]
         (is (= {:ms 1000000, :seconds 1000, :in 1005000, :since 1000}
                {:ms      (u/now-epoch-ms)
                 :seconds (u/now-epoch-seconds)
                 :in      (u/wallclock-ms-in 5000)
                 :since   (u/since-ms-wall-clock 999000)}))))
     (testing "each wall-clock helper can be redefined itself"
       (mt/with-dynamic-fn-redefs [u/now-epoch-seconds (constantly 7)
                                   u/wallclock-ms-in   (constantly 8)]
         (is (= [7 8] [(u/now-epoch-seconds) (u/wallclock-ms-in 5000)]))))))
