(ns metabase-enterprise.data-testing.schema-test
  "The `::expectations` schema and the records built from what it passes. The schema is the only
  gate: it normalizes the wire form, dispatches on `:type`, and refuses a repeated name. Pure — no
  warehouse, no app DB."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [malli.core :as mc]
   [metabase-enterprise.data-testing.expectations.empty :as expectations.empty]
   [metabase-enterprise.data-testing.expectations.equals :as expectations.equals]
   [metabase-enterprise.data-testing.expectations.protocol :as expectations.protocol]
   [metabase-enterprise.data-testing.models.card-test]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase.lib.core :as lib]
   [metabase.serialization.core :as serialization]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.yaml :as yaml]))

(set! *warn-on-reflection* true)

;;; -------------------------------------------- Harness --------------------------------------------

(defn- equals-rows
  "The wire form of an `equals`/`rows` expectation: string keys and string values, as JSON delivers it."
  ([nm]
   (equals-rows nm [{"name" "id" "cast_type" "INTEGER"}] [{"id" 1}]))
  ([nm columns rows]
   {"type" "equals" "name" nm "format" "rows" "columns" columns "rows" rows}))

(defn- empty-sql
  "The wire form of an `empty` expectation."
  [nm]
  {"type" "empty" "name" nm "sql" "SELECT 1 FROM out WHERE id IS NULL"})

(defn- normalized
  "`raw` normalized as the model's `:in` transform normalizes it."
  [raw]
  (lib/normalize ::data-testing.schema/expectations raw))

(defn- valid?
  "Whether `raw` is an acceptable `:expectations` value once normalized."
  [raw]
  (mr/validate ::data-testing.schema/expectations (normalized raw)))

