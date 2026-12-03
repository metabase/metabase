(ns metabase.search.permissions-test
  (:require
   [clojure.test :refer :all]
   [metabase.search.permissions :as search.permissions]))

(deftest ^:parallel restricted-lens-test
  (is (not (search.permissions/data-lens-restricted? {:data-lens-restricted? false})))
  (doseq [ctx [{} {:data-lens-restricted? nil} {:data-lens-restricted? true}]]
    (is (search.permissions/data-lens-restricted? ctx))))

(deftest ^:parallel analyst-sql-role-test
  (is (false? (:is-data-analyst?
               (search.permissions/user-info {:current-user-id                1
                                              :is-superuser?                  false
                                              :data-lens-restricted?          false
                                              :archived?                      false
                                              :filters                        {}
                                              :models                         #{}
                                              :enabled-transform-source-types #{}})))))
