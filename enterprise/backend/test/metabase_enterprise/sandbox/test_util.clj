(ns metabase-enterprise.sandbox.test-util
  "Shared test utilities for sandbox tests."
  (:require
   [malli.core :as mc]
   [mb.hawk.parallel]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase-enterprise.sandbox.schema :as sandbox.schema]
   [metabase.lib.core :as lib]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.request.core :as request]
   [metabase.test :as mt]
   [metabase.test.data :as data]
   [metabase.test.data.impl :as data.impl]
   [metabase.test.data.users :as test.users]
   [metabase.test.util :as tu]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(defn do-with-user-attributes! [test-user-name-or-user-id attributes-map thunk]
  (mb.hawk.parallel/assert-test-is-not-parallel "with-user-attributes!")
  (let [user-id (test.users/test-user-name-or-user-id->user-id test-user-name-or-user-id)]
    (tu/with-temp-vals-in-db :model/User user-id {:login_attributes attributes-map}
      (thunk))))

(defmacro with-user-attributes!
  "Execute `body` with the attributes for a User temporarily set to `attributes-map`. `test-user-name-or-user-id` can be
  either one of the predefined test users e.g. `:rasta` or a User ID.

    (with-user-attributes! :rasta {\"cans\" 2} ...)"
  {:style/indent 2}
  [test-user-name-or-user-id attributes-map & body]
  `(do-with-user-attributes! ~test-user-name-or-user-id ~attributes-map (fn [] ~@body)))

(defn- save-sandbox! [group table-kw query remappings]
  (request/as-admin
    (sandbox/save-prepared-sandbox-write!
     (sandbox/prepare-sandbox-write
      (lib/normalize ::sandbox.schema/sandbox.write {:group_id             (u/the-id group)
                                                     :table_id             (data/id table-kw)
                                                     :dataset_query        query
                                                     :attribute_remappings remappings})))))

(defn- do-with-gtap-defs!
  [group [[table-kw {:keys [query remappings]} :as gtap-def] & more] f]
  (if-not gtap-def
    (f)
    (let [{sandbox-id :id} (save-sandbox! group table-kw query remappings)]
      (try
        (data-perms/set-database-permission! group (data/id) :perms/view-data :unrestricted)
        (data-perms/set-table-permission! group (data/id table-kw) :perms/create-queries :query-builder)
        (do-with-gtap-defs! group more f)
        (finally
          (t2/delete! :model/Sandbox :id sandbox-id))))))

(def ^:private WithGTAPsArgs
  "Schema for valid arguments to `with-gtaps`."
  [:map
   [:gtaps [:map-of :keyword [:maybe
                              [:map
                               [:query      {:optional true} :map]
                               [:remappings {:optional true} :map]]]]]
   [:attributes {:optional true} :map]])

(defn do-with-gtaps-for-all-users! [args-fn f]
  (mb.hawk.parallel/assert-test-is-not-parallel "with-gtaps-for-user!")
  (letfn [(thunk []
            (mt/with-no-data-perms-for-all-users!
              (let [{:keys [gtaps]} (mc/assert WithGTAPsArgs (args-fn))]
                (mt/with-additional-premium-features #{:sandboxes}
                  (do-with-gtap-defs! (perms/all-users-group) gtaps f)))))]
    ;; create a temp copy of the current DB if we haven't already created one. If one is already created, keep using
    ;; that so we can test multiple sandboxed users against the same DB
    (if data.impl/*db-is-temp-copy?*
      (thunk)
      (data/with-temp-copy-of-db
        (thunk)))))

(defmacro with-gtaps-for-all-users!
  "Sets up a sandbox for the 'all users' group."
  {:style/indent :defn}
  [gtaps-and-attributes-map & body]
  `(do-with-gtaps-for-all-users! (fn [] ~gtaps-and-attributes-map) (fn [] ~@body)))

(defn do-with-gtaps-for-user! [args-fn test-user-name-or-user-id f]
  (mb.hawk.parallel/assert-test-is-not-parallel "with-gtaps-for-user!")
  (letfn [(thunk []
            (mt/with-no-data-perms-for-all-users!
              ;; create new perms group
              (test.users/with-group-for-user [group test-user-name-or-user-id]
                (let [{:keys [gtaps attributes]} (mc/assert WithGTAPsArgs (args-fn))]
                  ;; set user login_attributes
                  (with-user-attributes! test-user-name-or-user-id attributes
                    (mt/with-additional-premium-features #{:sandboxes}
                      (do-with-gtap-defs!
                       group gtaps
                       (fn []
                         ;; bind user as current user, then run f
                         (if (keyword? test-user-name-or-user-id)
                           (test.users/with-test-user test-user-name-or-user-id
                             (f group))
                           (request/with-current-user (u/the-id test-user-name-or-user-id)
                             (f group)))))))))))]
    ;; create a temp copy of the current DB if we haven't already created one. If one is already created, keep using
    ;; that so we can test multiple sandboxed users against the same DB
    (if data.impl/*db-is-temp-copy?*
      (thunk)
      (data/with-temp-copy-of-db
        (thunk)))))

(defmacro with-gtaps-for-user!
  "Like `with-gtaps!`, but for an arbitrary User. `test-user-name-or-user-id` can be a predefined test user e.g. `:rasta`
  or an arbitrary User ID."
  {:style/indent :defn}
  [test-user-name-or-user-id gtaps-and-attributes-map & body]
  `(do-with-gtaps-for-user! (fn [] ~gtaps-and-attributes-map) ~test-user-name-or-user-id (fn [~'&group] ~@body)))

;;; TODO (Cam 8/13/25) -- give this a more obvious name like `with-sandboxes!` or something.
(defmacro with-gtaps!
  "Execute `body` with `gtaps` and optionally user `attributes` in effect, for the :rasta test user. All underlying
  objects and permissions are created automatically.

  `gtaps-and-attributes-map` is a map containing `:gtaps` and optionally `:attributes`; see the `WithGTAPsArgs` schema
  in this namespace.

  * `:gtaps` is a map of test ID table name -> gtap def. Both `:query` and `:remappings` are optional.

    * If `:query` is specified, the sandbox is saved with it as its sandbox query. Otherwise the sandbox is
      attribute-only and uses the source table directly.

    * `:remappings`, if specified, is saved as the `:attribute_remappings` property of the GTAP.

  * `:attributes`, when specified, sets the user `:login_attributes` to the map in question.

    (met/with-gtaps! {:gtaps      {:checkins {:query      {:database (data/id), ...}
                                              :remappings {:user_category [\"variable\" ...]}}}
                     :attributes {\"user_category\" 1}}
      (mt/run-mbql-query checkins {:limit 2}))

  Introduces `&group` anaphor, bound to the PermissionsGroup associated with this GTAP."
  {:style/indent :defn}
  [gtaps-and-attributes-map & body]
  `(do-with-gtaps-for-user! (fn [] ~gtaps-and-attributes-map) :rasta (fn [~'&group] ~@body)))

(defn restricted-column-query
  "An MBQL query against Venues that only returns a subset of the columns."
  [db-id]
  {:database db-id
   :type     :query
   :query    (data/$ids venues
               {:source_table $$venues
                :fields       [$id
                               $name
                               $category_id]})})
