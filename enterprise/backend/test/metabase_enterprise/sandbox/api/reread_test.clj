(ns metabase-enterprise.sandbox.api.reread-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.models.params.field-values :as sandbox.field-values]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.queries.models.card :as card]
   [metabase.queries.test-util :as queries.tu]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- edit-question! [card-id changes]
  (mt/user-http-request :crowberto :put 200 (str "card/" card-id) changes))

(defn- copy! [card-id]
  (mt/user-http-request :crowberto :post 200 "mt/gtap/copy" {:card_ids [card-id]}))

(defn- reread!
  ([draft snapshot-ids]
   (reread! draft snapshot-ids 200))
  ([draft snapshot-ids status]
   (mt/user-http-request :crowberto :post status "mt/gtap/reread" {:query draft :snapshot_ids snapshot-ids})))

(defn- read-sandbox [sandbox-id]
  (mt/user-http-request :crowberto :get 200 (str "mt/gtap/" sandbox-id)))

(defn- states
  [sandbox-id group-id]
  (let [by-id    (:questions (read-sandbox sandbox-id))
        by-group (:questions (mt/user-http-request :crowberto :get 200 "mt/gtap"
                                                   :group_id group-id :table_id (mt/id :venues)))]
    (is (= by-id by-group))
    (into {} (map (juxt :id :state)) by-id)))

(defn- admin-count
  [query]
  (mt/with-test-user :crowberto
    (ffirst (mt/rows (qp/process-query (lib/aggregate (lib/query (mt/metadata-provider) query) (lib/count)))))))

(defn- do-with-nested-sandbox!
  "Calls `f` with the ids of a sandbox on Venues whose query is a copy of w, built on x, built on y (venues of price
  1)."
  [f]
  (mt/with-model-cleanup [:model/Card]
    (met/with-gtaps! {:gtaps {:venues {}}}
      (let [group-id   (:id &group)
            sandbox-id (t2/select-one-pk :model/Sandbox :group_id group-id :table_id (mt/id :venues))
            y          (met/create-question! (queries.tu/price-venues-query 1))
            x          (met/create-question! (queries.tu/card-query y))
            w          (met/create-question! (queries.tu/card-query x))
            {[w-copy] :questions, copy-ids :copy_ids} (copy! w)
            saved      (mt/user-http-request :crowberto :put 200 (str "mt/gtap/" sandbox-id)
                                             {:query (:query w-copy) :source_question_id w})]
        (f {:sandbox sandbox-id, :group group-id, :top (:card_id saved)
            :w w, :x x, :y y, :x-copy (copy-ids x), :y-copy (copy-ids y)
            :draft (:query (first (:questions saved)))})))))

