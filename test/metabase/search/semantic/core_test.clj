(ns metabase.search.semantic.core-test
  (:require
   [clojure.test :refer :all]
   [metabase.search.deadline :as search.deadline]
   [metabase.search.engine :as search.engine]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.semantic.core :as search.semantic]
   [metabase.search.settings :as search.settings]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(deftest init-outlives-a-deadline-that-passes-after-its-writes-test
  (doseq [[label during-init? expected] [["a deadline after every write does not fail the run" false :initialized]
                                         ["a deadline during the writes does"                  true  ::search.deadline/exceeded]]]
    (testing label
      (let [callbacks (atom [])
            time-out! #((first @callbacks))]
        (mt/with-dynamic-fn-redefs [search.settings/search-reindex-timeout-minutes (constantly 60)
                                    search.ingestion/searchable-documents          (constantly [])
                                    search.deadline/interrupt-worker?              (constantly false)
                                    search.deadline/report!                        (fn [& _])
                                    search.deadline/schedule!                      (fn [_ f] (swap! callbacks conj f) nil)
                                    search.semantic/init!                          (fn [_documents _opts]
                                                                                     (when during-init? (time-out!))
                                                                                     :initialized)]
          (is (= expected
                 (try
                   (search.deadline/do-with-run {:engine "semantic", :test (random-uuid)}
                                                #(let [result (search.engine/init! :search.engine/semantic {})]
                                                   (time-out!)
                                                   result))
                   (catch Exception e
                     (:type (ex-data e)))))))))))
