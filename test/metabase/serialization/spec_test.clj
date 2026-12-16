(ns metabase.serialization.spec-test
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [malli.core :as mc]
   [malli.error :as me]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.models.resolution :as models.resolution]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.connection :as u.conn]
   [metabase.util.malli.registry :as mr]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(use-fixtures :once
  (fixtures/initialize :db)
  (fn [thunk]
    (doseq [[model model-ns] models.resolution/model->namespace
            :when (or config/ee-available? (not (str/starts-with? (str model-ns) "metabase-enterprise")))]
      (t2/resolve-model model))
    (thunk)))

(defn- schema-entries
  "The entries `schema` declares, across every branch of a `:multi`."
  [schema]
  (let [schema (mc/deref-all (mr/resolve-schema schema))]
    (if (= :multi (mc/type schema))
      (mapcat (fn [[_ _ branch]] (mc/entries (mc/deref-all branch))) (mc/children schema))
      (mc/entries schema))))

(defn- schema-keys
  "The keys `schema` declares, across every branch of a `:multi`."
  [schema]
  (set (map first (schema-entries schema))))

(defn- model-specs []
  (for [model (keys (dissoc (methods serialization/spec) :default))
        :when (isa? model :metabase/model)]
    [(name model) model (serialization/spec model)]))

(deftest specs-describe-every-column-test
  (mt/with-empty-h2-app-db!
    (doseq [[model-name model spec] (model-specs)]
      (testing model-name
        (let [columns    (u.conn/app-db-column-types (mdb/app-db) (t2/table-name model))
              serialized (set (concat (:copy spec)
                                      (for [[k t] (:transform spec)
                                            :when (:export t)]
                                        (:as t k))
                                      (keys (:children spec))))]
          (testing "selects only its own columns"
            (is (empty? (set/difference (set (serialization/columns model))
                                        (set (map (comp keyword u/lower-case-en) (keys columns)))))))
          (testing "transforms with fns"
            (doseq [[k transform] (:transform spec)]
              (is (or (contains? transform :export) (contains? transform :import)) (str k))
              (is (every? ifn? (keep transform [:export :import])) (str k))))
          (testing "declares every serialized key in its schema"
            (is (empty? (remove (schema-keys (:schema spec)) serialized)))))))))

(deftest specs-match-spec-schema-test
  (testing "each spec is a closed map of the documented keys"
    (doseq [[model-name _model spec] (model-specs)]
      (testing model-name
        (is (nil? (me/humanize (mr/explain ::serialization.spec/spec spec)))))))
  (testing "spec with mistyped key fails"
    (is (some? (mr/explain ::serialization.spec/spec {:schema :string :storage-path identity}))))
  (testing "spec with fn key holding non-fn fails"
    (is (some? (mr/explain ::serialization.spec/spec {:schema :string :before-load :items})))))

(deftest specs-name-write-functions-test
  (testing "each spec names the write functions of its model"
    (doseq [[model-name _model spec] (model-specs)]
      (testing model-name
        (is (every? (comp fn? spec) [:insert! :update! :delete!])))))
  (testing "spec without a write function fails the spec schema"
    (is (some? (mr/explain ::serialization.spec/spec {:schema :string :insert! identity :update! identity})))))

(deftest specs-update-returns-rows-test
  (testing "the :update! of each spec returns the row it was given, so that an import loads the row and its children"
    (mt/with-premium-features #{:serialization :transforms-basic :transforms-python :transforms-testing}
      (doseq [[model-name model spec] (model-specs)
              :let [pk  (serialization.spec/primary-key model)
                    row {pk (if (= :model/Setting model) "no-such-setting" Integer/MAX_VALUE)}]]
        (testing model-name
          (is (= [row] (vec ((:update! spec) [row])))))))))

(deftest schema-keys-match-external-keys-test
  (testing "the schema of each spec declares exactly the keys an import reads from its entities"
    (doseq [[model-name model spec] (model-specs)]
      (testing model-name
        (is (= (serialization.entity/external-keys model)
               (schema-keys (:schema spec))))))))

(deftest validate-export-test
  (let [spec {:schema [:map {:closed true} [:name :string]]}]
    (mt/with-dynamic-fn-redefs [serialization.spec/spec-of (fn [_] spec)]
      (testing "export matching its spec's schema passes"
        (is (nil? (serialization.entity/validate-export :model/Model {:name "x"}))))
      (testing "export with key its spec's schema does not declare throws"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid Model"
                              (serialization.entity/validate-export :model/Model {:name "x" :id 1})))))
    (mt/with-dynamic-fn-redefs [serialization.spec/spec-of (fn [_] {})]
      (testing "spec without schema throws"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No :schema"
                              (serialization.entity/validate-export :model/Model {:name "x"})))))))

