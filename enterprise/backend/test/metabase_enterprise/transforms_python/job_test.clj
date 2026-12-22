(ns ^:mb/driver-tests ^:mb/transforms-python-test metabase-enterprise.transforms-python.job-test
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.transforms.schedule :as transforms.schedule]
   [metabase.transforms.test-dataset :as transforms-dataset]
   [metabase.transforms.test-util :as transforms.tu]
   [metabase.util :as u]
   [toucan2.core :as t2])
  (:import
   (org.quartz Scheduler)))

(set! *warn-on-reflection* true)

(deftest python-transform-scheduled-job-test
  (mt/test-helpers-set-global-values!
    (mt/with-temp-scheduler!
      (task/init! ::transforms.schedule/RunTransform)
      (mt/test-drivers #{:postgres}
        (mt/with-premium-features #{:transforms-python :transforms-basic :hosting}
          (mt/dataset transforms-dataset/transforms-test
            (transforms.tu/with-transform-cleanup! [target {:type   "table"
                                                            :schema (t2/select-one-fn :schema :model/Table :id (mt/id :transforms_products))
                                                            :name   "target_table"}]
              (mt/with-temp
                [:model/TransformTag {tag-id :id}       {:name "every second"}
                 :model/Transform    {transform-id :id} {:name   "Gadget Products"
                                                         :source {:type  :python
                                                                  :source-database (mt/id)
                                                                  :source-tables [(transforms.tu/source-table-entry "transforms_customers" (mt/id :transforms_customers))]
                                                                  :body  (str "import pandas as pd\n"
                                                                              "\n"
                                                                              "def transform():\n"
                                                                              "    return pd.DataFrame({'name': ['Alice', 'Bob'], 'age': [25, 30]})")}
                                                         :target  (assoc target :database (mt/id))}
                 :model/TransformTransformTag   _  {:transform_id transform-id :tag_id tag-id :position 0}
                 :model/TransformJob {job-id :id :as job} {:schedule "* * * * * ? *"}
                 :model/TransformJobTransformTag _ {:job_id job-id :tag_id tag-id :position 0}]
                (transforms.schedule/initialize-job! job)
                (transforms.schedule/update-job! job-id "* * * * * ? *")
                (try
                  (is (true? (u/poll {:thunk   (fn [] (driver/table-exists? driver/*driver* (lib.metadata/database (mt/metadata-provider)) target))
                                      :done?   true?
                                      :timeout-ms 20000
                                      :interval-ms 1000})))
                  (is (true? (u/poll {:thunk   (fn [] (t2/exists? :model/Table :name (:name target)))
                                      :done?   true?
                                      :timeout-ms 10000
                                      :interval-ms 1000})))
                  (finally
                    ;; The synced Table appears before the run writes the transform row, and the job fires every
                    ;; second. Shut down the scheduler and wait for the running job, so no run writes the transform or
                    ;; its target table during cleanup.
                    (.shutdown ^Scheduler (task/scheduler) true)))))))))))
