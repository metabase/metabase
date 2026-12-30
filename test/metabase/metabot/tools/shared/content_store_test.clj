(ns metabase.metabot.tools.shared.content-store-test
  "Unit tests for the read-checked ContentStore wrapper and the query database/table gates.

  These tests pin four properties:

  1. **Pass-through when no user is bound**: serdes import / background tasks / REPL runs
     must keep working without an authenticated user. The wrapper short-circuits the
     permission check and returns the inner store's row unchanged.

  2. **Every method is checked when a user is bound**: a row the user cannot read never
     reaches the caller, whichever direction it was looked up by. Unknown / `nil` returns pass
     through cleanly either way, so the per-model resolver can emit its `:unknown-…` agent
     error.

  3. **Only the audit trail varies**: the `-by-entity-id` methods use the audited
     [[api/read-check]], the `-by-id` methods an unaudited [[mi/can-read?]] +
     [[api/check-403]] unless `audited-by-id?` is set, and binding
     [[shared.content-store/*audit-refusals?*]] to false suppresses auditing on all six.

  4. **`repair` binds that suppression on**: the `source-card` refusals its mini-resolve passes
     catch and discard stay out of the audit trail."
  (:require
   [clojure.test :refer :all]
   [metabase.agent-lib.representations.repair :as repr.repair]
   [metabase.api.common :as api]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.test-util :as lib.tu]
   [metabase.metabot.agent.user-context :as user-context]
   [metabase.metabot.query-export :as query-export]
   [metabase.metabot.test-util :as test-util]
   [metabase.metabot.tools.shared.content-store :as shared.content-store]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.queries.models.card :as card]
   [metabase.query-processor.middleware.permissions :as qp.perms]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.serialization.protocol.mp :as protocol.mp]
   [metabase.serialization.resolve :as serialization.resolve]
   [metabase.test :as mt]
   [methodical.core :as methodical]
   [toucan2.core :as t2]
   [toucan2.protocols :as t2.protocols]))

(defn- record-store
  "A fake ContentStore that returns the configured row for each of its six methods."
  [{:keys [card measure-eid segment-eid card-id measure-id segment-id]}]
  (reify protocol.mp/ContentStore
    (card-by-entity-id    [_ _eid] card)
    (measure-by-entity-id [_ _eid] measure-eid)
    (segment-by-entity-id [_ _eid] segment-eid)
    (card-by-id           [_ _id]  card-id)
    (measure-by-id        [_ _id]  measure-id)
    (segment-by-id        [_ _id]  segment-id)))

(def ^:dynamic ^:private *stub-can-read?*
  "Controls the [[mi/can-read?]] answer for [[stub-row]]s below."
  true)

(methodical/defmethod t2/simple-hydrate [::stub-model :can_read]
  [_model k instance]
  (vary-meta instance assoc k (boolean *stub-can-read?*)))

(defn- stub-row
  "Tag `row` so it dispatches to the [[::stub-model]] `can-read?` method above, instead of the
  real per-model permission logic; `can-read?` is a multimethod, so it can't be redefined with
  `mt/with-dynamic-fn-redefs`."
  [row]
  (with-meta row {`t2.protocols/model         (fn [_] ::stub-model)
                  `t2.protocols/dispatch-value (fn [_] ::stub-model)}))

(def ^:private all-lookups
  "Every `ContentStore` method, paired with an argument of the right shape."
  [[protocol.mp/card-by-entity-id    "x"]
   [protocol.mp/measure-by-entity-id "x"]
   [protocol.mp/segment-by-entity-id "x"]
   [protocol.mp/card-by-id           1]
   [protocol.mp/measure-by-id        1]
   [protocol.mp/segment-by-id        1]])

;;; ============================================================
;;; Pass-through: no user bound
;;; ============================================================

(deftest pass-through-when-no-user-bound-test
  (testing "with api/*current-user-id* unbound, all six methods return the inner store's row unchanged"
    ;; Plain Clojure maps don't satisfy `mi/can-read?`, so a `read-check` call would throw.
    ;; The fact that these assertions pass proves no read-check fires.
    (let [row    {:opaque :marker}
          store  (record-store {:card row :measure-eid row :segment-eid row
                                :card-id row :measure-id row :segment-id row})
          gated  (shared.content-store/read-checked store)]
      (is (nil? api/*current-user-id*) "precondition: no user bound")
      (is (= row (protocol.mp/card-by-entity-id    gated "x")))
      (is (= row (protocol.mp/measure-by-entity-id gated "x")))
      (is (= row (protocol.mp/segment-by-entity-id gated "x")))
      (is (= row (protocol.mp/card-by-id           gated 1)))
      (is (= row (protocol.mp/measure-by-id        gated 1)))
      (is (= row (protocol.mp/segment-by-id        gated 1))))))

(deftest nil-from-inner-store-passes-through-unchanged-test
  (testing "when the inner store returns nil (unknown id), the wrapper returns nil, never throws"
    (let [empty-store (record-store {})
          gated       (shared.content-store/read-checked empty-store)]
      ;; The per-model resolver functions turn `nil` into a clean `:unknown-card` /
      ;; `:unknown-measure` / `:unknown-segment` agent error, so a throw here would turn that
      ;; diagnostic into a 500.
      (binding [api/*current-user-id* 1]
        (is (nil? (protocol.mp/card-by-entity-id    gated "x")))
        (is (nil? (protocol.mp/measure-by-entity-id gated "x")))
        (is (nil? (protocol.mp/segment-by-entity-id gated "x")))
        (is (nil? (protocol.mp/card-by-id           gated 1)))
        (is (nil? (protocol.mp/measure-by-id        gated 1)))
        (is (nil? (protocol.mp/segment-by-id        gated 1)))))))

;;; ============================================================
;;; Read-checked when a user is bound
;;; ============================================================

(deftest applies-read-check-when-user-bound-test
  (testing "with a user bound, the `-by-entity-id` methods route the row through `api/read-check`"
    (let [calls (atom [])
          row   {:opaque :marker}
          store (record-store {:card row :measure-eid row :segment-eid row})
          gated (shared.content-store/read-checked store)]
      (mt/with-dynamic-fn-redefs [api/read-check (fn [obj] (swap! calls conj obj) obj)]
        (binding [api/*current-user-id* 1]
          (testing "card-by-entity-id"
            (is (= row (protocol.mp/card-by-entity-id gated "x")))
            (is (= row (last @calls))))
          (testing "measure-by-entity-id"
            (is (= row (protocol.mp/measure-by-entity-id gated "x")))
            (is (= row (last @calls))))
          (testing "segment-by-entity-id"
            (is (= row (protocol.mp/segment-by-entity-id gated "x")))
            (is (= row (last @calls))))
          (testing "all three entity-id methods invoke read-check exactly once"
            (is (= 3 (count @calls)))))))))

(deftest applies-check-403-when-user-bound-test
  (testing (str "with a user bound, the `-by-id` methods route the row through the unaudited "
                "`mi/can-read?` + `api/check-403` pair instead, never `api/read-check`")
    (let [row   (stub-row {:opaque :marker})
          store (record-store {:card-id row :measure-id row :segment-id row})
          gated (shared.content-store/read-checked store)]
      (mt/with-dynamic-fn-redefs [api/read-check (fn [& _]
                                                   (is false "api/read-check ran on a -by-id lookup"))]
        (binding [api/*current-user-id* 1
                  *stub-can-read?*      true]
          (testing "card-by-id"
            (is (= row (protocol.mp/card-by-id gated 1))))
          (testing "measure-by-id"
            (is (= row (protocol.mp/measure-by-id gated 1))))
          (testing "segment-by-id"
            (is (= row (protocol.mp/segment-by-id gated 1)))))))))

(deftest audited-by-id-applies-read-check-test
  (testing (str "an `audited-by-id?` wrapper routes the `-by-id` methods through "
                "`api/read-check` too, for lookups driven by client-supplied queries")
    (let [calls (atom [])
          row   {:opaque :marker}
          store (record-store {:card-id row :measure-id row :segment-id row})
          gated (shared.content-store/read-checked store true)]
      (mt/with-dynamic-fn-redefs [api/read-check (fn [obj] (swap! calls conj obj) obj)]
        (binding [api/*current-user-id* 1]
          (is (= row (protocol.mp/card-by-id    gated 1)))
          (is (= row (protocol.mp/measure-by-id gated 1)))
          (is (= row (protocol.mp/segment-by-id gated 1)))
          (is (= 3 (count @calls))))))))

(deftest suppressing-the-audit-trail-still-checks-every-method-test
  (testing (str "with `*audit-refusals?*` bound off, every method (including the audited "
                "`-by-entity-id` ones and an `audited-by-id?` store) still admits a readable "
                "row and still refuses an unreadable one, without going through `api/read-check`.\n\n"
                "A refusal shows up differently per method by design: `-by-entity-id` 403s, and "
                "`-by-id` comes back nil so a guessable id cannot be used to probe for hidden "
                "content — see `collapses-read-check-403-for-numeric-lookups-test`. Both are the "
                "check having run, which is what this asserts.")
    (let [row (stub-row {:opaque :marker})]
      (doseq [audited-by-id? [false true]]
        (let [store (record-store {:card row :measure-eid row :segment-eid row
                                   :card-id row :measure-id row :segment-id row})
              gated (shared.content-store/read-checked store audited-by-id?)]
          (mt/with-dynamic-fn-redefs [api/read-check (fn [& _]
                                                       (is false "api/read-check ran with auditing suppressed"))]
            (binding [api/*current-user-id*            1
                      shared.content-store/*audit-refusals?*     false]
              (doseq [[lookup arg] all-lookups]
                (binding [*stub-can-read?* true]
                  (is (= row (lookup gated arg))))
                (binding [*stub-can-read?* false]
                  (if (int? arg)
                    (is (nil? (lookup gated arg))
                        "a -by-id refusal collapses rather than throwing")
                    (try
                      (lookup gated arg)
                      (is false "expected throw")
                      (catch clojure.lang.ExceptionInfo e
                        (is (= 403 (:status-code (ex-data e))))))))))))))))

(deftest collapses-read-check-403-for-numeric-lookups-test
  (testing (str "a read-check denial on a NUMERIC-id lookup comes back as nil rather than
                propagating the 403; an entity_id lookup still throws.\n\n"
                "Callers translate nil into their own `:unknown-…` error, which is what a missing\n"
                "id already produces — so \"exists but you may not read it\" and \"does not exist\"\n"
                "are indistinguishable to the caller. Letting the 403 escape made the status code\n"
                "an existence oracle for sequential, easily-guessed content ids. The store is the\n"
                "single chokepoint every content lookup passes through, so the collapse lives here.")
    (let [row   {:opaque :marker}
          store (record-store {:card row})
          gated (shared.content-store/read-checked store)]
      (mt/with-dynamic-fn-redefs [api/read-check (fn [_]
                                                   (throw (ex-info "Forbidden" {:status-code 403})))]
        (binding [api/*current-user-id* 1]
          (testing "numeric-id lookups collapse the denial to nil"
            (doseq [lookup [protocol.mp/card-by-id protocol.mp/measure-by-id]]
              (is (nil? (lookup gated 1)))))
          (testing "entity_id lookups keep the 403 — a NanoID is not guessable, so there is no
                    oracle to close, and callers depend on the accurate status"
            (try
              (protocol.mp/card-by-entity-id gated "x")
              (is false "expected the 403 to propagate for an entity_id lookup")
              (catch clojure.lang.ExceptionInfo e
                (is (= 403 (:status-code (ex-data e))))))))))))

(deftest non-403-exceptions-still-propagate-test
  (testing (str "only the 403 is collapsed. A read-check failing for any other reason is a real\n"
                "error, not a permission answer, and must not be reported as \"not found\".")
    (let [row   {:opaque :marker}
          store (record-store {:card row :card-id row})
          ;; the audited store, so `api/read-check` is the call that runs on a `-by-id` lookup
          gated (shared.content-store/read-checked store true)]
      (mt/with-dynamic-fn-redefs [api/read-check (fn [_]
                                                   (throw (ex-info "Boom" {:status-code 500})))]
        (binding [api/*current-user-id* 1]
          (try
            (protocol.mp/card-by-id gated 1)
            (is false "expected the 500 to propagate")
            (catch clojure.lang.ExceptionInfo e
              (is (= 500 (:status-code (ex-data e)))))))))))

;;; ============================================================
;;; Suppression at the repair call site
;;; ============================================================

(def ^:private source-card-entity-id
  "A syntactically valid entity_id, so the resolver reaches the store instead of short-circuiting."
  "GRLHTBIcE5nGFVJoxGr5D")

(deftest suppressed-refusals-during-repair-leave-no-audit-trail-test
  (testing "repair resolves a source-card ref through the store, and with auditing suppressed - as
            metabase.metabot.tools.construct suppresses it around the repair call - a 403 there
            leaves no trail"
    (let [lookups (atom 0)
          row     (stub-row {:id 1 :database_id 1 :entity_id source-card-entity-id})
          store   (reify protocol.mp/ContentStore
                    (card-by-entity-id    [_ _eid] (swap! lookups inc) row)
                    (measure-by-entity-id [_ _eid] nil)
                    (segment-by-entity-id [_ _eid] nil)
                    (card-by-id           [_ _id]  nil)
                    (measure-by-id        [_ _id]  nil)
                    (segment-by-id        [_ _id]  nil))
          mp      (lib.tu/mock-metadata-provider {:database {:id 1 :name "Sample"}})
          query   {"lib/type" "mbql/query"
                   "database" "Sample"
                   "stages"   [{"lib/type"    "mbql.stage/mbql"
                                "source-card" source-card-entity-id}]}]
      (mt/with-dynamic-fn-redefs [api/read-check (fn [& _]
                                                   (is false "api/read-check ran on a refusal repair discards"))]
        (binding [api/*current-user-id*        1
                  *stub-can-read?*             false
                  shared.content-store/*audit-refusals?* false]
          (let [repaired (repr.repair/repair mp query (shared.content-store/read-checked store))]
            (is (pos? @lookups) "precondition: repair looked the source card up")
            (is (= source-card-entity-id (get-in repaired ["stages" 0 "source-card"]))
                "the refused lookup is skipped, not fatal")))))))

;;; ============================================================
;;; Database / table gates
;;; ============================================================

(deftest query-gates-are-table-granular-test
  (testing "a query whose database is readable is still withheld when it references a table the user cannot query"
    (mt/with-no-data-perms-for-all-users!
      (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
      (perms/set-table-permission! (perms-group/all-users) (mt/id :orders) :perms/create-queries :query-builder)
      (mt/with-test-user :rasta
        (let [query-on (fn [table-id]
                         {:database (mt/id)
                          :type     :query
                          :query    {:source-table table-id}})]
          (is (mi/can-read? (t2/hydrate (t2/select-one :model/Database :id (mt/id)) :can_read))
              "precondition: query access to one table makes the whole database readable")
          (doseq [audited? [true false]]
            (is (some? (shared.content-store/query-for-export (query-on (mt/id :orders)) audited?)))
            (is (nil? (shared.content-store/query-for-export (query-on (mt/id :venues)) audited?)))))))))

(deftest unparseable-query-renders-unresolved-test
  (testing "a stored query that will not parse is not a denial: it comes back with no provider, so
            the caller renders it without resolving anything in it"
    (mt/with-test-user :rasta
      (let [malformed {:lib/type :mbql/query :type :query :database (mt/id) :stages []}]
        (is (= {:query malformed :unchecked? true}
               (shared.content-store/query-for-export malformed false)))))))

(deftest unresolvable-database-is-unchecked-test
  (testing "a database id that will not resolve is a check that could not be made, so native SQL on it
            is withheld like any other unchecked query"
    (mt/with-test-user :rasta
      (doseq [database-id [lib.schema.id/saved-questions-virtual-database-id 0]]
        (let [query (test-util/unpermissionable-native-query database-id)]
          (is (= {:query query :unchecked? true}
                 (shared.content-store/query-for-export query false))
              (str database-id)))))))

(deftest native-query-needs-database-wide-native-access-test
  (testing "a native query is withheld unless the user may write native queries against the whole database"
    (mt/with-no-data-perms-for-all-users!
      (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
      (perms/set-table-permission! (perms-group/all-users) (mt/id :orders) :perms/create-queries :query-builder)
      (let [native-query {:database (mt/id)
                          :type     :native
                          :native   {:query "SELECT * FROM orders"}}]
        (mt/with-test-user :rasta
          (doseq [audited? [true false]]
            (is (nil? (shared.content-store/query-for-export native-query audited?)))))
        (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :query-builder-and-native)
        (mt/with-test-user :rasta
          (doseq [audited? [true false]]
            (is (some? (shared.content-store/query-for-export native-query audited?)))))))))

(deftest saved-question-source-authorizes-through-its-collection-test
  (testing "a query on a saved question the user can read is exported without query access to its database"
    (mt/with-temp [:model/Card {card-id :id}
                   {:dataset_query (lib/query (mt/metadata-provider)
                                              (lib.metadata/table (mt/metadata-provider) (mt/id :venues)))}]
      (let [query {:database (mt/id)
                   :type     :query
                   :query    {:source-table (str "card__" card-id)}}]
        (mt/with-no-data-perms-for-all-users!
          (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
          (mt/with-test-user :rasta
            (is (not (mi/can-query? (t2/hydrate (t2/select-one :model/Database :id (mt/id)) :can_query)))
                "precondition: nothing grants query access to the database")
            (doseq [audited? [true false]]
              (is (some? (shared.content-store/query-for-export query audited?))))))
        (testing "but not without view-data access to the card's table, since the query processor needs it too"
          (mt/with-no-data-perms-for-all-users!
            (mt/with-test-user :rasta
              (is (not (mi/can-read? (t2/hydrate (t2/select-one :model/Database :id (mt/id)) :can_read)))
                  "precondition: the database is not even readable")
              (doseq [audited? [true false]]
                (is (nil? (shared.content-store/query-for-export query audited?)))))))))))

(deftest card-source-check-preprocesses-only-a-card-query-for-a-non-admin-test
  (testing "the query processor check on a saved question preprocesses only a query on a saved question,
            and only for a non-admin"
    (mt/with-temp [:model/Card {card-id :id}
                   {:dataset_query (lib/query (mt/metadata-provider)
                                              (lib.metadata/table (mt/metadata-provider) (mt/id :venues)))}]
      (let [query-on (fn [source-table]
                       {:database (mt/id) :type :query :query {:source-table source-table}})
            calls    (fn [user query]
                       (let [n    (atom 0)
                             orig (mt/original-fn #'qp.perms/check-query-permissions*)]
                         (mt/with-dynamic-fn-redefs [qp.perms/check-query-permissions*
                                                     (fn [q] (swap! n inc) (orig q))]
                           (mt/with-test-user user
                             (is (some? (:mp (shared.content-store/query-for-export query false)))
                                 "precondition: the query is cleared")))
                         @n))]
        (is (= 0 (calls :rasta (query-on (mt/id :venues)))))
        (is (= 1 (calls :rasta (query-on (str "card__" card-id)))))
        (is (= 0 (calls :crowberto (query-on (str "card__" card-id)))))))))

(deftest card-source-check-refuses-a-wrapped-refusal-test
  (testing "a permission refusal in the cause chain of the query processor's check is a refusal, not an unchecked query"
    (mt/with-temp [:model/Card {card-id :id}
                   {:dataset_query (lib/query (mt/metadata-provider)
                                              (lib.metadata/table (mt/metadata-provider) (mt/id :venues)))}]
      (let [query       {:database (mt/id) :type :query :query {:source-table (str "card__" card-id)}}
            normalized  (lib-be/normalize-query nil query {:strict? true})
            check-fails (fn [cause]
                          (fn [_] (throw (ex-info "Error preprocessing query" {:type :qp} cause))))]
        (mt/with-test-user :rasta
          (is (some? (:mp (shared.content-store/query-for-export query false)))
              "precondition: the query is cleared")
          (mt/with-dynamic-fn-redefs [qp.perms/check-query-permissions*
                                      (check-fails (ex-info "Denied" {:status-code 403}))]
            (is (false? (shared.content-store/card-sources-accessible? normalized)))
            (is (nil? (shared.content-store/query-for-export query false))))
          (testing "a wrapped error that is not a permission refusal is thrown, not read as a refusal"
            (mt/with-dynamic-fn-redefs [qp.perms/check-query-permissions*
                                        (check-fails (ex-info "boom" {:type :invalid-query}))]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Error preprocessing query"
                                    (shared.content-store/card-sources-accessible? normalized))))))))))

(deftest card-source-over-an-inactive-table-is-refused-test
  (testing "a query on a saved question over an inactive table is refused, not rendered unchecked: the query
            processor rejects the inactive table before it checks any permission"
    (mt/with-temp [:model/Card {card-id :id}
                   {:dataset_query (lib/query (mt/metadata-provider)
                                              (lib.metadata/table (mt/metadata-provider) (mt/id :venues)))}]
      (let [query {:database (mt/id)
                   :type     :query
                   :query    {:source-table (str "card__" card-id)
                              :filter       [:= [:field "NAME" {:base-type :type/Text}] "a filter value"]}}]
        (mt/with-no-data-perms-for-all-users!
          (mt/with-test-user :rasta
            (is (nil? (shared.content-store/query-for-export query false))
                "precondition: with the table active, a user with no data access is refused"))
          (mt/with-temp-vals-in-db :model/Table (mt/id :venues) {:active false}
            (testing "for a user with no data access"
              (mt/with-test-user :rasta
                (doseq [audited? [true false]]
                  (is (nil? (shared.content-store/query-for-export query audited?))))))
            (testing "and for a user with view-data access too, since no check clears the card's sources"
              (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
              (mt/with-test-user :rasta
                (doseq [audited? [true false]]
                  (is (nil? (shared.content-store/query-for-export query audited?))))))))))))

(deftest card-source-that-does-not-preprocess-renders-unchecked-test
  (testing "a query on a model whose source question is gone renders unchecked, not refused: preprocessing fails for a
            reason that is not a permission, as it does for an admin"
    (mt/with-temp [:model/Card {source-id :id} {:dataset_query (lib/query (mt/metadata-provider)
                                                                          (lib.metadata/table (mt/metadata-provider)
                                                                                              (mt/id :venues)))}
                   :model/Card {model-id :id} {:type          :model
                                               :dataset_query {:database (mt/id)
                                                               :type     :query
                                                               :query    {:source-table (str "card__" source-id)}}}]
      (let [query {:database (mt/id) :type :query :query {:source-table (str "card__" model-id)}}]
        (mt/with-test-user :rasta
          (is (some? (:mp (shared.content-store/query-for-export query false)))
              "precondition: the query is cleared while the source question exists"))
        (card/delete-cards! [source-id])
        (mt/with-test-user :crowberto
          (is (some? (:mp (shared.content-store/query-for-export query false)))
              "an admin skips the check and gets the query"))
        (mt/with-test-user :rasta
          (doseq [audited? [true false]]
            (let [export (shared.content-store/query-for-export query audited?)]
              (is (=? {:query map? :unchecked? true} export))
              (testing "a conversation query renders, rather than the withheld message"
                (is (string? (query-export/export->text export shared.content-store/default-store))))))
          (testing "the viewing context shows the query"
            (is (re-find #"(?m)^Query:"
                         (user-context/format-viewing-context {:user_is_viewing [{:type "adhoc" :query query}]})))))))))

(deftest card-source-refused-in-preprocessing-is-refused-test
  (testing "a preprocessing failure caused by a permission refusal is a refusal, not an unchecked query"
    (mt/with-temp [:model/Card {card-id :id}
                   {:dataset_query (lib/query (mt/metadata-provider)
                                              (lib.metadata/table (mt/metadata-provider) (mt/id :venues)))}]
      (let [query (fn [] {:database (mt/id) :type :query :query {:source-table (str "card__" card-id)}})
            fails (fn [cause]
                    (fn [_] (throw (ex-info "Error preprocessing query" {:type :qp :fn `fails} cause))))]
        (mt/with-test-user :rasta
          (mt/with-dynamic-fn-redefs [qp.preprocess/preprocess (fails (ex-info "Denied" {:status-code 403}))]
            (doseq [audited? [true false]]
              (is (nil? (shared.content-store/query-for-export (query) audited?)))))
          (testing "while one with any other cause renders unchecked"
            (mt/with-dynamic-fn-redefs [qp.preprocess/preprocess (fails (ex-info "boom" {:type :invalid-query}))]
              (doseq [audited? [true false]]
                (is (=? {:unchecked? true} (shared.content-store/query-for-export (query) audited?)))))))))))

;;; ============================================================
;;; default-store integration shape
;;; ============================================================

(deftest default-store-shape-test
  (testing "default-store satisfies the ContentStore protocol"
    (is (satisfies? protocol.mp/ContentStore shared.content-store/default-store)))
  (testing "default-store returns nil for nonsense entity-ids (gated on entity-id?)"
    ;; The underlying unchecked-app-db-content-store short-circuits non-NanoID strings to
    ;; nil; the wrapper passes that through. No DB hit, no read-check invoked.
    (is (nil? (protocol.mp/card-by-entity-id    shared.content-store/default-store "not-a-nanoid")))
    (is (nil? (protocol.mp/measure-by-entity-id shared.content-store/default-store "not-a-nanoid")))
    (is (nil? (protocol.mp/segment-by-entity-id shared.content-store/default-store "not-a-nanoid")))))

;;; ============================================================
;;; Card export through the default store
;;; ============================================================

(deftest export-card-entity-id-is-permission-gated-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection {collection-id :id} {}
                   :model/Card       {card-id :id, entity-id :entity_id}
                   {:collection_id collection-id
                    :database_id   (mt/id)
                    :dataset_query (lib/query (mt/metadata-provider)
                                              (lib.metadata/table (mt/metadata-provider) (mt/id :orders)))}]
      (let [store   (protocol.mp/export-store (lib-be/application-database-metadata-provider (mt/id))
                                              shared.content-store/default-store)
            export! #(get (serialization.resolve/entity-ids store :model/Card #{card-id}) card-id)]
        (testing "a user who can read the source Card gets its entity_id"
          (mt/with-current-user (mt/user->id :crowberto)
            (is (= entity-id (export!)))))
        (testing "a user who cannot read the source Card's collection does NOT get its entity_id"
          ;; The denial now surfaces as the store's own not-found error rather than a 403 —
          ;; the store collapses the two so the status cannot be used to probe for hidden cards.
          ;; What matters here is unchanged: the entity_id does not leak.
          (mt/with-current-user (mt/user->id :rasta)
            (try
              (let [result (export!)]
                (is (not= entity-id result)
                    "an unreadable card's entity_id must never be exported"))
              (catch clojure.lang.ExceptionInfo e
                (is (= 400 (:status-code (ex-data e))))
                (is (= :unknown-card-id (:error (ex-data e))))))))))))
