(ns metabase-enterprise.serialization.v2.models-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.v2.models :as serdes.models]
   [metabase.models.resolution :as models.resolution]
   [metabase.serialization.spec :as serialization.spec]))

(defn- exported-on-its-own?
  "Whether `model` has a serialization spec and its rows export as entities, not nested in the entity of a parent."
  [model]
  (when-let [{:keys [parent]} (serialization.spec/spec model)]
    (or (nil? parent) (:import-only? parent))))

(deftest exported-models-match-specs-test
  (testing "exported-models lists exactly the models that export as entities of their own"
    (is (= (into (sorted-set) (filter exported-on-its-own?) (keys models.resolution/model->namespace))
           (into (sorted-set) serdes.models/exported-models)))))
