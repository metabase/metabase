(ns metabase.documents.api.document-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.documents.api.document-test]}}}}}}
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.documents.api.document :as api.document]
   [metabase.documents.models.document :as m.document]
   [metabase.documents.prose-mirror :as prose-mirror]
   [metabase.documents.test-util :as documents.test-util]
   [metabase.events.core :as events]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.public-sharing.test-util :as public-sharing.test-util]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util :as tu]
   [metabase.util :as u]
   [metabase.util.malli.fn :as mu.fn]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users :test-users-personal-collections))

(deftest post-document-basic-creation-test
  (testing "POST /api/document/ - basic document creation"
    (mt/with-model-cleanup [:model/Document]
      (let [result (mt/user-http-request :crowberto
                                         :post 200 "document/" {:name "Document 1"
                                                                :document (documents.test-util/text->prose-mirror-ast "Doc 1")})
            document-row (t2/select-one :model/Document :id (:id result))]
        (is (partial= {:name "Document 1" :document (documents.test-util/text->prose-mirror-ast "Doc 1")} result))
        (is (pos? (:id result)))
        (is (partial= {:name "Document 1" :document (documents.test-util/text->prose-mirror-ast "Doc 1")} document-row))))))

(deftest post-document-creation-non-blank-name-test
  (testing "POST /api/document/ - basic document creation"
    (mt/with-model-cleanup [:model/Document]
      (is (=? {:errors {:name "value must be a non-blank string between 1 and 254 characters."}}
              (mt/user-http-request :crowberto
                                    :post 400 "document/" {:name ""
                                                           :document (documents.test-util/text->prose-mirror-ast "Doc 1")}))))))

(deftest post-document-creation-long-name-test
  (testing "POST /api/document/id - basic document update"
    (is (=? {:errors {:name "value must be a non-blank string between 1 and 254 characters."}}
            (mt/user-http-request :crowberto
                                  :post 400 "document"
                                  {:name (apply str (repeat 255 "c"))
                                   :document (documents.test-util/text->prose-mirror-ast "Doc 1")})))))

(deftest put-document-basic-update-test
  (testing "PUT /api/document/id - basic document update"
    (mt/with-temp [:model/Document {document-id :id} {:name "Test Document"
                                                      :document (documents.test-util/text->prose-mirror-ast "Initial Doc")}]
      (let [result (mt/user-http-request :crowberto
                                         :put 200 (format "document/%s" document-id) {:name "Document 2" :document (documents.test-util/text->prose-mirror-ast "Doc 2")})]
        (is (partial= {:name "Document 2"
                       :document (documents.test-util/text->prose-mirror-ast "Doc 2")} result))))))

(deftest put-document-update-non-blank-name-test
  (testing "PUT /api/document/id - basic document update"
    (mt/with-temp [:model/Document {document-id :id} {:name "Test Document"
                                                      :document (documents.test-util/text->prose-mirror-ast "Initial Doc")}]
      (is (=? {:errors {:name "value must be a non-blank string between 1 and 254 characters."}}
              (mt/user-http-request :crowberto
                                    :put 400 (format "document/%s" document-id)
                                    {:name ""
                                     :document (documents.test-util/text->prose-mirror-ast "Doc 1")}))))))

(deftest put-document-update-long-name-test
  (testing "PUT /api/document/id - basic document update"
    (mt/with-temp [:model/Document {document-id :id} {:name "Test Document"
                                                      :document (documents.test-util/text->prose-mirror-ast "Initial Doc")}]
      (is (=? {:errors {:name "value must be a non-blank string between 1 and 254 characters."}}
              (mt/user-http-request :crowberto
                                    :put 400 (format "document/%s" document-id)
                                    {:name (apply str (repeat 255 "c"))
                                     :document (documents.test-util/text->prose-mirror-ast "Doc 1")}))))))

(deftest put-document-nonexistent-document-test
  (testing "PUT /api/document/id - should return 404 for non-existent document"
    (mt/user-http-request :crowberto
                          :put 404 "document/99999" {:name "Non-existent Document" :document (documents.test-util/text->prose-mirror-ast "Doc")})))

(deftest put-document-with-no-perms-test
  (mt/with-temp [:model/Collection {coll-id :id} {}
                 :model/Document {document-id :id} {:collection_id coll-id
                                                    :name "Test Document"
                                                    :document (documents.test-util/text->prose-mirror-ast "Doc 1")}]
    (mt/with-non-admin-groups-no-collection-perms coll-id
      (mt/user-http-request :rasta :put 403 (str "document/" document-id)
                            {:name "Meow"}))))

(deftest put-document-archived-test
  (testing "PUT /api/document/:id - cannot update archived document"
    (mt/with-temp [:model/Document {doc-id :id} {:name "Test Document"
                                                 :document (documents.test-util/text->prose-mirror-ast "Initial")
                                                 :archived true}]
      (testing "editing archived document returns 404"
        (is (= "The object has been archived."
               (:message (mt/user-http-request :crowberto
                                               :put 404 (format "document/%s" doc-id)
                                               {:name "Updated Name"}))))))))

(deftest post-document-with-no-perms-test
  (mt/with-temp [:model/Collection {coll-id :id} {}]
    (mt/with-non-admin-groups-no-collection-perms coll-id
      (mt/user-http-request :rasta :post 403 "document/"
                            {:name "Foo"
                             :document (documents.test-util/text->prose-mirror-ast "Bar")
                             :collection_id coll-id}))))

(deftest get-document-test
  (testing "GET /api/document/id"
    (mt/with-temp [:model/Document {document-id :id} {:name "Test Document"
                                                      :document (documents.test-util/text->prose-mirror-ast "Doc 1")}]
      (testing "should get the document"
        (let [result (mt/user-http-request :crowberto
                                           :get 200 (format "document/%s" document-id))]
          (is (partial= {:name "Test Document"
                         :document (documents.test-util/text->prose-mirror-ast "Doc 1")} result))
          result))
      (testing "should return 404 for non-existent document"
        (mt/user-http-request :crowberto
                              :get 404 "document/99999")))))

(deftest get-document-runs-content-gate-once-test
  (testing "one GET /api/document/:id adjudicates the document's content once"
    (mt/with-model-cleanup [:model/Collection]
      (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Document   {document-id :id} {:name          "Test Document"
                                                            :collection_id coll-id
                                                            :document      (documents.test-util/text->prose-mirror-ast "Doc 1")}]
          (let [gate  @#'m.document/doc-content-visibility-fn
                orig  @gate
                calls (atom 0)]
            (try
              (reset! gate (fn [_docs] (fn [_doc] (swap! calls inc) true)))
              (mt/user-http-request :rasta :get 200 (format "document/%s" document-id))
              (is (= 1 @calls))
              (finally
                (reset! gate orig)))))))))

(defn- recent-view
  "The RecentViews row, if any, for `user-id` viewing document `document-id`. Document reads record a recent
  view (asynchronously via grouper, so these tests force synchronous batching), giving us a reliable signal
  of whether a request counted as a view."
  [user-id document-id]
  (t2/select-one :model/RecentViews
                 :user_id user-id
                 :model "document"
                 :model_id document-id))

(deftest get-document-records-view-test
  (testing "GET /api/document/:id records the read as a recent view"
    (mt/with-temporary-setting-values [synchronous-batch-updates true]
      (mt/with-temp [:model/Document {document-id :id} {:name "Test Document"
                                                        :document (documents.test-util/text->prose-mirror-ast "Doc 1")}]
        (is (nil? (recent-view (mt/user->id :crowberto) document-id))
            "no recent view should exist before reading")
        (mt/user-http-request :crowberto :get 200 (format "document/%s" document-id))
        (is (some? (recent-view (mt/user->id :crowberto) document-id))
            "reading a document should record a recent view")))))

(deftest post-document-records-a-recent-view-test
  (testing "POST /api/document should record a recent view so the creator finds the document in recents (UXW-1786)"
    ;; The command palette surfaces a freshly created document only through recents, and the only thing that
    ;; writes that row is the `:event/document-read` handler. Creating is arguably not reading, but the two are
    ;; carried by one event: suppressing it to keep view counts honest silently drops the document out of the
    ;; palette. Pinned here because the only other guard is an e2e spec (onboarding/command-palette.cy.spec.js),
    ;; which reports an empty palette without saying why.
    (mt/with-temporary-setting-values [synchronous-batch-updates true]
      (mt/with-model-cleanup [:model/Document]
        (let [document (mt/user-http-request :crowberto
                                             :post 200 "document/"
                                             {:name "Test Document"
                                              :document (documents.test-util/text->prose-mirror-ast "Doc 1")})]
          (is (some? (recent-view (mt/user->id :crowberto) (:id document)))
              "creating a document should record a recent view"))))))

(deftest put-document-does-not-record-view-test
  (testing "PUT /api/document/:id should not record a view (saving is not a read)"
    (mt/with-temporary-setting-values [synchronous-batch-updates true]
      (mt/with-temp [:model/Document {document-id :id} {:name "Test Document"
                                                        :document (documents.test-util/text->prose-mirror-ast "Initial Doc")}]
        (mt/user-http-request :crowberto
                              :put 200 (format "document/%s" document-id)
                              {:name "Updated" :document (documents.test-util/text->prose-mirror-ast "Updated Doc")})
        (is (nil? (recent-view (mt/user->id :crowberto) document-id))
            "saving a document should not record a recent view")))))

