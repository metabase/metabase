(ns metabase-enterprise.data-apps.generate.actions-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.generate.actions :as generate.actions]
   [metabase.actions.models]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(defn- generated-action-yaml
  "The YAML of the action `generate` writes for one definition while the spec of Action is at `schema-version`, whose
  version 0 reads no action."
  [schema-version]
  (let [original (get-method serialization/spec :model/Action)]
    (.addMethod ^clojure.lang.MultiFn serialization/spec :model/Action
                (fn [model]
                  (cond-> (original model)
                    schema-version (assoc :schema-version schema-version :version-schemas {0 [:fn (constantly false)]}))))
    (try
      (mt/with-current-user (mt/user->id :crowberto)
        (:contents (first (generate.actions/generate "collectioncollectionc"
                                                     {"createSparrow" {:entityId "sparrowsparrowsparrow"
                                                                       :kind     "row/create"
                                                                       :table    {:id (mt/id :venues)}}}))))
      (finally
        (.addMethod ^clojure.lang.MultiFn serialization/spec :model/Action original)))))

(deftest generated-action-has-schema-version-of-action-spec-test
  (testing "a generated action names only its model when the spec of Action declares no schema version"
    (is (str/ends-with? (generated-action-yaml nil) "serdes/meta:\n- model: Action\n")))
  (testing "a generated action has the schema version the spec of Action declares"
    (is (str/ends-with? (generated-action-yaml 1) "serdes/meta:\n- model: Action\n  schema_version: 1\n"))))