(deftest children-name-their-parent-test
  (testing "each child model a spec names under :children names that model as its :parent, and only those do"
    (let [specs    (into {} (map (fn [[_ model spec]] [model spec])) (model-specs))
          children (for [[model spec] specs, [_ child] (:children spec)] [child model])
          parents  (for [[model spec] specs :when (:parent spec)] [model (:model (:parent spec))])]
      (is (= (set children) (set parents)))
      (doseq [[child parent] parents]
        (testing child
          (is (keyword? (:key (serialization.spec/parent child))))
          (is (contains? (set (keys (:children (get specs parent)))) (some (fn [[k c]] (when (= c child) k))
                                                                           (:children (get specs parent))))))))))

(deftest primary-keys-match-models-test
  (testing "each serialized model has one primary key column, which serialization uses"
    (doseq [[model-name model] (model-specs)]
      (testing model-name
        (is (= (t2/primary-keys model) [(serialization.spec/primary-key model)]))))))

(methodical/defmethod t2/primary-keys ::two-key-model [_model] [:kind :local_id])

(deftest primary-key-rejects-several-columns-test
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"single primary key column"
                        (serialization.spec/primary-key ::two-key-model))))

(def ^:private implicit-columns
  "The columns a spec never declares, since serialization never exports them."
  #{:id :created_at :updated_at :worktree_id})

(defn- boolean-default
  "The boolean value of `default-value`, the database default of a column, or nil when it is none."
  [default-value]
  (when default-value
    (case (u/upper-case-en default-value)
      ("TRUE" "'TRUE'")   true
      ("FALSE" "'FALSE'") false
      nil)))

(defn- table-columns
  "The map from each column of the table of `model` to its type info, by lower-case keyword."
  [model]
  (update-keys (u.conn/app-db-column-types (mdb/app-db) (t2/table-name model))
               (comp keyword u/lower-case-en)))

(deftest specs-declare-exactly-table-columns-test
  (mt/with-empty-h2-app-db!
    (doseq [[model-name model spec] (model-specs)]
      (testing model-name
        (let [columns  (set (keys (table-columns model)))
              declared (concat (:copy spec) (:skip spec) (keys (:transform spec)))]
          (testing "declares each column once"
            (is (= (count declared) (count (set declared)))))
          (testing "copies, transforms and skips exactly the columns of its table"
            (is (= (set/difference columns implicit-columns) (set declared)))))))))

(deftest specs-declare-exactly-boolean-defaults-test
  (mt/with-empty-h2-app-db!
    (doseq [[model-name model spec] (model-specs)]
      (testing model-name
        (let [serialized (set (concat (:copy spec)
                                      (for [[k t] (:transform spec)
                                            :when (:export t)]
                                        k)))
              expected   (into {}
                               (keep (fn [[k {:keys [default]}]]
                                       (let [v (boolean-default default)]
                                         (when (and (some? v) (contains? serialized k))
                                           [k v]))))
                               (table-columns model))]
          (is (= expected (:defaults spec {}))))))))

(defn- schema-boolean-defaults
  "The map from each key `schema` declares with a boolean `:default` to that default."
  [schema]
  (into {}
        (keep (fn [[k entry-schema]]
                (let [default (:default (mc/properties (mc/deref-all entry-schema)))]
                  (when (boolean? default)
                    [k default]))))
        (schema-entries schema)))

(deftest specs-match-schema-boolean-defaults-test
  (testing "the schema of each spec declares the boolean defaults of the spec"
    (doseq [[model-name _model spec] (model-specs)]
      (testing model-name
        (is (= (:defaults spec {})
               (schema-boolean-defaults (:schema spec))))))))

(def ^:private derived-or-kept-columns
  "The columns without a null by model that a file can leave out, since an import computes them or keeps the local ones."
  {"Card"                     #{:card_schema :database_id}
   "Collection"               #{:slug :parent_id}
   "CustomVizPlugin"          #{:display_name}
   "DashboardCard"            #{:entity_id}
   "Database"                 #{:engine}
   "MetabotPrompt"            #{:entity_id}
   "OsiAiContext"             #{:entity_id}
   "Setting"                  #{:value}
   "TimelineEvent"            #{:entity_id :icon}
   "TransformJobTransformTag" #{:entity_id}
   "TransformTransformTag"    #{:entity_id}})

(defn- optional-keys
  "The keys `schema` declares that can be missing or nil, across every branch of a `:multi`."
  [schema]
  (into #{}
        (keep (fn [[k entry-schema]]
                (when (or (:optional (mc/properties entry-schema))
                          (mr/validate entry-schema nil))
                  k)))
        (schema-entries schema)))

(deftest schemas-require-non-null-columns-test
  (testing "the schema of each spec requires, or gives a default to, the columns its table takes no null for"
    (mt/with-empty-h2-app-db!
      (doseq [[model-name model spec] (model-specs)]
        (testing model-name
          (let [serialized (into (zipmap (:copy spec) (:copy spec))
                                 (for [[k t] (:transform spec)
                                       :when (:export t)]
                                   [k (:as t k)]))
                non-null   (into #{}
                                 (keep (fn [[k {:keys [notnull]}]]
                                         (when notnull
                                           (serialized k))))
                                 (table-columns model))]
            (is (= (get derived-or-kept-columns model-name #{})
                   (set/intersection non-null (optional-keys (:schema spec)))))))))))
