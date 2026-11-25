(ns metabase-enterprise.impersonation.util-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.impersonation.util :as impersonation.util]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase.api.common :as api]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.request.core :as request]
   [metabase.test :as mt]
   [metabase.test.data :as data]
   [metabase.test.data.users :as test.users]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(defn- do-with-conn-impersonation-defs
  [group [{:keys [db-id attribute] :as impersonation-def} & more] f]
  (if-not impersonation-def
    (f)
    (mt/with-temp [:model/ConnectionImpersonation _ {:db_id db-id
                                                     :group_id (u/the-id group)
                                                     :attribute attribute}]
      (do-with-conn-impersonation-defs group more f))))

(defn do-with-impersonations-for-user!
  [args test-user-name-or-user-id f]
  (letfn [(thunk []
            ;; remove perms for All Users group
            (mt/with-no-data-perms-for-all-users!
              ;; create new perms group
              (test.users/with-group-for-user [group test-user-name-or-user-id]
                ;; grant full data access to the group
                (data-perms/set-database-permission! group (data/id) :perms/view-data :unrestricted)
                (data-perms/set-database-permission! group (data/id) :perms/create-queries :query-builder-and-native)
                (let [{:keys [impersonations attributes]} args]
                  ;; set user login_attributes
                  (met/with-user-attributes! test-user-name-or-user-id attributes
                    (do-with-conn-impersonation-defs
                     group impersonations
                     (fn []
                       ;; bind user as current user, then run f
                       (if (keyword? test-user-name-or-user-id)
                         (test.users/with-test-user test-user-name-or-user-id
                           (f group))
                         (request/with-current-user (u/the-id test-user-name-or-user-id)
                           (f group))))))))))]
    (thunk)))