(defn- explained
  "Every message the explanation of `value` against `schema` carries, wherever in the structure it sits, without
  the value each one echoes back."
  [schema value]
  (into #{}
        (comp (filter string?)
              (map #(first (str/split % #", received: "))))
        (tree-seq coll? seq (mu/explain schema value))))

(defn- normalized-inputs
  "`raw` normalized as the model's `:in` transform normalizes an `:inputs` value."
  [raw]
  (lib/normalize ::data-testing.schema/inputs raw))

(defn- records
  "The expectation records `raw` builds into, as the runner builds them."
  [raw]
  (mapv expectations.protocol/build (normalized raw)))

(defn- record-name
  "The simple class name of `x` — how a test names the record type it expected."
  [x]
  (.getSimpleName (class x)))

;;; ------------------------------------------- Normalization -------------------------------------------

(deftest normalizes-the-wire-form-test
  (testing "string keys and values become keywords where the schema says so"
    (is (= [{:type :equals :name "n" :format :rows
             :columns [{:name "id" :cast_type "INTEGER"}]
             :rows    [{"id" 1}]}]
           (normalized [(equals-rows "n")]))))
  (testing "row keys stay strings — a warehouse column can be named 2024 or order-id"
    (let [[e] (normalized [(equals-rows "n" [{"name" "2024" "cast_type" "INTEGER"}] [{"2024" 1}])])]
      (is (= [{"2024" 1}] (:rows e)))
      (is (every? string? (mapcat keys (:rows e))))))
  (testing "declared order is kept, across types"
    (is (= ["one" "two" "three"]
           (mapv :name (normalized [(equals-rows "one") (empty-sql "two") (equals-rows "three")]))))))

;;; --------------------------------------------- What passes ---------------------------------------------

(deftest accepts-every-known-type-test
  (is (valid? [(equals-rows "a") (empty-sql "b")]))
  (testing "no expectations at all is fine"
    (is (valid? []))
    (is (= [] (records []))))
  (testing "an `equals` comparing against SQL is fine"
    (is (valid? [{"type" "equals" "name" "n" "format" "sql" "sql" "SELECT 1"}]))))

(deftest builds-the-type-that-owns-each-branch-test
  (is (= ["EqualsRows" "Empty"]
         (mapv record-name (records [(equals-rows "a") (empty-sql "b")]))))
  (is (= ["EqualsSql"]
         (mapv record-name (records [{"type" "equals" "name" "n" "format" "sql" "sql" "SELECT 1"}])))))

;;; --------------------------------------------- What it refuses ---------------------------------------------

(deftest refuses-a-repeated-name-test
  ;; Uniqueness is a property of the whole sequence rather than of one expectation, and a failure
  ;; report leads with the name, so two expectations sharing one would be unreadable.
  (testing "two expectations with the same name are refused, however they are typed"
    (is (not (valid? [(equals-rows "dup") (empty-sql "dup")])))
    (is (not (valid? [(empty-sql "dup") (empty-sql "other") (empty-sql "dup")]))))
  (testing "names differing in case are different names"
    (is (valid? [(empty-sql "dup") (empty-sql "DUP")]))))

(deftest rows-must-carry-exactly-the-declared-columns-test
  (testing "a row naming a column that was not declared is refused"
    (is (not (valid? [(equals-rows "n" [{"name" "id" "cast_type" "INTEGER"}] [{"id" 1 "nope" 2}])])))
    (is (= #{"every row must carry exactly the declared columns; not declared: \"nope\""}
           (explained ::data-testing.schema/expectations
                      (normalized [(equals-rows "n" [{"name" "id" "cast_type" "INTEGER"}]
                                                [{"id" 1 "nope" 2}])])))))
  (testing "a row leaving a declared column out is refused, rather than becoming a null cell"
    (is (= #{"every row must carry exactly the declared columns; missing \"name\""}
           (explained ::data-testing.schema/expectations
                      (normalized [(equals-rows "n"
                                                [{"name" "id" "cast_type" "INTEGER"}
                                                 {"name" "name" "cast_type" "VARCHAR(5)"}]
                                                [{"id" 1}])])))))
  (testing "the message names what one offending row got wrong, both ways at once"
    (is (= #{"every row must carry exactly the declared columns; missing \"name\"; not declared: \"nope\""}
           (explained ::data-testing.schema/expectations
                      (normalized [(equals-rows "n"
                                                [{"name" "id" "cast_type" "INTEGER"}
                                                 {"name" "name" "cast_type" "VARCHAR(5)"}]
                                                [{"id" 1 "nope" 2}])])))))
  (testing "a declared column holding a null is carried by the row, not left out"
    (is (valid? [(equals-rows "n" [{"name" "id" "cast_type" "INTEGER"}] [{"id" nil}])])))
  (testing "no rows at all declares columns and stands for an empty table"
    (is (valid? [(equals-rows "n" [{"name" "id" "cast_type" "INTEGER"}] [])])))
  (testing "and an input's rows answer to its columns the same way"
    (is (mr/validate ::data-testing.schema/inputs
                     (normalized-inputs [{"table" {"name" "PEOPLE"} "format" "rows"
                                          "columns" [{"name" "ID" "cast_type" "INTEGER"}]
                                          "rows" [{"ID" 1}]}])))
    (is (= #{"every row must carry exactly the declared columns; not declared: \"NOPE\""}
           (explained ::data-testing.schema/inputs
                      (normalized-inputs [{"table" {"name" "PEOPLE"} "format" "rows"
                                           "columns" [{"name" "ID" "cast_type" "INTEGER"}]
                                           "rows" [{"ID" 1 "NOPE" 2}]}]))))))

(deftest refuses-a-malformed-expectation-test
  (testing "an unknown type matches no branch"
    (is (not (valid? [{"type" "nope" "name" "n"}]))))
  (testing "a missing or blank name"
    (is (not (valid? [{"type" "empty" "sql" "SELECT 1"}])))
    (is (not (valid? [{"type" "empty" "name" "" "sql" "SELECT 1"}]))))
  (testing "a missing body, an undeclared key, and a non-map"
    (is (not (valid? [{"type" "empty" "name" "n"}])))
    (is (not (valid? [{"type" "empty" "name" "n" "sql" "SELECT 1" "nope" 1}])))
    (is (not (valid? ["SELECT 1"])))))

;;; ----------------------------------- Checks deferred to run time -----------------------------------

(deftest database-type-and-column-name-are-not-checked-here-test
  ;; Neither is checked anywhere: `compile/rows-query` writes a column name as one quoted identifier
  ;; and quotes a cast target that is not a plain type name, leaving the database to refuse it.
  (testing "a type that could escape its cast, and a name SQL could not carry unquoted, both store"
    (is (valid? [(equals-rows "n" [{"name" "id" "cast_type" "INT) FROM x; --"}] [{"id" 1}])]))
    (is (valid? [(equals-rows "n" [{"name" "a.b" "cast_type" "INTEGER"}] [{"a.b" 1}])]))))

;;; ---------------------------------- Every type owns both of its schemas ----------------------------------

(def ^:private expected-types
  "The schemas every expectation type must own. Exhaustive over the aggregates by assertion below, so
  a type added with no result schema fails here rather than reaching a client as an undescribed
  result map."
  {:equals {:schema ::data-testing.schema/expectation.equals
            :result ::expectations.equals/result}
   :empty  {:schema ::data-testing.schema/expectation.empty
            :result ::expectations.empty/result}})

(defn- branches
  "The dispatch values the `:multi` registered as `schema` has branches for, and the schema each names."
  [schema]
  (into {} (map (juxt first last)) (mc/children (mr/schema schema))))

(deftest aggregates-are-exhaustive-over-the-types-test
  (testing "the schema a client sends has a branch per known type, naming that type's own schema"
    (is (= (update-vals expected-types :schema)
           (update-vals (branches ::data-testing.schema/expectation) mc/form))))
  (testing "the aggregate a run reports too — a type with no result schema cannot ship"
    (is (= (update-vals expected-types :result)
           (update-vals (branches ::data-testing.schema/expectation-result) mc/form))))
  (testing "and every one of those schemas is registered"
    (doseq [[type {:keys [schema result]}] expected-types]
      (testing (str type)
        (is (some? (mr/registered-schema schema)))
        (is (some? (mr/registered-schema result)))))))

(deftest every-type-can-be-built-test
  (testing "every branch of the aggregate has a `build` method, so nothing storable is unrunnable"
    (is (= (conj (set (keys expected-types)) :default)
           (set (keys (methods expectations.protocol/build)))))))

(deftest every-build-validates-before-constructing-test
  (testing "every known type's build method puts its value through the schema before constructing anything"
    (doseq [type (keys expected-types)]
      (testing type
        (let [e (try (expectations.protocol/build {:type type}) nil (catch Exception e e))]
          (is (some? e))
          (testing "and the refusal is the schema's own explanation"
            (is (some? (:error (ex-data e))))))))))

(deftest the-schema-explains-its-own-refusals-test
  (testing "an unknown type names the types there are"
    (is (= #{"unknown type \"nope\", must be one of: empty, equals"}
           (explained ::data-testing.schema/expectations (normalized [{"type" "nope" "name" "n"}])))))
  (testing "an unknown format names the formats there are"
    (is (= #{"unknown format \"nope\", must be one of: rows, sql"}
           (explained ::data-testing.schema/expectations
                      (normalized [{"type" "equals" "name" "n" "format" "nope"}])))))
  (testing "something that is not a map at all"
    (is (= #{"must be a map whose type is one of: empty, equals"}
           (explained ::data-testing.schema/expectations (normalized ["SELECT 1"])))))
  (testing "a repeated name explains itself over the whole sequence"
    (is (= #{"expectation names must be unique within a test"}
           (explained ::data-testing.schema/expectations
                      (normalized [(empty-sql "dup") (empty-sql "dup")])))))
  (testing "and an input's format, which is the same kind of dispatch"
    (is (= #{"unknown format :nope, must be one of: fixture, rows, sql"}
           (explained ::data-testing.schema/inputs [{:table {:name "PEOPLE"} :format :nope}])))))

;;; ---------------------------------- One test shape, one subject key per type ----------------------------------

(def ^:private definition
  {:name "t" :inputs [] :expectations [{:type :empty :name "none" :sql "SELECT 1"}]})

(def ^:private saved
  {:id 1 :entity_id "abcdefghijklmnopqrstu" :creator_id 1
   :created_at #t "2026-11-06T00:00:00Z" :updated_at #t "2026-11-06T00:00:00Z"})

(deftest test-schemas-differ-only-in-the-subject-key-test
  (doseq [[test-type subject-key other-key] [[:transform-test :transform_id :card_id]
                                             [:card-test      :card_id      :transform_id]
                                             [:measure-test   :measure_id   :transform_id]]
          :let [schema (fn [suffix] (keyword "metabase-enterprise.data-testing.schema"
                                             (str (name test-type) suffix)))]]
    (testing (str test-type)
      (testing "create takes the definition, the creator and the subject key, and no other subject's key"
        (is (mr/validate (schema ".create") (assoc definition subject-key 1 :creator_id 1)))
        (is (not (mr/validate (schema ".create") (assoc definition :creator_id 1))))
        (is (not (mr/validate (schema ".create") (assoc definition other-key 1 :creator_id 1)))))
      (testing "update takes the id and any subset of the columns"
        (is (mr/validate (schema ".update") {:id 1}))
        (is (mr/validate (schema ".update") {:id 1 subject-key 2 :name "renamed"}))
        (is (not (mr/validate (schema ".update") {subject-key 2 :name "renamed"})))
        (is (not (mr/validate (schema ".update") {:id 1 other-key 2}))))
      (testing "a saved test is the definition, the subject key and the row's own columns"
        (is (mr/validate (schema "") (merge saved definition {subject-key 1})))
        (is (not (mr/validate (schema "") (merge saved definition {other-key 1}))))))))

;;; ---------------------------------------------- now ----------------------------------------------

(deftest only-action-tests-take-no-now-test
  (is (= {::data-testing.schema/card-test      true
          ::data-testing.schema/transform-test true
          ::data-testing.schema/segment-test   true
          ::data-testing.schema/measure-test   true
          ::data-testing.schema/action-test    false}
         (into {}
               (map (juxt identity #(mr/validate % {:id 1 :now nil})))
               [::data-testing.schema/card-test ::data-testing.schema/transform-test
                ::data-testing.schema/segment-test ::data-testing.schema/measure-test
                ::data-testing.schema/action-test]))))

(defn- now-valid?
  "Whether `value`, as a client sends it, decodes to a valid `now`."
  [value]
  (mr/validate ::data-testing.schema/now (lib/normalize ::data-testing.schema/now value)))

(deftest now-is-a-moment-every-app-db-stores-test
  (testing "a date-time with an offset or Z is a moment"
    (is (now-valid? "2026-10-13T09:00:00+09:00"))
    (is (now-valid? "2026-10-13T00:00:00Z")))
  (testing "a date-time without an offset names no moment"
    (is (not (now-valid? "2026-10-13T00:00:00"))))
  (testing "the first and last moments a MySQL app DB's TIMESTAMP column stores are accepted"
    (is (now-valid? "1970-01-01T00:00:01Z"))
    (is (now-valid? "2038-01-19T03:14:07Z")))
  (testing "moments outside that range are refused, whatever the app DB"
    (is (not (now-valid? "1970-01-01T00:00:00Z")))
    (is (not (now-valid? "2038-01-19T03:14:08Z")))
    (is (not (now-valid? "2038-01-19T03:14:07.5Z")))))

(deftest external-now-needs-an-offset-test
  (let [external (fn [now]
                   (mr/validate ::data-testing.schema/external-card-test
                                {:entity_id "aaaaaaaaaaaaaaaaaaaaa" :name "t" :card_id "bbbbbbbbbbbbbbbbbbbbb"
                                 :creator_id "user@example.com" :now now :inputs [] :expectations []}))]
    (testing "a serialized `now` with an offset is accepted"
      (is (external "2026-10-13T00:00:00Z")))
    (testing "a serialized `now` without an offset is refused by the file's schema"
      (is (not (external "2026-10-13T00:00:00")))
      (is (not (external "2026-10-13")))))
  (testing "a `now` written without quotes, which YAML reads as a date and so loses its offset, is refused"
    (doseq [text ["now: 2026-10-13T00:00:00Z" "now: 2026-10-13T00:00:00" "now: 2026-10-13"]]
      (let [now (:now (yaml/parse-string text))]
        (is (instance? java.util.Date now) text)
        (is (not (mr/validate ::data-testing.schema/now-string now)) text)))))

(def ^:private external-measure-test
  {:entity_id    "aaaaaaaaaaaaaaaaaaaaa"
   :name         "t"
   :measure_id   "bbbbbbbbbbbbbbbbbbbbb"
   :creator_id   "user@example.com"
   :inputs       []
   :expectations []})

(deftest measure-tests-take-now-test
  (testing "a measure test is written with an optional `now`, and serialized with it as an ISO-8601 string"
    (is (mr/validate ::data-testing.schema/measure-test.create
                     (assoc definition :measure_id 1 :creator_id 1 :now "2026-10-13T00:00:00Z")))
    (is (mr/validate ::data-testing.schema/measure-test.create
                     (assoc definition :measure_id 1 :creator_id 1 :now nil)))
    (is (mr/validate ::data-testing.schema/external-measure-test
                     (assoc external-measure-test :now "2026-10-13T00:00:00Z")))
    (is (not (mr/validate ::data-testing.schema/external-measure-test
                          (assoc external-measure-test :now "2026-10-13T00:00:00"))))))

(deftest suite-member-response-keys-follow-status-test
  (let [valid-member? (partial mr/validate ::data-testing.schema/test-suite.member.response)
        member        {:test_type :segment :test_entity_id "aaaaaaaaaaaaaaaaaaaaa" :position 0}
        readable      (assoc member :status :readable :test_id 1 :name "A" :subject_id 2)]
    (testing "a readable member has its test's id and name and its subject's id"
      (is (valid-member? readable))
      (is (valid-member? (assoc readable :table {:id 1 :db_id 1 :schema nil})))
      (doseq [k [:test_id :name :subject_id]]
        (testing k
          (is (not (valid-member? (dissoc readable k)))))))
    (testing "an unreadable or missing member has none of them, and no table"
      (doseq [status [:unreadable :missing]]
        (testing status
          (is (valid-member? (assoc member :status status)))
          (doseq [extra [{:test_id 1} {:name "A"} {:subject_id 2} {:table nil}]]
            (testing extra
              (is (not (valid-member? (merge member {:status status} extra)))))))))))

(deftest import-refusal-of-now-names-the-reason-test
  (testing "an import that refuses a test's `now` says why, as the API does"
    (let [refusal (fn [now]
                    (try
                      (serialization/check-entity :model/CardTest {:entity_id    "aaaaaaaaaaaaaaaaaaaaa"
                                                                   :name         "t"
                                                                   :card_id      "bbbbbbbbbbbbbbbbbbbbb"
                                                                   :creator_id   "user@example.com"
                                                                   :now          now
                                                                   :inputs       []
                                                                   :expectations []})
                      nil
                      (catch clojure.lang.ExceptionInfo e
                        (ex-message e))))]
      (let [refused   #(str "Invalid CardTest \"aaaaaaaaaaaaaaaaaaaaa\": " (pr-str {:now %}))
            no-offset "must be an ISO-8601 date-time with an offset, such as 2026-10-13T00:00:00Z"
            unquoted  "must be a quoted string, such as \"2026-10-13T00:00:00Z\": YAML reads an unquoted date-time as a date"]
        (is (= (refused no-offset) (refusal "2026-10-13T00:00:00")))
        (is (= (refused "must be from 1970-01-01T00:00:01Z to 2038-01-19T03:14:07Z, inclusive")
               (refusal "2040-01-01T00:00:00Z")))
        (testing "a `now` YAML read as a date, and any other value that is not a string, asks for a quoted string"
          (is (= (refused unquoted) (refusal (:now (yaml/parse-string "now: 2026-10-13T00:00:00")))))
          (is (= (refused unquoted) (refusal 12345)))))
      (testing "control: a `now` with an offset in range is accepted"
        (is (nil? (refusal "2026-10-13T00:00:00Z")))))))
