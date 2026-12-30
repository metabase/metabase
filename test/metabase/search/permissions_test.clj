(ns metabase.search.permissions-test
  (:require
   [clojure.test :refer :all]
   [metabase.search.permissions :as search.permissions]))

(deftest ^:parallel restriction-flags-fail-closed-test
  (let [unrestricted {:is-impersonated-user? false
                      :is-sandboxed-user?    false
                      :is-routed-user?       false}]
    (is (not (search.permissions/sandboxed-impersonated-or-routed-user? unrestricted)))
    (is (search.permissions/sandboxed-impersonated-or-routed-user? {}))
    (doseq [flag (keys unrestricted)
            context [(assoc unrestricted flag true)
                     (assoc unrestricted flag nil)
                     (dissoc unrestricted flag)]]
      (is (search.permissions/sandboxed-impersonated-or-routed-user? context)))))

(deftest ^:parallel analyst-sql-role-test
  (is (false? (:is-data-analyst?
               (search.permissions/user-info {:current-user-id                1
                                              :is-superuser?                  false
                                              :is-impersonated-user?          false
                                              :is-sandboxed-user?             false
                                              :is-routed-user?                false
                                              :archived?                      false
                                              :filters                        {}
                                              :models                         #{}
                                              :enabled-transform-source-types #{}})))))
