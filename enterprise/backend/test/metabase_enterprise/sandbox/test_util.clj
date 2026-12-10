(ns metabase-enterprise.sandbox.test-util
  "Shared test utilities for sandbox tests."
  (:require
   [java-time.api :as t]
   [malli.core :as mc]
   [mb.hawk.parallel]
   [metabase-enterprise.sandbox.upgrade :as sandbox.upgrade]
   [metabase.collections.models.collection :as collection]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.queries.models.card :as card]
   [metabase.queries.test-util :as queries.tu]
   [metabase.query-processor :as qp]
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

(defn convert-sandbox!
  "Gives `sandbox`, a Sandbox whose card is an ordinary question, copies of that question and of what it reads as its
  sandbox questions, as the upgrade does, so that its query is enforced."
  [sandbox]
  (request/as-admin
    (#'sandbox.upgrade/convert-sandbox! sandbox)))

(defn do-with-sandbox-card!
  "Calls `thunk` while the Sandbox with `sandbox-id` reads copies of the Card with `card-id` and of what it reads."
  [sandbox-id card-id thunk]
  (mt/with-model-cleanup [:model/Card]
    (tu/with-temp-vals-in-db :model/Sandbox sandbox-id {:card_id card-id}
      (convert-sandbox! (t2/select-one :model/Sandbox :id sandbox-id))
      (thunk))))

(defn- do-with-gtap-defs!
  [group old-shape? [[table-kw {:keys [query remappings]} :as gtap-def] & more] f]
  (if-not gtap-def
    (f)
    (let [do-with-card (fn [f]
                         (cond
                           (not query)
                           (f nil)

                           (lib/native-only-query? (lib/query (mt/metadata-provider) query))
                           (mt/with-temp [:model/Card {card-id :id} {:dataset_query query}]
                             (f card-id))

                           :else
                           (mt/with-model-cleanup [:model/Card]
                             (let [[{card-id :id}] (card/create-cards! [{:creator_id             (test.users/user->id :rasta)
                                                                         :database_id            (data/id)
                                                                         :dataset_query          (lib/query (mt/metadata-provider) query)
                                                                         :display                :table
                                                                         :name                   (str "Sandbox " (name table-kw))
                                                                         :visualization_settings {}}])]
                               (f card-id)))))]
      (do-with-card
       (fn [card-id]
         (let [copy-ids (volatile! nil)]
           (try
             (mt/with-temp [:model/Sandbox gtap {:group_id             (u/the-id group)
                                                 :table_id             (data/id table-kw)
                                                 :card_id              card-id
                                                 :attribute_remappings remappings}]
               (when (and card-id (not old-shape?))
                 (convert-sandbox! gtap)
                 (vreset! copy-ids (t2/select-pks-vec :model/Card :sandbox_id (:id gtap))))
               (data-perms/set-database-permission! group (data/id) :perms/view-data :unrestricted)
               (data-perms/set-table-permission! group (data/id table-kw) :perms/create-queries :query-builder)
               (do-with-gtap-defs! group old-shape? more f))
             (finally
               (when-let [ids (not-empty @copy-ids)]
                 (t2/delete! :model/Card :id [:in ids]))))))))))

(def ^:private WithGTAPsArgs
  "Schema for valid arguments to `with-gtaps`."
  [:map
   [:gtaps [:map-of :keyword [:maybe
                              [:map
                               [:query      {:optional true} :map]
                               [:remappings {:optional true} :map]]]]]
   [:attributes {:optional true} :map]
   [:old-shape? {:optional true} :boolean]])

(defn do-with-gtaps-for-all-users! [args-fn f]
  (mb.hawk.parallel/assert-test-is-not-parallel "with-gtaps-for-user!")
  (letfn [(thunk []
            (mt/with-no-data-perms-for-all-users!
              (let [{:keys [gtaps old-shape?]} (mc/assert WithGTAPsArgs (args-fn))]
                (mt/with-additional-premium-features #{:sandboxes}
                  (do-with-gtap-defs! (perms/all-users-group) old-shape? gtaps f)))))]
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
                (let [{:keys [gtaps attributes old-shape?]} (mc/assert WithGTAPsArgs (args-fn))]
                  ;; set user login_attributes
                  (with-user-attributes! test-user-name-or-user-id attributes
                    (mt/with-additional-premium-features #{:sandboxes}
                      ;; create Cards/GTAPs from defs
                      (do-with-gtap-defs!
                       group old-shape? gtaps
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

    * If `:query` is specified, a corresponding Card is created, and the GTAP is saved with that `:card_id`, then
      converted as the upgrade converts it: its `:card_id` becomes a sandbox question it owns, a copy of that Card.
      Without `:query` Card ID is nil and the GTAP uses the source table directly.

    * `:remappings`, if specified, is saved as the `:attribute_remappings` property of the GTAP.

  * `:attributes`, when specified, sets the user `:login_attributes` to the map in question.

  * `:old-shape? true` leaves each GTAP pointing at its ordinary Card, as before the upgrade; such a GTAP fails every
    query until it is converted.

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

;;; ------------------------------------------------ Sandbox questions -------------------------------------------------

(def price-1-venues
  "The number of Venues of price 1."
  22)

(def price-2-venues
  "The number of Venues of price 2."
  59)

(defn convert-sandboxes!
  "Runs the upgrade's conversion of every Sandbox whose card is an ordinary question."
  []
  (request/with-current-user nil
    (sandbox.upgrade/convert-card-sandboxes!)))

(defn sandbox-of
  "The Sandbox of `group` on the test Table `table-kw`, Venues when not given."
  ([group]
   (sandbox-of group :venues))
  ([group table-kw]
   (t2/select-one :model/Sandbox :group_id (u/the-id group) :table_id (data/id table-kw))))

(defn sandbox-question-ids
  "The set of the ids of the sandbox questions of the Sandbox `sandbox-id`, empty when it has none."
  [sandbox-id]
  (set (t2/select-pks-set :model/Card :sandbox_id sandbox-id)))

(defn backdate-top-question!
  "Sets the `updated_at` of the top sandbox question of the Sandbox `sandbox-id` a day back, so that a later write of
  it stamps another time."
  [sandbox-id]
  (t2/update! (t2/table-name :model/Card) :id (:card_id (t2/select-one :model/Sandbox :id sandbox-id))
              {:updated_at (t/minus (t/offset-date-time) (t/days 1))}))

(defn do-with-venues-sandbox!
  "Calls `f` with the id of a Sandbox on Venues without a card, and the id of its group."
  [f]
  (mt/with-model-cleanup [:model/Card]
    (with-gtaps! {:gtaps {:venues {}}}
      (f (:id (sandbox-of &group)) (:id &group)))))

(defn create-question!
  "Creates an ordinary question of `query` through the API, as Crowberto, and returns its id."
  [query]
  (:id (mt/user-http-request :crowberto :post 200 "card" {:name                   (mt/random-name)
                                                          :display                :table
                                                          :visualization_settings {}
                                                          :dataset_query          query})))

(defn count-of
  "The number of rows of the test Table `table-kw` that the current user gets."
  [table-kw]
  (ffirst (mt/rows (qp/process-query (lib/aggregate (queries.tu/table-query table-kw) (lib/count))))))

(defn venue-count
  "The number of Venues that Rasta gets, bound again so that Rasta's sandboxes are read afresh."
  []
  (mt/with-test-user :rasta
    (count-of :venues)))

(defn sandboxed-venues
  "Rasta's Venues through the API: their columns and rows, or the status of a query that did not complete."
  []
  (let [query  (lib/order-by (queries.tu/venues-query) (lib.metadata/field (mt/metadata-provider) (data/id :venues :id)))
        result (mt/user-http-request :rasta :post "dataset" query)]
    (if (= "completed" (:status result))
      {:cols (mapv :name (get-in result [:data :cols]))
       :rows (mt/rows result)}
      (select-keys result [:status :error_type :row_count]))))

(defn in-db-copy!
  "Calls `thunk` on a copy of the test database, with the features sandboxes need, cleaning up what it creates."
  [thunk]
  (mt/with-premium-features #{:sandboxes :advanced-permissions}
    (mt/with-temp-copy-of-db
      (mt/with-model-cleanup [:model/Card :model/NativeQuerySnippet :model/Segment]
        (thunk)))))

(defn with-writer!
  "Calls `f` with a non-admin who may query the test database natively and curate the root Collection and
  `collections`, so that only a sandboxing rule could refuse a write."
  [collections f]
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                 :model/User             writer          {:is_data_analyst true}]
    (perms-group-membership/add-users-to-groups! [{:user (:id writer) :group group-id}])
    (perms/set-database-permission! group-id (data/id) :perms/view-data :unrestricted)
    (perms/set-database-permission! group-id (data/id) :perms/create-queries :query-builder-and-native)
    (doseq [coll (cons collection/root-collection collections)]
      (perms/grant-collection-readwrite-permissions! group-id coll))
    (f writer)))
