(ns metabase.serialization.spec-test
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [malli.core :as mc]
   [malli.error :as me]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.lib.core :as lib]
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

(defn- schema-keys
  "The keys `schema` declares, across every branch of a `:multi`."
  [schema]
  (let [schema (mc/deref-all (mr/resolve-schema schema))]
    (set (if (= :multi (mc/type schema))
           (for [[_ _ branch] (mc/children schema)
                 [k]          (mc/entries (mc/deref-all branch))]
             k)
           (map first (mc/entries schema))))))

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

(defn- column-default
  "The value of `default-value`, the database default of a column, as a file holds it, or nil when it is none."
  [default-value]
  (when-let [s (some-> default-value (str/replace #"^'(.*)'$" "$1"))]
    (case (u/lower-case-en s)
      "null"  nil
      "true"  true
      "false" false
      (or (parse-long s) s))))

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

(def ^:private derived-columns
  "The required columns a file can leave out, as the write functions derive them from the rest of the entity: the
  Database of a Card from its query, the location of a Collection from its parent, and the icon of a Timeline event from
  its Timeline. The schema of a Collection derives its slug from its name, and the value of a Setting is not written as
  a row."
  {:model/Card          #{:database_id}
   :model/Collection    #{:location :slug}
   :model/Setting       #{:value}
   :model/TimelineEvent #{:icon}})

(def ^:private missing-in-valid-files
  "The required columns that files an import must accept can lack: the engine of the internal analytics Database, whose
  local value it keeps, the Field of a Dimension nested in it, and the entity id of an OsiAiContext of release 64 or
  older, which its entity identifies."
  {:model/Database     #{:engine}
   :model/Dimension    #{:field_id}
   :model/OsiAiContext #{:entity_id}})

(def ^:private other-defaults
  "The columns whose schema has another default than the database, whose default is the one of rows that predate the
  column, or the id of a row: the current `card_schema`, and the email of the internal User."
  {:model/Card      #{:card_schema}
   :model/Glossary  #{:creator_id}
   :model/Transform #{:creator_id}})

(defn- schema-properties
  "The map from each key of the external schema of `spec` to `{:optional bool :default value :nilable bool}`."
  [spec]
  (let [schema (mc/deref-all (mr/resolve-schema (:schema spec)))
        schema (if (= :and (mc/type schema)) (mc/deref-all (first (mc/children schema))) schema)
        maps   (if (= :multi (mc/type schema))
                 (map (comp mc/deref-all peek) (mc/children schema))
                 [schema])]
    (into {}
          (for [m maps, [k props child] (mc/children m)]
            [k {:optional (boolean (:optional props))
                :default  (:default (mc/properties child))
                :nilable  (mr/validate child nil)}]))))

(defn- exported-columns
  "The `[column key]` pairs of the columns `spec` copies or exports, but its parent column, with the keys of an entity
  that hold them."
  [spec]
  (concat (map (juxt identity identity) (:copy spec))
          (for [[k transform] (:transform spec)
                :when (:export transform)]
            [k (:as transform k)])))

(deftest external-schemas-cover-required-columns-test
  (testing "for each column that is not nullable, the external schema has a default or requires the key, so that an
           import never leaves a missing key to the hooks or the database"
    (mt/with-empty-h2-app-db!
      (doseq [[model-name model spec] (model-specs)
              :let [columns    (table-columns model)
                    properties (schema-properties spec)
                    nested?    (some? (:parent spec))]
              [column k] (exported-columns spec)
              :let [{:keys [notnull default]} (get columns column)
                    property                  (get properties k)]
              :when (not (or (contains? (get derived-columns model) column)
                             (contains? (get missing-in-valid-files model) column)))]
        (testing (str model-name " " k)
          (when (and notnull (not (and nested? (= :entity_id k))))
            (is (=? {:optional false :nilable false} property)))
          (when-let [expected (and (not (contains? (get other-defaults model) column))
                                   (some? (column-default default))
                                   [(column-default default)])]
            (is (= expected [(:default property)]))))))))

(deftest defaults-fill-missing-keys-test
  (testing "normalizing gives each missing or nil key the default of its schema, a valid value"
    (doseq [[model-name model spec] (model-specs)
            [k {:keys [default]}]    (schema-properties spec)
            :when (some? default)
            :let  [entity (if (= :model/Channel model) {:type "channel/email"} {})]]
      (testing (str model-name " " k)
        (let [value (get (lib/normalize (:schema spec) entity) k)]
          (is (some? value))
          (is (= value (get (lib/normalize (:schema spec) (assoc entity k nil)) k))))))))

(deftest boolean-defaults-match-database-test
  (testing "an export leaves out exactly the boolean columns at their database default"
    (mt/with-empty-h2-app-db!
      (doseq [[model-name model spec] (model-specs)]
        (testing model-name
          (let [columns (table-columns model)]
            (is (= (into {}
                         (keep (fn [[column k]]
                                 (let [default (column-default (:default (get columns column)))]
                                   (when (boolean? default) [k default]))))
                         (exported-columns spec))
                   (serialization.spec/boolean-defaults model)))))))))

(deftest write-schemas-have-no-row-defaults-test
  (testing "the defaults of the row schema of a model stay out of the schemas of what its writes take, so that an update
           never writes a default over a column given as nil"
    (doseq [[model-name _model spec] (model-specs)
            :let  [external (:schema spec)]
            :when (keyword? external)
            suffix ["create" "update" "revision"]
            :let  [write-schema (keyword (namespace external)
                                         (str (str/replace (name external) #"^external-" "") "." suffix))]
            :when (mr/registered-schema write-schema)
            [k {:keys [default]}] (schema-properties {:schema write-schema})]
      (testing (str model-name " " write-schema " " k)
        (is (nil? default))))))