(deftest get-documents-test
  (testing "GET /api/document"
    (mt/with-temp [:model/Document _ {:name "Document 1"
                                      :document (documents.test-util/text->prose-mirror-ast "Initial Doc 1")}
                   :model/Document _ {:name "Document 2"
                                      :document (documents.test-util/text->prose-mirror-ast "Initial Doc 2")}]
      (testing "should get existing documents"
        (let [result (:items (mt/user-http-request :crowberto
                                                   :get 200 "document/"))]
          (is (set/subset? #{"Document 1" "Document 2"} (set (map :name result))))
          (is (set/subset? #{(documents.test-util/text->prose-mirror-ast "Initial Doc 1") (documents.test-util/text->prose-mirror-ast "Initial Doc 2")} (set (map :document result))))
          result))))
  (testing "should return 404 for non-existent document"
    (mt/user-http-request :crowberto
                          :get 404 "document/99999")))

(deftest copy-document-test
  (testing "POST /api/document/:id/copy"
    (mt/with-model-cleanup [:model/Document :model/Card]
      (mt/with-temp [:model/Collection {coll-id :id} {}
                     :model/Document {doc-id :id} {:name "Source Document"
                                                   :content_type prose-mirror/prose-mirror-content-type}
                     :model/Card {card-1-id :id} {:name "Card 1"
                                                  :document_id doc-id
                                                  :collection_id coll-id
                                                  :dataset_query (mt/mbql-query venues)
                                                  :archived false}
                     :model/Card {card-2-id :id} {:name "Card 2"
                                                  :document_id doc-id
                                                  :collection_id coll-id
                                                  :dataset_query (mt/mbql-query users)
                                                  :archived false}
                     :model/Card {archived-card-id :id} {:name "Archived Card"
                                                         :document_id doc-id
                                                         :collection_id coll-id
                                                         :dataset_query (mt/mbql-query venues)
                                                         :archived true}]
        ;; Ensure the source document embeds the cards we expect to be copied (and one archived card that should not).
        (t2/update! :model/Document :id doc-id
                    {:document {:type "doc"
                                :content [{:type "cardEmbed" :attrs {:id card-1-id :name nil}}
                                          {:type "paragraph"}
                                          {:type "cardEmbed" :attrs {:id card-2-id :name nil}}
                                          {:type "cardEmbed" :attrs {:id archived-card-id :name nil}}]}})
        (let [copied (mt/user-http-request :crowberto :post 200
                                           (format "document/%d/copy" doc-id)
                                           {:name "Copied Document"
                                            :collection_id coll-id})]
          (testing "creates a new document row"
            (is (pos? (:id copied)))
            (is (not= doc-id (:id copied)))
            (is (= "Copied Document" (:name copied)))
            (is (= coll-id (:collection_id copied))))
          (testing "copies cards onto the new document"
            (let [new-cards (t2/select :model/Card :document_id (:id copied))]
              (is (= 3 (count new-cards)))
              (is (every? #(not (contains? #{card-1-id card-2-id archived-card-id} (:id %))) new-cards))))
          (testing "updates embedded card IDs in the copied document AST for all copied cards"
            (let [new-cards-by-name (into {} (map (juxt :name :id)) (t2/select :model/Card :document_id (:id copied)))
                  embedded-ids      (keep #(get-in % [:attrs :id]) (get-in copied [:document :content]))]
              (is (contains? (set embedded-ids) (get new-cards-by-name "Card 1")))
              (is (contains? (set embedded-ids) (get new-cards-by-name "Card 2")))
              (is (contains? (set embedded-ids) (get new-cards-by-name "Archived Card"))))))))))

(defn- copy-statement-count!
  "The number of app DB statements of copying a Document with `n` cards, the first `n-archived` of them archived, as
  `user`."
  [user n n-archived]
  (let [mp         (mt/metadata-provider)
        query      (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        collection (collection/user->personal-collection (mt/user->id user))]
    (mt/with-temp [:model/Document {doc-id :id} {:name         "Source Document"
                                                 :collection_id (:id collection)
                                                 :content_type prose-mirror/prose-mirror-content-type}]
      (doseq [i (range n)]
        (t2/insert! :model/Card {:name                   (str "Card " i)
                                 :type                   :question
                                 :document_id            doc-id
                                 :collection_id          (:id collection)
                                 :creator_id             (mt/user->id user)
                                 :database_id            (mt/id)
                                 :dataset_query          query
                                 :display                "table"
                                 :visualization_settings {}
                                 :archived               (< i n-archived)
                                 :archived_directly      (< i n-archived)}))
      (events.tu/real-statement-count!
       #(mt/user-http-request user :post 200 (format "document/%d/copy" doc-id)
                              {:collection_id (:id collection)})))))

(deftest copy-document-statement-count-test
  (testing "POST /api/document/:id/copy costs the same number of statements for more cards, archived or not"
    (mt/with-model-cleanup [:model/Document :model/Card]
      (doseq [user [:crowberto :rasta]]
        (copy-statement-count! user 2 1)
        (testing (str "as " (name user))
          (is (= (copy-statement-count! user 3 1)
                 (copy-statement-count! user 9 7)))
          (is (= (copy-statement-count! user 3 0)
                 (copy-statement-count! user 9 0))))))))

(deftest copy-document-keeps-cards-and-archived-state-test
  (testing "POST /api/document/:id/copy copies every card in order with its archived state"
    (mt/with-model-cleanup [:model/Document :model/Card]
      (mt/with-temp [:model/Document {doc-id :id} {:name "Source Document"
                                                   :content_type prose-mirror/prose-mirror-content-type}
                     :model/Card {live-id :id} {:name "Live" :document_id doc-id
                                                :dataset_query (let [mp (mt/metadata-provider)]
                                                                 (lib/query mp (lib.metadata/table mp (mt/id :venues))))}
                     :model/Card {gone-id :id} {:name "Gone" :document_id doc-id
                                                :dataset_query (let [mp (mt/metadata-provider)]
                                                                 (lib/query mp (lib.metadata/table mp (mt/id :users))))
                                                :archived true :archived_directly true}]
        (let [copied (mt/user-http-request :crowberto :post 200 (format "document/%d/copy" doc-id) {})
              by-name (m/index-by :name (t2/select :model/Card :document_id (:id copied)))]
          (is (= #{"Live" "Gone"} (set (keys by-name))))
          (is (=? {:archived false :archived_directly false} (get by-name "Live")))
          (is (=? {:archived true :archived_directly true} (get by-name "Gone")))
          (is (not-any? #{live-id gone-id} (map :id (vals by-name)))))))))

(deftest copy-document-permissions-test
  (testing "POST /api/document/:id/copy - permission checks"
    (mt/with-model-cleanup [:model/Document]
      (testing "fails with 403 when user cannot read the source document"
        (mt/with-temp [:model/Collection {restricted-col :id} {}
                       :model/Document {doc-id :id} {:name "Restricted Source Doc"
                                                     :collection_id restricted-col
                                                     :document (documents.test-util/text->prose-mirror-ast "restricted")}]
          (mt/with-non-admin-groups-no-collection-perms restricted-col
            (mt/user-http-request :rasta :post 403
                                  (format "document/%d/copy" doc-id)
                                  {:name "Should Not Copy"}))))
      (testing "fails with 403 when user cannot create the new document in destination collection"
        (mt/with-temp [:model/Collection {allowed-col :id} {}
                       :model/Collection {restricted-dest-col :id} {}
                       :model/Document {doc-id :id} {:name "Source Doc"
                                                     :collection_id allowed-col
                                                     :document (documents.test-util/text->prose-mirror-ast "source")}]
          ;; Ensure the user can read the source document, but cannot write to the destination collection.
          (mt/with-non-admin-groups-no-collection-perms restricted-dest-col
            (mt/user-http-request :rasta :post 403
                                  (format "document/%d/copy" doc-id)
                                  {:name "Should Not Copy"
                                   :collection_id restricted-dest-col})))))))

(deftest copy-document-nonexistent-document-test
  (testing "POST /api/document/:id/copy - non-existent source document returns 404"
    (is (= "Not found."
           (mt/user-http-request :crowberto :post 404
                                 (format "document/%d/copy" Integer/MAX_VALUE)
                                 {:name "Copy"})))))

(deftest copy-document-read-checks-foreign-cards-test
  (testing "POST /api/document/:id/copy read-checks every card it copies, so a card the caller cannot read is not
            laundered into an owned copy"
    (mt/with-model-cleanup [:model/Document :model/Card]
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {readable-coll :id} {}
                       :model/Collection {secret-coll :id} {}
                       :model/Document {doc-id :id} {:name "Source"
                                                     :collection_id readable-coll
                                                     :content_type prose-mirror/prose-mirror-content-type
                                                     :document {:type "doc" :content []}}
                       ;; The card belongs to the document by FK, but lives in a collection the caller cannot read and
                       ;; is no longer embedded in the document body.
                       :model/Card {secret-card :id} {:name "Secret"
                                                      :document_id doc-id
                                                      :collection_id secret-coll
                                                      :dataset_query (mt/mbql-query venues)}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) readable-coll)
          (testing "the caller can read the source document but not the foreign card"
            (is (mt/user-http-request :rasta :get 200 (format "document/%d" doc-id)))
            (mt/user-http-request :rasta :get 403 (format "card/%d" secret-card)))
          (testing "copy refuses to duplicate the unreadable card and commits no copy"
            (mt/user-http-request :rasta :post 403 (format "document/%d/copy" doc-id)
                                  {:name "Copy" :collection_id readable-coll})
            ;; only the original card remains — no laundered duplicate was committed
            (is (= [secret-card] (map :id (t2/select :model/Card :name "Secret"))))))))))

(deftest document-card-parameter-field-permissions-test
  (testing "POST /api/document enforces the same parameter-target data-permission check POST /api/card enforces"
    ;; mu.fn/*enforce* false reproduces a production JAR where mu/defn :- schemas are not compiled in, so the guard
    ;; under test must be a plain runtime call that still fires here.
    (binding [mu.fn/*enforce* false]
      (mt/with-model-cleanup [:model/Document :model/Card]
        (mt/with-non-admin-groups-no-root-collection-perms
          (mt/with-temp [:model/Collection {coll-id :id} {}]
            (perms/grant-collection-readwrite-permissions! (perms/all-users-group) coll-id)
            (mt/with-no-data-perms-for-all-users!
              (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
              (perms/set-table-permission! (perms/all-users-group) (mt/id :categories) :perms/create-queries :query-builder)
              ;; deliberately NOT granting create-queries on VENUES, the table the parameter target names
              (let [card-body {:name "c" :display "table" :visualization_settings {}
                               :dataset_query (mt/mbql-query categories)
                               :parameters [{:id "pid" :name "p" :slug "p" :type "category"
                                             :target [:dimension [:field (mt/id :venues :name) nil]]}]}]
                (testing "the Card endpoint refuses it — the control"
                  (is (= "You must have data permissions to add a parameter referencing this Field."
                         (mt/user-http-request :rasta :post 403 "card"
                                               (assoc card-body :collection_id coll-id)))))
                (testing "the Document endpoint must refuse it too"
                  (mt/user-http-request :rasta :post 403 "document/"
                                        {:name "d"
                                         :collection_id coll-id
                                         :document {:type "doc" :content []}
                                         :cards {"-1" card-body}}))
                (testing "no Card carrying that target may exist afterwards"
                  (is (empty? (t2/select :model/Card :collection_id coll-id))))))))))))

(deftest document-draft-card-inherits-source-card-timeline-visibility-test
  (testing "a draft card forked from a saved card inherits the source card's timeline selection"
    (mt/with-model-cleanup [:model/Document :model/Card]
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {coll-id :id}       {}
                       :model/Collection {restricted-id :id} {}
                       :model/Timeline   private-timeline    {:collection_id restricted-id}
                       :model/Timeline   private-timeline-2  {:collection_id restricted-id}
                       :model/Card       source              {:collection_id          coll-id
                                                              :display                :line
                                                              :dataset_query          (mt/mbql-query venues)
                                                              :visualization_settings {:timeline.selected_timeline_ids
                                                                                       [(:id private-timeline)]}}
                       :model/Card       unreadable-source   {:collection_id          restricted-id
                                                              :display                :line
                                                              :dataset_query          (mt/mbql-query venues)
                                                              :visualization_settings {:timeline.selected_timeline_ids
                                                                                       [(:id private-timeline)]}}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) coll-id)
          (let [draft     (-> source
                              (select-keys [:dataset_query :visualization_settings])
                              (assoc :name "Draft" :display "bar"))
                save-doc! (fn [status card]
                            (mt/user-http-request :rasta :post status "document/"
                                                  {:name          "d"
                                                   :collection_id coll-id
                                                   :document      {:type "doc" :content []}
                                                   :cards         {"-1" card}}))]
            (testing "with the source card id the draft saves with the inherited timeline selection"
              (let [doc-id (:id (save-doc! 200 (assoc draft :source_card_id (:id source))))]
                (is (=? {:display                :bar
                         :visualization_settings {:timeline.selected_timeline_ids [(:id private-timeline)]}}
                        (t2/select-one :model/Card :document_id doc-id)))))
            (t2/delete! :model/Card :name "Draft")
            (testing "without the source card id the unreadable timeline is refused"
              (save-doc! 403 draft))
            (testing "a newly added unreadable timeline is still refused"
              (save-doc! 403 (-> draft
                                 (assoc :source_card_id (:id source))
                                 (assoc-in [:visualization_settings :timeline.selected_timeline_ids]
                                           [(:id private-timeline) (:id private-timeline-2)]))))
            (testing "a source card the user cannot read is refused"
              (save-doc! 403 (assoc draft :source_card_id (:id unreadable-source))))
            (testing "no draft card exists after the refused saves"
              (is (empty? (t2/select :model/Card :name "Draft"))))))))))

(deftest copy-document-archived-document-test
  (testing "POST /api/document/:id/copy - archived source document returns 404"
    (mt/with-temp [:model/Document {doc-id :id} {:name "Archived Document"
                                                 :document (documents.test-util/text->prose-mirror-ast "archived")
                                                 :archived true}]
      (is (= "Not found."
             (mt/user-http-request :crowberto :post 404
                                   (format "document/%d/copy" doc-id)
                                   {:name "Copy"}))))))

(deftest document-collection-sync-integration-test
  (testing "End-to-end collection synchronization through API"
    (mt/with-temp [:model/Collection {old-collection-id :id} {:name "Old Collection"}
                   :model/Collection {new-collection-id :id} {:name "New Collection"}
                   :model/Document {document-id :id} {:collection_id old-collection-id
                                                      :name "Integration Test Document"
                                                      :document (documents.test-util/text->prose-mirror-ast "Integration test doc")}]
      ;; Create cards associated with the document
      (mt/with-temp [:model/Card {card1-id :id} {:name "Integration Card 1"
                                                 :document_id document-id
                                                 :collection_id old-collection-id
                                                 :dataset_query (mt/mbql-query venues)}
                     :model/Card {card2-id :id} {:name "Integration Card 2"
                                                 :document_id document-id
                                                 :collection_id old-collection-id
                                                 :dataset_query (mt/mbql-query venues)}
                     ;; This card should NOT be affected (different type)
                     :model/Card {other-card-id :id} {:name "Other Card"
                                                      :type :question
                                                      :collection_id old-collection-id
                                                      :dataset_query (mt/mbql-query venues)}]
        (testing "PUT /api/document/:id with collection change syncs cards"
          ;; Update document through API to move to new collection
          (let [response (mt/user-http-request :crowberto
                                               :put 200 (format "document/%s" document-id)
                                               {:collection_id new-collection-id})]
            (is (= new-collection-id (:collection_id response)))
            ;; Verify document was moved
            (is (= new-collection-id (:collection_id (t2/select-one :model/Document :id document-id))))
            ;; Verify associated cards were moved
            (is (= new-collection-id (:collection_id (t2/select-one :model/Card :id card1-id))))
            (is (= new-collection-id (:collection_id (t2/select-one :model/Card :id card2-id))))
            ;; Verify other card was NOT moved
            (is (= old-collection-id (:collection_id (t2/select-one :model/Card :id other-card-id))))))
        (testing "Moving to root collection (nil) works"
          (let [response (mt/user-http-request :crowberto
                                               :put 200 (format "document/%s" document-id)
                                               {:collection_id nil})]
            (is (nil? (:collection_id response)))
            ;; Verify all associated cards moved to root
            (is (nil? (:collection_id (t2/select-one :model/Card :id card1-id))))
            (is (nil? (:collection_id (t2/select-one :model/Card :id card2-id))))
            ;; Other card should still be in old collection
            (is (= old-collection-id (:collection_id (t2/select-one :model/Card :id other-card-id))))))))))

(deftest api-permission-edge-cases-test
  (testing "API permission validation edge cases"
    (mt/with-temp [:model/User {user-id :id} {:first_name "Test" :last_name "User" :email "test@integration.com"}
                   :model/Collection {collection1-id :id} {:name "Permission Collection 1"}
                   :model/Collection {collection2-id :id} {:name "Permission Collection 2"}
                   :model/Document {document-id :id} {:collection_id collection1-id
                                                      :name "Permission Test Document"
                                                      :document (documents.test-util/text->prose-mirror-ast "Permission test doc")}]
      ;; Create cards in the original collection
      (mt/with-temp [:model/Card {card-id :id} {:name "Permission Test Card"
                                                :document_id document-id
                                                :collection_id collection1-id
                                                :dataset_query (mt/mbql-query venues)}]
        (testing "regular user without permissions cannot move document"
          ;; Should fail with 403
          (mt/with-non-admin-groups-no-collection-perms collection1-id
            (mt/with-non-admin-groups-no-collection-perms collection2-id
              (mt/user-http-request user-id
                                    :put 403 (format "document/%s" document-id)
                                    {:collection_id collection2-id})
              ;; Verify nothing changed
              (is (= collection1-id (:collection_id (t2/select-one :model/Document :id document-id))))
              (is (= collection1-id (:collection_id (t2/select-one :model/Card :id card-id)))))))
        (testing "regular user without source permissions cannot move document"
          ;; Should fail with 403
          (mt/with-non-admin-groups-no-collection-perms collection1-id
            (mt/user-http-request user-id
                                  :put 403 (format "document/%s" document-id)
                                  {:collection_id collection2-id})
            ;; Verify nothing changed
            (is (= collection1-id (:collection_id (t2/select-one :model/Document :id document-id))))
            (is (= collection1-id (:collection_id (t2/select-one :model/Card :id card-id))))))
        (testing "regular user without destination permissions cannot move document"
          ;; Should fail with 403
          (mt/with-non-admin-groups-no-collection-perms collection2-id
            (mt/user-http-request user-id
                                  :put 403 (format "document/%s" document-id)
                                  {:collection_id collection2-id})
            ;; Verify nothing changed
            (is (= collection1-id (:collection_id (t2/select-one :model/Document :id document-id))))
            (is (= collection1-id (:collection_id (t2/select-one :model/Card :id card-id))))))
        (testing "moving to non-existent collection fails gracefully"
          (mt/user-http-request :crowberto
                                :put 404 (format "document/%s" document-id)
                                {:collection_id 99999})
          ;; Verify nothing changed
          (is (= collection1-id (:collection_id (t2/select-one :model/Document :id document-id))))
          (is (= collection1-id (:collection_id (t2/select-one :model/Card :id card-id)))))))))

(deftest post-document-with-cards-to-create-test
  (testing "POST /api/document/ - create document with new cards via cards"
    (mt/with-model-cleanup [:model/Document :model/Card]
      (mt/with-temp [:model/Collection {col-id :id} {}]
        (let [cards-to-create {-1 {:name "Generated Card 1"
                                   :type :question
                                   :dataset_query (mt/mbql-query venues)
                                   :display :table
                                   :visualization_settings {}}
                               -2 {:name "Generated Card 2"
                                   :type :question
                                   :dataset_query (mt/mbql-query users)
                                   :display :scalar
                                   :visualization_settings {}}}
              result (mt/user-http-request :crowberto
                                           :post 200 "document/"
                                           {:name "Document with Generated Cards"
                                            :document {:type "doc"
                                                       :content [{:type "cardEmbed"
                                                                  :attrs {:id -1
                                                                          :name nil}},
                                                                 {:type "cardEmbed"
                                                                  :attrs {:id -2
                                                                          :name nil}}
                                                                 {:type "paragraph"}]}
                                            :collection_id col-id
                                            :cards cards-to-create})]
          (testing "should create document successfully"
            (is (pos? (:id result)))
            (is (= "Document with Generated Cards" (:name result))))
          (testing "should create cards with correct properties"
            (let [created-cards (t2/select :model/Card :document_id (:id result))
                  card1 (first (filter #(= "Generated Card 1" (:name %)) created-cards))
                  card2 (first (filter #(= "Generated Card 2" (:name %)) created-cards))]
              (testing "should have created exactly 2 cards"
                (is (= 2 (count created-cards))))
              (testing "card1 inherits document's collection_id"
                (is (some? card1))
                (is (= "Generated Card 1" (:name card1)))
                (is (= :question (:type card1)))
                (is (= (:id result) (:document_id card1)))
                (is (= col-id (:collection_id card1))))
              (testing "card2 uses explicit collection_id"
                (is (some? card2))
                (is (= "Generated Card 2" (:name card2)))
                (is (= :question (:type card2)))
                (is (= (:id result) (:document_id card2)))
                (is (= col-id (:collection_id card2))))
              (testing "should update the doc with the substituted card ids"
                (let [[card1-embed card2-embed] (get-in result [:document :content])]
                  (is (= (:id card1)
                         (get-in card1-embed [:attrs :id])))
                  (is (= (:id card2)
                         (get-in card2-embed [:attrs :id])))))))
          (testing "document should have correct properties"
            (let [document (t2/select-one :model/Document :id (:id result))]
              (is (= "Document with Generated Cards" (:name document)))
              (is (= col-id (:collection_id document))))))))))

(defn- embedded-card-ids [ast]
  (->> (tree-seq map? :content ast)
       (filter #(= prose-mirror/card-embed-type (:type %)))
       (map #(get-in % [:attrs :id]))))

(defn- document-revisions
  "The Revisions of the Document with `doc-id`, oldest first."
  [doc-id]
  (t2/select :model/Revision :model "Document" :model_id doc-id {:order-by [[:id :asc]]}))

(deftest post-document-with-new-card-records-one-revision-naming-card-test
  (testing "POST /api/document/ with a new card records one creation revision that embeds the created card"
    (mt/with-model-cleanup [:model/Document :model/Card :model/Revision]
      (let [mp      (mt/metadata-provider)
            doc-id  (:id (mt/user-http-request :crowberto :post 200 "document/"
                                               {:name     "Document with New Card"
                                                :document (documents.test-util/cards->prose-mirror-ast [-1])
                                                :cards    {-1 {:name                   "New Card"
                                                               :display                :table
                                                               :visualization_settings {}
                                                               :dataset_query          (lib/query mp (lib.metadata/table mp (mt/id :venues)))}}}))
            card-id (t2/select-one-pk :model/Card :document_id doc-id)]
        (is (=? [{:is_creation true}] (document-revisions doc-id)))
        (is (= [card-id] (embedded-card-ids (:document (:object (first (document-revisions doc-id)))))))))))

(deftest copy-document-records-one-revision-naming-copied-cards-test
  (testing "POST /api/document/:id/copy records one creation revision that embeds the cards of the copy"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Document {doc-id :id} {:name         "Source Document"
                                                   :content_type prose-mirror/prose-mirror-content-type}
                     :model/Card {card-id :id} {:name          "Source Card"
                                                :document_id   doc-id
                                                :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}]
        (mt/with-model-cleanup [:model/Document :model/Card :model/Revision]
          (t2/update! :model/Document :id doc-id {:document (documents.test-util/cards->prose-mirror-ast [card-id])})
          (let [copy-id      (:id (mt/user-http-request :crowberto :post 200 (format "document/%d/copy" doc-id) {}))
                copy-card-id (t2/select-one-pk :model/Card :document_id copy-id)]
            (is (=? [{:is_creation true}] (document-revisions copy-id)))
            (is (= [copy-card-id] (embedded-card-ids (:document (:object (first (document-revisions copy-id)))))))))))))

(deftest post-document-with-empty-cards-to-create-test
  (testing "POST /api/document/ - handle empty cards gracefully"
    (mt/with-model-cleanup [:model/Document]
      (let [result (mt/user-http-request :crowberto
                                         :post 200 "document/"
                                         {:name "Document with Empty Cards To Create"
                                          :document (documents.test-util/text->prose-mirror-ast "Doc with empty cards")
                                          :cards {}})]
        (is (pos? (:id result)))))))

(deftest post-document-with-nil-cards-to-create-test
  (testing "POST /api/document/ - handle nil cards gracefully"
    (mt/with-model-cleanup [:model/Document]
      (let [result (mt/user-http-request :crowberto
                                         :post 200 "document/"
                                         {:name "Document with Nil Cards To Create"
                                          :document (documents.test-util/text->prose-mirror-ast "Doc with nil cards")
                                          :cards nil})]
        (is (pos? (:id result)))))))

(deftest put-document-with-cards-to-create-test
  (testing "PUT /api/document/:id - update document with new cards via cards"
    (mt/with-temp [:model/Collection {col-id :id} {}
                   :model/Document {document-id :id} {:name "Test Document"
                                                      :document (documents.test-util/text->prose-mirror-ast "Initial Doc")
                                                      :collection_id col-id}]
      (let [cards-to-create {-10 {:name "Updated Generated Card 1"
                                  :type :question
                                  :dataset_query (mt/mbql-query venues)
                                  :display :table
                                  :visualization_settings {}}
                             -20 {:name "Updated Generated Card 2"
                                  :type :question
                                  :dataset_query (mt/mbql-query users)
                                  :display :bar
                                  :visualization_settings {}}}
            result (mt/user-http-request :crowberto
                                         :put 200 (format "document/%s" document-id)
                                         {:name "Updated Document with Generated Cards"
                                          :document {:type "doc"
                                                     :content [{:type "cardEmbed"
                                                                :attrs {:id -10
                                                                        :name nil}},
                                                               {:type "cardEmbed"
                                                                :attrs {:id -20
                                                                        :name nil}}
                                                               {:type "paragraph"}]}
                                          :collection_id col-id
                                          :cards cards-to-create})]
        (testing "should update document successfully"
          (is (= document-id (:id result)))
          (is (= "Updated Document with Generated Cards" (:name result)))
          (is (= col-id (:collection_id result))))
        (testing "should create cards with correct properties"
          (let [created-cards (t2/select :model/Card :document_id document-id)
                card1 (first (filter #(= "Updated Generated Card 1" (:name %)) created-cards))
                card2 (first (filter #(= "Updated Generated Card 2" (:name %)) created-cards))]
            (testing "should have created exactly 2 cards"
              (is (= 2 (count created-cards))))
            (testing "card1 inherits document's updated collection_id"
              (is (some? card1))
              (is (= "Updated Generated Card 1" (:name card1)))
              (is (= :question (:type card1)))
              (is (= document-id (:document_id card1)))
              (is (= col-id (:collection_id card1))))
            (testing "card2 uses explicit collection_id"
              (is (some? card2))
              (is (= "Updated Generated Card 2" (:name card2)))
              (is (= :question (:type card2)))
              (is (= document-id (:document_id card2)))
              (is (= col-id (:collection_id card2))))
            (testing "should update the doc with the substituted card ids"
              (let [[card1-embed card2-embed] (get-in result [:document :content])]
                (is (= (:id card1)
                       (get-in card1-embed [:attrs :id])))
                (is (= (:id card2)
                       (get-in card2-embed [:attrs :id])))))))
        (testing "document should have updated properties"
          (let [document (t2/select-one :model/Document :id document-id)]
            (is (= "Updated Document with Generated Cards" (:name document)))
            (is (= col-id (:collection_id document)))))))))

(deftest put-document-adhoc-card-without-stored-result-inserts-no-pairings-test
  (testing "PUT /api/document/:id creating an ad-hoc card with no stored_result_id inserts no stored_result_use rows"
    (mt/with-temp [:model/Collection {col-id :id} {}
                   :model/Document {document-id :id} {:name "Test Document"
                                                      :document (documents.test-util/text->prose-mirror-ast "Initial Doc")
                                                      :collection_id col-id}]
      (let [before (t2/count :model/StoredResultUse)
            result (mt/user-http-request :crowberto
                                         :put 200 (format "document/%s" document-id)
                                         {:name "Updated"
                                          :document {:type "doc"
                                                     :content [{:type "cardEmbed"
                                                                :attrs {:id -10}}]}
                                          :cards {-10 {:name "Ad hoc Card"
                                                       ;; Lib, not the deprecated `mt/mbql-query`
                                                       :dataset_query (let [mp (mt/metadata-provider)]
                                                                        (lib/query mp (lib.metadata/table mp (mt/id :venues))))
                                                       :display :table
                                                       :visualization_settings {}}}})
            new-card-id (-> result :document :content first :attrs :id)]
        (is (pos-int? new-card-id))
        (is (= before (t2/count :model/StoredResultUse))
            "no stored_result_use rows are created for a live ad-hoc embed")
        (is (zero? (t2/count :model/StoredResultUse :card_id new-card-id)))))))

(deftest cards-to-create-schema-validation-test
  (testing "POST /api/document/ - cards schema validation"
    (mt/with-model-cleanup [:model/Document]
      (testing "should reject non-negative integer keys"
        (mt/user-http-request :crowberto
                              :post 400 "document/"
                              {:name "Document with Invalid Keys"
                               :document (documents.test-util/text->prose-mirror-ast "Doc")
                               :cards {1 {:name "Invalid Key Card"
                                          :type :question
                                          :dataset_query (mt/mbql-query venues)
                                          :display :table
                                          :visualization_settings {}}}}))
      (testing "should reject missing required card fields"
        (mt/user-http-request :crowberto
                              :post 400 "document/"
                              {:name "Document with Invalid Card"
                               :document (documents.test-util/text->prose-mirror-ast "Doc")
                               :cards {-1 {:name "Incomplete Card"}}})) ; missing required fields

      (testing "should reject non-map card data"
        (mt/user-http-request :crowberto
                              :post 400 "document/"
                              {:name "Document with Invalid Card Data"
                               :document (documents.test-util/text->prose-mirror-ast "Doc")
                               :cards {-1 "not a map"}})))))

(deftest cards-to-create-transaction-rollback-test
  (testing "POST /api/document/ - transaction rollback on card creation failure"
    (mt/with-model-cleanup [:model/Document :model/Card]
      (let [invalid-cards {-1 {:name "Card with Invalid Query"
                               :type :question
                               :dataset_query {:type :invalid-type} ; invalid query
                               :display :table
                               :visualization_settings {}}}]
        (mt/user-http-request :crowberto
                              :post 400 "document/"
                              {:name "Document That Should Rollback"
                               :document (documents.test-util/text->prose-mirror-ast "Doc that should rollback")
                               :cards invalid-cards})
        ;; Verify no document was created
        (is (zero? (t2/count :model/Document :name "Document That Should Rollback")))))))

(deftest put-document-cards-to-create-transaction-rollback-test
  (testing "PUT /api/document/:id - transaction rollback on card creation failure"
    (mt/with-temp [:model/Document {document-id :id} {:name "Test Document"
                                                      :document (documents.test-util/text->prose-mirror-ast "Initial Doc")}]
      (let [initial-document (t2/select-one :model/Document :id document-id)
            invalid-cards {-1 {:name "Card with Invalid Query"
                               :type :question
                               :dataset_query {:type :invalid-type} ; invalid query
                               :display :table
                               :visualization_settings {}}}]
        (mt/user-http-request :crowberto
                              :put 400 (format "document/%s" document-id)
                              {:name "Document That Should Rollback"
                               :document (documents.test-util/text->prose-mirror-ast "Doc that should rollback")
                               :cards invalid-cards})
        ;; Verify document wasn't updated
        (let [unchanged-document (t2/select-one :model/Document :id document-id)]
          (is (= (:name initial-document) (:name unchanged-document)))
          (is (= (:document initial-document) (:document unchanged-document))))))))

(deftest cards-to-create-collection-inheritance-edge-cases-test
  (testing "Collection inheritance edge cases for cards"
    (mt/with-model-cleanup [:model/Document :model/Card]
      (testing "cards inherit from document when document has nil collection_id"
        (let [cards-to-create {-1 {:name "Root Collection Card"
                                   :type :question
                                   :dataset_query (mt/mbql-query venues)
                                   :display :table
                                   :visualization_settings {}}}
              result (mt/user-http-request :crowberto
                                           :post 200 "document/"
                                           {:name "Root Collection Document"
                                            :document (documents.test-util/text->prose-mirror-ast "Doc in root collection")
                                            :collection_id nil
                                            :cards cards-to-create})
              created-cards (t2/select :model/Card :document_id (:id result))
              card (first created-cards)]
          (is (= 1 (count created-cards)))
          (is (nil? (:collection_id card))) ; should inherit nil from document
          (is (= (:id result) (:document_id card))))))))

(deftest post-document-cards-type-normalization-test
  (testing "POST /api/document/ - normalizes card type from :model to :question and removes dashboard_id"
    (mt/with-model-cleanup [:model/Document :model/Card]
      (mt/with-temp [:model/Collection {col-id :id} {}
                     :model/Dashboard {dash-id :id} {:name "Test Dashboard"}]
        (let [cards-to-create {-1 {:name "Model Card"
                                   :type :model
                                   :dataset_query (mt/mbql-query venues)
                                   :display :table
                                   :visualization_settings {}
                                   :dashboard_id dash-id}}
              result (mt/user-http-request :crowberto
                                           :post 200 "document/"
                                           {:name "Document with Model Card"
                                            :document {:type "doc"
                                                       :content [{:type "cardEmbed"
                                                                  :attrs {:id -1
                                                                          :name nil}}]}
                                            :collection_id col-id
                                            :cards cards-to-create})
              created-cards (t2/select :model/Card :document_id (:id result))
              card (first created-cards)]
          (testing "should create document successfully"
            (is (pos? (:id result)))
            (is (= "Document with Model Card" (:name result))))
          (testing "should normalize card type from :model to :question"
            (is (= 1 (count created-cards)))
            (is (= "Model Card" (:name card)))
            (is (= :question (:type card)))
            (is (not= :model (:type card))))
          (testing "should remove dashboard_id"
            (is (nil? (:dashboard_id card))))
          (testing "should preserve other card properties"
            (is (= (:id result) (:document_id card)))
            (is (= col-id (:collection_id card)))
            (is (= :table (:display card)))))))))

(deftest put-document-cards-type-normalization-test
  (testing "PUT /api/document/:id - normalizes card type from :model to :question and removes dashboard_id"
    (mt/with-temp [:model/Collection {col-id :id} {}
                   :model/Document {document-id :id} {:name "Test Document"
                                                      :document (documents.test-util/text->prose-mirror-ast "Initial Doc")
                                                      :collection_id col-id}
                   :model/Dashboard {dash-id :id} {:name "Test Dashboard"}]
      (let [cards-to-create {-10 {:name "Updated Model Card"
                                  :type :model
                                  :dataset_query (mt/mbql-query venues)
                                  :display :bar
                                  :visualization_settings {}
                                  :dashboard_id dash-id}}
            result (mt/user-http-request :crowberto
                                         :put 200 (format "document/%s" document-id)
                                         {:name "Updated Document with Model Card"
                                          :document {:type "doc"
                                                     :content [{:type "cardEmbed"
                                                                :attrs {:id -10
                                                                        :name nil}}]}
                                          :collection_id col-id
                                          :cards cards-to-create})
            created-cards (t2/select :model/Card :document_id document-id)
            card (first created-cards)]
        (testing "should update document successfully"
          (is (= document-id (:id result)))
          (is (= "Updated Document with Model Card" (:name result))))
        (testing "should normalize card type from :model to :question"
          (is (= 1 (count created-cards)))
          (is (= "Updated Model Card" (:name card)))
          (is (= :question (:type card)))
          (is (not= :model (:type card))))
        (testing "should remove dashboard_id"
          (is (nil? (:dashboard_id card))))
        (testing "should preserve other card properties"
          (is (= document-id (:document_id card)))
          (is (= col-id (:collection_id card)))
          (is (= :bar (:display card))))))))

(deftest cards-type-normalization-mixed-types-test
  (testing "POST /api/document/ - handles mixed card types correctly"
    (mt/with-model-cleanup [:model/Document :model/Card]
      (mt/with-temp [:model/Collection {col-id :id} {}
                     :model/Dashboard {dash-id :id} {:name "Test Dashboard"}]
        (let [cards-to-create {-1 {:name "Model Card"
                                   :type :model
                                   :dataset_query (mt/mbql-query venues)
                                   :display :table
                                   :visualization_settings {}
                                   :dashboard_id dash-id}
                               -2 {:name "Question Card"
                                   :type :question
                                   :dataset_query (mt/mbql-query users)
                                   :display :scalar
                                   :visualization_settings {}}}
              result (mt/user-http-request :crowberto
                                           :post 200 "document/"
                                           {:name "Document with Mixed Card Types"
                                            :document {:type "doc"
                                                       :content [{:type "cardEmbed"
                                                                  :attrs {:id -1
                                                                          :name nil}}
                                                                 {:type "cardEmbed"
                                                                  :attrs {:id -2
                                                                          :name nil}}]}
                                            :collection_id col-id
                                            :cards cards-to-create})
              created-cards (t2/select :model/Card :document_id (:id result))
              model-card (first (filter #(= "Model Card" (:name %)) created-cards))
              question-card (first (filter #(= "Question Card" (:name %)) created-cards))]
          (testing "should create both cards"
            (is (= 2 (count created-cards)))
            (is (some? model-card))
            (is (some? question-card)))
          (testing "model card should be normalized to question type"
            (is (= :question (:type model-card)))
            (is (nil? (:dashboard_id model-card))))
          (testing "question card should remain unchanged"
            (is (= :question (:type question-card)))
            (is (nil? (:dashboard_id question-card)))))))))

(deftest post-document-clone-existing-cards-test
  (testing "POST /api/document/ - clones existing cards and substitutes IDs in AST"
    (mt/with-model-cleanup [:model/Document :model/Card]
      (mt/with-temp [:model/Collection {col-id :id} {}
                     :model/Card {existing-card-1 :id} {:name "Existing Card 1"
                                                        :type :question
                                                        :dataset_query (mt/mbql-query venues)
                                                        :display :table
                                                        :visualization_settings {}}
                     :model/Card {existing-card-2 :id} {:name "Existing Card 2"
                                                        :type :question
                                                        :dataset_query (mt/mbql-query users)
                                                        :display :bar
                                                        :visualization_settings {}}]
        (let [result (mt/user-http-request :crowberto
                                           :post 200 "document/"
                                           {:name "Document with Cloned Cards"
                                            :document {:type "doc"
                                                       :content [{:type "cardEmbed"
                                                                  :attrs {:id existing-card-1
                                                                          :name nil}}
                                                                 {:type "cardEmbed"
                                                                  :attrs {:id existing-card-2
                                                                          :name nil}}
                                                                 {:type "paragraph"}]}
                                            :collection_id col-id})]
          (testing "should create document successfully"
            (is (pos? (:id result)))
            (is (= "Document with Cloned Cards" (:name result))))
          (testing "should clone cards with correct properties"
            (let [cloned-cards (t2/select :model/Card :document_id (:id result))
                  cloned-card-1 (first (filter #(= "Existing Card 1" (:name %)) cloned-cards))
                  cloned-card-2 (first (filter #(= "Existing Card 2" (:name %)) cloned-cards))]
              (testing "should have created exactly 2 cloned cards"
                (is (= 2 (count cloned-cards))))
              (testing "cloned cards should not be the same as originals"
                (is (not= existing-card-1 (:id cloned-card-1)))
                (is (not= existing-card-2 (:id cloned-card-2))))
              (testing "cloned cards should have document_id set"
                (is (= (:id result) (:document_id cloned-card-1)))
                (is (= (:id result) (:document_id cloned-card-2))))
              (testing "cloned cards should inherit document's collection_id"
                (is (= col-id (:collection_id cloned-card-1)))
                (is (= col-id (:collection_id cloned-card-2))))
              (testing "should update the AST with cloned card IDs"
                (let [[card1-embed card2-embed] (get-in result [:document :content])]
                  (is (= (:id cloned-card-1)
                         (get-in card1-embed [:attrs :id])))
                  (is (= (:id cloned-card-2)
                         (get-in card2-embed [:attrs :id])))))))
          (testing "original cards should remain unchanged"
            (let [original-1 (t2/select-one :model/Card :id existing-card-1)
                  original-2 (t2/select-one :model/Card :id existing-card-2)]
              (is (nil? (:document_id original-1)))
              (is (nil? (:document_id original-2))))))))))

(deftest post-document-mixed-cloned-and-new-cards-test
  (testing "POST /api/document/ - handles both cloned existing cards and new cards"
    (mt/with-model-cleanup [:model/Document :model/Card]
      (mt/with-temp [:model/Collection {col-id :id} {}
                     :model/Card {existing-card :id} {:name "Existing Card"
                                                      :type :question
                                                      :dataset_query (mt/mbql-query venues)
                                                      :display :table
                                                      :visualization_settings {}}]
        (let [result (mt/user-http-request :crowberto
                                           :post 200 "document/"
                                           {:name "Document with Mixed Cards"
                                            :document {:type "doc"
                                                       :content [{:type "cardEmbed"
                                                                  :attrs {:id existing-card
                                                                          :name nil}}
                                                                 {:type "cardEmbed"
                                                                  :attrs {:id -1
                                                                          :name nil}}
                                                                 {:type "paragraph"}]}
                                            :collection_id col-id
                                            :cards {-1 {:name "New Card"
                                                        :type :question
                                                        :dataset_query (mt/mbql-query users)
                                                        :display :scalar
                                                        :visualization_settings {}}}})]
          (testing "should create document successfully"
            (is (pos? (:id result)))
            (is (= "Document with Mixed Cards" (:name result))))
          (testing "should handle both cloned and new cards"
            (let [all-cards (t2/select :model/Card :document_id (:id result))
                  cloned-card (first (filter #(= "Existing Card" (:name %)) all-cards))
                  new-card (first (filter #(= "New Card" (:name %)) all-cards))]
              (testing "should have created exactly 2 cards total"
                (is (= 2 (count all-cards))))
              (testing "cloned card should be different from original"
                (is (not= existing-card (:id cloned-card)))
                (is (= (:id result) (:document_id cloned-card))))
              (testing "new card should be created properly"
                (is (some? new-card))
                (is (= "New Card" (:name new-card)))
                (is (= (:id result) (:document_id new-card))))
              (testing "should update the AST with both cloned and new card IDs"
                (let [[cloned-embed new-embed] (get-in result [:document :content])]
                  (is (= (:id cloned-card)
                         (get-in cloned-embed [:attrs :id])))
                  (is (= (:id new-card)
                         (get-in new-embed [:attrs :id]))))))))))))

(deftest post-document-no-skip-already-associated-cards-test
  (testing "POST /api/document/ - does not skip cloning cards already associated with a document"
    (mt/with-model-cleanup [:model/Document :model/Card]
      (mt/with-temp [:model/Collection {col-id :id} {}
                     :model/Document {other-doc-id :id} {:name "Other Document"
                                                         :document (documents.test-util/text->prose-mirror-ast "Other Doc")
                                                         :collection_id col-id}
                     :model/Card {associated-card :id} {:name "Already Associated Card"
                                                        :type :question
                                                        :document_id other-doc-id
                                                        :dataset_query (mt/mbql-query venues)
                                                        :display :table
                                                        :visualization_settings {}}
                     :model/Card {unassociated-card :id} {:name "Unassociated Card"
                                                          :type :question
                                                          :dataset_query (mt/mbql-query users)
                                                          :display :bar
                                                          :visualization_settings {}}]
        (let [result (mt/user-http-request :crowberto
                                           :post 200 "document/"
                                           {:name "Document with Mixed Association Cards"
                                            :document {:type "doc"
                                                       :content [{:type "cardEmbed"
                                                                  :attrs {:id associated-card
                                                                          :name nil}}
                                                                 {:type "cardEmbed"
                                                                  :attrs {:id unassociated-card
                                                                          :name nil}}
                                                                 {:type "paragraph"}]}
                                            :collection_id col-id})]
          (testing "should create document successfully"
            (is (pos? (:id result)))
            (is (= "Document with Mixed Association Cards" (:name result))))
          (testing "should clone cards"
            (let [cloned-cards (t2/select :model/Card :document_id (:id result))]
              (testing "should have cloned only 1 card"
                (is (= 2 (count cloned-cards))))
              (testing "should update AST correctly"
                (let [associated-ids (set (keep #(get-in % [:attrs :id]) (get-in result [:document :content])))]
                  (is (= #{(:id (first cloned-cards))
                           (:id (second cloned-cards))}
                         associated-ids))))))
          (testing "original associated card should remain with its document"
            (let [original-associated (t2/select-one :model/Card :id associated-card)]
              (is (= other-doc-id (:document_id original-associated))))))))))

(deftest document-clone-only-cards-not-already-in-document-test
  (testing "Cards already belonging to the current document are not cloned"
    (mt/with-temp [:model/Collection {col-id :id} {}
                   :model/Document {document-id :id} {:name "Test Document"
                                                      :document (documents.test-util/text->prose-mirror-ast "Initial Doc")
                                                      :collection_id col-id}
                   :model/Card {existing-card-in-doc :id} {:name "Card Already in Document"
                                                           :type :question
                                                           :document_id document-id
                                                           :dataset_query (mt/mbql-query venues)
                                                           :display :table
                                                           :visualization_settings {}}
                   :model/Card {card-without-doc :id} {:name "Card Without Document"
                                                       :type :question
                                                       :dataset_query (mt/mbql-query users)
                                                       :display :bar
                                                       :visualization_settings {}}]
      ;; Update the document with both cards
      (let [result (mt/user-http-request :crowberto
                                         :put 200 (format "document/%s" document-id)
                                         {:document {:type "doc"
                                                     :content [{:type "cardEmbed"
                                                                :attrs {:id existing-card-in-doc
                                                                        :name nil}}
                                                               {:type "cardEmbed"
                                                                :attrs {:id card-without-doc
                                                                        :name nil}}
                                                               {:type "paragraph"}]}})]
        (testing "should update document successfully"
          (is (= document-id (:id result))))
        (testing "should only clone card not already in document"
          (let [cards-in-doc (t2/select :model/Card :document_id document-id)
                card-already-in-doc (first (filter #(= "Card Already in Document" (:name %)) cards-in-doc))
                cloned-card (first (filter #(= "Card Without Document" (:name %)) cards-in-doc))]
            (testing "should have exactly 2 cards - 1 original and 1 cloned"
              (is (= 2 (count cards-in-doc))))
            (testing "card already in document should not be cloned"
              (is (= existing-card-in-doc (:id card-already-in-doc))))
            (testing "card without document should be cloned"
              (is (not= card-without-doc (:id cloned-card)))
              (is (= "Card Without Document" (:name cloned-card))))
            (testing "should update AST correctly"
              (let [associated-ids (set (keep #(get-in % [:attrs :id]) (get-in result [:document :content])))]
                (is (= #{existing-card-in-doc
                         (:id cloned-card)}
                       associated-ids))))))))))

(deftest put-document-clone-existing-cards-test
  (testing "PUT /api/document/:id - clones existing cards and substitutes IDs in AST"
    (mt/with-temp [:model/Collection {col-id :id} {}
                   :model/Document {document-id :id} {:name "Test Document"
                                                      :document (documents.test-util/text->prose-mirror-ast "Initial Doc")
                                                      :collection_id col-id}
                   :model/Card {existing-card-1 :id} {:name "Existing Card 1"
                                                      :type :question
                                                      :dataset_query (mt/mbql-query venues)
                                                      :display :table
                                                      :visualization_settings {}}
                   :model/Card {existing-card-2 :id} {:name "Existing Card 2"
                                                      :type :question
                                                      :dataset_query (mt/mbql-query users)
                                                      :display :bar
                                                      :visualization_settings {}}]
      (let [result (mt/user-http-request :crowberto
                                         :put 200 (format "document/%s" document-id)
                                         {:name "Updated Document with Cloned Cards"
                                          :document {:type "doc"
                                                     :content [{:type "cardEmbed"
                                                                :attrs {:id existing-card-1
                                                                        :name nil}}
                                                               {:type "cardEmbed"
                                                                :attrs {:id existing-card-2
                                                                        :name nil}}
                                                               {:type "paragraph"}]}})]
        (testing "should update document successfully"
          (is (= document-id (:id result)))
          (is (= "Updated Document with Cloned Cards" (:name result))))
        (testing "should clone cards with correct properties"
          (let [cloned-cards (t2/select :model/Card :document_id document-id)
                cloned-card-1 (first (filter #(= "Existing Card 1" (:name %)) cloned-cards))
                cloned-card-2 (first (filter #(= "Existing Card 2" (:name %)) cloned-cards))]
            (testing "should have created exactly 2 cloned cards"
              (is (= 2 (count cloned-cards))))
            (testing "cloned cards should not be the same as originals"
              (is (not= existing-card-1 (:id cloned-card-1)))
              (is (not= existing-card-2 (:id cloned-card-2))))
            (testing "cloned cards should have document_id set"
              (is (= document-id (:document_id cloned-card-1)))
              (is (= document-id (:document_id cloned-card-2))))
            (testing "should update the AST with cloned card IDs"
              (let [[card1-embed card2-embed] (get-in result [:document :content])]
                (is (= (:id cloned-card-1)
                       (get-in card1-embed [:attrs :id])))
                (is (= (:id cloned-card-2)
                       (get-in card2-embed [:attrs :id])))))))
        (testing "original cards should remain unchanged"
          (let [original-1 (t2/select-one :model/Card :id existing-card-1)
                original-2 (t2/select-one :model/Card :id existing-card-2)]
            (is (nil? (:document_id original-1)))
            (is (nil? (:document_id original-2)))))))))

(deftest put-document-mixed-cloned-and-new-cards-test
  (testing "PUT /api/document/:id - handles both cloned existing cards and new cards"
    (mt/with-temp [:model/Collection {col-id :id} {}
                   :model/Document {document-id :id} {:name "Test Document"
                                                      :document (documents.test-util/text->prose-mirror-ast "Initial Doc")
                                                      :collection_id col-id}
                   :model/Card {existing-card :id} {:name "Existing Card"
                                                    :type :question
                                                    :dataset_query (mt/mbql-query venues)
                                                    :display :table
                                                    :visualization_settings {}}]
      (let [result (mt/user-http-request :crowberto
                                         :put 200 (format "document/%s" document-id)
                                         {:name "Updated Document with Mixed Cards"
                                          :document {:type "doc"
                                                     :content [{:type "cardEmbed"
                                                                :attrs {:id existing-card
                                                                        :name nil}}
                                                               {:type "cardEmbed"
                                                                :attrs {:id -1
                                                                        :name nil}}
                                                               {:type "paragraph"}]}
                                          :cards {-1 {:name "New Card"
                                                      :type :question
                                                      :dataset_query (mt/mbql-query users)
                                                      :display :scalar
                                                      :visualization_settings {}}}})]
        (testing "should update document successfully"
          (is (= document-id (:id result)))
          (is (= "Updated Document with Mixed Cards" (:name result))))
        (testing "should handle both cloned and new cards"
          (let [all-cards (t2/select :model/Card :document_id document-id)
                cloned-card (first (filter #(= "Existing Card" (:name %)) all-cards))
                new-card (first (filter #(= "New Card" (:name %)) all-cards))]
            (testing "should have created exactly 2 cards total"
              (is (= 2 (count all-cards))))
            (testing "cloned card should be different from original"
              (is (not= existing-card (:id cloned-card)))
              (is (= document-id (:document_id cloned-card))))
            (testing "new card should be created properly"
              (is (some? new-card))
              (is (= "New Card" (:name new-card)))
              (is (= document-id (:document_id new-card))))
            (testing "should update the AST with both cloned and new card IDs"
              (let [[cloned-embed new-embed] (get-in result [:document :content])]
                (is (= (:id cloned-card)
                       (get-in cloned-embed [:attrs :id])))
                (is (= (:id new-card)
                       (get-in new-embed [:attrs :id])))))))))))

(deftest document-cloning-permissions-test
  (testing "Card cloning respects read permissions"
    (mt/with-model-cleanup [:model/Document :model/Card]
      (mt/with-temp [:model/Collection {restricted-col :id} {}
                     :model/Collection {allowed-col :id} {}
                     :model/Card {restricted-card :id} {:name "Restricted Card"
                                                        :type :question
                                                        :collection_id restricted-col
                                                        :dataset_query (mt/mbql-query venues)
                                                        :display :table
                                                        :visualization_settings {}}]
        (mt/with-non-admin-groups-no-collection-perms restricted-col
          (testing "user without read permissions cannot clone card"
            (mt/user-http-request :rasta
                                  :post 403 "document/"
                                  {:name "Document with Restricted Card"
                                   :document {:type "doc"
                                              :content [{:type "cardEmbed"
                                                         :attrs {:id restricted-card
                                                                 :name nil}}]}
                                   :collection_id allowed-col})))))))

(deftest document-cloning-nested-ast-test
  (testing "POST /api/document/ - handles card IDs in nested AST structures"
    (mt/with-model-cleanup [:model/Document :model/Card]
      (mt/with-temp [:model/Collection {col-id :id} {}
                     :model/Card {card-1 :id} {:name "Card 1"
                                               :type :question
                                               :dataset_query (mt/mbql-query venues)
                                               :display :table
                                               :visualization_settings {}}
                     :model/Card {card-2 :id} {:name "Card 2"
                                               :type :question
                                               :dataset_query (mt/mbql-query users)
                                               :display :bar
                                               :visualization_settings {}}]
        (let [result (mt/user-http-request :crowberto
                                           :post 200 "document/"
                                           {:name "Document with Nested Cards"
                                            :document {:type "doc"
                                                       :content [{:type "bulletList"
                                                                  :content [{:type "listItem"
                                                                             :content [{:type "paragraph"
                                                                                        :content [{:type "text"
                                                                                                   :text "First item with card:"}]}
                                                                                       {:type "cardEmbed"
                                                                                        :attrs {:id card-1
                                                                                                :name nil}}]}
                                                                            {:type "listItem"
                                                                             :content [{:type "cardEmbed"
                                                                                        :attrs {:id card-2
                                                                                                :name nil}}]}]}
                                                                 {:type "paragraph"}]}
                                            :collection_id col-id})]
          (testing "should create document successfully"
            (is (pos? (:id result)))
            (is (= "Document with Nested Cards" (:name result))))
          (testing "should clone cards in nested structures"
            (let [cloned-cards (t2/select :model/Card :document_id (:id result))
                  cloned-card-1 (first (filter #(= "Card 1" (:name %)) cloned-cards))
                  cloned-card-2 (first (filter #(= "Card 2" (:name %)) cloned-cards))]
              (testing "should have created exactly 2 cloned cards"
                (is (= 2 (count cloned-cards))))
              (testing "should update nested AST with cloned card IDs"
                (let [bullet-list (first (get-in result [:document :content]))
                      [list-item-1 list-item-2] (:content bullet-list)
                      card-1-embed (second (:content list-item-1))
                      card-2-embed (first (:content list-item-2))]
                  (is (= (:id cloned-card-1)
                         (get-in card-1-embed [:attrs :id])))
                  (is (= (:id cloned-card-2)
                         (get-in card-2-embed [:attrs :id]))))))))))))

(deftest document-clone-cards-preserve-metadata-test
  (testing "Cloned cards preserve all metadata from original cards"
    (mt/with-model-cleanup [:model/Document :model/Card]
      (mt/with-temp [:model/Collection {col-id :id} {}
                     :model/Card {original-card :id} {:name "Complex Card"
                                                      :type :question
                                                      :dataset_query (mt/mbql-query venues
                                                                       {:filter [:= $price 3]
                                                                        :aggregation [[:count]]
                                                                        :breakout [$category_id]})
                                                      :display :bar
                                                      :visualization_settings {:graph.dimensions ["category_id"]
                                                                               :graph.metrics ["count"]}
                                                      :description "A complex card with metadata"
                                                      :cache_ttl 100
                                                      :parameters [{:id "abc123"
                                                                    :type "category"
                                                                    :target [:dimension [:field 10 nil]]
                                                                    :name "Category"
                                                                    :slug "category"}]}]
        (let [result (mt/user-http-request :crowberto
                                           :post 200 "document/"
                                           {:name "Document with Complex Card"
                                            :document {:type "doc"
                                                       :content [{:type "cardEmbed"
                                                                  :attrs {:id original-card
                                                                          :name nil}}]}
                                            :collection_id col-id})
              cloned-cards (t2/select :model/Card :document_id (:id result))
              cloned-card (first cloned-cards)]
          (testing "cloned card preserves all metadata"
            (is (= "Complex Card" (:name cloned-card)))
            (is (= (:dataset_query (t2/select-one :model/Card :id original-card))
                   (:dataset_query cloned-card)))
            (is (= :bar (:display cloned-card)))
            (is (= {:graph.dimensions ["category_id"]
                    :graph.metrics ["count"]}
                   (:visualization_settings cloned-card)))
            (is (= "A complex card with metadata" (:description cloned-card)))
            (is (= 100 (:cache_ttl cloned-card)))
            (is (= [{:id "abc123"
                     :type :category
                     :target [:dimension [:field 10 nil]]
                     :name "Category"
                     :slug "category"}]
                   (:parameters cloned-card))))
          (testing "cloned card has new ID and document association"
            (is (not= original-card (:id cloned-card)))
            (is (= (:id result) (:document_id cloned-card)))
            (is (= col-id (:collection_id cloned-card)))))))))

(deftest document-cloning-idempotent-test
  (testing "Multiple updates with same cards don't create duplicate clones"
    (mt/with-temp [:model/Collection {col-id :id} {}
                   :model/Document {document-id :id} {:name "Test Document"
                                                      :document (documents.test-util/text->prose-mirror-ast "Initial Doc")
                                                      :collection_id col-id}
                   :model/Card {existing-card :id} {:name "Existing Card"
                                                    :type :question
                                                    :dataset_query (mt/mbql-query venues)
                                                    :display :table
                                                    :visualization_settings {}}]
      ;; First update - should clone the card
      (mt/user-http-request :crowberto
                            :put 200 (format "document/%s" document-id)
                            {:document {:type "doc"
                                        :content [{:type "cardEmbed"
                                                   :attrs {:id existing-card
                                                           :name nil}}]}})
      (let [first-cloned-cards (t2/select :model/Card :document_id document-id)
            first-cloned-id (:id (first first-cloned-cards))]
        (testing "first update creates one clone"
          (is (= 1 (count first-cloned-cards))))
        ;; Second update with the already-cloned card ID - should NOT create another clone
        (let [second-result (mt/user-http-request :crowberto
                                                  :put 200 (format "document/%s" document-id)
                                                  {:document {:type "doc"
                                                              :content [{:type "cardEmbed"
                                                                         :attrs {:id first-cloned-id
                                                                                 :name nil}}]}})
              second-cloned-cards (t2/select :model/Card :document_id document-id)]
          (testing "second update doesn't create additional clones"
            (is (= 1 (count second-cloned-cards)))
            (is (= first-cloned-id (:id (first second-cloned-cards))))
            (testing "document AST remains with the same card ID"
              (let [card-embed (first (get-in second-result [:document :content]))]
                (is (= first-cloned-id (get-in card-embed [:attrs :id])))))))))))

(deftest rasta-document-create-permissions-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (testing "Document creation permissions for non-admin user :rasta"
      (mt/with-temp [:model/Collection {read-only-col :id} {:name "Read Only Collection"}
                     :model/Collection {write-col :id} {:name "Write Collection"}
                     :model/Collection {no-access-col :id} {:name "No Access Collection"}]
        ;; Set up permissions for :rasta user
        (mt/with-group-for-user [group :rasta {:name "Rasta Group"}]
          ;; Grant read-only access to read-only-col
          (perms/grant-collection-read-permissions! group read-only-col)
          ;; Grant write access to write-col
          (perms/grant-collection-readwrite-permissions! group write-col)
          ;; No permissions for no-access-col (implicitly)

          (testing "POST /api/document/ - :rasta can create documents in collections with write access"
            (mt/with-model-cleanup [:model/Document]
              (let [result (mt/user-http-request :rasta
                                                 :post 200 "document/"
                                                 {:name "Rasta's Document"
                                                  :document (documents.test-util/text->prose-mirror-ast "Created by Rasta")
                                                  :collection_id write-col})]
                (is (pos? (:id result)))
                (is (= "Rasta's Document" (:name result)))
                (is (= write-col (:collection_id result))))))
          (testing "POST /api/document/ - :rasta cannot create documents in read-only collections"
            (mt/user-http-request :rasta
                                  :post 403 "document/"
                                  {:name "Should Fail"
                                   :document (documents.test-util/text->prose-mirror-ast "Should not be created")
                                   :collection_id read-only-col}))
          (testing "POST /api/document/ - :rasta cannot create documents in no-access collections"
            (mt/user-http-request :rasta
                                  :post 403 "document/"
                                  {:name "Should Fail"
                                   :document (documents.test-util/text->prose-mirror-ast "Should not be created")
                                   :collection_id no-access-col})))))))

(deftest rasta-document-update-permissions-test
  (testing "Document update permissions for non-admin user :rasta"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {read-only-col :id} {:name "Read Only Collection"}
                     :model/Collection {write-col :id} {:name "Write Collection"}
                     :model/Collection {no-access-col :id} {:name "No Access Collection"}]
        ;; Set up permissions for :rasta user
        (mt/with-group-for-user [group :rasta {:name "Rasta Group"}]
          ;; Grant read-only access to read-only-col
          (perms/grant-collection-read-permissions! group read-only-col)
          ;; Grant write access to write-col
          (perms/grant-collection-readwrite-permissions! group write-col)
          ;; No permissions for no-access-col (implicitly)

          (testing "PUT /api/document/:id - :rasta can update documents in collections with write access"
            (mt/with-temp [:model/Document {doc-id :id} {:name "Original Document"
                                                         :document (documents.test-util/text->prose-mirror-ast "Original content")
                                                         :collection_id write-col}]
              (let [result (mt/user-http-request :rasta
                                                 :put 200 (format "document/%s" doc-id)
                                                 {:name "Updated by Rasta"
                                                  :document (documents.test-util/text->prose-mirror-ast "Updated content")})]
                (is (= doc-id (:id result)))
                (is (= "Updated by Rasta" (:name result)))
                (is (= (documents.test-util/text->prose-mirror-ast "Updated content") (:document result))))))
          (testing "PUT /api/document/:id - :rasta cannot update documents in read-only collections"
            (mt/with-temp [:model/Document {doc-id :id} {:name "Read Only Document"
                                                         :document (documents.test-util/text->prose-mirror-ast "Read only content")
                                                         :collection_id read-only-col}]
              (mt/user-http-request :rasta
                                    :put 403 (format "document/%s" doc-id)
                                    {:name "Should not update"})))
          (testing "PUT /api/document/:id - :rasta cannot update documents in no-access collections"
            (mt/with-temp [:model/Document {doc-id :id} {:name "No Access Document"
                                                         :document (documents.test-util/text->prose-mirror-ast "No access content")
                                                         :collection_id no-access-col}]
              (mt/user-http-request :rasta
                                    :put 403 (format "document/%s" doc-id)
                                    {:name "Should not update"}))))))))

(deftest rasta-document-move-permissions-test
  (testing "Document move permissions for non-admin user :rasta"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {read-only-col :id} {:name "Read Only Collection"}
                     :model/Collection {write-col :id} {:name "Write Collection"}
                     :model/Collection {destination-col :id} {:name "Destination Collection"}]
        ;; Set up permissions for :rasta user
        (mt/with-group-for-user [group :rasta {:name "Rasta Group"}]
          ;; Grant read-only access to read-only-col
          (perms/grant-collection-read-permissions! group read-only-col)
          ;; Grant write access to write-col
          (perms/grant-collection-readwrite-permissions! group write-col)
          ;; Grant write access to destination-col
          (perms/grant-collection-readwrite-permissions! group destination-col)
          (testing "PUT /api/document/:id - :rasta can move documents between collections with write access to both"
            (mt/with-temp [:model/Document {doc-id :id} {:name "Document to Move"
                                                         :document (documents.test-util/text->prose-mirror-ast "Moving document")
                                                         :collection_id write-col}]
              (let [result (mt/user-http-request :rasta
                                                 :put 200 (format "document/%s" doc-id)
                                                 {:collection_id destination-col})]
                (is (= doc-id (:id result)))
                (is (= destination-col (:collection_id result)))
                ;; Verify document was actually moved
                (is (= destination-col (:collection_id (t2/select-one :model/Document :id doc-id)))))))
          (testing "PUT /api/document/:id - :rasta cannot move documents from collections without write access"
            (mt/with-temp [:model/Document {doc-id :id} {:name "Cannot Move From Here"
                                                         :document (documents.test-util/text->prose-mirror-ast "No permission to move")
                                                         :collection_id read-only-col}]
              (mt/user-http-request :rasta
                                    :put 403 (format "document/%s" doc-id)
                                    {:collection_id destination-col})
              ;; Verify document wasn't moved
              (is (= read-only-col (:collection_id (t2/select-one :model/Document :id doc-id))))))
          (testing "PUT /api/document/:id - :rasta cannot move documents to collections without write access"
            (mt/with-temp [:model/Document {doc-id :id} {:name "Cannot Move To There"
                                                         :document (documents.test-util/text->prose-mirror-ast "No permission for destination")
                                                         :collection_id write-col}]
              (mt/user-http-request :rasta
                                    :put 403 (format "document/%s" doc-id)
                                    {:collection_id read-only-col})
              ;; Verify document wasn't moved
              (is (= write-col (:collection_id (t2/select-one :model/Document :id doc-id)))))))))))

(deftest document-move-to-or-from-root-requires-root-write-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (perms/grant-collection-read-permissions! (perms/all-users-group) collection/root-collection)
    (mt/with-temp [:model/Collection {write-col :id} {:name "Write Collection"}
                   :model/Document   {doc-id :id}      {:name          "In a writable collection"
                                                        :document      (documents.test-util/text->prose-mirror-ast "x")
                                                        :collection_id write-col}
                   :model/Document   {root-doc-id :id} {:name     "In root"
                                                        :document (documents.test-util/text->prose-mirror-ast "x")}]
      (perms/grant-collection-readwrite-permissions! (perms/all-users-group) write-col)
      (testing "moving a document into root without root write perms is forbidden"
        (mt/user-http-request :rasta :put 403 (format "document/%s" doc-id) {:collection_id nil})
        (is (= write-col (t2/select-one-fn :collection_id :model/Document :id doc-id))))
      (testing "moving a document out of root without root write perms is forbidden"
        (mt/user-http-request :rasta :put 403 (format "document/%s" root-doc-id) {:collection_id write-col})
        (is (nil? (t2/select-one-fn :collection_id :model/Document :id root-doc-id))))
      (testing "an update that doesn't mention collection_id doesn't move the document"
        (mt/user-http-request :rasta :put 200 (format "document/%s" doc-id) {:name "Renamed"})
        (is (= write-col (t2/select-one-fn :collection_id :model/Document :id doc-id))))
      (testing "a user with root write perms can move a document into root"
        (mt/user-http-request :crowberto :put 200 (format "document/%s" doc-id) {:collection_id nil})
        (is (nil? (t2/select-one-fn :collection_id :model/Document :id doc-id)))))))

(deftest rasta-document-read-permissions-test
  (testing "Document read permissions for non-admin user :rasta"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {read-only-col :id} {:name "Read Only Collection"}
                     :model/Collection {write-col :id} {:name "Write Collection"}
                     :model/Collection {no-access-col :id} {:name "No Access Collection"}]
        ;; Set up permissions for :rasta user
        (mt/with-group-for-user [group :rasta {:name "Rasta Group"}]
          ;; Grant read-only access to read-only-col
          (perms/grant-collection-read-permissions! group read-only-col)
          ;; Grant write access to write-col
          (perms/grant-collection-readwrite-permissions! group write-col)
          ;; No permissions for no-access-col (implicitly)

          (testing "GET /api/document/:id - :rasta can read documents from collections with write access"
            (mt/with-temp [:model/Document {doc-id :id} {:name "Write Access Document"
                                                         :document (documents.test-util/text->prose-mirror-ast "Can read with write access")
                                                         :collection_id write-col}]
              (let [result (mt/user-http-request :rasta
                                                 :get 200 (format "document/%s" doc-id))]
                (is (= "Write Access Document" (:name result)))
                (is (= (documents.test-util/text->prose-mirror-ast "Can read with write access") (:document result)))
                (testing "includes can_write=true for collections with write access"
                  (is (true? (get result :can_write)))))))
          (testing "GET /api/document/:id - :rasta can read documents from collections with read access"
            (mt/with-temp [:model/Document {doc-id :id} {:name "Read Access Document"
                                                         :document (documents.test-util/text->prose-mirror-ast "Can read with read access")
                                                         :collection_id read-only-col}]
              (let [result (mt/user-http-request :rasta
                                                 :get 200 (format "document/%s" doc-id))]
                (is (= "Read Access Document" (:name result)))
                (is (= (documents.test-util/text->prose-mirror-ast "Can read with read access") (:document result)))
                (testing "includes can_write=false for collections with only read access"
                  (is (false? (get result :can_write)))))))
          (testing "GET /api/document/:id - :rasta cannot read documents from collections without access"
            (mt/with-temp [:model/Document {doc-id :id} {:name "No Access Document"
                                                         :document (documents.test-util/text->prose-mirror-ast "Cannot read this")
                                                         :collection_id no-access-col}]
              (mt/user-http-request :rasta
                                    :get 403 (format "document/%s" doc-id)))))))))

(deftest rasta-document-list-permissions-test
  (testing "Document list permissions for non-admin user :rasta"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {read-only-col :id} {:name "Read Only Collection"}
                     :model/Collection {write-col :id} {:name "Write Collection"}
                     :model/Collection {no-access-col :id} {:name "No Access Collection"}]
        ;; Set up permissions for :rasta user
        (mt/with-group-for-user [group :rasta {:name "Rasta Group"}]
          ;; Grant read-only access to read-only-col
          (perms/grant-collection-read-permissions! group read-only-col)
          ;; Grant write access to write-col
          (perms/grant-collection-readwrite-permissions! group write-col)
          ;; No permissions for no-access-col (implicitly)

          (testing "GET /api/document - :rasta only sees documents from accessible collections"
            (mt/with-temp [:model/Document _ {:name "Doc in Write Collection"
                                              :document (documents.test-util/text->prose-mirror-ast "In write collection")
                                              :collection_id write-col}
                           :model/Document _ {:name "Doc in Read Collection"
                                              :document (documents.test-util/text->prose-mirror-ast "In read collection")
                                              :collection_id read-only-col}
                           :model/Document _ {:name "Doc in No Access Collection"
                                              :document (documents.test-util/text->prose-mirror-ast "In no access collection")
                                              :collection_id no-access-col}]
              (let [result (mt/user-http-request :rasta :get 200 "document/")
                    doc-names (set (map :name (:items result)))]
                (testing "includes documents from write-access collections"
                  (is (contains? doc-names "Doc in Write Collection")))
                (testing "includes documents from read-access collections"
                  (is (contains? doc-names "Doc in Read Collection")))
                (testing "excludes documents from no-access collections"
                  (is (not (contains? doc-names "Doc in No Access Collection"))))
                (testing "each document includes can_write attribute"
                  (doseq [doc result]
                    (when (= "Doc in Write Collection" (:name doc))
                      (is (true? (get doc :can_write))))
                    (when (= "Doc in Read Collection" (:name doc))
                      (is (false? (get doc :can_write))))))))))))))

(deftest document-archive-basic-test
  (testing "PUT /api/document/:id - basic document archiving"
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Document {doc-id :id} {:name "Test Document"
                                                 :document (documents.test-util/text->prose-mirror-ast "Test content")
                                                 :collection_id coll-id}]
      (testing "can archive document with archived=true"
        (let [result (mt/user-http-request :crowberto
                                           :put 200 (format "document/%s" doc-id)
                                           {:archived true})]
          (is (true? (:archived result)))
          ;; Verify document is actually archived in database
          (is (true? (:archived (t2/select-one :model/Document :id doc-id))))))
      (testing "archived document doesn't appear in normal listings"
        (let [documents (mt/user-http-request :crowberto :get 200 "document/")]
          (is (not (some #(= doc-id (:id %)) (:items documents))))))
      (testing "can unarchive document with archived=false"
        (let [result (mt/user-http-request :crowberto
                                           :put 200 (format "document/%s" doc-id)
                                           {:archived false})]
          (is (false? (:archived result)))
          ;; Verify document is actually unarchived in database
          (is (false? (:archived (t2/select-one :model/Document :id doc-id)))))))))

(deftest document-archive-with-cards-test
  (testing "Document archiving includes associated cards"
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Document {doc-id :id} {:name "Document with Cards"
                                                 :document (documents.test-util/text->prose-mirror-ast "Doc with cards")
                                                 :collection_id coll-id}
                   :model/Card {card1-id :id} {:name "Associated Card 1"
                                               :document_id doc-id
                                               :collection_id coll-id
                                               :dataset_query (mt/mbql-query venues)}
                   :model/Card {card2-id :id} {:name "Associated Card 2"
                                               :document_id doc-id
                                               :collection_id coll-id
                                               :dataset_query (mt/mbql-query users)}
                   :model/Card {other-card-id :id} {:name "Other Card"
                                                    :collection_id coll-id
                                                    :dataset_query (mt/mbql-query venues)}]
      (testing "archiving document archives associated cards"
        (mt/user-http-request :crowberto
                              :put 200 (format "document/%s" doc-id)
                              {:archived true})
        ;; Verify document is archived
        (is (true? (:archived (t2/select-one :model/Document :id doc-id))))
        ;; Verify associated cards are archived
        (is (true? (:archived (t2/select-one :model/Card :id card1-id))))
        (is (true? (:archived (t2/select-one :model/Card :id card2-id))))
        ;; Verify non-associated card is NOT archived
        (is (false? (:archived (t2/select-one :model/Card :id other-card-id)))))
      (testing "unarchiving document unarchives associated cards"
        (mt/user-http-request :crowberto
                              :put 200 (format "document/%s" doc-id)
                              {:archived false})
        ;; Verify document is unarchived
        (is (false? (:archived (t2/select-one :model/Document :id doc-id))))
        ;; Verify associated cards are unarchived
        (is (false? (:archived (t2/select-one :model/Card :id card1-id))))
        (is (false? (:archived (t2/select-one :model/Card :id card2-id))))
        ;; Verify other card remains unchanged
        (is (false? (:archived (t2/select-one :model/Card :id other-card-id))))))))

(deftest revert-document-archive-state-archives-and-restores-cards-test
  (let [mp (mt/metadata-provider)]
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Document {doc-id :id} {:name "Document with Card"
                                                 :document (documents.test-util/text->prose-mirror-ast "Doc")
                                                 :collection_id coll-id}
                   :model/Card {card-id :id} {:name "Document Card"
                                              :document_id doc-id
                                              :collection_id coll-id
                                              :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}]
      (mt/with-model-cleanup [:model/Revision]
        (mt/user-http-request :crowberto :put 200 (str "document/" doc-id)
                              {:document (documents.test-util/cards->prose-mirror-ast [card-id])})
        (mt/user-http-request :crowberto :put 200 (str "document/" doc-id) {:archived true})
        (let [revision-id (fn [archived?]
                            (:id (m/find-first #(= archived? (get-in % [:object :archived]))
                                               (t2/select :model/Revision :model "Document" :model_id doc-id))))
              live-id     (revision-id false)
              archived-id (revision-id true)]
          (testing "revert of an archived Document to a live revision restores its card"
            (mt/user-http-request :crowberto :post 200 "revision/revert"
                                  {:entity "document" :id doc-id :revision_id live-id})
            (is (= {:document false :card false}
                   {:document (t2/select-one-fn :archived :model/Document :id doc-id)
                    :card     (t2/select-one-fn :archived :model/Card :id card-id)})))
          (testing "revert of a live Document to an archived revision archives its card"
            (mt/user-http-request :crowberto :post 200 "revision/revert"
                                  {:entity "document" :id doc-id :revision_id archived-id})
            (is (= {:document true :card true}
                   {:document (t2/select-one-fn :archived :model/Document :id doc-id)
                    :card     (t2/select-one-fn :archived :model/Card :id card-id)}))))))))

(deftest document-archive-permissions-test
  (testing "Document archiving permission requirements"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {read-only-col :id} {}
                     :model/Collection {write-col :id} {}
                     :model/Document {read-only-doc-id :id} {:name "Read Only Document"
                                                             :document (documents.test-util/text->prose-mirror-ast "Read only")
                                                             :collection_id read-only-col}
                     :model/Document {write-doc-id :id} {:name "Write Document"
                                                         :document (documents.test-util/text->prose-mirror-ast "Writable")
                                                         :collection_id write-col}]
        (mt/with-group-for-user [group :rasta]
          ;; Grant read-only access to read-only collection
          (perms/grant-collection-read-permissions! group read-only-col)
          ;; Grant write access to write collection
          (perms/grant-collection-readwrite-permissions! group write-col)
          (testing "user with write permissions can archive document"
            (let [result (mt/user-http-request :rasta
                                               :put 200 (format "document/%s" write-doc-id)
                                               {:archived true})]
              (is (true? (:archived result)))))
          (testing "user without write permissions cannot archive document"
            (mt/user-http-request :rasta
                                  :put 403 (format "document/%s" read-only-doc-id)
                                  {:archived true})
            ;; Verify document wasn't archived
            (is (false? (:archived (t2/select-one :model/Document :id read-only-doc-id)))))
          (testing "user with write permissions can unarchive document"
            (let [result (mt/user-http-request :rasta
                                               :put 200 (format "document/%s" write-doc-id)
                                               {:archived false})]
              (is (false? (:archived result))))))))))

(deftest collection-archive-includes-documents-test
  (testing "Collection archiving includes documents and associated cards"
    (mt/with-temp [:model/Collection {coll-id :id} {:name "Collection to Archive"}
                   :model/Document {doc1-id :id} {:name "Document 1"
                                                  :document (documents.test-util/text->prose-mirror-ast "Doc 1")
                                                  :collection_id coll-id}
                   :model/Document {doc2-id :id} {:name "Document 2"
                                                  :document (documents.test-util/text->prose-mirror-ast "Doc 2")
                                                  :collection_id coll-id}
                   :model/Card {card1-id :id} {:name "Associated Card 1"
                                               :document_id doc1-id
                                               :collection_id coll-id
                                               :dataset_query (mt/mbql-query venues)}
                   :model/Card {card2-id :id} {:name "Associated Card 2"
                                               :document_id doc2-id
                                               :collection_id coll-id
                                               :dataset_query (mt/mbql-query users)}
                   :model/Card {standalone-card-id :id} {:name "Standalone Card"
                                                         :collection_id coll-id
                                                         :dataset_query (mt/mbql-query venues)}]
      (testing "archiving collection archives documents and all cards"
        (mt/user-http-request :crowberto
                              :put 200 (format "collection/%s" coll-id)
                              {:archived true})
        ;; Verify collection is archived
        (is (true? (:archived (t2/select-one :model/Collection :id coll-id))))
        ;; Verify documents are archived (not directly)
        (is (true? (:archived (t2/select-one :model/Document :id doc1-id))))
        (is (false? (:archived_directly (t2/select-one :model/Document :id doc1-id))))
        (is (true? (:archived (t2/select-one :model/Document :id doc2-id))))
        (is (false? (:archived_directly (t2/select-one :model/Document :id doc2-id))))
        ;; Verify all cards are archived (not directly)
        (is (true? (:archived (t2/select-one :model/Card :id card1-id))))
        (is (false? (:archived_directly (t2/select-one :model/Card :id card1-id))))
        (is (true? (:archived (t2/select-one :model/Card :id card2-id))))
        (is (false? (:archived_directly (t2/select-one :model/Card :id card2-id))))
        (is (true? (:archived (t2/select-one :model/Card :id standalone-card-id))))
        (is (false? (:archived_directly (t2/select-one :model/Card :id standalone-card-id)))))
      (testing "unarchiving collection restores documents and cards"
        (mt/user-http-request :crowberto
                              :put 200 (format "collection/%s" coll-id)
                              {:archived false})
        ;; Verify collection is unarchived
        (is (false? (:archived (t2/select-one :model/Collection :id coll-id))))
        ;; Verify documents are unarchived
        (is (false? (:archived (t2/select-one :model/Document :id doc1-id))))
        (is (false? (:archived (t2/select-one :model/Document :id doc2-id))))
        ;; Verify cards are unarchived
        (is (false? (:archived (t2/select-one :model/Card :id card1-id))))
        (is (false? (:archived (t2/select-one :model/Card :id card2-id))))
        (is (false? (:archived (t2/select-one :model/Card :id standalone-card-id))))))))

(deftest document-archived-directly-flag-test
  (testing "Document archived_directly flag behavior"
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Document {doc-id :id} {:name "Test Document"
                                                 :document (documents.test-util/text->prose-mirror-ast "Test")
                                                 :collection_id coll-id}
                   :model/Card {card-id :id} {:name "Associated Card"
                                              :document_id doc-id
                                              :collection_id coll-id
                                              :dataset_query (mt/mbql-query venues)}]
      (testing "directly archiving document sets archived_directly=true"
        (mt/user-http-request :crowberto
                              :put 200 (format "document/%s" doc-id)
                              {:archived true})
        (let [doc (t2/select-one :model/Document :id doc-id)
              card (t2/select-one :model/Card :id card-id)]
          (is (true? (:archived doc)))
          (is (true? (:archived_directly doc)))
          (is (true? (:archived card)))
          (is (false? (:archived_directly card)))))
      (testing "unarchiving directly archived document works"
        (mt/user-http-request :crowberto
                              :put 200 (format "document/%s" doc-id)
                              {:archived false})
        (let [doc (t2/select-one :model/Document :id doc-id)
              card (t2/select-one :model/Card :id card-id)]
          (is (false? (:archived doc)))
          (is (false? (:archived_directly doc)))
          (is (false? (:archived card)))
          (is (false? (:archived_directly card)))))
      ;; Archive via collection to test indirect archiving
      (testing "indirectly archiving via collection sets archived_directly=false"
        (mt/user-http-request :crowberto
                              :put 200 (format "collection/%s" coll-id)
                              {:archived true})
        (let [doc (t2/select-one :model/Document :id doc-id)
              card (t2/select-one :model/Card :id card-id)]
          (is (true? (:archived doc)))
          (is (false? (:archived_directly doc)))
          (is (true? (:archived card)))
          (is (false? (:archived_directly card)))))
      (testing "directly archived documents stay archived when collection is unarchived"
        (mt/user-http-request :crowberto
                              :put 200 (format "collection/%s" coll-id)
                              {:archived false})
        (mt/user-http-request :crowberto
                              :put 200 (format "document/%s" doc-id)
                              {:archived true})
        (mt/user-http-request :crowberto
                              :put 200 (format "collection/%s" coll-id)
                              {:archived true})
        (mt/user-http-request :crowberto
                              :put 200 (format "collection/%s" coll-id)
                              {:archived false})
        (let [doc (t2/select-one :model/Document :id doc-id)
              card (t2/select-one :model/Card :id card-id)]
          (is (true? (:archived doc)))
          (is (true? (:archived_directly doc)))
          (is (true? (:archived card)))
          (is (false? (:archived_directly card)))))
      (testing "a document that is not archived in an archived collection is archived as following it"
        (mt/user-http-request :crowberto
                              :put 200 (format "collection/%s" coll-id)
                              {:archived true})
        (mt/user-http-request :crowberto
                              :put 200 (format "document/%s" doc-id)
                              {:archived false})
        (mt/user-http-request :crowberto
                              :put 200 (format "document/%s" doc-id)
                              {:archived true})
        (is (=? {:archived true, :archived_directly false}
                (t2/select-one [:model/Document :archived :archived_directly] :id doc-id)))))))

(deftest archived-documents-filtering-test
  (testing "Archived documents are properly filtered from various endpoints"
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Document {active-doc-id :id} {:name "Active Document"
                                                        :document (documents.test-util/text->prose-mirror-ast "Active")
                                                        :collection_id coll-id}
                   :model/Document {archived-doc-id :id} {:name "Archived Document"
                                                          :document (documents.test-util/text->prose-mirror-ast "Archived")
                                                          :collection_id coll-id
                                                          :archived true}]
      (testing "GET /api/document/ excludes archived documents"
        (let [documents (mt/user-http-request :crowberto :get 200 "document/")
              document-names (set (map :name (:items documents)))]
          (is (contains? document-names "Active Document"))
          (is (not (contains? document-names "Archived Document")))))
      (testing "GET /api/document/:id returns 200 for archived documents"
        ;; Active document should be accessible
        (mt/user-http-request :crowberto :get 200 (format "document/%s" active-doc-id))
        ;; Archived document should return 404
        (mt/user-http-request :crowberto :get 200 (format "document/%s" archived-doc-id)))
      (testing "Collection items endpoint excludes archived documents"
        (let [items (mt/user-http-request :crowberto :get 200 (format "collection/%s/items" coll-id))
              item-names (set (map :name (:data items)))]
          (is (contains? item-names "Active Document"))
          (is (not (contains? item-names "Archived Document"))))))))

(deftest document-archive-events-test
  (testing "Document archiving publishes appropriate events"
    (mt/with-temp [:model/Document {doc-id :id} {:name "Event Test Document"
                                                 :document (documents.test-util/text->prose-mirror-ast "Event test")}]
      (testing "archiving document publishes archive event"
        (mt/with-model-cleanup [:model/Document]
          (let [events (atom [])]
            (with-redefs [events/publish-event! (fn [topic event]
                                                  (swap! events conj {:topic topic :event event}))]
              (mt/user-http-request :crowberto
                                    :put 200 (format "document/%s" doc-id)
                                    {:archived true})
              ;; Should have published document-archive event
              (is (some #(and (= :event/document-update (:topic %))
                              (some (comp true? :archived :object) (:changes (:event %))))
                        @events))))))
      (testing "unarchiving document publishes update event"
        (mt/with-model-cleanup [:model/Document]
          (let [events (atom [])]
            (with-redefs [events/publish-event! (fn [topic event]
                                                  (swap! events conj {:topic topic :event event}))]
              (mt/user-http-request :crowberto
                                    :put 200 (format "document/%s" doc-id)
                                    {:archived false})
              ;; Should have published document-update event (not archive event)
              (is (some #(and (= :event/document-update (:topic %))
                              (some (comp false? :archived :object) (:changes (:event %))))
                        @events)))))))))

(deftest document-archive-transaction-rollback-test
  (testing "Document archiving transaction rollback on failure"
    (mt/with-temp [:model/Document {doc-id :id} {:name "Transaction Test Document"
                                                 :document (documents.test-util/text->prose-mirror-ast "Transaction test")}
                   :model/Card {card-id :id} {:name "Associated Card"
                                              :document_id doc-id
                                              :dataset_query (mt/mbql-query venues)}]
      ;; Simulate a failure during card archiving
      (testing "failure during card archiving rolls back document archiving"
        (let [orig-update! (mt/original-fn #'t2/update!)]
          (mt/with-dynamic-fn-redefs [t2/update! (fn [model & args]
                                                   (if (and (= model :model/Card) (:archived (last args)))
                                                     (throw (ex-info "Simulated card archive failure" {}))
                                                     (apply orig-update! model args)))]
            (mt/user-http-request :crowberto
                                  :put 500 (format "document/%s" doc-id)
                                  {:archived true})
            ;; Verify document wasn't archived due to rollback
            (is (false? (:archived (t2/select-one :model/Document :id doc-id))))
            (is (false? (:archived (t2/select-one :model/Card :id card-id))))))))))

(deftest document-archive-mixed-scenarios-test
  (testing "Mixed archiving scenarios - documents with different archival states"
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Document {directly-archived-doc :id} {:name "Directly Archived Document"
                                                                :document (documents.test-util/text->prose-mirror-ast "Direct")
                                                                :collection_id coll-id
                                                                :archived true
                                                                :archived_directly true}
                   :model/Document {collection-archived-doc :id} {:name "Collection Archived Document"
                                                                  :document (documents.test-util/text->prose-mirror-ast "Collection")
                                                                  :collection_id coll-id
                                                                  :archived false
                                                                  :archived_directly false}
                   :model/Document {active-doc :id} {:name "Active Document"
                                                     :document (documents.test-util/text->prose-mirror-ast "Active")
                                                     :collection_id coll-id}]
      (testing "unarchiving collection only restores collection-archived documents"
        (mt/user-http-request :crowberto
                              :put 200 (format "collection/%s" coll-id)
                              {:archived true})
        (mt/user-http-request :crowberto
                              :put 200 (format "collection/%s" coll-id)
                              {:archived false})
        ;; Directly archived document should remain archived
        (is (true? (:archived (t2/select-one :model/Document :id directly-archived-doc))))
        (is (true? (:archived_directly (t2/select-one :model/Document :id directly-archived-doc))))
        ;; Collection archived document should be unarchived
        (is (false? (:archived (t2/select-one :model/Document :id collection-archived-doc))))
        (is (false? (:archived_directly (t2/select-one :model/Document :id collection-archived-doc))))
        ;; Active document should remain active
        (is (false? (:archived (t2/select-one :model/Document :id active-doc))))))))

(deftest document-archive-edge-cases-test
  (testing "Document archiving edge cases"
    (testing "archiving already archived document is idempotent"
      (mt/with-temp [:model/Document {doc-id :id} {:name "Already Archived"
                                                   :document (documents.test-util/text->prose-mirror-ast "Already archived")
                                                   :archived true
                                                   :archived_directly true}]
        (let [result (mt/user-http-request :crowberto
                                           :put 200 (format "document/%s" doc-id)
                                           {:archived true})]
          (is (true? (:archived result)))
          (is (true? (:archived_directly (t2/select-one :model/Document :id doc-id)))))))
    (testing "unarchiving already active document is idempotent"
      (mt/with-temp [:model/Document {doc-id :id} {:name "Already Active"
                                                   :document (documents.test-util/text->prose-mirror-ast "Already active")}]
        (let [result (mt/user-http-request :crowberto
                                           :put 200 (format "document/%s" doc-id)
                                           {:archived false})]
          (is (false? (:archived result))))))
    (testing "archiving document in trash collection"
      (let [trash-collection-id (collection/trash-collection-id)]
        (mt/with-temp [:model/Document {doc-id :id} {:name "Document in Trash"
                                                     :document (documents.test-util/text->prose-mirror-ast "In trash")
                                                     :collection_id trash-collection-id}]
          ;; Should be able to archive document in trash
          (let [result (mt/user-http-request :crowberto
                                             :put 200 (format "document/%s" doc-id)
                                             {:archived true})]
            (is (true? (:archived result)))))))
    (testing "document with no associated cards"
      (mt/with-temp [:model/Document {doc-id :id} {:name "No Cards Document"
                                                   :document (documents.test-util/text->prose-mirror-ast "No cards")}]
        (let [result (mt/user-http-request :crowberto
                                           :put 200 (format "document/%s" doc-id)
                                           {:archived true})]
          (is (true? (:archived result)))
          ;; Should not fail even with no associated cards
          (is (zero? (t2/count :model/Card :document_id doc-id))))))
    (testing "archiving and updating other fields simultaneously"
      (mt/with-temp [:model/Document {doc-id :id} {:name "Original Name"
                                                   :document (documents.test-util/text->prose-mirror-ast "Original")}]
        (let [result (mt/user-http-request :crowberto
                                           :put 200 (format "document/%s" doc-id)
                                           {:archived true
                                            :name "Updated Name"
                                            :document (documents.test-util/text->prose-mirror-ast "Updated content")})]
          (is (true? (:archived result)))
          (is (= "Updated Name" (:name result)))
          (is (= (documents.test-util/text->prose-mirror-ast "Updated content") (:document result))))))))

(deftest delete-document-basic-test
  (testing "DELETE /api/document/:id - basic document deletion"
    (mt/with-temp [:model/Document {doc-id :id} {:name "Test Document"
                                                 :document (documents.test-util/text->prose-mirror-ast "Test content")
                                                 :archived true}]
      (testing "can delete archived document"
        (mt/user-http-request :crowberto :delete (format "document/%s" doc-id))
        ;; Verify document is actually deleted from database
        (is (nil? (t2/select-one :model/Document :id doc-id))))
      (testing "cannot delete same document twice"
        (mt/user-http-request :crowberto :delete 404 (format "document/%s" doc-id))))))

(deftest delete-document-not-archived-test
  (testing "DELETE /api/document/:id - cannot delete non-archived document"
    (mt/with-temp [:model/Document {doc-id :id} {:name "Active Document"
                                                 :document (documents.test-util/text->prose-mirror-ast "Active content")
                                                 :archived false}]
      (testing "returns 400 error when trying to delete non-archived document"
        (mt/user-http-request :crowberto :delete 400 (format "document/%s" doc-id))
        ;; Verify document still exists
        (is (some? (t2/select-one :model/Document :id doc-id)))))))

(deftest delete-document-permissions-test
  (testing "DELETE /api/document/:id - permission requirements"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {read-only-col :id} {}
                     :model/Collection {write-col :id} {}
                     :model/Document {read-only-doc-id :id} {:name "Read Only Document"
                                                             :document (documents.test-util/text->prose-mirror-ast "Read only")
                                                             :collection_id read-only-col
                                                             :archived true}
                     :model/Document {write-doc-id :id} {:name "Write Document"
                                                         :document (documents.test-util/text->prose-mirror-ast "Writable")
                                                         :collection_id write-col
                                                         :archived true}]
        (mt/with-group-for-user [group :rasta]
          ;; Grant read-only access to read-only collection
          (perms/grant-collection-read-permissions! group read-only-col)
          ;; Grant write access to write collection
          (perms/grant-collection-readwrite-permissions! group write-col)
          (testing "user with write permissions can delete archived document"
            (mt/user-http-request :rasta :delete (format "document/%s" write-doc-id))
            ;; Verify document is deleted
            (is (nil? (t2/select-one :model/Document :id write-doc-id))))
          (testing "user without write permissions cannot delete archived document"
            (mt/user-http-request :rasta :delete 403 (format "document/%s" read-only-doc-id))
            ;; Verify document still exists
            (is (some? (t2/select-one :model/Document :id read-only-doc-id)))))))))

(deftest delete-document-with-cards-test
  (testing "DELETE /api/document/:id - deletes document with associated cards"
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Document {doc-id :id} {:name "Document with Cards"
                                                 :document (documents.test-util/text->prose-mirror-ast "Doc with cards")
                                                 :collection_id coll-id
                                                 :archived true}
                   :model/Card {card1-id :id} {:name "Associated Card 1"
                                               :document_id doc-id
                                               :collection_id coll-id
                                               :dataset_query (mt/mbql-query venues)
                                               :archived true}
                   :model/Card {card2-id :id} {:name "Associated Card 2"
                                               :document_id doc-id
                                               :collection_id coll-id
                                               :dataset_query (mt/mbql-query users)
                                               :archived true}
                   :model/Card {other-card-id :id} {:name "Other Card"
                                                    :collection_id coll-id
                                                    :dataset_query (mt/mbql-query venues)}]
      (testing "deleting document also deletes associated cards via cascade"
        (mt/user-http-request :crowberto :delete (format "document/%s" doc-id))
        ;; Verify document is deleted
        (is (nil? (t2/select-one :model/Document :id doc-id)))
        ;; Verify associated cards are deleted (assuming CASCADE DELETE in schema)
        (is (nil? (t2/select-one :model/Card :id card1-id)))
        (is (nil? (t2/select-one :model/Card :id card2-id)))
        ;; Verify non-associated card still exists
        (is (some? (t2/select-one :model/Card :id other-card-id)))))))

(deftest delete-document-nonexistent-test
  (testing "DELETE /api/document/:id - returns 404 for nonexistent document"
    (mt/user-http-request :crowberto :delete 404 "document/999999")))

(deftest delete-document-events-test
  (testing "DELETE /api/document/:id - publishes delete event"
    (mt/with-temp [:model/Document {doc-id :id} {:name "Event Test Document"
                                                 :document (documents.test-util/text->prose-mirror-ast "Event test")
                                                 :archived true}]
      (let [events (atom [])]
        (with-redefs [events/publish-event! (fn [topic event]
                                              (swap! events conj {:topic topic :event event}))]
          (mt/user-http-request :crowberto :delete 204 (format "document/%s" doc-id))
          ;; Should have published document-delete event
          (is (some #(= :event/document-delete (:topic %)) @events))
          (let [delete-event (first (filter #(= :event/document-delete (:topic %)) @events))]
            (is (= "Event Test Document" (get-in delete-event [:event :changes 0 :previous-object :name])))
            (is (= (mt/user->id :crowberto) (get-in delete-event [:event :user-id])))))))))

(deftest document-position-reconciliation-on-create-test
  (testing "Position reconciliation works for new documents via API"
    (mt/with-temp [:model/Collection {collection-id :id} {:name "Test Collection"}]
      ;; Create existing document with position 3 via API
      (let [existing-doc-result (mt/user-http-request :crowberto
                                                      :post 200 "document/"
                                                      {:name "Existing Document"
                                                       :document (documents.test-util/text->prose-mirror-ast "Existing doc")
                                                       :collection_id collection-id
                                                       :collection_position 3})
            existing-doc-id (:id existing-doc-result)]
        (testing "inserting document at existing position shifts others"
          ;; Insert new document at position 3 via API - should shift existing document
          (let [new-doc-result (mt/user-http-request :crowberto
                                                     :post 200 "document/"
                                                     {:name "New Document"
                                                      :document (documents.test-util/text->prose-mirror-ast "New doc")
                                                      :collection_id collection-id
                                                      :collection_position 3})]
            ;; New document should have position 3
            (is (= 3 (:collection_position new-doc-result)))
            ;; Existing document should be shifted to position 4
            (let [shifted-document (t2/select-one :model/Document :id existing-doc-id)]
              (is (= 4 (:collection_position shifted-document))))))
        (testing "inserting document without position works"
          (let [no-position-result (mt/user-http-request :crowberto
                                                         :post 200 "document/"
                                                         {:name "No Position Document"
                                                          :document (documents.test-util/text->prose-mirror-ast "No position doc")
                                                          :collection_id collection-id})]
            (is (nil? (:collection_position no-position-result)))))))))

(deftest document-position-reconciliation-on-update-test
  (testing "Position reconciliation works for document updates via API"
    (mt/with-temp [:model/Collection {collection-id :id} {:name "Test Collection"}]
      ;; Create documents with positions via API
      (let [doc1-result (mt/user-http-request :crowberto
                                              :post 200 "document/"
                                              {:name "Document 1"
                                               :document (documents.test-util/text->prose-mirror-ast "Doc 1")
                                               :collection_id collection-id
                                               :collection_position 1})
            doc2-result (mt/user-http-request :crowberto
                                              :post 200 "document/"
                                              {:name "Document 2"
                                               :document (documents.test-util/text->prose-mirror-ast "Doc 2")
                                               :collection_id collection-id
                                               :collection_position 2})
            doc3-result (mt/user-http-request :crowberto
                                              :post 200 "document/"
                                              {:name "Document 3"
                                               :document (documents.test-util/text->prose-mirror-ast "Doc 3")
                                               :collection_id collection-id
                                               :collection_position 3})
            doc1-id (:id doc1-result)
            doc2-id (:id doc2-result)
            doc3-id (:id doc3-result)]
        (testing "moving document to different position reconciles others"
          ;; Move document 3 to position 1 via API - should shift others
          (let [updated-doc3 (mt/user-http-request :crowberto
                                                   :put 200 (format "document/%s" doc3-id)
                                                   {:collection_position 1})]
            ;; Document 3 should now be at position 1
            (is (= 1 (:collection_position updated-doc3)))
            ;; Check that other documents were shifted
            (let [doc1 (t2/select-one :model/Document :id doc1-id)
                  doc2 (t2/select-one :model/Document :id doc2-id)]
              ;; Original documents should be shifted
              (is (= 2 (:collection_position doc1)))
              (is (= 3 (:collection_position doc2))))))
        (testing "moving document to different collection reconciles both"
          (mt/with-temp [:model/Collection {other-collection-id :id} {:name "Other Collection"}]
            ;; Move document 1 to other collection at position 1 via API
            (let [moved-doc (mt/user-http-request :crowberto
                                                  :put 200 (format "document/%s" doc1-id)
                                                  {:collection_id other-collection-id
                                                   :collection_position 1})]
              ;; Moved document should be in new collection at position 1
              (is (= other-collection-id (:collection_id moved-doc)))
              (is (= 1 (:collection_position moved-doc)))
              ;; Document 2 should be shifted down in original collection
              (let [doc2 (t2/select-one :model/Document :id doc2-id)]
                (is (= 2 (:collection_position doc2)))))))))))

(deftest document-collection-position-field-handling-test
  (testing "Document model supports collection_position field via API"
    (mt/with-temp [:model/Collection {collection-id :id} {:name "Test Collection"}]
      (testing "collection_position is stored and retrieved correctly"
        (let [document-result (mt/user-http-request :crowberto
                                                    :post 200 "document/"
                                                    {:name "Positioned Document"
                                                     :document (documents.test-util/text->prose-mirror-ast "Positioned doc")
                                                     :collection_id collection-id
                                                     :collection_position 5})]
          (is (= 5 (:collection_position document-result)))))
      (testing "collection_position can be updated"
        (let [document-result (mt/user-http-request :crowberto
                                                    :post 200 "document/"
                                                    {:name "Update Position Document"
                                                     :document (documents.test-util/text->prose-mirror-ast "Update position doc")
                                                     :collection_id collection-id
                                                     :collection_position 5})
              document-id (:id document-result)
              updated-result (mt/user-http-request :crowberto
                                                   :put 200 (format "document/%s" document-id)
                                                   {:collection_position 10})]
          (is (= 10 (:collection_position updated-result)))))
      (testing "collection_position can be set to nil"
        (let [document-result (mt/user-http-request :crowberto
                                                    :post 200 "document/"
                                                    {:name "Nil Position Document"
                                                     :document (documents.test-util/text->prose-mirror-ast "Nil position doc")
                                                     :collection_id collection-id
                                                     :collection_position 5})
              document-id (:id document-result)
              updated-result (mt/user-http-request :crowberto
                                                   :put 200 (format "document/%s" document-id)
                                                   {:collection_position nil})]
          (is (nil? (:collection_position updated-result))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                            PUBLIC SHARING ENDPOINTS                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- shared-document []
  {:public_uuid       (str (random-uuid))
   :made_public_by_id (mt/user->id :crowberto)})

(defn- document-with-public-link
  "Create test Document data including a public UUID and made_public_by_id.

  Accepts an `overrides` map to customize the returned Document attributes. Base attributes include
  `:name`, `:document` (ProseMirror AST), `:public_uuid`, and `:made_public_by_id`."
  [overrides]
  (merge {:name "Test Document"
          :document (documents.test-util/text->prose-mirror-ast "Test content")}
         (shared-document)
         overrides))

;;; -------------------------------------- POST /api/document/:id/public-link ---------------------------------------

(deftest share-document-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (testing "Test that we can share a Document"
      (mt/with-temp [:model/Document document {:name "Test Document"
                                               :document (documents.test-util/text->prose-mirror-ast "Test content")}]
        (let [{uuid :uuid} (mt/user-http-request :crowberto :post 200
                                                 (format "document/%d/public-link" (:id document)))]
          (is (t2/exists? :model/Document :id (:id document), :public_uuid uuid))
          (testing "Test that if a Document has already been shared we reuse the existing UUID"
            (is (= uuid
                   (:uuid (mt/user-http-request :crowberto :post 200
                                                (format "document/%d/public-link" (:id document))))))))))
    (mt/with-temp [:model/Document document {:name "Test Document"
                                             :document (documents.test-util/text->prose-mirror-ast "Test content")}]
      (testing "Test that we *cannot* share a Document if we aren't admins"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :post 403 (format "document/%d/public-link" (:id document))))))
      (testing "Test that we *cannot* share a Document if the setting is disabled"
        (mt/with-temporary-setting-values [enable-public-sharing false]
          (is (= "Public sharing is not enabled."
                 (mt/user-http-request :crowberto :post 400 (format "document/%d/public-link" (:id document))))))))
    (testing "Test that we get a 404 if the Document doesn't exist"
      (is (= "Not found."
             (mt/user-http-request :crowberto :post 404 (format "document/%d/public-link" Integer/MAX_VALUE)))))))

(defn- embed-cards-in-document!
  [document-id card-ids]
  (t2/update! :model/Document :id document-id
              {:document (documents.test-util/cards->prose-mirror-ast card-ids)}))

(deftest share-document-on-routed-database-test
  (when config/ee-available?
    (testing "POST /api/document/:id/public-link"
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/with-premium-features #{:database-routing}
          (testing "a Document embedding a question on a routed database that does not allow anonymous access cannot
                 be shared"
            (mt/with-temp [:model/DatabaseRouter _        {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Document       document {}
                           :model/Card           card     {:document_id (:id document)}]
              (embed-cards-in-document! (:id document) [(:id card)])
              (is (= (public-sharing.test-util/anonymous-access-refused-message (:name (mt/db)))
                     (mt/user-http-request :crowberto :post 400
                                           (format "document/%d/public-link" (:id document)))))
              (is (not (t2/exists? :model/Document :id (:id document), :public_uuid [:not= nil])))))
          (testing "once an admin allows anonymous access it can"
            (mt/with-temp [:model/DatabaseRouter _        {:database_id              (mt/id)
                                                           :user_attribute           "db_name"
                                                           :anonymous_access_granted true}
                           :model/Document       document {}
                           :model/Card           card     {:document_id (:id document)}]
              (embed-cards-in-document! (:id document) [(:id card)])
              (is (=? {:uuid string?}
                      (mt/user-http-request :crowberto :post 200
                                            (format "document/%d/public-link" (:id document)))))))
          (testing "a question the Document owns but does not embed is served by no public route, so it does not refuse"
            (mt/with-temp [:model/DatabaseRouter _        {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Document       document {}
                           :model/Card           _        {:document_id (:id document)}]
              (is (=? {:uuid string?}
                      (mt/user-http-request :crowberto :post 200
                                            (format "document/%d/public-link" (:id document)))))))
          (testing "the permission check runs before the refusal, so a non-admin is refused generically and the
                 explanation naming the database reaches only a viewer who could act on it"
            (mt/with-temp [:model/DatabaseRouter _        {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Document       document {}
                           :model/Card           card     {:document_id (:id document)}]
              (embed-cards-in-document! (:id document) [(:id card)])
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :post 403
                                           (format "document/%d/public-link" (:id document)))))))
          (testing "an already-shared Document still returns its existing link, so a dead one stays deletable"
            (mt/with-temp [:model/DatabaseRouter _        {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Document       document (document-with-public-link {})
                           :model/Card           card     {:document_id (:id document)}]
              (embed-cards-in-document! (:id document) [(:id card)])
              (is (= (:public_uuid document)
                     (:uuid (mt/user-http-request :crowberto :post 200
                                                  (format "document/%d/public-link" (:id document))))))))
          (testing "a Document embedding nothing queries nothing, so it can"
            (mt/with-temp [:model/DatabaseRouter _        {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Document       document {}]
              (is (=? {:uuid string?}
                      (mt/user-http-request :crowberto :post 200
                                            (format "document/%d/public-link" (:id document))))))))
        (testing "without the database-routing feature it is still refused: the router refuses anonymous queries either way"
          (mt/with-premium-features #{}
            (mt/with-temp [:model/DatabaseRouter _        {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Document       document {}
                           :model/Card           card     {:document_id (:id document)}]
              (embed-cards-in-document! (:id document) [(:id card)])
              (is (= (public-sharing.test-util/anonymous-access-refused-message (:name (mt/db)))
                     (mt/user-http-request :crowberto :post 400
                                           (format "document/%d/public-link" (:id document)))))
              (is (not (t2/exists? :model/Document :id (:id document), :public_uuid [:not= nil]))))))))))

(deftest delete-public-link-test
  (testing "DELETE /api/document/:id/public-link"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (testing "Test that we can unshare a Document"
        (mt/with-temp [:model/Document document (document-with-public-link {})]
          (mt/user-http-request :crowberto :delete 204 (format "document/%d/public-link" (:id document)))
          (is (not (t2/exists? :model/Document :id (:id document), :public_uuid (:public_uuid document))))))
      (testing "Test that we *cannot* unshare a Document if we are not admins"
        (mt/with-temp [:model/Document document (document-with-public-link {})]
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :delete 403 (format "document/%d/public-link" (:id document)))))))
      (testing "Test that we get a 404 if Document isn't shared"
        (mt/with-temp [:model/Document document {:name "Test Document"
                                                 :document (documents.test-util/text->prose-mirror-ast "Test content")}]
          (is (= "Not found."
                 (mt/user-http-request :crowberto :delete 404 (format "document/%d/public-link" (:id document)))))))
      (testing "Test that we get a 404 if Document doesn't exist"
        (is (= "Not found."
               (mt/user-http-request :crowberto :delete 404 (format "document/%d/public-link" Integer/MAX_VALUE))))))))

(deftest fetch-public-documents-test
  (testing "GET /api/document/public"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Document _document (document-with-public-link {:name "Public Document"
                                                                           :document (documents.test-util/text->prose-mirror-ast "Public content")})]
        (testing "Test that it requires superuser"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 "document/public"))))
        (testing "Test that superusers can fetch a list of publicly-accessible documents"
          (is (= [{:name true, :id true, :public_uuid true}]
                 (for [doc (mt/user-http-request :crowberto :get 200 "document/public")]
                   (m/map-vals boolean doc)))))))))

;;; ---------------------------------------- GET /api/public/document/:uuid ----------------------------------------------

(deftest fetch-public-document-test
  (testing "GET /api/public/document/:uuid"
    (testing "Test that we can fetch a public Document"
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/with-temp [:model/Document document (document-with-public-link {:name "Public Test Document"
                                                                            :document (documents.test-util/text->prose-mirror-ast "Public test content")})]
          (is (partial= {:name "Public Test Document"
                         :document (documents.test-util/text->prose-mirror-ast "Public test content")
                         :id (:id document)}
                        (mt/client :get 200 (str "public/document/" (:public_uuid document))))))))))

(deftest public-document-returns-only-safe-fields-test
  (testing "GET /api/public/document/:uuid should only return safe fields"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Document document (document-with-public-link {:name "Public Test Document"
                                                                          :document (documents.test-util/text->prose-mirror-ast "Public test content")})]
        (let [result (mt/client :get 200 (str "public/document/" (:public_uuid document)))]
          (testing "Should include safe fields"
            (is (contains? result :id))
            (is (contains? result :name))
            (is (contains? result :document))
            (is (contains? result :created_at))
            (is (contains? result :updated_at)))
          (testing "Should not include sensitive fields"
            (is (not (contains? result :public_uuid)))
            (is (not (contains? result :made_public_by_id)))
            (is (not (contains? result :collection_id)))
            (is (not (contains? result :description)))))))))

(deftest get-public-document-errors-test
  (testing "GET /api/public/document/:uuid"
    (testing "Shouldn't be able to fetch a public Document if public sharing is disabled"
      (mt/with-temporary-setting-values [enable-public-sharing false]
        (mt/with-temp [:model/Document document (document-with-public-link {})]
          (is (= "An error occurred."
                 (mt/client :get 400 (str "public/document/" (:public_uuid document))))))))
    (testing "Should get a 404 if the Document doesn't exist"
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (is (= "Not found."
               (mt/client :get 404 (str "public/document/" (random-uuid)))))))))

(deftest share-archived-document-test
  (testing "POST /api/document/:id/public-link should not work for archived documents"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Document document {:name "Archived Document"
                                               :document (documents.test-util/text->prose-mirror-ast "Archived content")
                                               :archived true}]
        (is (= "Not found."
               (mt/user-http-request :crowberto :post 404 (format "document/%d/public-link" (:id document)))))))))

(deftest unshare-archived-document-test
  (testing "DELETE /api/document/:id/public-link should not work for archived documents"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Document document (document-with-public-link {:name "Archived Shared Document"
                                                                          :document (documents.test-util/text->prose-mirror-ast "Archived shared content")
                                                                          :archived true})]
        (is (= "Not found."
               (mt/user-http-request :crowberto :delete 404 (format "document/%d/public-link" (:id document)))))))))

(deftest public-document-not-accessible-when-archived-test
  (testing "GET /api/public/document/:uuid should not work for archived documents"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Document document (document-with-public-link {})]
        (let [uuid (:public_uuid document)]
          (testing "Document is accessible when not archived"
            (is (= 200
                   (:status (mt/client-full-response :get (str "public/document/" uuid))))))
          (testing "Document is not accessible after archiving"
            (t2/update! :model/Document :id (:id document) {:archived true})
            (is (= "Not found."
                   (mt/client :get 404 (str "public/document/" uuid))))))))))

(deftest public-document-listing-excludes-archived-test
  (testing "GET /api/document/public should not include archived documents"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Document active-doc (document-with-public-link {:name "Active Public Document"
                                                                            :document (documents.test-util/text->prose-mirror-ast "Active content")})
                     :model/Document _archived-doc (document-with-public-link {:name "Archived Public Document"
                                                                               :document (documents.test-util/text->prose-mirror-ast "Archived content")
                                                                               :archived true})]
        (let [public-docs (mt/user-http-request :crowberto :get 200 "document/public")
              public-doc-ids (set (map :id public-docs))]
          (testing "Active document should be in the list"
            (is (contains? public-doc-ids (:id active-doc))))
          (testing "Archived document should not be in the list"
            (is (= 1 (count public-docs)))))))))

(deftest download-document-card-test
  (testing "POST /api/document/:document-id/card/:card-id/query/:export-format"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {coll-id :id} {}
                     :model/Card {card-id :id} {:name "Test Card"
                                                :dataset_query (mt/mbql-query venues {:limit 10})
                                                :display :table
                                                :collection_id coll-id}
                     :model/Document {doc-id :id} {:name "Test Document"
                                                   :collection_id coll-id
                                                   :document {:type "doc"
                                                              :content [{:type "cardEmbed"
                                                                         :attrs {:id card-id}}]}}]
        (t2/update! :model/Card :id card-id {:document_id doc-id})
        (mt/with-group-for-user [group :rasta {:name "Rasta Group"}]
          (testing "Read-only users can download"
            (perms/grant-collection-read-permissions! group coll-id)
            (let [response (mt/user-http-request :rasta
                                                 :post 200
                                                 (format "document/%s/card/%s/query/csv" doc-id card-id)
                                                 {:parameters []
                                                  :format_rows false
                                                  :pivot_results false})]
              (is (some? response))
              (is (string? response))))
          (testing "No access returns 403"
            (perms/revoke-collection-permissions! group coll-id)
            (mt/user-http-request :rasta
                                  :post 403
                                  (format "document/%s/card/%s/query/csv" doc-id card-id)
                                  {:parameters []
                                   :format_rows false
                                   :pivot_results false}))
          (testing "Card not in document returns 404"
            (perms/grant-collection-read-permissions! group coll-id)
            (mt/with-temp [:model/Card {other-card-id :id} {:name "Other Card"
                                                            :dataset_query (mt/mbql-query venues {:limit 5})
                                                            :display :table
                                                            :collection_id coll-id}]
              (mt/user-http-request :rasta
                                    :post 404
                                    (format "document/%s/card/%s/query/csv" doc-id other-card-id)
                                    {:parameters []
                                     :format_rows false
                                     :pivot_results false})))
          (testing "Archived document returns 404"
            (t2/update! :model/Document :id doc-id {:archived true})
            (mt/user-http-request :rasta
                                  :post 404
                                  (format "document/%s/card/%s/query/csv" doc-id card-id)
                                  {:parameters []
                                   :format_rows false
                                   :pivot_results false})))))))

(deftest download-document-card-respects-download-permissions-test
  (testing "POST /api/document/:document-id/card/:card-id/query/:export-format respects database download permissions"
    (mt/when-ee-evailable
     (mt/with-premium-features #{:advanced-permissions}
       (mt/with-non-admin-groups-no-root-collection-perms
         (mt/with-temp [:model/Collection {coll-id :id} {}
                        :model/Card {card-id :id} {:name "Test Card"
                                                   :dataset_query (mt/mbql-query venues {:limit 10})
                                                   :display :table
                                                   :collection_id coll-id}
                        :model/Document {doc-id :id} {:name "Test Document"
                                                      :collection_id coll-id
                                                      :document {:type "doc"
                                                                 :content [{:type "cardEmbed"
                                                                            :attrs {:id card-id}}]}}]
           (t2/update! :model/Card :id card-id {:document_id doc-id})
           (let [all-users-group (perms/all-users-group)]
             ;; Grant collection read permissions so user can access the document
             (perms/grant-collection-read-permissions! all-users-group coll-id)
             (testing "User without download permissions yields permissions error"
               ;; Set download permissions to :no (no downloads allowed) for All Users group
               (data-perms/set-database-permission! all-users-group (mt/id) :perms/download-results :no)
               (is (malli= [:map
                            [:status [:= "failed"]]
                            [:error_type [:= "missing-required-permissions"]]]
                           (mt/user-http-request :rasta
                                                 :post 403
                                                 (format "document/%s/card/%s/query/csv" doc-id card-id)
                                                 {:parameters []
                                                  :format_rows false
                                                  :pivot_results false}))))
             (testing "User with limited download permissions (10k rows) can download"
               (data-perms/set-database-permission! all-users-group (mt/id) :perms/download-results :ten-thousand-rows)
               (let [response (mt/user-http-request :rasta
                                                    :post 200
                                                    (format "document/%s/card/%s/query/csv" doc-id card-id)
                                                    {:parameters []
                                                     :format_rows false
                                                     :pivot_results false})]
                 (is (some? response))
                 (is (string? response))))
             (testing "User with full download permissions can download"
               (data-perms/set-database-permission! all-users-group (mt/id) :perms/download-results :one-million-rows)
               (let [response (mt/user-http-request :rasta
                                                    :post 200
                                                    (format "document/%s/card/%s/query/csv" doc-id card-id)
                                                    {:parameters []
                                                     :format_rows false
                                                     :pivot_results false})]
                 (is (some? response))
                 (is (string? response)))))))))))

(deftest post-document-to-personal-collection-test
  (testing "POST /api/document/ - creating a document in a personal collection"
    (mt/with-model-cleanup [:model/Document]
      (let [personal-coll-id (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :rasta))]
        (testing "User can create a document in their own personal collection"
          (let [result (mt/user-http-request :rasta
                                             :post 200 "document/"
                                             {:name "Personal Document"
                                              :document (documents.test-util/text->prose-mirror-ast "My personal notes")
                                              :collection_id personal-coll-id})]
            (is (pos? (:id result)))
            (is (= "Personal Document" (:name result)))
            (is (= personal-coll-id (:collection_id result)))
            (testing "Document is successfully saved in the database"
              (let [doc (t2/select-one :model/Document :id (:id result))]
                (is (some? doc))
                (is (= personal-coll-id (:collection_id doc)))
                (is (= "Personal Document" (:name doc)))))))
        (testing "Admin can also create a document in someone else's personal collection"
          (let [result (mt/user-http-request :crowberto
                                             :post 200 "document/"
                                             {:name "Admin Document in Personal Collection"
                                              :document (documents.test-util/text->prose-mirror-ast "Admin's notes")
                                              :collection_id personal-coll-id})]
            (is (pos? (:id result)))
            (is (= personal-coll-id (:collection_id result)))))
        (testing "Other users cannot create documents in someone else's personal collection"
          (mt/user-http-request :lucky
                                :post 403 "document/"
                                {:name "Should Fail"
                                 :document (documents.test-util/text->prose-mirror-ast "Should not be created")
                                 :collection_id personal-coll-id}))))))

(deftest document-list-excludes-exploration-documents-test
  (testing "GET /api/document excludes documents attached to an exploration"
    (mt/with-temp [:model/Collection {coll-id :id} {:name "Doc List Collection"}
                   :model/Exploration {expl-id :id} {:name       "List Exclusion Expl"
                                                     :creator_id (mt/user->id :crowberto)
                                                     :collection_id coll-id}
                   :model/Document _ {:name          "Standalone Doc"
                                      :document      (documents.test-util/text->prose-mirror-ast "standalone")
                                      :collection_id coll-id}
                   :model/Document _ {:name           "Exploration Summary"
                                      :document       (documents.test-util/text->prose-mirror-ast "attached")
                                      :collection_id  coll-id
                                      :exploration_id expl-id}]
      (let [doc-names (->> (mt/user-http-request :crowberto :get 200 "document/")
                           :items
                           (map :name)
                           set)]
        (testing "standalone documents are listed"
          (is (contains? doc-names "Standalone Doc")))
        (testing "exploration-attached documents are not (matching search / recents / collection items)"
          (is (not (contains? doc-names "Exploration Summary"))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                  EMBEDDING CARDS THE USER CAN READ BUT COULD NOT AUTHOR (UXW-5037)                             |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- card-embed-ast
  "ProseMirror AST embedding a single card by id."
  [card-id]
  {:type "doc"
   :content [{:type "cardEmbed" :attrs {:id card-id :name nil}}
             {:type "paragraph"}]})

(deftest post-document-embedding-existing-native-card-without-native-perms-test
  (testing "POST /api/document/ - user without native perms can embed an existing native card they can read (UXW-5037)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Document :model/Card]
        (mt/with-temp [:model/Collection {coll-id :id} {}
                       :model/Card {native-card-id :id} {:name          "Existing Native Card"
                                                         :collection_id coll-id
                                                         :dataset_query (mt/native-query
                                                                         {:query "SELECT COUNT(*) FROM VENUES"})
                                                         :display       :scalar}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) coll-id)
          (mt/with-restored-data-perms!
            (data-perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :query-builder)
            (let [result (mt/user-http-request :rasta
                                               :post 200 "document/"
                                               {:name          "Doc referencing native card"
                                                :collection_id coll-id
                                                :document      (card-embed-ast native-card-id)})
                  cloned-card (t2/select-one :model/Card :document_id (:id result))]
              (testing "the embedded card is cloned into the document with the same query"
                (is (some? cloned-card))
                (is (not= native-card-id (:id cloned-card)))
                (is (= (t2/select-one-fn :dataset_query :model/Card :id native-card-id)
                       (:dataset_query cloned-card)))))))))))

(deftest put-document-embedding-existing-native-card-without-native-perms-test
  (testing "PUT /api/document/:id - user without native perms can embed an existing native card they can read (UXW-5037)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Card]
        (mt/with-temp [:model/Collection {coll-id :id} {}
                       :model/Card {native-card-id :id} {:name          "Existing Native Card"
                                                         :collection_id coll-id
                                                         :dataset_query (mt/native-query
                                                                         {:query "SELECT COUNT(*) FROM VENUES"})
                                                         :display       :scalar}
                       :model/Document {doc-id :id} {:name          "My Doc"
                                                     :collection_id coll-id
                                                     :document      (documents.test-util/text->prose-mirror-ast "empty")}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) coll-id)
          (mt/with-restored-data-perms!
            (data-perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :query-builder)
            (mt/user-http-request :rasta
                                  :put 200 (str "document/" doc-id)
                                  {:document (card-embed-ast native-card-id)})
            (testing "the embedded card is cloned into the document"
              (is (t2/exists? :model/Card :document_id doc-id)))))))))

(deftest put-document-create-card-without-collection-id-in-body-test
  (testing "PUT /api/document/:id - new cards default to the document's collection when the body omits :collection_id"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Card]
        (mt/with-temp [:model/Collection {coll-id :id} {}
                       :model/Document {doc-id :id} {:name          "My Doc"
                                                     :collection_id coll-id
                                                     :document      (documents.test-util/text->prose-mirror-ast "")}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) coll-id)
          (mt/user-http-request :rasta
                                :put 200 (str "document/" doc-id)
                                {:document {:type    "doc"
                                            :content [{:type "cardEmbed" :attrs {:id -1 :name nil}}]}
                                 :cards    {-1 {:name                   "New Card"
                                                :type                   :question
                                                :dataset_query          (mt/mbql-query venues)
                                                :display                :table
                                                :visualization_settings {}}}})
          (testing "the card is created in the document's collection"
            (is (=? [{:name "New Card" :collection_id coll-id}]
                    (t2/select :model/Card :document_id doc-id)))))))))

(deftest copy-document-containing-native-card-without-native-perms-test
  (testing "POST /api/document/:id/copy - user without native perms can copy a document containing a native card (UXW-5037)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Document :model/Card]
        (mt/with-temp [:model/Collection {coll-id :id} {}
                       :model/Document {doc-id :id} {:name          "Doc with native card"
                                                     :collection_id coll-id
                                                     :document      (documents.test-util/text->prose-mirror-ast "placeholder")}
                       :model/Card {native-card-id :id} {:name          "Doc-owned Native Card"
                                                         :collection_id coll-id
                                                         :document_id   doc-id
                                                         :dataset_query (mt/native-query
                                                                         {:query "SELECT COUNT(*) FROM VENUES"})
                                                         :display       :scalar}]
          (t2/update! :model/Document :id doc-id {:document (card-embed-ast native-card-id)})
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) coll-id)
          (mt/with-restored-data-perms!
            (data-perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :query-builder)
            (let [result (mt/user-http-request :rasta
                                               :post 200 (format "document/%d/copy" doc-id)
                                               {:collection_id coll-id})]
              (testing "the document-owned card is copied"
                (is (t2/exists? :model/Card :document_id (:id result)))))))))))

(deftest copy-document-with-inaccessible-timeline-selection-test
  (testing "POST /api/document/:id/copy keeps a timeline selection the copier cannot read (mirrors card copy behavior)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Document :model/Card]
        (mt/with-temp [:model/Collection {coll-id :id} {}
                       :model/Collection {timeline-coll-id :id} {}
                       :model/Timeline {timeline-id :id} {:collection_id timeline-coll-id}
                       :model/Document {doc-id :id} {:name          "Doc with timeline card"
                                                     :collection_id coll-id
                                                     :document      (documents.test-util/text->prose-mirror-ast "placeholder")}
                       :model/Card {card-id :id} {:name                   "Doc-owned Card"
                                                  :collection_id          coll-id
                                                  :document_id            doc-id
                                                  :dataset_query          (mt/mbql-query venues)
                                                  :visualization_settings {:timeline.selected_timeline_ids [timeline-id]}}]
          (t2/update! :model/Document :id doc-id {:document (card-embed-ast card-id)})
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) coll-id)
          (perms/revoke-collection-permissions! (perms/all-users-group) timeline-coll-id)
          (let [result      (mt/user-http-request :rasta :post 200 (format "document/%d/copy" doc-id)
                                                  {:collection_id coll-id})
                cloned-card (t2/select-one :model/Card :document_id (:id result))]
            (testing "the document-owned card is cloned"
              (is (some? cloned-card))
              (is (not= card-id (:id cloned-card))))
            (testing "the inherited timeline selection is preserved without a fresh read check"
              (is (= [timeline-id]
                     (get-in cloned-card [:visualization_settings :timeline.selected_timeline_ids]))))))))))

(deftest post-document-draft-native-card-still-requires-native-perms-test
  (testing "POST /api/document/ - client-supplied draft native cards still require native query perms"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Document :model/Card]
        (mt/with-temp [:model/Collection {coll-id :id} {}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) coll-id)
          (mt/with-restored-data-perms!
            (data-perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :query-builder)
            (mt/user-http-request :rasta
                                  :post 403 "document/"
                                  {:name          "Doc with draft native card"
                                   :collection_id coll-id
                                   :document      (card-embed-ast -1)
                                   :cards         {-1 {:name                   "Draft Native Card"
                                                       :dataset_query          (mt/native-query
                                                                                {:query "SELECT * FROM VENUES"})
                                                       :display                "table"
                                                       :visualization_settings {}}}})))))))

(deftest post-document-embedding-unreadable-card-still-403-test
  (testing "POST /api/document/ - embedding a card the user cannot read is still forbidden"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Document :model/Card]
        (mt/with-temp [:model/Collection {secret-coll-id :id} {}
                       :model/Collection {doc-coll-id :id} {}
                       :model/Card {native-card-id :id} {:name          "Secret Native Card"
                                                         :collection_id secret-coll-id
                                                         :dataset_query (mt/native-query
                                                                         {:query "SELECT COUNT(*) FROM VENUES"})
                                                         :display       :scalar}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) doc-coll-id)
          (mt/user-http-request :rasta
                                :post 403 "document/"
                                {:name          "Doc referencing secret card"
                                 :collection_id doc-coll-id
                                 :document      (card-embed-ast native-card-id)}))))))

(deftest cloned-native-card-query-cannot-be-edited-without-native-perms-test
  (testing "PUT /api/card/:id - editing a document-owned card's query still requires perms to author the new query"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Card]
        (mt/with-temp [:model/Collection {coll-id :id} {}
                       :model/Document {doc-id :id} {:name          "Doc"
                                                     :collection_id coll-id
                                                     :document      (documents.test-util/text->prose-mirror-ast "doc")}
                       :model/Card {cloned-card-id :id} {:name          "Cloned Native Card"
                                                         :collection_id coll-id
                                                         :document_id   doc-id
                                                         :dataset_query (mt/native-query
                                                                         {:query "SELECT COUNT(*) FROM VENUES"})
                                                         :display       :scalar}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) coll-id)
          (mt/with-restored-data-perms!
            (data-perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :query-builder)
            (let [query-before (t2/select-one-fn :dataset_query :model/Card :id cloned-card-id)]
              (mt/user-http-request :rasta
                                    :put 403 (str "card/" cloned-card-id)
                                    {:dataset_query (mt/native-query
                                                     {:query "SELECT * FROM ORDERS"})})
              (testing "the card's query is unchanged"
                (is (= query-before
                       (t2/select-one-fn :dataset_query :model/Card :id cloned-card-id)))))))))))

(deftest post-document-embedding-mbql-card-without-query-builder-perms-test
  (testing "POST /api/document/ - view-data-only user can embed a readable MBQL card (the fix is not native-specific)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Document :model/Card]
        (mt/with-temp [:model/Collection {coll-id :id} {}
                       :model/Card {mbql-card-id :id} {:name          "Existing MBQL Card"
                                                       :collection_id coll-id
                                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})
                                                       :display       :scalar}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) coll-id)
          (mt/with-restored-data-perms!
            (data-perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :no)
            (let [result (mt/user-http-request :rasta
                                               :post 200 "document/"
                                               {:name          "Doc referencing MBQL card"
                                                :collection_id coll-id
                                                :document      (card-embed-ast mbql-card-id)})]
              (is (t2/exists? :model/Card :document_id (:id result))))))))))

(deftest add-card-to-document-test
  (mt/with-temp [:model/Document {document-id :id} {:name           "Test Document"
                                                    :document       (documents.test-util/text->prose-mirror-ast "Doc")
                                                    :is_placeholder true}
                 :model/Card     {card-1 :id}      {:document_id document-id}
                 :model/Card     {card-2 :id}      {:document_id document-id}]
    (mt/with-current-user (mt/user->id :crowberto)
      (testing "add-card-to-document! returns the hydrated document"
        (let [result (api.document/add-card-to-document! document-id card-1 nil)]
          (is (=? {:id document-id :is_placeholder false :can_write true :creator map?} result))
          (is (= [card-1] (embedded-card-ids (:document result))))))
      (testing "add-card-to-document-row! returns the plain row, without hydrating it"
        (let [result (api.document/add-card-to-document-row! document-id card-2 nil
                                                             :extra-attrs {:chart_href "/x"})]
          (is (=? {:id document-id :is_placeholder false} result))
          (is (not-any? #(contains? result %) [:can_write :creator]))
          (is (= [card-1 card-2]
                 (embedded-card-ids (:document result))
                 (embedded-card-ids (t2/select-one-fn :document :model/Document :id document-id)))))))))

(deftest move-needs-write-access-to-both-collections-test
  (testing "PUT /api/document/:id moves a Document only when the user writes its Collection and the target"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {old-id :id} {}
                     :model/Collection {new-id :id} {}
                     :model/Document {document-id :id} {:collection_id old-id}]
        (perms/grant-collection-readwrite-permissions! (perms/all-users-group) old-id)
        (mt/user-http-request :rasta :put 403 (str "document/" document-id) {:collection_id new-id})
        (is (= old-id (t2/select-one-fn :collection_id :model/Document :id document-id)))
        (perms/revoke-collection-permissions! (perms/all-users-group) old-id)
        (perms/grant-collection-readwrite-permissions! (perms/all-users-group) new-id)
        (mt/user-http-request :rasta :put 403 (str "document/" document-id) {:collection_id new-id})
        (is (= old-id (t2/select-one-fn :collection_id :model/Document :id document-id)))
        (perms/grant-collection-readwrite-permissions! (perms/all-users-group) old-id)
        (mt/user-http-request :rasta :put 200 (str "document/" document-id) {:collection_id new-id})
        (is (= new-id (t2/select-one-fn :collection_id :model/Document :id document-id)))))))

(deftest public-link-create-and-delete-publish-document-update-test
  (testing "creating and removing a public link publish :event/document-update, as other document writes do"
    (tu/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Document document {}]
        (let [published (atom [])
              original  (mt/original-fn #'events/publish-event!)]
          (with-redefs [events/publish-event! (fn [topic event]
                                                (when (= :event/document-update topic)
                                                  (swap! published into (for [change (:changes event)]
                                                                          [topic (some-> change :object :id)])))
                                                (original topic event))]
            (mt/user-http-request :crowberto :post 200 (format "document/%d/public-link" (:id document)))
            (is (= [[:event/document-update (:id document)]] @published))
            (reset! published [])
            (mt/user-http-request :crowberto :post 200 (format "document/%d/public-link" (:id document)))
            (is (empty? @published))
            (mt/user-http-request :crowberto :delete 204 (format "document/%d/public-link" (:id document)))
            (is (= [[:event/document-update (:id document)]] @published))))))))

(deftest collection-archive-and-restore-publish-document-update-test
  (testing "archiving and restoring collection publish :event/document-update for its documents"
    (mt/with-temp [:model/Collection {collection-id :id} {}
                   :model/Document {document-id :id} {:collection_id collection-id}]
      (let [published (atom [])
            original  (mt/original-fn #'events/publish-event!)]
        (with-redefs [events/publish-event! (fn [topic event]
                                              (when (= :event/document-update topic)
                                                (swap! published into (map (comp :id :object) (:changes event))))
                                              (original topic event))]
          (mt/user-http-request :crowberto :put 200 (str "collection/" collection-id) {:archived true})
          (is (= [document-id] @published))
          (is (true? (t2/select-one-fn :archived :model/Document :id document-id)))
          (reset! published [])
          (mt/user-http-request :crowberto :put 200 (str "collection/" collection-id) {:archived false})
          (is (= [document-id] @published)))))))

(deftest document-cards-refusals-through-endpoints-test
  (mt/with-model-cleanup [:model/Document :model/Card]
    (mt/with-temp-copy-of-db
      (mt/with-no-data-perms-for-all-users!
        (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/view-data :unrestricted)
        (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/create-queries :query-builder)
        (mt/with-temp [:model/Collection {write-id :id}  {}
                       :model/Collection {read-id :id}   {}
                       :model/Card       {secret-id :id} {:collection_id (u/the-id (collection/user->personal-collection (mt/user->id :crowberto)))}
                       :model/Document   {doc-id :id}    {:collection_id write-id
                                                          :content_type  prose-mirror/prose-mirror-content-type
                                                          :document      {:type "doc" :content []}}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) write-id)
          (perms/grant-collection-read-permissions! (perms/all-users-group) read-id)
          (let [good    (fn [] {:name (mt/random-name) :display "table" :visualization_settings {} :dataset_query (mt/mbql-query venues)})
                three   (fn [second-card third-card] {"-1" (good) "-2" second-card "-3" third-card})
                orders  (fn [] (assoc (good) :dataset_query (mt/mbql-query orders)))
                field   (fn [] (assoc (good) :parameters [{:id "p" :name "p" :slug "p" :type "category"
                                                           :target [:dimension [:field (mt/id :orders :total) nil]]}]))
                ast     (documents.test-util/cards->prose-mirror-ast [-1 -2 -3])
                counts  (fn [] [(t2/count :model/Document) (t2/count :model/Card)])
                post!   (fn [collection-id cards status]
                          (mt/user-http-request :rasta :post status "document/"
                                                {:name (mt/random-name) :collection_id collection-id :document ast :cards cards}))
                put!    (fn [cards status]
                          (mt/user-http-request :rasta :put status (format "document/%d" doc-id) {:document ast :cards cards}))
                refused (fn [f expected-message]
                          (let [before (counts)]
                            (is (= expected-message (f)))
                            (is (= before (counts)) "nothing is written")))]
            (doseq [[label cards message]
                    [["a query on a table the user cannot query" (three (orders) (good)) "You cannot save this Question because you do not have permissions to run its query."]
                     ["a parameter field the user cannot see"    (three (field) (good))  "You must have data permissions to add a parameter referencing this Field."]
                     ["a source card the user cannot read"       (three (assoc (good) :source_card_id secret-id) (good)) "You don't have permissions to do that."]
                     ["the first refused card in order"          (three (orders) (field)) "You cannot save this Question because you do not have permissions to run its query."]]]
              (testing (str "POST /api/document with " label)
                (refused #(post! write-id cards 403) message))
              (testing (str "PUT /api/document/:id with " label)
                (refused #(put! cards 403) message)))
            (testing "POST /api/document with cards in a collection the user cannot write"
              (refused #(post! read-id (three (good) (good)) 403) "You don't have permissions to do that."))
            (testing "cards the user may create are saved by both endpoints"
              (is (some? (post! write-id (three (good) (good)) 200)))
              (is (some? (put! (three (good) (good)) 200))))))))))

(deftest document-entity-id-test
  (testing "GET, PUT and DELETE /api/document/:document-id accept an entity id"
    (mt/with-temp [:model/Document {document-id :id entity-id :entity_id}
                   {:name     "Entity id document"
                    :document (documents.test-util/text->prose-mirror-ast "Initial Doc")}]
      (testing "GET"
        (is (=? {:id document-id :name "Entity id document"}
                (mt/user-http-request :crowberto :get 200 (str "document/" entity-id)))))
      (testing "PUT"
        (is (=? {:id document-id :name "Renamed by entity id"}
                (mt/user-http-request :crowberto :put 200 (str "document/" entity-id)
                                      {:name "Renamed by entity id"}))))
      (testing "an unknown entity id is a 404"
        (is (= "Not found."
               (mt/user-http-request :crowberto :get 404 "document/aaaaaaaaaaaaaaaaaaaaa"))))
      (testing "DELETE"
        (mt/user-http-request :crowberto :put 200 (str "document/" entity-id) {:archived true})
        (mt/user-http-request :crowberto :delete 204 (str "document/" entity-id))
        (is (not (t2/exists? :model/Document :id document-id)))))))