(defmacro with-impersonations-for-user!
  "Like `with-impersonations`, but for an arbitrary User. `test-user-name-or-user-id` can be a predefined test user e.g.
  `:rasta` or an arbitrary User ID."
  [test-user-name-or-user-id impersonations-and-attributes-map & body]
  `(do-with-impersonations-for-user! ~impersonations-and-attributes-map
                                     ~test-user-name-or-user-id
                                     (fn [~'&group] ~@body)))

(defmacro with-impersonations!
  "Execute `body` with `impersonations` and optionally user `attributes` in effect for the :rasta test user, for the
  current test database. All underlying objects and permissions are created automatically.

  Introduces `&group` anaphor, bound to the PermissionsGroup associated with this Connection Impersonation policy."
  {:style/indent :defn}
  [impersonations-and-attributes-map & body]
  `(do-with-impersonations-for-user! ~impersonations-and-attributes-map :rasta (fn [~'&group] ~@body)))

(deftest impersonated-user-test
  (mt/with-premium-features #{:advanced-permissions}
    (testing "Returns true when a user has an active connection impersonation policy"
      (with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "KEY"}]
                             :attributes     {"KEY" "VAL"}}
        (is (impersonation.util/impersonated-user?))))
    (testing "Returns true if current user is a superuser, even if they are in a group with an impersonation policy in place"
      (with-impersonations-for-user! :crowberto {:impersonations [{:db-id (mt/id) :attribute "KEY"}]
                                                 :attributes     {"KEY" "VAL"}}
        (is (not (impersonation.util/impersonated-user?)))))
    (testing "An exception is thrown if no user is bound"
      (binding [api/*current-user-id* nil]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"No current user found"
                              (impersonation.util/impersonated-user?)))))))

(deftest impersonated-user-without-advanced-permissions-feature-test
  (testing "A configured impersonation policy is still reported when the `:advanced-permissions` feature is unavailable (e.g. token check failing)"
    (with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "KEY"}]
                           :attributes     {"KEY" "VAL"}}
      (mt/with-premium-features #{}
        (is (impersonation.util/impersonated-user?))))))

(defn- answer-and-statement-count
  "Calls `f` and returns `[its value, the number of app-DB statements it ran]`."
  [f]
  (let [answer (volatile! nil)
        n      (t2/with-call-count [call-count]
                 (vreset! answer (f))
                 (call-count))]
    [@answer n]))

(deftest sandboxed-or-impersonated-user?-reads-memberships-and-impersonations-once-test
  (testing "control: the counter counts one statement for one select"
    ;; the id is looked up first: in a fresh test JVM the first `user->id` creates the test users
    (let [rasta-id (mt/user->id :rasta)]
      (is (= 1 (second (answer-and-statement-count #(t2/select-one :model/User :id rasta-id)))))))
  (mt/with-premium-features #{:advanced-permissions :sandboxes}
    (testing "a user who is neither sandboxed nor impersonated: one read each of memberships, sandboxes, impersonations"
      (mt/with-temp [:model/User {user-id :id} {}]
        ;; `with-temp` puts a User in no group, where `user/create-users!` puts it in All Users; with no group the
        ;; sandbox read is skipped
        (perms/allow-changing-all-users-group-members
         (perms-group-membership/add-users-to-groups! [{:user user-id :group (:id (perms/all-users-group))}]))
        (request/with-current-user user-id
          (is (= [false 3] (answer-and-statement-count perms/sandboxed-or-impersonated-user?)))
          (testing "a later sandbox check in the same block reads nothing"
            (is (= [nil 0] (answer-and-statement-count (comp seq perms/sandboxes-for-user))))))))
    (testing "an impersonated user: one read each of memberships, sandboxes, impersonations"
      (with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "KEY"}]
                             :attributes     {"KEY" "VAL"}}
        (is (= [true 3] (answer-and-statement-count perms/sandboxed-or-impersonated-user?)))
        (testing "with the sandboxes already read in this request, only the memberships and impersonations are read"
          (is (= [true 2] (answer-and-statement-count perms/sandboxed-or-impersonated-user?))))
        (testing "a policy deleted after a call is seen by the next call"
          (t2/delete! :model/ConnectionImpersonation :group_id (u/the-id &group))
          (is (= [false 2] (answer-and-statement-count perms/sandboxed-or-impersonated-user?))))))
    (testing (str "a sandboxed user: one read each of memberships, sandboxes, impersonations, the sandboxed table, and"
                  " the database and the table rows of the view-data permission of the user's other group")
      (met/with-gtaps-for-user! :rasta {:gtaps {:venues {}}}
        (is (= [true 6] (answer-and-statement-count perms/sandboxed-or-impersonated-user?)))
        (testing "a later sandbox check in the same block reads nothing"
          (is (= [1 0] (answer-and-statement-count (comp count perms/sandboxes-for-user)))))))
    (testing (str "a call while the current user id names another user does not judge the block user's sandboxes by"
                  " the other user's groups")
      (met/with-gtaps-for-user! :rasta {:gtaps {:venues {}}}
        (mt/with-temp [:model/PermissionsGroup {unrestricted-group-id :id} {}
                       :model/PermissionsGroupMembership _ {:user_id  (mt/user->id :rasta)
                                                            :group_id unrestricted-group-id}
                       :model/User {other-id :id} {}]
          (data-perms/set-database-permission! unrestricted-group-id (mt/id) :perms/view-data :unrestricted)
          (testing "premise: another group of Rasta's lifts the sandbox"
            (request/with-current-user (mt/user->id :rasta)
              (is (empty? (perms/sandboxes-for-user)))))
          (request/with-current-user (mt/user->id :rasta)
            (binding [api/*current-user-id* other-id]
              (perms/sandboxed-or-impersonated-user?))
            (is (empty? (perms/sandboxes-for-user)))))))
    (testing (str "a call while the current user id names a user with no sandboxes does not empty the block user's"
                  " enforced sandboxes")
      (met/with-gtaps-for-user! :rasta {:gtaps {:venues {}}}
        (mt/with-temp [:model/User {other-id :id} {}]
          (testing "premise: Rasta's sandbox is enforced"
            (request/with-current-user (mt/user->id :rasta)
              (is (= 1 (count (perms/sandboxes-for-user))))))
          (testing "premise: the other user has no sandbox"
            (request/with-current-user other-id
              (is (empty? (perms/sandboxes-for-user)))))
          (request/with-current-user (mt/user->id :rasta)
            (binding [api/*current-user-id* other-id]
              (perms/sandboxed-or-impersonated-user?))
            (is (= 1 (count (perms/sandboxes-for-user))))))))
    (testing "an admin: nothing is read"
      (with-impersonations-for-user! :crowberto {:impersonations [{:db-id (mt/id) :attribute "KEY"}]
                                                 :attributes     {"KEY" "VAL"}}
        (is (= [false 0] (answer-and-statement-count perms/sandboxed-or-impersonated-user?)))))))
