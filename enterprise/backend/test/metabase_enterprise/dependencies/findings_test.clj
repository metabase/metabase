(ns metabase-enterprise.dependencies.findings-test
  (:require
   [clojure.test :refer :all]
   [malli.core :as mc]
   [metabase-enterprise.dependencies.analysis-finding :as deps.analysis-finding]
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.findings :as deps.findings]
   [metabase.lib.schema.validate :as lib.schema.validate]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(deftest reported-entity-columns-cover-every-analyzed-type-test
  (is (= (set (keys (#'deps.analysis-finding/analysis-types)))
         (set (keys @#'dependencies.db/reported-entity-columns)))))

(deftest cause-columns-cover-every-source-type-test
  (is (= (set (mc/children (mr/resolve-schema ::lib.schema.validate/source-entity-type)))
         (set (keys @#'deps.findings/cause-columns)))))