(deftest snapshot-states-test
  (do-with-nested-sandbox!
   (fn [{:keys [sandbox group top w x y x-copy y-copy]}]
     (testing "a fresh sandbox's snapshots are current, and the top sandbox question has no state"
       (is (= {top nil, x-copy "current", y-copy "current"} (states sandbox group))))
     (testing "an edit of an unrelated question changes nothing"
       (edit-question! (met/create-question! (queries.tu/price-venues-query 1)) {:dataset_query (queries.tu/price-venues-query 2)})
       (is (= {top nil, x-copy "current", y-copy "current"} (states sandbox group))))
     (testing "an edit of the top sandbox question's own source question is never reported"
       (edit-question! w {:dataset_query (queries.tu/price-venues-query 2)})
       (is (= {top nil, x-copy "current", y-copy "current"} (states sandbox group))))
     (testing "an edit of a source question marks its snapshot changed, and only that one"
       (edit-question! y {:dataset_query (queries.tu/price-venues-query 2)})
       (is (= {top nil, x-copy "current", y-copy "changed"} (states sandbox group))))
     (testing "an archived source question"
       (edit-question! x {:archived true})
       (is (= {top nil, x-copy "archived", y-copy "changed"} (states sandbox group))))
     (testing "a deleted source question"
       (mt/user-http-request :crowberto :delete 204 (str "card/" y))
       (is (= {top nil, x-copy "archived", y-copy "deleted"} (states sandbox group))))
     (testing "the list read carries no state"
       (is (every? #(not (contains? % :state))
                   (mapcat :questions (mt/user-http-request :crowberto :get 200 "mt/gtap")))))
     (testing "reading the states leaves no copy behind and the rows alone"
       (is (= #{top x-copy y-copy} (met/sandbox-question-ids sandbox)))
       (is (= met/price-1-venues (met/venue-count)))))))

(deftest reads-write-nothing-test
  (do-with-nested-sandbox!
   (fn [{:keys [sandbox group top y x-copy y-copy]}]
     (edit-question! y {:dataset_query (queries.tu/price-venues-query 2)})
     (mt/with-dynamic-fn-redefs [card/create-cards! (fn [& _] (throw (ex-info "A read wrote a Card." {})))]
       (is (= {top nil, x-copy "current", y-copy "changed"} (states sandbox group)))
       (is (=? [{:id sandbox, :reason "changed"}]
               (mt/user-http-request :crowberto :get 200 "mt/gtap/downgrade")))))))

(defn- fingerprint []
  (mt/with-test-user :rasta
    (#'sandbox.field-values/field->sandbox-attributes-for-current-user {:table_id (mt/id :venues)})))

(deftest reread-nested-snapshot-test
  (do-with-nested-sandbox!
   (fn [{:keys [sandbox group top y x-copy y-copy draft]}]
     (edit-question! y {:dataset_query (queries.tu/price-venues-query 2)})
     (let [{:keys [replacements query added dropped questions]} (reread! draft [y-copy])
           y-fresh (get replacements y-copy)
           x-fresh (get replacements x-copy)]
       (testing "the snapshot and the snapshot above it are replaced by new copies"
         (is (= #{y-copy x-copy} (set (keys replacements))))
         (is (= #{y-fresh x-fresh} (set (map :id questions))))
         (is (=? {:source_question_id y :question_ids []} (some #(when (= y-fresh (:id %)) %) questions)))
         (is (=? {:question_ids [y-fresh]} (some #(when (= x-fresh (:id %)) %) questions))))
       (testing "a re-read that changes no reference adds and drops nothing"
         (is (= [] added))
         (is (= [] dropped)))
       (testing "the draft runs and gives the rows of the changed original"
         (is (= met/price-2-venues (admin-count query))))
       (testing "the draft, never saved, leaves the stored sandbox questions and the sandboxed user's rows alone"
         (is (= #{top x-copy y-copy} (met/sandbox-question-ids sandbox)))
         (is (= {top nil, x-copy "current", y-copy "changed"} (states sandbox group)))
         (is (= met/price-1-venues (met/venue-count))))
       (testing "after the save, the old snapshots are gone and the rows change"
         (mt/user-http-request :crowberto :put 200 (str "mt/gtap/" sandbox) {:query query})
         (is (= #{top x-fresh y-fresh} (met/sandbox-question-ids sandbox)))
         (is (= {top nil, x-fresh "current", y-fresh "current"} (states sandbox group)))
         (is (= met/price-2-venues (met/venue-count))))))))

(deftest saved-reread-changes-fingerprint-test
  (mt/with-premium-features #{:sandboxes}
    (mt/with-model-cleanup [:model/Sandbox :model/Card :model/PermissionsGroup]
      (let [group-id   (t2/insert-returning-pk! :model/PermissionsGroup {:name (mt/random-name)})
            _          (t2/insert! :model/PermissionsGroupMembership {:group_id group-id :user_id (mt/user->id :rasta)})
            sandbox-id (t2/insert-returning-pk! :model/Sandbox {:group_id group-id :table_id (mt/id :venues)})
            y          (met/create-question! (queries.tu/price-venues-query 1))
            x          (met/create-question! (queries.tu/card-query y))
            {[x-copy] :questions, copy-ids :copy_ids} (copy! x)
            saved      (mt/user-http-request :crowberto :put 200 (str "mt/gtap/" sandbox-id)
                                             {:query (queries.tu/card-query (:id x-copy))})
            _          (met/backdate-top-question! sandbox-id)
            before     (fingerprint)]
        (edit-question! y {:dataset_query (queries.tu/price-venues-query 2)})
        (let [{:keys [query]} (reread! (:query (first (:questions saved))) [(copy-ids y)])]
          (mt/user-http-request :crowberto :put 200 (str "mt/gtap/" sandbox-id) {:query query})
          (let [after (fingerprint)]
            (testing "the top sandbox question stays, and its updated_at changes"
              (is (= (first before) (first after)))
              (is (not= (second before) (second after))))))))))

(deftest reread-reports-added-and-dropped-test
  (do-with-nested-sandbox!
   (fn [{:keys [sandbox group top x x-copy y-copy draft]}]
     (let [v (met/create-question! (queries.tu/price-venues-query 2))]
       (edit-question! x {:dataset_query (queries.tu/card-query v)})
       (is (= {top nil, x-copy "changed", y-copy "current"} (states sandbox group)))
       (testing "re-reading all changed snapshots: the original now reads v instead of y"
         (let [changed (keep (fn [[id state]] (when (= "changed" state) id)) (states sandbox group))
               {:keys [replacements query added dropped questions]} (reread! draft changed)
               x-fresh (get replacements x-copy)
               v-copy  (some #(when (= v (:source_question_id %)) (:id %)) questions)]
           (is (= {x-copy x-fresh} replacements))
           (is (= #{x-fresh v-copy} (set (map :id questions))))
           (is (= [v-copy] added))
           (is (= [y-copy] dropped))
           (is (= met/price-2-venues (admin-count query)))
           (testing "nothing stored changes before the save"
             (is (= #{top x-copy y-copy} (met/sandbox-question-ids sandbox)))
             (is (= met/price-1-venues (met/venue-count))))
           (testing "the save keeps what the draft reaches and deletes the dropped snapshot"
             (mt/user-http-request :crowberto :put 200 (str "mt/gtap/" sandbox) {:query query})
             (is (= #{top x-fresh v-copy} (met/sandbox-question-ids sandbox)))
             (is (not (t2/exists? :model/Card :id y-copy)))
             (is (= met/price-2-venues (met/venue-count))))))))))

(deftest reread-repoints-draft-at-copied-questions-test
  (testing "a draft that reads a saved question which the re-read copies comes back reading the copy"
    (do-with-nested-sandbox!
     (fn [{:keys [sandbox x x-copy y-copy draft]}]
       (let [v     (met/create-question! (queries.tu/price-venues-query 1))
             mp    (mt/metadata-provider)
             draft (lib/join (lib/query mp draft)
                             (lib/join-clause (lib.metadata/card mp v)
                                              [(lib/= (lib.metadata/field mp (mt/id :venues :id))
                                                      (lib.metadata/field mp (mt/id :venues :id)))]))]
         (edit-question! x {:dataset_query (queries.tu/card-query v)})
         (let [{:keys [replacements query added dropped questions]} (reread! draft [x-copy])
               v-copy (some #(when (= v (:source_question_id %)) (:id %)) questions)]
           (is (= #{(get replacements x-copy) v-copy} (set (lib/all-source-card-ids (lib/query mp query)))))
           (testing "the copy of the question the draft read directly counts as added"
             (is (= [v-copy] added))
             (is (= [y-copy] dropped)))
           (testing "and is a draft a write accepts"
             (mt/user-http-request :crowberto :put 200 (str "mt/gtap/" sandbox) {:query query})
             (is (= met/price-1-venues (met/venue-count))))))))))

(deftest reread-refusals-test
  (do-with-nested-sandbox!
   (fn [{:keys [sandbox top x y x-copy y-copy draft]}]
     (let [stored (met/sandbox-question-ids sandbox)
           newest #(t2/select-one-pk :model/Card {:order-by [[:id :desc]]})
           before (newest)]
       (testing "a re-read needs the draft query and a snapshot to re-read"
         (is (= "value must be a valid MBQL query." (reread! nil [y-copy] 400)))
         (is (=? {:errors {:snapshot_ids some?}} (reread! draft [] 400))))
       (testing "the top sandbox question, or a question the draft does not read, is not a snapshot to re-read"
         (is (=? {:error-code "not-a-snapshot"} (reread! draft [top] 400)))
         (is (=? {:error-code "not-a-snapshot"} (reread! draft [x] 400))))
       (testing "an archived source question cannot be re-read"
         (edit-question! x {:archived true})
         (is (=? {:error-code "source-question-archived"} (reread! draft [x-copy] 400))))
       (testing "a deleted source question cannot be re-read"
         (mt/user-http-request :crowberto :delete 204 (str "card/" y))
         (is (=? {:error-code "source-question-deleted"} (reread! draft [y-copy] 400))))
       (testing "a refused re-read makes no copy and changes nothing stored"
         (is (= before (newest)))
         (is (= stored (met/sandbox-question-ids sandbox)))
         (is (= met/price-1-venues (met/venue-count))))))))

(deftest snapshot-whose-source-cannot-be-copied-test
  (do-with-nested-sandbox!
   (fn [{:keys [sandbox group top y x-copy y-copy draft]}]
     (let [v (met/create-question! (queries.tu/price-venues-query 2))]
       (edit-question! y {:dataset_query (queries.tu/card-query v)})
       (mt/user-http-request :crowberto :delete 204 (str "card/" v))
       (testing "a source question that cannot be copied now is changed, with the reason, and so is each snapshot
                 whose source question reads it, as a fresh copy is deep"
         (let [questions (:questions (read-sandbox sandbox))]
           (is (= {top nil, x-copy "changed", y-copy "changed"} (states sandbox group)))
           (is (=? [{:id top, :state nil}
                    {:id x-copy, :reread_error {:error_code "missing-question" :message string?}}
                    {:id y-copy, :reread_error {:error_code "missing-question" :message string?}}]
                   questions))
           (is (not (contains? (first questions) :reread_error)))))
       (testing "re-reading it gives the reason"
         (is (=? {:error-code "missing-question"} (reread! draft [y-copy] 400))))))))
