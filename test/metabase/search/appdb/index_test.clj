(ns metabase.search.appdb.index-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.search.appdb.index-test]}}}}}}
  (:require
   [clojure.core.memoize :as memoize]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.analytics-interface.core :as analytics]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.global-system.mutable-component :as mc]
   [metabase.indexed-entities.models.model-index :as model-index]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.queries.models.card :as card]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.appdb.specialization.api :as specialization]
   [metabase.search.appdb.specialization.mysql :as search.mysql]
   [metabase.search.core :as search]
   [metabase.search.db :as search.db]
   [metabase.search.deadline :as search.deadline]
   [metabase.search.engine :as search.engine]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.lease :as search.lease]
   [metabase.search.models.search-index-metadata :as search-index-metadata]
   [metabase.search.spec :as search.spec]
   [metabase.search.test-util :as search.tu]
   [metabase.search.util :as u.search]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.connection :as u.conn]
   [metabase.util.i18n :as i18n]
   [metabase.util.json :as json]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2])
  (:import
   (java.sql SQLException)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defmacro ^:private with-temp-index-version
  "Run `body` under index version `version`, then drop its metadata rows and any tables they tracked."
  [version & body]
  `(let [version# ~version]
     (binding [search.spec/*testing-only-index-version-hash* version#]
       (try
         ~@body
         (finally
           (t2/delete! :model/SearchIndexMetadata :version (search.index/index-version))
           (search.index/delete-obsolete-tables!))))))

(defn- every-id
  "A `present-doc-ids` for tests whose documents exist only in the index."
  [_model ids]
  (set ids))

(defn- index-document
  "A card document that exists only in the index."
  [id title & {:as attrs}]
  (merge {:model "card", :id id, :name title, :display_data {}, :legacy_input {}, :archived false} attrs))

(defn- error-with-message
  "The exception with `message` in the cause chain of what `thunk` throws. Toucan can wrap an exception that escapes a
  connection's body."
  [message thunk]
  (try
    (thunk)
    nil
    (catch Exception e
      (some #(when (= message (ex-message %)) %) (u/full-exception-chain e)))))

(defn- ambient-connection? [conn]
  (t2/with-connection [ambient]
    (identical? ambient conn)))

(deftest ^:parallel lease-and-metadata-identity-test
  (is (= (search.index/index-version)
         (:version (search.lease/coordinates :search.engine/appdb))))
  (let [claim (search.lease/coordinates :search.engine/appdb)]
    (is (= {:coordinate {:engine    :appdb
                         :lang-code (:lang_code claim)
                         :version   (:version claim)}
            :table      :rebuild-destination}
           (search.index/rebuild-context :rebuild-destination)))))

(deftest ^:parallel index-version-is-the-version-of-the-lease-test
  (binding [search.lease/*lease-context* {:claim {:version "leased-version"}}]
    (is (= "leased-version" (search.index/index-version)))))

(deftest strict-batch-failure-test
  (t2/with-connection [conn]
    (binding [search.ingestion/*fail-on-error* true]
      (is (thrown? Exception
                   (#'search.index/safe-batch-upsert! conn :pending
                                                      :search_index_intentionally_missing
                                                      (constantly nil)
                                                      specialization/batch-upsert!
                                                      [{:model "card", :model_id "1"}]))))))

(deftest strict-rebuild-leaves-out-rejected-documents-test
  (let [document   (fn [id] {:model "card", :id id})
        rejection  (fn [state] (SQLException. "rejected" ^String state))
        index!     (fn [documents rejected-ids error & {:keys [build-failures] :or {build-failures 0}}]
                     (let [written (atom [])]
                       (mt/with-dynamic-fn-redefs [search.index/batch-update! (fn [_table _since batch]
                                                                                (when (some (comp rejected-ids :id) batch)
                                                                                  (throw error))
                                                                                (swap! written into (map :id) batch)
                                                                                (frequencies (map :model batch)))]
                         (binding [search.ingestion/*fail-on-error* true]
                           (let [result (try
                                          (search.index/index-docs! :search/reindexing documents
                                                                    (search.index/rebuild-context :rebuild-destination)
                                                                    (volatile! build-failures))
                                          (catch Exception e (ex-message e)))]
                             {:result result, :written @written})))))]
    (doseq [state ["22001" "54000"]]
      (testing (str "a document rejected with SQLSTATE " state " is left out, though it is alone in the last batch")
        (is (= {:result {"card" 150}, :written (range 150)}
               (index! (map document (range 151)) #{150} (rejection state)))))
      (testing (str "the documents that share a batch with one rejected with SQLSTATE " state " are written")
        (is (= {:result {"card" 2}, :written [1 3]}
               (index! (map document [1 2 3]) #{2} (rejection state))))))
    (testing "the rebuild fails when the app DB rejects too many documents"
      (is (= "Search rebuild left out too many of 20 documents: 0 failed to build and the app DB rejected 11"
             (:result (index! (map document (range 20)) (set (range 11)) (rejection "22001"))))))
    (testing "documents that failed to build count toward the same limit"
      (is (= {"card" 14}
             (:result (index! (map document (range 20)) (set (range 6)) (rejection "22001") :build-failures 4))))
      (is (= "Search rebuild left out too many of 25 documents: 5 failed to build and the app DB rejected 6"
             (:result (index! (map document (range 20)) (set (range 6)) (rejection "22001") :build-failures 5)))))
    (testing "an oversized MySQL row counts as rejected"
      (is (= {:result {"card" 2}, :written [1 3]}
             (index! (map document [1 2 3]) #{2} (ex-info "too large" {:type ::specialization/document-rejected})))))
    (testing "a failure that is not about a document stops the rebuild at once"
      (is (= {:result "rejected", :written []}
             (index! (map document [1 2 3]) #{2} (rejection "40P01")))))))

(deftest strict-rebuild-error-counts-the-documents-left-out-test
  (mt/with-dynamic-fn-redefs [search.index/batch-update! (fn [& _] (throw (SQLException. "rejected" "22001")))]
    (binding [search.ingestion/*fail-on-error* true]
      (is (= {:documents 11, :failures 5, :rejected 6}
             (try
               (search.index/index-docs! :search/reindexing
                                         (for [id (range 6)] {:model "card", :id id})
                                         (search.index/rebuild-context :rebuild-destination)
                                         (volatile! 5))
               (catch Exception e
                 (ex-data e))))))))

(deftest strict-rebuild-writes-the-documents-of-a-rejected-batch-alone-test
  (let [since    (t/offset-date-time)
        rejected (SQLException. "rejected" "22001")
        index!   (fn [error-alone]
                   (let [writes (atom [])]
                     (mt/with-dynamic-fn-redefs [search.index/batch-update! (fn [table since batch]
                                                                              (let [ids (map :id batch)]
                                                                                (swap! writes conj [table since ids])
                                                                                (condp = ids
                                                                                  [1 2] (throw rejected)
                                                                                  [2]   (throw error-alone)
                                                                                  {"card" 1})))]
                       (binding [search.ingestion/*fail-on-error* true]
                         (search.index/index-docs! :search/reindexing
                                                   [{:model "card", :id 1} {:model "card", :id 2}]
                                                   (search.index/rebuild-context :rebuild-destination since))))
                     @writes))]
    (testing "each document is written to the table of the rebuild, and the one left out is logged"
      (mt/with-log-messages-for-level [messages [metabase.search.appdb.index :warn]]
        (is (= [[:rebuild-destination since [1 2]]
                [:rebuild-destination since [1]]
                [:rebuild-destination since [2]]]
               (index! rejected)))
        (is (= ["Skipping search document card 2, which the app DB rejected: rejected"]
               (map :message (messages))))))
    (testing "a document that fails alone for another reason stops the rebuild"
      (is (thrown-with-msg? SQLException #"connection lost"
                            (index! (SQLException. "connection lost" "08006")))))))

(deftest ^:synchronized strict-rebuild-survives-oversized-postgres-document-test
  (when (= :postgres (mdb/db-type))
    (with-temp-index-version "oversized-document-test"
      (mc/with-bindings {(search.index/indexes-handle) nil}
        (search.index/reset-index!)
        (let [letters   "abcdefghijklmnopqrstuvwxyz"
              ;; The stemmed and unstemmed copies of these words share no lexeme, so neither copy is over the limit of a
              ;; tsvector, but the two together are.
              words     (for [a letters, b letters, c letters, d letters] (str "q" a b c d "ings"))
              text      (str/join " " (take 49000 words))
              document  (fn [id searchable-text]
                          {:model "card", :id id, :name (str "Document " id), :searchable_text searchable-text
                           :display_data {}, :legacy_input {}, :archived false})
              documents [(document "1" "small") (document "2" text) (document "3" "small")]
              pending   (search.index/maybe-create-pending!)
              rebuild   (search.index/rebuild-context pending)
              matches   (fn [q native?]
                          (set (map :model_id (search.db/search-index-rows pending q native? [:model_id]))))]
          (mt/with-temporary-setting-values [search-language "english"]
            (testing "PostgreSQL rejects the document"
              (is (thrown-with-msg? Exception #"too long for tsvector"
                                    (specialization/batch-upsert!
                                     pending [(#'search.index/document->entry (second documents))]))))
            (binding [search.ingestion/*fail-on-error* true]
              (mt/with-dynamic-fn-redefs [search.ingestion/present-doc-ids every-id]
                (is (= {"card" 3} (search.index/index-docs! :search/reindexing documents rebuild)))))
            (doseq [native? [false true]]
              (testing "The neighboring documents keep their searchable text"
                (is (= #{"1" "3"} (matches "small" native?))))
              (testing "The oversized document remains searchable by title"
                (is (= #{"2"} (matches "Document 2" native?)))))
            (testing "An incremental update still writes the neighbors and replaces the oversized title"
              (search.index/index-docs! :search/updating
                                        [(document "1" "updated")
                                         (assoc (second documents) :name "Renamed")
                                         (document "3" "updated")])
              (is (= #{"1" "3"} (matches "updated" false)))
              (is (= #{"2"} (matches "Renamed" false))))
            (testing "A card whose SQL is too large keeps the rest of its text"
              ;; PostgreSQL indexes a hyphenated word whole and in parts, so this SQL is over the limit by itself.
              (let [sql  (->> (for [a letters, b letters, c letters, d letters] (str "q" a b c d))
                              (partition 2)
                              (take 40000)
                              (map #(str/join "-" %))
                              (str/join " "))
                    card (assoc (document "4" "enterprise accounts") :native_query sql)]
                (is (thrown-with-msg? Exception #"too long for tsvector"
                                      (specialization/batch-upsert! pending [(#'search.index/document->entry card)])))
                (search.index/index-docs! :search/updating [card])
                (doseq [native? [false true]]
                  (is (= #{"4"} (matches "enterprise accounts" native?))))
                (is (= #{} (matches "qaaaa" true)))))
            (testing "An oversized table keeps its display name and the words of its physical name"
              (search.index/index-docs! :search/updating
                                        [(#'search.ingestion/->document
                                          {:model "table", :id "5", :name "OrderHdr", :display_name "Purchase Header"
                                           :description text})])
              (is (= #{"5"} (matches "purchase header" false)))
              (is (= #{"5"} (matches "hdr" false))))
            (testing "A title over the limit by itself is found by its first words, and its neighbors are written"
              (search.index/index-docs! :search/updating
                                        [(document "9" "beside")
                                         {:model "indexed-entity", :id "10:1", :name text, :searchable_text text
                                          :display_data {}, :legacy_input {}, :archived false}
                                         (document "11" "beside")])
              (is (= #{"9" "11"} (matches "beside" false)))
              (is (= #{"10:1"} (matches "qaaaaings" false)))
              (is (= text (t2/select-one-fn :name pending :model_id "10:1"))))
            (testing "A failure after the batch was split leaves none of its rows"
              (let [entries (map #(#'search.index/document->entry (assoc %1 :id %2)) documents ["6" "7" "8"])
                    write!  (fn [conn table rows]
                              (when (= ["8"] (map :model_id rows))
                                (throw (ex-info "rejected" {})))
                              (specialization/batch-upsert! conn table rows))]
                (t2/with-connection [conn]
                  (is (nil? (#'search.index/safe-batch-upsert! conn :pending pending (constantly pending)
                                                               write! entries))))
                (is (empty? (t2/select-fn-set :model_id pending :model_id [:in ["6" "7" "8"]])))))))))))

(defn- update-with-rejections!
  "Index `documents` as if the app DB were `db-type`, without a database write. `rejection` returns the exception to
  throw for an entry, or nil. Returns the result, the ids of each attempted write, the entries written, and the logs."
  [db-type rejection documents]
  (let [table    (search.index/active-table)
        attempts (atom [])
        written  (atom [])]
    (mt/with-log-messages-for-level [messages [metabase.search.appdb.index :warn]]
      (mt/with-dynamic-fn-redefs [mdb/db-type             (constantly db-type)
                                  ;; Other app DBs have no text search configurations to read.
                                  u.search/tsv-language   (constantly "english")
                                  search.db/table-exists? (constantly true)]
        ;; The specialization is a multimethod, which with-dynamic-fn-redefs cannot proxy.
        (with-redefs [specialization/batch-upsert! (fn [conn t entries]
                                                     (is (ambient-connection? conn))
                                                     (is (= table t))
                                                     (swap! attempts conj (mapv :model_id entries))
                                                     (some-> (some rejection entries) throw)
                                                     (swap! written into entries))]
          (let [result (search.engine/update! :search.engine/appdb documents)]
            {:result   result
             :attempts @attempts
             :written  @written
             :messages (mapv :message (messages))}))))))

(deftest vector-overflow-splits-the-batch-test
  (search.tu/with-temp-index-table
    (let [vector-text #(pr-str (:with_native_query_vector %))
          overflow    (ex-info "Write failed" {} (SQLException. "string is too long for tsvector" "54000"))
          documents   [(index-document "1" "One")
                       (index-document "2" "Two" :searchable_text "description" :native_query "SELECT 1")
                       (index-document "3" "Three")]]
      (testing "the batch is halved down to the oversized document, whose text is reduced until PostgreSQL accepts it"
        (let [{:keys [result attempts written messages]}
              (update-with-rejections! :postgres
                                       #(when (str/includes? (vector-text %) "description") overflow)
                                       documents)]
          (is (= {"card" 3} result))
          (is (= [["1" "2" "3"] ["1"] ["2" "3"] ["2"] ["2"] ["2"] ["3"]] attempts))
          (is (= [["card" "1" "One"] ["card" "2" "Two"] ["card" "3" "Three"]]
                 (map (juxt :model :model_id :name) written)))
          (is (str/includes? (vector-text (second written)) "Two"))
          (is (= ["The PostgreSQL text vector of card 2 is too large. Indexing only its text without its SQL."
                  "The PostgreSQL text vector of card 2 is too large. Indexing only its title."]
                 messages))))
      (testing "a document that is too large even when reduced to its title is skipped, with the original error"
        (let [{:keys [result attempts messages]}
              (update-with-rejections! :postgres (constantly overflow) [(index-document "1" "One")])]
          (is (= {} result))
          (is (= [["1"] ["1"]] attempts))
          (is (str/ends-with? (last messages) "skipping batch and continuing: Write failed")))))))

(deftest only-a-postgres-vector-overflow-splits-the-batch-test
  (search.tu/with-temp-index-table
    (doseq [[label db-type error] [["another error"          :postgres (SQLException. "bad tsvector" "22001")]
                                   ["another limit"          :postgres (SQLException. "too many columns" "54011")]
                                   ["another app DB's error" :h2       (SQLException. "tsvector" "54000")]]]
      (testing label
        (is (=? {:result {}, :attempts [["1" "2"]]}
                (update-with-rejections! db-type (constantly error)
                                         [(index-document "1" "One") (index-document "2" "Two")])))))))

(deftest touch-active-index-outside-transactions-only-test
  (let [touches (atom 0)]
    (mt/with-dynamic-fn-redefs [search.db/touch-active-index-metadata! (fn [& _] (swap! touches inc))]
      (testing "a caller's transaction may hold the metadata row, so its use is not recorded there"
        (t2/with-transaction [_conn]
          (#'search.index/touch-active-index!))
        (is (= 0 @touches)))
      (testing "a read outside a transaction records the use"
        (#'search.index/touch-active-index!)
        (is (= 1 @touches))))))

(deftest reading-the-active-table-records-its-use-test
  (when (search/supports-index?)
    (with-temp-index-version "record-use-test"
      (mc/with-bindings {(search.index/indexes-handle) nil}
        (search.index/reset-index!)
        (let [active         (search.index/active-table)
              last-used      #(t2/select-one-fn :updated_at :search_index_metadata :index_name (name active))
              read-when-due! (fn []
                               (mc/swap! (search.index/indexes-handle)
                                         assoc-in [mdb/default-worktree-id :next-sync-at] nil)
                               (search.index/active-table))
              refreshed?     (fn [age]
                               (t2/update! :search_index_metadata {:index_name (name active)}
                                           {:updated_at (t/minus (t/offset-date-time) age)})
                               (let [before (last-used)]
                                 (read-when-due!)
                                 (not= before (last-used))))]
          (testing "a record of its use that is over an hour old is refreshed"
            (is (true? (refreshed? (t/minutes 90)))))
          (testing "a more recent one is left alone"
            (is (false? (refreshed? (t/minutes 30)))))
          (testing "a failure to record the use is logged, and the read still succeeds"
            (mt/with-dynamic-fn-redefs [search.db/touch-active-index-metadata! (fn [& _]
                                                                                 (throw (ex-info "Touch failed" {})))]
              (mt/with-log-messages-for-level [messages [metabase.search.appdb.index :warn]]
                (is (= active (read-when-due!)))
                (is (= ["Failed to record use of the search index: Touch failed"]
                       (map :message (messages))))))))))))

(deftest activate-exact-populated-table-test
  (search.tu/with-temp-index-table
    (let [active (search.index/active-table)]
      (is (=? {:type ::search.index/pending-replaced, :pending :not-the-pending-table}
              (ex-data (error-with-message "Pending index was replaced before it could be activated"
                                           #(search.index/activate-table!
                                             (search.index/rebuild-context :not-the-pending-table))))))
      (is (= active (search.index/active-table))))))

(deftest incremental-writes-use-current-index-metadata-test
  (when (search/supports-index?)
    (with-temp-index-version "incremental-destinations-test"
      (let [handle   (search.index/indexes-handle)
            document (fn [id title]
                       {:model "card", :id id, :name title, :display_data {}, :legacy_input {}, :archived false})
            initial  [(document "1" "Original") (document "2" "Delete before") (document "3" "Delete after")]]
        (mc/with-bindings {handle nil}
          (search.index/reset-index!)
          (search.engine/update! :search.engine/appdb initial)
          (let [old-active (search.index/active-table)
                peer-cache {mdb/default-worktree-id {:active old-active, :pending nil, :next-sync-at Long/MAX_VALUE}}
                pending    (search.index/maybe-create-pending!)
                rebuild    (search.index/rebuild-context pending)]
            ;; These cards exist only in the index.
            (mt/with-dynamic-fn-redefs [search.ingestion/present-doc-ids every-id]
              (search.index/index-docs! :search/reindexing initial rebuild))
            (testing "A peer with no cached pending name writes to the rebuilding table"
              (mc/with-bindings {handle peer-cache}
                (search.engine/update! :search.engine/appdb [(document "1" "Renamed before publication")])
                (search.engine/delete! :search.engine/appdb "card" ["2"]))
              (is (= "Renamed before publication" (:name (search.db/index-row pending "card" "1"))))
              (is (nil? (search.db/index-row pending "card" "2"))))
            (testing "A write still reaches the rebuilding table when the active table is gone"
              (search.db/drop-search-index-table-if-exists! old-active)
              (mc/with-bindings {handle peer-cache}
                (search.engine/update! :search.engine/appdb [(document "1" "Renamed without an active table")]))
              (is (= "Renamed without an active table" (:name (search.db/index-row pending "card" "1")))))
            (is (true? (search.index/activate-table! rebuild)))
            (testing "A peer with a retired cached active name writes to the promoted table"
              (mc/with-bindings {handle peer-cache}
                (is (= old-active (search.index/active-table)))
                (search.engine/update! :search.engine/appdb [(document "1" "Renamed after publication")])
                (search.engine/delete! :search.engine/appdb "card" ["3"]))
              (is (= "Renamed after publication" (:name (search.db/index-row pending "card" "1"))))
              (is (nil? (search.db/index-row pending "card" "3"))))))))))

(deftest incremental-update-uses-one-connection-test
  (when (search/supports-index?)
    (testing "An update whose active table is dropped before its write still writes the pending table, on one connection"
      (with-temp-index-version "incremental-connection-test"
        (mc/with-bindings {(search.index/indexes-handle) nil}
          (search.index/reset-index!)
          (let [active        (search.index/active-table)
                pending       (search.index/maybe-create-pending!)
                table-type    #(get {(name active) :active, (name pending) :pending} (u/lower-case-en (name %)))
                upsert!       specialization/batch-upsert!
                indexes       (mt/original-fn #'search-index-metadata/indexes)
                table-exists? (mt/original-fn #'search.db/table-exists?)
                calls         (atom [])
                ;; Reads of the tracking state pass no connection.
                record!       (fn [conn call]
                                (when (and conn (ambient-connection? conn))
                                  (swap! calls conj call)))]
            (mt/with-dynamic-fn-redefs [search-index-metadata/indexes (fn [conn & args]
                                                                        (record! conn :read-metadata)
                                                                        (apply indexes conn args))
                                        search.db/table-exists?       (fn [conn table]
                                                                        (record! conn [:exists? (table-type table)])
                                                                        (table-exists? conn table))]
              (with-redefs [specialization/batch-upsert! (fn [conn table entries]
                                                           (record! conn [:write (table-type table)])
                                                           (when (= active table)
                                                             (#'search.index/drop-table! active))
                                                           (upsert! conn table entries))]
                (is (= {"card" 1}
                       (search.engine/update! :search.engine/appdb [(index-document "1" "One")])))))
            (is (= "One" (:name (search.db/index-row pending "card" "1"))))
            (is (= [:read-metadata [:exists? :active] [:exists? :pending]
                    [:write :active]
                    ;; The failed write checks its table, then reads the names again.
                    [:exists? :active] :read-metadata [:exists? :active] [:exists? :pending]
                    [:write :pending]]
                   @calls))))))))

(deftest pending-metadata-without-a-table-test
  (when (search/supports-index?)
    (with-temp-index-version "missing-pending-table-test"
      (mc/with-bindings {(search.index/indexes-handle) nil}
        (search.index/reset-index!)
        (let [active  (search.index/active-table)
              missing (search.index/gen-table-name)]
          (search-index-metadata/create-pending! :appdb (search.index/index-version) missing)
          (testing "the tracking state names the missing table, but not as pending"
            (is (= {:active active, :pending/not-found missing}
                   (dissoc (search.index/sync-tracking-atoms!) :next-sync-at))))
          (testing "an incremental update writes only the active table"
            (is (= {"card" 1}
                   (search.engine/update! :search.engine/appdb [(index-document "1" "One")])))
            (is (= "One" (:name (search.db/index-row active "card" "1"))))))))))

(deftest complete-rebuild-of-a-replaced-table-test
  (when (search/supports-index?)
    (with-temp-index-version "complete-replaced-test"
      (mc/with-bindings {(search.index/indexes-handle) nil}
        (search.index/reset-index!)
        (let [rebuild (search.index/rebuild-context :not-the-active-table)]
          (is (=? {:type ::search.index/destination-replaced, :rebuild rebuild}
                  (ex-data (error-with-message "Rebuild destination is no longer active"
                                               #(search.index/complete-rebuild! rebuild))))))))))

(deftest leased-activation-classifies-replaced-pending-table-test
  (when (search/supports-index?)
    (with-temp-index-version "pending-replacement-test"
      (let [handle         (search.index/indexes-handle)
            coordinate     (search.lease/coordinates :search.engine/appdb)
            activate-error (fn [table]
                             (try
                               (search.index/activate-table! (search.index/rebuild-context table))
                               (catch clojure.lang.ExceptionInfo e e)))
            assert-current! (mt/original-fn #'search.lease/assert-current!)]
        (mc/with-bindings {handle nil}
          (search.index/reset-index!)
          (let [active (search.index/active-table)
                owner  (search.lease/try-acquire! coordinate)]
            (is (some? owner))
            (try
              (binding [search.lease/*lease-context* {:claim owner, :lost? (atom false)}]
                (testing "A missing destination under the current owner is a rebuild failure"
                  (let [error (activate-error :missing-pending-index)]
                    (is (= ::search.index/pending-replaced (:type (ex-data error))))
                    (is (not (search.lease/expected-abort? error)))))
                (let [pending (search.index/maybe-create-pending!)
                      expired (t/minus (t/offset-date-time) (t/minutes 1))]
                  (t2/update! :search_index_lease
                              {:engine    (:engine coordinate)
                               :version   (:version coordinate)
                               :lang_code (:lang_code coordinate)}
                              {:expires_at expired})
                  (when-let [replacement (is (search.lease/try-acquire! coordinate))]
                    (try
                      (let [new-pending (binding [search.lease/*lease-context* {:claim replacement, :lost? (atom false)}]
                                          (search.index/maybe-create-pending!))]
                        (is (:taken-over? replacement))
                        (is (not= pending new-pending))
                        (testing "The stale owner proves lease loss after releasing the tracking lock"
                          (mt/with-dynamic-fn-redefs [search.lease/assert-current! (fn []
                                                                                     (is (not (Thread/holdsLock (mc/slot-lock handle))))
                                                                                     (assert-current!))]
                            (let [error (activate-error pending)]
                              (is (= ::search.lease/lease-lost (:type (ex-data error))))
                              (is (search.lease/expected-abort? error)))))
                        (is (= active (search.index/active-table)))
                        (is (= new-pending (#'search.index/pending-table))))
                      (finally
                        (search.lease/release! replacement))))))
              (finally
                (search.lease/release! owner)))))))))

(deftest leased-reindex-drops-the-replaced-pending-table-before-population-test
  (when (search/supports-index?)
    (testing "A leased reindex replaces the pending table, and drops the old one before a stale writer can fill it"
      (with-temp-index-version "leased-pending-sweep-test"
        (mc/with-bindings {(search.index/indexes-handle) nil}
          (search.index/reset-index!)
          (let [old-pending   (search.index/maybe-create-pending!)
                at-population (promise)
                documents     (mt/original-fn #'search.ingestion/searchable-documents)]
            (mt/with-dynamic-fn-redefs [search.ingestion/searchable-documents
                                        (fn [& _]
                                          (deliver at-population (#'search.index/exists? old-pending))
                                          (documents))]
              (is (:acquired? (search.lease/do-with-lease
                               (search.lease/coordinates :search.engine/appdb)
                               #(search.engine/reindex! :search.engine/appdb {})))))
            (is (false? (deref at-population 0 ::not-populated)))))))))

(deftest leased-batch-write-fails-after-takeover-test
  (when (search/supports-index?)
    (with-temp-index-version "batch-takeover-test"
      (mc/with-bindings {(search.index/indexes-handle) nil}
        (search.index/reset-index!)
        (let [coordinate (search.lease/coordinates :search.engine/appdb)
              version    (:version coordinate)
              table      (search.index/active-table)
              document   {:model "card", :id "1", :name "Stale", :display_data {}, :legacy_input {}, :archived false}]
          (try
            (is (= ::search.lease/lease-lost
                   (try
                     (search.lease/do-with-lease
                      coordinate
                      (fn []
                        (t2/update! :search_index_lease {:version version} {:owner (str (random-uuid))})
                        (search.index/index-docs! :search/reindexing [document] (search.index/rebuild-context table))))
                     (catch Exception e
                       (:type (ex-data e))))))
            (is (zero? (t2/count table)) "the stale owner's batch is not written")
            (finally
              (t2/delete! :search_index_lease :version version))))))))

(deftest forced-reset-reports-a-held-lease-test
  (when (search/supports-index?)
    (with-temp-index-version "held-lease-test"
      (mc/with-bindings {(search.index/indexes-handle) nil}
        (search.index/reset-index!)
        (let [active  (search.index/active-table)
              timings @#'search.lease/default-timings
              claim   (search.lease/try-acquire! (search.lease/coordinates :search.engine/appdb))]
          (is (some? claim))
          (try
            (mt/with-dynamic-fn-redefs [search.engine/active-engines (constantly [:search.engine/appdb])]
              (with-redefs [search.lease/default-timings (assoc timings :acquire-timeout-ms 200)]
                (is (= {:engine :search.engine/appdb, :type ::search/index-busy}
                       (try
                         (search/init-index! {:force-reset? true})
                         (catch Exception e
                           (ex-data e)))))))
            (is (= active (:active (search.index/sync-tracking-atoms!))) "the active index is kept")
            (finally
              (search.lease/release! claim))))))))

(deftest population-failure-policy-test
  (when (search/supports-index?)
    (with-temp-index-version "failure-policy-test"
      (mc/with-bindings {(search.index/indexes-handle) nil}
        (let [policies (atom [])]
          (mt/with-dynamic-fn-redefs [search.engine/active-engines         (constantly [:search.engine/appdb])
                                      search.ingestion/searchable-documents (fn [& _]
                                                                              (swap! policies conj search.ingestion/*fail-on-error*)
                                                                              [])]
            (testing "a leased build aborts rather than activate an incomplete index"
              (search/init-index! {:force-reset? false})
              (search/reindex! {:async? false})
              (is (= [true true] @policies)))
            (testing "an unleased reset fills the active table, so it skips batches it cannot write"
              (reset! policies [])
              (search.tu/with-sync-search-indexing
                (search/init-index! {:force-reset? true}))
              (is (= [:except-writes] @policies)))))))))

(deftest obsolete-locale-does-not-sync-tracking-test
  (when (search/supports-index?)
    (with-temp-index-version "obsolete-locale-test"
      (mc/with-bindings {(search.index/indexes-handle) nil}
        (search.index/reset-index!)
        (mc/with-bindings {(search.index/indexes-handle) nil}
          (is (= ::search.lease/coordinate-obsolete
                 (try
                   (search.lease/do-with-lease
                    (assoc (search.lease/coordinates :search.engine/appdb) :site-locale "obsolete")
                    #(search.index/ensure-ready!))
                   (catch Exception e
                     (:type (ex-data e))))))
          (is (nil? @(search.index/indexes-handle)) "the process keeps the state it tracked"))))))

(deftest staged-activation-refuses-caller-transaction-test
  (let [rebuild (search.index/rebuild-context :not-published)
        error   (error-with-message "Cannot activate a staged search rebuild inside a caller transaction"
                                    #(t2/with-transaction [_conn]
                                       (search.index/activate-table! rebuild)))]
    (is (=? {:rebuild rebuild} (ex-data error)))))

(deftest activation-refuses-a-rebuild-of-another-coordinate-test
  (doseq [[k v] {:version "another-version", :lang-code "another-locale"}]
    (testing k
      (let [rebuild (assoc-in (search.index/rebuild-context :not-published) [:coordinate k] v)
            error   (error-with-message "Rebuild coordinate changed before activation"
                                        #(search.index/activate-table! rebuild))]
        (is (=? {:rebuild rebuild} (ex-data error)))))))

(deftest activate-temporary-index-test
  (testing "A temporary index is activated in the tracking state alone, also inside a caller's transaction"
    (search.tu/with-temp-index-table
      (let [pending  (search.index/maybe-create-pending!)
            analyzed (atom [])]
        (try
          (mt/with-dynamic-fn-redefs [search.index/analyze-table! (fn [table] (swap! analyzed conj table))]
            (t2/with-transaction [_conn]
              (is (true? (search.index/activate-table! (search.index/rebuild-context pending))))))
          (is (= {:active pending, :pending nil}
                 (dissoc (get @(search.index/indexes-handle) mdb/default-worktree-id) :next-sync-at)))
          (is (= [pending] @analyzed))
          (testing "\nwith no pending table there is nothing to activate"
            (is (false? (search.index/activate-table!))))
          (finally
            (#'search.index/drop-table! pending)))))))

(defn- do-with-pending-index!
  "Call `f` with the names of the active and pending tables of a fresh index with its own `version`."
  [version f]
  (when (search/supports-index?)
    (with-temp-index-version version
      (mc/with-bindings {(search.index/indexes-handle) nil}
        (search.index/reset-index!)
        (f (search.index/active-table) (search.index/maybe-create-pending!))))))

(defn- synced-tables!
  "The index tables that the metadata names, by status."
  []
  (dissoc (search.index/sync-tracking-atoms!) :next-sync-at))

(deftest activate-pending-index-test
  (do-with-pending-index!
   "activate-pending-test"
   (fn [_active pending]
     (let [activate! (mt/original-fn #'search-index-metadata/activate-named-pending!)
           analyzed  (atom [])]
       (mt/with-dynamic-fn-redefs [search.index/analyze-table! (fn [table] (swap! analyzed conj table))
                                   search-index-metadata/activate-named-pending!
                                   (fn [conn & args]
                                     (testing "the metadata is written on the fenced connection"
                                       (is (ambient-connection? conn)))
                                     (apply activate! conn args))]
         (mt/with-log-messages-for-level [messages [metabase.search.appdb.index :info]]
           (is (true? (search.index/activate-table! (search.index/rebuild-context pending))))
           (is (= [(format "Activating pending index %s" pending)
                   (format "Activated pending index %s" pending)]
                  (map :message (messages))))))
       (is (= [pending] @analyzed))
       (is (= {:active pending, :pending nil}
              (dissoc (get @(search.index/indexes-handle) mdb/default-worktree-id) :next-sync-at)))))))

(deftest activation-skips-an-incomplete-pending-index-test
  (do-with-pending-index!
   "activate-incomplete-test"
   (fn [active pending]
     ;; The specialization is a multimethod, which with-dynamic-fn-redefs cannot proxy.
     (with-redefs [specialization/table-complete? #(not= pending %)]
       (mt/with-log-messages-for-level [messages [metabase.search.appdb.index :warn]]
         (is (false? (search.index/activate-table! (search.index/rebuild-context pending))))
         (is (= [(format "Not activating pending index %s: it is missing indexes" pending)]
                (map :message (messages))))))
     (is (= {:active active, :pending pending} (synced-tables!))))))

(deftest activation-rolls-back-without-a-completion-time-test
  (do-with-pending-index!
   "activate-completion-test"
   (fn [active pending]
     (let [rebuild (search.index/rebuild-context pending)]
       (mt/with-dynamic-fn-redefs [search.db/record-active-completion! (constantly 0)]
         (is (=? {:rebuild rebuild, :type ::search.index/destination-replaced}
                 (ex-data (error-with-message "Could not record the completion of the search rebuild"
                                              #(search.index/activate-table! rebuild))))))
       (is (= {:active active, :pending pending} (synced-tables!)))))))

(deftest activation-never-activates-the-replacement-of-its-table-test
  (do-with-pending-index!
   "activate-replaced-test"
   (fn [active pending]
     (let [rebuild     (search.index/rebuild-context pending)
           replacement (search.index/gen-table-name)
           sync!       (mt/original-fn #'search.index/sync-tracking-atoms!)
           replace!    (delay (search-index-metadata/replace-pending!
                               nil :appdb (search.index/index-version) replacement))]
       (search.index/create-table! replacement)
       ;; Another node replaces the pending table just after the activation checks that it is still pending.
       (mt/with-dynamic-fn-redefs [search.index/sync-tracking-atoms! (fn [] (u/prog1 (sync!) @replace!))]
         (is (=? {:active active, :pending pending, :type ::search.index/destination-replaced}
                 (ex-data (error-with-message "Pending index was replaced before it could be activated"
                                              #(search.index/activate-table! rebuild))))))
       (is (= {:active active, :pending replacement} (synced-tables!)))))))

(defn- index-hits [term]
  (count (search.index/search term)))

(defn- index-names
  "The names of the entities the index matches for `term`."
  [term]
  (into #{} (map second) (search.index/search term)))

(defn- now []
  ;; Truncate to milliseconds as precision may be lost when roundtripping to the database.
  (t/truncate-to (t/offset-date-time) :millis))

(defmacro with-fulltext-filtering [& body]
  `(case (mdb/db-type)
     :postgres
     (do ~@body)
     :h2
     ;; Fulltext features not supported
     nil
     ;; MySQL has separate coverage for its linguistic differences.
     :mysql nil))

;; These helpers only mutate the temp local AppDb.
;; TODO make this a :once fixture so that we avoid so much setup and tear down
(defmacro with-index
  "Ensure a clean, small index."
  [& body]
  `(search.tu/with-temp-index-table
     (binding [search.ingestion/*force-sync* true]
       (mt/dataset ~(symbol "test-data")
         ;; Sneaky trick so make sure we have a user with ID 1
         (mt/with-temp [:model/User       {}            (when-not (t2/exists? :model/User 1) {:id 1})
                        :model/Collection {col-id# :id} {:name "Collection"}
                        :model/Card       {}            {:name "Customer Satisfaction"          :collection_id col-id#}
                        :model/Card       {}            {:name "The Latest Revenue Projections" :collection_id col-id#}
                        :model/Card       {}            {:name "Projected Revenue"              :collection_id col-id#}
                        :model/Card       {}            {:name "Employee Satisfaction"          :collection_id col-id#}
                        :model/Card       {}            {:name "Projected Satisfaction"         :collection_id col-id#}
                        :model/Card       {}            {:name "Organization Reference"         :collection_id col-id#}
                        ;; this is to show off that our storage can give false positives (stemming etc)
                        :model/Card       {}            {:name "Nobody Expects Organi"          :collection_id col-id#}
                        :model/Database   {db-id# :id}  {:name "Indexed Database"}
                        :model/Table      {}            {:name "Indexed Table", :db_id db-id#}]
           (search.engine/reindex! :search.engine/appdb {:in-place? true})
           ~@body)))))

(deftest idempotent-test
  (with-index
    (let [count-rows  (fn [] (t2/count (search.index/active-table)))
          rows-before (count-rows)]
      (search.engine/reindex! :search.engine/appdb {:in-place? true})
      (is (= rows-before (count-rows))))))

(deftest incremental-update-test
  (let [fulltext? (= :postgres (mdb/db-type))]
    (with-index
      (testing "The index is updated when models change"
        ;; Has a second entry is "Revenue Project(ions)", when using English dictionary
        (is (= (if fulltext? 2 1) (count (search.index/search "Projected Revenue"))))
        (is (= 0 (count (search.index/search "Protected Avenue"))))
        (card/update-cards! [{:id (t2/select-one-pk :model/Card :name "Projected Revenue") :name "Protected Avenue"}])
        (is (= (if fulltext? 1 0) (count (search.index/search "Projected Revenue"))))
        (is (= 1 (count (search.index/search "Protected Avenue"))))
        ;; Delete hooks are remove for now, over performance concerns.
       ;(t2/delete! :model/Card :name "Protected Avenue")
        #_(is (= 0 #_1 (count (search.index/search "Projected Revenue"))))
        #_(is (= 0 (count (search.index/search "Protected Avenue"))))))))

(deftest related-update-test
  (with-index
    (testing "The index is updated when model dependencies change"
      (let [index-table    (search.index/active-table)
            table-id       (t2/select-one-pk :model/Table :name "Indexed Table")
            legacy-input   #(-> (t2/select-one [index-table :legacy_input] :model "table" :model_id (str table-id))
                                :legacy_input
                                json/decode+kw)
            db-id          (t2/select-one-fn :db_id :model/Table :id table-id)
            db-name-fn     (comp :database_name legacy-input)
            alternate-name (str (random-uuid))]
        (is (= "Indexed Database" (db-name-fn)))
        (database/update-databases! [{:id db-id :name alternate-name}])
        (is (= alternate-name (db-name-fn)))))))

(deftest partial-word-test
  (with-index
    (with-fulltext-filtering
      (testing "It does not match partial words"
        ;; does not include revenue
        (is (= #{"venues"} (into #{} (comp (map second) (map u/lower-case-en)) (search.index/search "venue")))))
      ;; no longer works without using the english dictionary
      (testing "Unless their lexemes are matching"
        (doseq [[a b] [["revenue" "revenues"]
                       ["collect" "collection"]]]
          (is (= (search.index/search a)
                 (search.index/search b)))))
      (testing "Or we match a completion of the final word"
        (is (seq (search.index/search "sat")))
        (is (seq (search.index/search "satisf")))
        (is (seq (search.index/search "employee sat")))
        (is (seq (search.index/search "satisfaction empl")))
        (is (empty? (search.index/search "sat employee")))
        (is (empty? (search.index/search "emp satisfaction")))))))

(deftest either-test
  (with-index
    (with-fulltext-filtering
      (testing "We get results for both terms"
        (is (= 3 (index-hits "satisfaction")))
        (is (<= 1 (index-hits "user"))))
      (testing "But stop words are skipped"
        (is (= 0 (index-hits "or")))
        ;; stop words depend on a dictionary
        (is (= #_0 3 (index-hits "its the satisfaction of it"))))
      (testing "We can combine the individual results"
        (is (= (+ (index-hits "satisfaction")
                  (index-hits "user"))
               (index-hits "satisfaction or user")))))))

(deftest negation-test
  (with-index
    (with-fulltext-filtering
      (testing "We can filter out results"
        (is (= 3 (index-hits "satisfaction")))
        (is (= 1 (index-hits "customer")))
        (is (= 1 (index-hits "satisfaction and customer")))
        (is (= 2 (index-hits "satisfaction -customer")))))))

(defn- postgres-major-version
  "The major version of the Postgres app DB."
  []
  (-> (t2/query-one ["SHOW server_version_num"]) :server_version_num parse-long (quot 10000)))

(deftest phrase-test
  (mt/with-dynamic-fn-redefs [u.search/tsv-language (constantly "english")]
    (with-index
      (with-fulltext-filtering
        ;; Less matches without an english dictionary
        (is (= #_2 3 (index-hits "projected")))
        (is (= 2 (index-hits "revenue")))
        (is (= #_1 2 (index-hits "projected revenue")))
        (let [organ-cards #{"Nobody Expects Organi" "Organization Reference"}]
          (testing "Simple dictionary allows searching for unstemmed words #60649"
            (is (= organ-cards (index-names "organ")))
            (is (= organ-cards (index-names "organi"))))
          (testing "Before PostgreSQL 19 we get a false positive for 'Organi' here"
            ;; Older stemmers reduce "organization" to "organ", a prefix of "Organi". PostgreSQL 19's gives "organiz".
            (is (= (if (< (postgres-major-version) 19) organ-cards #{"Organization Reference"})
                   (index-names "organization")))))
        (testing "only sometimes do these occur sequentially in a phrase"
          (is (= 1 (index-hits "\"projected revenue\""))))))))

(defn ingest!
  [model where-clause]
  (#'search.engine/update!
   :search.engine/appdb
   (#'search.ingestion/query->documents
    (#'search.ingestion/spec-index-reducible model where-clause))))

(defn fetch [model & clauses]
  (apply t2/select (search.index/active-table) :model model clauses))

(defn fetch-one [model & clauses]
  (apply t2/select-one (search.index/active-table) :model model clauses))

(defn ingest-then-fetch!
  [model entity-name]
  (ingest! model [:= :this.name entity-name])
  (fetch-one model :name entity-name))

(def ^:parallel default-index-entity
  {:model               nil
   :model_id            nil
   :name                nil
   :official_collection nil
   :database_id         nil
   :pinned              nil
   :view_count          nil
   :collection_id       nil
   :last_viewed_at      nil
   :model_created_at    nil
   :model_updated_at    nil
   :dashboardcard_count nil
   :last_edited_at      nil
   :last_editor_id      nil
   :verified            nil})

(defn- index-entity
  [entity]
  (merge default-index-entity entity))

(deftest card-complex-ingestion-test
  (search.tu/with-temp-index-table
    (doseq [[model-type card-type] [["card" "question"] ["dataset" "model"] ["metric" "metric"]]]
      (testing (format "simple %s" model-type)
        (let [card-name (mt/random-name)
              yesterday (t/- (now) (t/days 1))]
          (mt/with-temp [:model/Card {card-id :id} {:name         card-name
                                                    :type         card-type
                                                    :created_at   yesterday
                                                    :updated_at   yesterday
                                                    :last_used_at yesterday}]
            (is (=? (index-entity
                     {:model                    model-type
                      :model_id                 (str card-id)
                      :name                     card-name
                      :official_collection      nil
                      :database_id              (mt/id)
                      :pinned                   false
                      :view_count               0
                      :collection_id            nil
                      :dashboardcard_count      0
                      :model_created_at         yesterday
                      :model_updated_at         yesterday
                      :last_viewed_at           yesterday
                      :last_edited_at           nil
                      :last_editor_id           nil
                      :verified                 nil})
                    (ingest-then-fetch! model-type card-name))))))
      (testing (format "everything %s" model-type)
        (let [card-name    (mt/random-name)
              yesterday    (t/- (now) (t/days 1))
              two-days-ago (t/- yesterday (t/days 1))]
          (mt/with-temp
            [:model/Collection    {coll-id :id}      {:name            "My collection"
                                                      ;; :official_collection = true
                                                      :authority_level "official"}
             :model/Card          {card-id :id}      {:name                card-name
                                                      :type                card-type
                                                      :query_type          "query"
                                                      ;; :database_id = (mt/id)
                                                      :database_id         (mt/id)
                                                      ;; :pinned = true
                                                      :collection_position 1
                                                      ;; :view_count = 42
                                                      :view_count          42
                                                      ;; :collection_id = coll-id
                                                      :collection_id       coll-id
                                                      ;; :last_viewed_at = yesterday
                                                      :last_used_at        yesterday
                                                      ;; :model_created_at = two-days-ago
                                                      :created_at          two-days-ago
                                                      ;; :model_updated_at = two-days-ago
                                                      :updated_at          two-days-ago}

             ;; :dashboardcard_count = 2
             :model/Dashboard     {dashboard-id :id} {}
             :model/DashboardCard _                  {:dashboard_id dashboard-id :card_id card-id}
             :model/DashboardCard _                  {:dashboard_id dashboard-id :card_id card-id}

             ;; :last_edited_at = yesterday
             ;; :last_editor_id = rasta-id
             :model/Revision      _                 {:model_id    card-id
                                                     :model       "Card"
                                                     :user_id     (mt/user->id :rasta)
                                                     :most_recent true
                                                     :timestamp   yesterday
                                                     :object      {}}
             ;; :verified = true
             :model/ModerationReview _              {:moderated_item_type "card"
                                                     :moderated_item_id   card-id
                                                     :most_recent         true
                                                     :status              "verified"
                                                     :moderator_id        (mt/user->id :crowberto)}]
            (is (=? (index-entity
                     {:model                    model-type
                      :model_id                 (str card-id)
                      :name                     card-name
                      :official_collection      true
                      :database_id              (mt/id)
                      :pinned                   true
                      :view_count               42
                      :collection_id            coll-id
                      :last_viewed_at           yesterday
                      :model_created_at         two-days-ago
                      :model_updated_at         two-days-ago
                      :dashboardcard_count      2
                      :last_edited_at           yesterday
                      :last_editor_id           (mt/user->id :rasta)
                      :verified                 true})
                    (ingest-then-fetch! model-type card-name)))))))))

(deftest database-ingestion-test
  (search.tu/with-temp-index-table
    (let [db-name (mt/random-name)
          yesterday (t/- (now) (t/days 1))]
      (mt/with-temp [:model/Database {db-id :id} {:name       db-name
                                                  :created_at yesterday
                                                  :updated_at yesterday}]
        (is (=? (index-entity
                 {:model            "database"
                  :model_id         (str db-id)
                  :name             db-name
                  :model_created_at yesterday
                  :model_updated_at yesterday})
                (ingest-then-fetch! "database" db-name)))))))

(deftest table-ingestion-test
  (search.tu/with-temp-index-table
    (let [table-name (mt/random-name)
          yesterday  (t/- (now) (t/days 1))]
      (mt/with-temp [:model/Database {db-id :id} {}
                     :model/Table {table-id :id} {:name       table-name
                                                  ;; :view_count = 42
                                                  :view_count 42
                                                  ;; :database_id = db-id
                                                  :db_id      db-id
                                                  ;; :model_created_at = yesterday
                                                  :created_at yesterday
                                                  ;; :model_updated_at = yesterday
                                                  :updated_at yesterday}]
        (is (=? (index-entity
                 {:model            "table"
                  :model_id         (str table-id)
                  :name             table-name
                  :view_count       42
                  :database_id      db-id
                  :model_created_at yesterday
                  :model_updated_at yesterday})
                (ingest-then-fetch! "table" table-name)))))))

(deftest collection-ingestion-test
  (search.tu/with-temp-index-table
    (let [collection-name (mt/random-name)
          yesterday       (t/- (now) (t/days 1))]
      (mt/with-temp [:model/Collection {coll-id :id} {:name collection-name
                                                      ;; :authority_level = "official"
                                                      :authority_level "official"
                                                      ;; :archived = true
                                                      :archived true
                                                      ;; :model_created_at = yesterday
                                                      :created_at yesterday}]
        (is (=? (index-entity
                 {:model            "collection"
                  :model_id         (str coll-id)
                  :collection_id    coll-id
                  :name             collection-name
                  :archived         true
                  :model_created_at yesterday})
                (ingest-then-fetch! "collection" collection-name)))))))

(deftest action-ingestion-test
  (search.tu/with-temp-index-table
    (let [action-name (mt/random-name)
          yesterday   (t/- (now) (t/days 1))]
      (mt/with-temp [:model/Database   {db-id :id}     {}
                     :model/Collection {coll-id :id}   {}
                     :model/Card       {model-id :id}  {:type "model"
                                                        ;; :collection_id = coll-id
                                                        :collection_id coll-id}
                     :model/Action     {action-id :id} {:name          action-name
                                                        :type          "query"
                                                        :collection_id coll-id
                                                        :model_id      model-id
                                                        ;; :model_created_at = yesterday
                                                        :created_at yesterday
                                                        ;; :model_updated_at = yesterday
                                                        ;; :last_edited_at = yesterday
                                                        :updated_at yesterday
                                                        ;; :archived = true
                                                        :archived true}
                     :model/QueryAction _               {:dataset_query (assoc (mt/native-query {:query "select * from metabase"})
                                                                               :database db-id)
                                                         ;; :database_id = db-id
                                                         :database_id   db-id
                                                         :action_id     action-id}]
        (is (=? (index-entity
                 {:model            "action"
                  :model_id         (str action-id)
                  :name             action-name
                  :collection_id    coll-id
                  :model_created_at yesterday
                  :model_updated_at yesterday
                  :last_edited_at   yesterday
                  :database_id      db-id})
                (ingest-then-fetch! "action" action-name)))))))

(deftest dashboard-ingestion-test
  (search.tu/with-temp-index-table
    (let [dashboard-name (mt/random-name)
          yesterday      (t/- (now) (t/days 1))
          two-days-ago   (t/- yesterday (t/days 1))]
      (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name       dashboard-name
                                                          ;; :model_created_at = yesterday
                                                          :created_at yesterday
                                                          ;; :model_updated_at = yesterday
                                                          :updated_at yesterday
                                                          ;; :last_viewed_at = yesterday
                                                          :last_viewed_at yesterday
                                                          ;; :view_count = 42
                                                          :view_count 42
                                                          ;; :pinned = true
                                                          :collection_position 2}
                     :model/Revision  _                 {:model_id    dashboard-id
                                                         :model       "Dashboard"
                                                         ;; :last_editor_id = rasta-id
                                                         :user_id     (mt/user->id :rasta)
                                                         ;; :last_edited_at = two-days-ago
                                                         :timestamp   two-days-ago
                                                         :most_recent true
                                                         :object      {}}]
        (is (=? (index-entity
                 {:model            "dashboard"
                  :model_id         (str dashboard-id)
                  :name             dashboard-name
                  :model_created_at yesterday
                  :model_updated_at yesterday
                  :last_viewed_at   yesterday
                  :view_count       42
                  :pinned           true
                  :last_editor_id   (mt/user->id :rasta)
                  :last_edited_at   two-days-ago})
                (ingest-then-fetch! "dashboard" dashboard-name)))))))

(deftest segment-ingestion-test
  (search.tu/with-temp-index-table
    (let [segment-name (mt/random-name)
          yesterday    (t/- (now) (t/days 1))]
      (mt/with-temp [:model/Segment {segment-id :id} {:name       segment-name
                                                      ;; :model_updated_at = yesterday
                                                      :updated_at yesterday}]
        (is (=? (index-entity
                 {:model            "segment"
                  :model_id         (str segment-id)
                  :name             segment-name
                  :database_id      (mt/id)
                  :model_updated_at yesterday})
                (ingest-then-fetch! "segment" segment-name)))))))

(deftest indexed-entity-ingestion-test
  (let [model-id (fn [miv] (str (:model_index_id miv) ":" (:model_pk miv)))]
    (search.tu/with-temp-index-table
      (mt/with-temp [:model/Collection      {coll-id :id} {}
                     :model/Card            model         (assoc (mt/card-with-source-metadata-for-query
                                                                  (mt/mbql-query products {:fields [$id $title]
                                                                                           :limit  1}))
                                                                 :type          "model"
                                                                 :database_id   (mt/id)
                                                                 :collection_id coll-id)
                     :model/ModelIndex      model-index   {:model_id   (:id model)
                                                           :pk_ref     (mt/$ids :products $id)
                                                           :value_ref  (mt/$ids :products $title)
                                                           :schedule   "0 0 0 * * *"
                                                           :state      "initial"
                                                           :creator_id (mt/user->id :rasta)}]
        (model-index/add-values! model-index)
        (let [miv (t2/select-one :model/ModelIndexValue :model_index_id (:id model-index))]
          (testing "Adding values indexes them"
            (is (=? [(index-entity
                      {:model         "indexed-entity"
                       :model_id      (model-id miv)
                       :name          (:name miv)
                       :database_id   (mt/id)
                       :collection_id coll-id})]
                    (fetch "indexed-entity" :name (:name miv)))))
          (testing "Changing values syncs the index"
            (t2/update! :model/Card :id (:id model) (update model :dataset_query (fn [query]
                                                                                   (let [products-id (lib.metadata/field query (mt/id :products :id))]
                                                                                     (-> query
                                                                                         (lib/filter (lib/!= products-id (:model_pk miv))))))))
            (model-index/add-values! model-index)
            (let [miv2 (t2/select-one :model/ModelIndexValue :model_index_id (:id model-index))]
              (is (=? [(index-entity
                        {:model         "indexed-entity"
                         :model_id      (model-id miv2)
                         :name          (:name miv2)
                         :database_id   (mt/id)
                         :collection_id coll-id})]
                      (fetch "indexed-entity" :model_id [:in [(model-id miv) (model-id miv2)]]))))))))))

(deftest indexed-entity-last-test
  (search.tu/with-temp-index-table
    (mt/with-temp [:model/Collection      {coll-id :id} {}
                   :model/Card            model         (assoc (mt/card-with-source-metadata-for-query
                                                                (mt/mbql-query products {:fields [$id $title]
                                                                                         :limit  1}))
                                                               :type          "model"
                                                               :database_id   (mt/id)
                                                               :collection_id coll-id)
                   :model/ModelIndex      model-index   {:model_id   (:id model)
                                                         :pk_ref     (mt/$ids :products $id)
                                                         :value_ref  (mt/$ids :products $title)
                                                         :schedule   "0 0 0 * * *"
                                                         :state      "initial"
                                                         :creator_id (mt/user->id :rasta)}]
      (model-index/add-values! model-index)
      (is (= "indexed-entity" (:model (u/rlast (search.ingestion/searchable-documents))))))))

(deftest ^:synchronized table-cleanup-test
  (when (search/supports-index?)
    ;; this test destroys the actual current index, regrettably
    (let [related-table   :search_index_related_table_that_is_important
          obsolete-tables [:search_index :search_index_next :search_index_retired :search_index__oh_so_random]]
      (try
        (doseq [tn (cons related-table obsolete-tables)]
          (try
            (search.index/create-table! tn)
            ;; They might already exist
            (catch Exception _)))
        (testing "Given various obsolete search indexes"
          (is (every? #'search.index/exists? (cons related-table obsolete-tables))))
        (search.engine/init! :search.engine/appdb {:force-reset? true})
        (testing "We can create new index"
          (is (#'search.index/exists? (search.index/active-table))))
        (testing "... without destroying any related non-index tables"
          (is (#'search.index/exists? related-table)))
        (testing "... and we clear out all the obsolete tables"
          (is (every? (comp not #'search.index/exists?) obsolete-tables)))
        (testing "... and there is no more pending table"
          (is (not (#'search.index/exists? (#'search.index/pending-table)))))
        (finally
          (#'search.index/drop-table! related-table))))))

;; We don't currently track database deletes in realtime in the search index.
;; To do so, we would make use of the following mechanism to find downstream elements deleted by a cascade.
;; For now, as we lack a low-impact way to decorate toucan2 to do such a thing, we simply track the relations as a test.
;; This way we will at least be aware of the implication for staleness in the index whenever we change the specs.

(def ^:private model->deleted-descendants
  ;; Note that these refer to the table names, not the search-model names.
  {"collection"         #{"action" "document" "exploration" "model_index_value" "report_card" "report_dashboard" "transform"}
   "core_user"          #{"action" "collection" "document" "exploration" "measure" "model_index_value" "report_card" "report_dashboard" "segment" "transform"}
   "model_index"        #{"model_index_value"}
   "metabase_database"  #{"action" "measure" "metabase_table" "model_index_value" "report_card" "segment" "transform"}
   "metabase_table"     #{"action" "measure" "model_index_value" "report_card" "segment"}
   "document"           #{"action" "model_index_value" "report_card"}
   "exploration"        #{"action" "document" "model_index_value" "report_card"}
   "report_card"        #{"action" "model_index_value"}
   "report_dashboard"   #{"action" "model_index_value" "report_card"}
   "remote_sync_worktree" #{"action" "collection" "document" "exploration" "measure" "model_index_value" "report_card"
                            "report_dashboard" "segment" "transform"}})

(def ^:private ee-model->deleted-descendants
  "The cascades of [[model->deleted-descendants]] that only the models of EE add."
  {"remote_sync_worktree" #{"data_app"}})

(deftest search-model-cascade-test
  (is (= (cond->> model->deleted-descendants
           config/ee-available? (merge-with into ee-model->deleted-descendants))
         (mt/with-empty-h2-app-db!
           (let [table->children    (u.conn/app-db-cascading-deletes (mdb/app-db) (map t2/table-name (descendants :metabase/model)))
                 table->sub-tables  (into {} (for [[t cs] table->children] [t (map :child-table cs)]))
                 table->descendants (mt/transitive table->sub-tables)
                 search-model?      (into #{} (map (comp name t2/table-name :model val)) (search.spec/specifications))]
             (into {}
                   (keep (fn [[p ds]]
                           (when-let [ds (not-empty (into (sorted-set) (filter search-model? ds)))]
                             [p ds])))
                   table->descendants))))))

(defn- active-table-after [simulated-delay-ns]
  (mt/with-dynamic-fn-redefs [search.index/now (constantly (+ simulated-delay-ns (System/nanoTime)))]
    (search.index/active-table)))

(deftest auto-refresh-test
  (when (search/supports-index?)
    (with-temp-index-version "auto-refresh-test"
      (mc/swap! (search.index/indexes-handle) update mdb/default-worktree-id assoc :next-sync-at nil)
      (search.index/reset-index!)
      (let [active-before (search.index/active-table)
            active-after  (search.index/gen-table-name)
            pending-after (search.index/gen-table-name)
            period        @#'search.index/sync-tracking-period
            version       (search.index/index-version)]
        (search-index-metadata/create-pending! :appdb version active-after)
        (search.index/create-table! active-after)
        (t2/with-transaction [conn]
          (search-index-metadata/activate-named-pending! conn :appdb version active-after))
        (search-index-metadata/create-pending! :appdb version pending-after)
        (search.index/create-table! pending-after)
        (testing "We continue using our cached references for some time"
          (is (= active-before (active-table-after 100)))
          (is (= active-before (active-table-after (/ period 2)))))
        (testing "But eventually we refresh"
          (is (= active-after (active-table-after period))))))))

(deftest tracking-state-is-fresh-until-its-sync-time-passes-test
  (when (search/supports-index?)
    (with-temp-index-version "sync-time-test"
      (mc/with-bindings {(search.index/indexes-handle)
                         {mdb/default-worktree-id {:active :not-in-the-metadata, :next-sync-at 1000}}}
        (testing "at the sync time the tracked table is still used"
          (mt/with-dynamic-fn-redefs [search.index/now (constantly 1000)]
            (is (= :not-in-the-metadata (search.index/active-table)))))
        (testing "after it, the state syncs with the metadata"
          (mt/with-dynamic-fn-redefs [search.index/now (constantly 1001)]
            (is (nil? (search.index/active-table)))))))))

(deftest active-table-call-is-isolated-only-on-postgres-test
  (doseq [[db-type rows-left] {:postgres 1, :h2 0}]
    (testing db-type
      (search.tu/with-temp-index-table
        (let [table (search.index/active-table)]
          (search.tu/index-labelled-documents! {1 {:name "One"}} identity)
          (mt/with-dynamic-fn-redefs [mdb/db-type (constantly db-type)]
            (testing "outside a transaction the call gets none"
              (is (= [table false]
                     (search.index/do-with-active-table (fn [t] [t (mdb/in-transaction?)])))))
            (t2/with-transaction [_conn]
              (testing "inside a transaction the call returns its result"
                (is (= table (search.index/do-with-active-table identity))))
              (testing "a failed call loses its own writes only if it ran in a savepoint"
                (is (some? (error-with-message "Call failed"
                                               #(search.index/do-with-active-table
                                                 (fn [t]
                                                   (t2/query {:delete-from [t]})
                                                   (throw (ex-info "Call failed" {})))))))
                (is (= rows-left (t2/count table)))))))))))

(deftest search-reads-the-table-another-node-activated-test
  (when (search/supports-index?)
    (with-temp-index-version "search-current-table-test"
      (mc/with-bindings {(search.index/indexes-handle) {}}
        (search.index/reset-index!)
        (let [retired (search.index/active-table)
              current (search.index/gen-table-name)
              version (search.index/index-version)]
          (search-index-metadata/create-pending! nil :appdb version current)
          (search.index/create-table! current)
          (search-index-metadata/activate-named-pending! nil :appdb version current)
          (testing "the tracking state still names the retired table"
            (is (= retired (search.index/active-table))))
          (testing "a search reads the table that is active now"
            (is (= current (search.index/current-active-table)))
            (is (= current (search.index/do-with-active-table identity)))))))))

(deftest search-does-not-read-the-index-of-another-locale-test
  (when (search/supports-index?)
    (with-temp-index-version "search-other-locale-test"
      (mc/with-bindings {(search.index/indexes-handle) {}}
        (binding [i18n/*site-locale-override* "en"]
          (search.index/reset-index!))
        (binding [i18n/*site-locale-override* "de"]
          (testing "the tracking state still names the index of the old locale"
            (is (some? (search.index/active-table))))
          (testing "a search in a locale with no index finds none"
            (is (nil? (search.index/current-active-table)))
            (is (=? {:search/index-not-found? true}
                    (try
                      (search.index/do-with-active-table identity)
                      (catch Exception e
                        (ex-data e)))))))))))

(deftest pending-table-expiry-test
  (when (search/supports-index?)
    (with-temp-index-version "pending-timeout-test"
      (mc/swap! (search.index/indexes-handle) update mdb/default-worktree-id assoc :next-sync-at nil)
      (search.index/reset-index!)
      (let [active-table (search.index/active-table)
            pending-old  (search.index/gen-table-name)
            pending-new  (search.index/gen-table-name)
            version      (search.index/index-version)]
        ;; Set up old pending table (more than a day old)
        (search.index/create-table! pending-old)
        (search-index-metadata/create-pending! :appdb version pending-old)
        (t2/update! :model/SearchIndexMetadata
                    {:index_name (name pending-old)}
                    {:created_at (t/minus (t/offset-date-time) (t/days 2))})
        (#'search.index/sync-tracking-atoms!)
        (testing "Active table is returned"
          (is (= active-table (search.index/active-table))))
        (testing "Old pending table is ignored (more than a day old)"
          (is (nil? (#'search.index/pending-table))))
        ;; Create new pending table (less than a day old)
        (search.index/create-table! pending-new)
        (search-index-metadata/create-pending! :appdb version pending-new)
        (#'search.index/sync-tracking-atoms!)
        (testing "New pending table is included (less than a day old)"
          (is (= active-table (search.index/active-table)))
          (is (= pending-new (#'search.index/pending-table))))))))

(deftest failed-reindex-drops-orphaned-tables-test
  (when (search/supports-index?)
    (with-temp-index-version "orphan-cleanup-test"
      (mc/swap! (search.index/indexes-handle) update mdb/default-worktree-id assoc :next-sync-at nil)
      (search.index/reset-index!)
      (let [orphan (search.index/gen-table-name)]
        (search.index/create-table! orphan)
        (mt/with-dynamic-fn-redefs [search.ingestion/searchable-documents (fn [& _] (throw (ex-info "Simulated connection loss" {})))]
          (mt/with-log-level [metabase.search.appdb.core :fatal]
            (is (thrown-with-msg? Exception #"Simulated connection loss"
                                  (search.engine/reindex! :search.engine/appdb {})))))
        (testing "the orphan is dropped even though the reindex never reached activation"
          (is (not (search.index/exists? orphan))))
        (testing "the active table and the pending table left behind by the failed run are kept"
          (is (search.index/exists? (search.index/active-table)))
          (is (search.index/exists? (#'search.index/pending-table))))))))

(deftest sweep-leaves-an-enclosing-transaction-intact-test
  (when (search/supports-index?)
    (with-temp-index-version "sweep-in-transaction-test"
      (search.index/reset-index!)
      (let [orphan (search.index/gen-table-name)
            before (t2/count :model/Collection)]
        (search.index/create-table! orphan)
        (testing "a rollback-only transaction survives a sweep inside it, which leaves the orphan behind"
          (mt/with-temp [:model/Collection _ {}]
            (mt/with-temp [:model/Collection _ {}]
              (search.index/delete-obsolete-tables!)))
          (is (= before (t2/count :model/Collection)))
          (is (search.index/exists? orphan)))
        (testing "a later sweep, outside any transaction, drops it"
          (search.index/delete-obsolete-tables!)
          (is (not (search.index/exists? orphan))))))))

(deftest sweep-reports-dropped-and-failed-orphans-test
  (when (search/supports-index?)
    (with-temp-index-version "sweep-report-test"
      (let [undroppable (search.index/gen-table-name)
            orphan      (search.index/gen-table-name)
            drop!       (mt/original-fn #'search.db/drop-search-index-table!)]
        (search.index/create-table! orphan)
        (mt/with-dynamic-fn-redefs [search.db/orphan-index-table-names (constantly [{:table_name (name undroppable)}
                                                                                    {:table_name (name orphan)}])
                                    search.db/drop-search-index-table! (fn [conn table]
                                                                         (if (= undroppable table)
                                                                           (throw (ex-info "Already dropped" {}))
                                                                           (drop! conn table)))]
          (mt/with-log-messages-for-level [messages [metabase.search.appdb.index :info]]
            (testing "the sweep goes on after a failed drop, and returns only the tables it dropped"
              (is (= [orphan] (search.index/delete-obsolete-tables!)))
              (is (not (search.index/exists? orphan))))
            (is (= [(format "Failed to drop orphan index %s: Already dropped" undroppable)
                    (format "Dropped 1 orphan indexes: [%s]" orphan)]
                   (map :message (messages))))))))))

(deftest leased-reindex-still-drops-orphans-test
  (when (search/supports-index?)
    (with-temp-index-version "sweep-under-lease-test"
      (search.index/reset-index!)
      (let [orphan           (search.index/gen-table-name)
            sweep            (mt/original-fn #'search.index/delete-obsolete-tables!)
            in-transaction?s (atom [])]
        (search.index/create-table! orphan)
        ;; The sweep defers its drops while any transaction is open, so it is only safe because the production
        ;; caller -- a reindex under the search lease -- holds none. Pin that here, so a transaction appearing on
        ;; that path fails a test instead of silently stopping the sweep.
        (testing "a reindex under the lease sweeps outside any transaction and drops the orphan"
          (mt/with-dynamic-fn-redefs [search.index/delete-obsolete-tables!
                                      (fn []
                                        (swap! in-transaction?s conj (mdb/in-transaction?))
                                        (sweep))]
            (search/reindex! {:async? false}))
          (is (seq @in-transaction?s))
          (is (every? false? @in-transaction?s))
          (is (not (search.index/exists? orphan))))))))

(deftest strip-junk-chars-test
  (let [strip @#'search.index/strip-junk-chars]
    (testing "non-string values pass through unchanged"
      (is (= 42        (strip 42)))
      (is (= :a-kw     (strip :a-kw)))
      (is (= nil       (strip nil)))
      (is (= [:|| "x"] (strip [:|| "x"]))))
    (testing "NUL byte (0x00) is replaced with a space — Postgres rejects raw NUL in text columns"
      (is (= "a b" (strip "a b"))))
    (testing "C0 controls (BEL, BS, VT, FF, US) are replaced with spaces"
      (is (= "a b c d e f"
             (strip "abcdef"))))
    (testing "tab/newline/CR also become spaces (already whitespace for tsvector tokenization)"
      (is (= "a b c d" (strip "a\tb\nc\rd"))))
    (testing "DEL (0x7F) and C1 controls (0x80-0x9F) are replaced"
      (is (= "a b c d" (strip "abcd"))))
    (testing "unpaired surrogate code points are replaced"
      (is (= "a b" (strip (str "a" (char 0xD800) "b")))))
    (testing "ordinary text — letters, digits, punctuation, CJK, emoji — is untouched"
      (is (= "Hello, world! 123 你好 🦄"
             (strip "Hello, world! 123 你好 🦄"))))
    (testing "BOM (U+FEFF) and zero-width joiner (U+200D — Cf class) are intentionally NOT stripped"
      (is (= "a﻿b‍c" (strip "a﻿b‍c"))))
    (testing "control chars at start/end of string"
      (is (= " a " (strip " a"))))
    (testing "consecutive control chars each become a space"
      (is (= "a   b" (strip "a b"))))))

(deftest document->entry-junk-chars-test
  (when (#{:postgres :h2 :mysql} (mdb/db-type))
    (let [->entry    @#'search.index/document->entry
          FF         (str (char 0x000C))
          NUL        (str (char 0x0000))
          BEL        (str (char 0x0007))
          DEL        (str (char 0x007F))
          dirty-name (str "Title" FF "Sub" NUL "title" BEL)
          dirty-st   (str "line1" DEL "line2")
          entity     {:model           "card"
                      :name            dirty-name
                      :searchable_text dirty-st
                      :display_data    {:name dirty-name}
                      :legacy_input    {}
                      :archived        false}
          entry      (->entry entity)]
      (testing "top-level :name column has control chars replaced with spaces"
        (is (= "Title Sub title " (:name entry))))
      (testing "search_vector / extra fields built from the stripped entity contain no raw control chars"
        (let [printed (pr-str (vals (select-keys entry [:search_vector
                                                        :with_native_query_vector
                                                        :name_terms
                                                        :search_terms
                                                        :native_search_terms
                                                        :prefix_terms])))]
          (is (false? (.contains printed NUL)) "no NUL byte")
          (is (false? (.contains printed BEL)) "no BEL")
          (is (false? (.contains printed FF))  "no form feed")
          (is (false? (.contains printed DEL)) "no DEL")))
      (testing "display_data preserves original characters (value was a map at strip time, encoded after)"
        (let [^String json-str (:display_data entry)]
          (is (false? (.contains json-str ^CharSequence NUL)) "encoded JSON has no raw NUL")
          (is (false? (.contains json-str ^CharSequence FF))  "encoded JSON has no raw form feed"))))))

(deftest reindex-survives-duplicate-most-recent-revisions-test
  ;; Two `revision` rows with `most_recent = true` for the same card cause the spec's LEFT
  ;; JOIN to produce two rows per card. Before this fix, the resulting duplicate (model, model_id)
  ;; pair in one upsert batch tripped a unique constraint, failing the batch (and the whole reindex).
  (when (search/supports-index?)
    (with-index
      (let [card-id (t2/select-one-pk :model/Card :name "Customer Satisfaction")
            insert-rev! (fn []
                          ;; Raw SQL to bypass the before/after-insert hooks that would normally
                          ;; demote older revisions to most_recent=false.
                          (t2/query {:insert-into [(t2/table-name :model/Revision)]
                                     :values [{:model "Card"
                                               :model_id card-id
                                               :user_id (mt/user->id :rasta)
                                               :object "{}"
                                               :is_creation false
                                               :is_reversion false
                                               :most_recent true
                                               :timestamp [:now]}]}))]
        (insert-rev!)
        (insert-rev!)
        (testing "two revision rows with most_recent=true exist for the card"
          (is (= 2 (t2/count :model/Revision :model "Card" :model_id card-id :most_recent true))))
        (testing "reindex completes and writes a single row for the card"
          (search.engine/reindex! :search.engine/appdb {:in-place? true})
          (is (= 1 (t2/count (search.index/active-table) :model "card" :model_id (str card-id)))))))))

(deftest reindex-does-not-misdirect-writes-to-active-when-pending-tracking-lost-test
  ;; Regression for the reindex write-misdirection race. A full reindex resolved its destination table
  ;; per batch from the tracking atom. If a concurrent TTL resync transiently blanked the :pending entry
  ;; mid-reindex, later batches fell through to the LIVE active table instead of the pending one -- so
  ;; the index that then got activated was silently missing whole models (real incident: indexed-entity
  ;; and dataset, the last models processed, were written into the outgoing active table).
  (when (search/supports-index?)
    (search.tu/with-temp-index-table
      (let [active-tbl    (search.index/active-table)
            pending-tbl   (search.index/gen-table-name)
            pending-lost? (atom false)
            real-upsert   specialization/batch-upsert-unless-newer!
            docs          (mapv (fn [i] {:model "card" :id (str i) :name (str "Reindex doc " i)
                                         :display_data {} :legacy_input {} :archived false})
                                (range 1 6))]
        (try
          (search.index/create-table! pending-tbl)
          (is (zero? (t2/count active-tbl)) "active index starts empty")
          (with-redefs [search.index/insert-batch-size              1
                        ;; Real pending table until the first batch is written, then the tracking atom
                        ;; "loses" it -- exactly what a background resync did mid-reindex in the incident.
                        search.index/pending-table                  (fn [] (when-not @pending-lost? pending-tbl))
                        specialization/batch-upsert-unless-newer!   (fn [conn t entries since]
                                                                      (reset! pending-lost? true)
                                                                      (real-upsert conn t entries since))
                        ;; These cards exist only in the index.
                        search.ingestion/present-doc-ids            every-id]
            ;; *force-sync* false so we exercise the real reindex write path (not the dual-write path)
            (binding [search.ingestion/*force-sync* false]
              (#'search.index/index-docs! :search/reindexing docs)))
          (is @pending-lost? "the test simulated losing pending-table tracking after the first write")
          (testing "no batch is written to the live active table"
            (is (zero? (t2/count active-tbl))))
          (testing "every document lands in the pending table captured at the start of the reindex"
            (is (= (count docs) (t2/count pending-tbl))))
          (finally
            (#'search.index/drop-table! pending-tbl)))))))

(deftest reindex-without-pending-populates-active-table-test
  ;; The initial-build path populates the freshly-activated table directly with :search/reindexing context
  ;; and NO pending table. That must keep writing to the active table (it is the captured destination), even
  ;; if the tracking atom is blanked mid-build -- it must NOT be treated as an error.
  (when (search/supports-index?)
    (search.tu/with-temp-index-table
      (let [active-tbl  (search.index/active-table)
            atom-blank? (atom false)
            real-upsert specialization/batch-upsert-unless-newer!
            docs        (mapv (fn [i] {:model "card" :id (str i) :name (str "Init doc " i)
                                       :display_data {} :legacy_input {} :archived false})
                              (range 1 4))]
        (is (zero? (t2/count active-tbl)) "active index starts empty")
        (with-redefs [search.index/insert-batch-size            1
                      ;; No pending table at all; the active reference is "lost" after the first write to
                      ;; prove the destination captured at the start is used for the whole build.
                      search.index/pending-table                (constantly nil)
                      search.index/active-table                 (fn [] (when-not @atom-blank? active-tbl))
                      specialization/batch-upsert-unless-newer! (fn [conn t entries since]
                                                                  (reset! atom-blank? true)
                                                                  (real-upsert conn t entries since))
                      ;; These cards exist only in the index.
                      search.ingestion/present-doc-ids          every-id]
          (binding [search.ingestion/*force-sync* false]
            (#'search.index/index-docs! :search/reindexing docs)))
        (is @atom-blank? "the test simulated losing active-table tracking after the first write")
        (testing "every document lands in the active table that was captured at the start of the build"
          (is (= (count docs) (t2/count active-tbl))))))))

(deftest failed-pending-upsert-does-not-roll-back-active-upsert-test
  (when (= :postgres (mdb/db-type))
    (search.tu/with-temp-index-table
      (let [active-tbl  (search.index/active-table)
            pending-tbl (search.index/gen-table-name)
            attempts    (atom 0)
            real-upsert specialization/batch-upsert!
            document    {:model "card" :id "savepoint-regression" :name "Savepoint regression"
                         :display_data {} :legacy_input {} :archived false}]
        (try
          (search.index/create-table! pending-tbl)
          (mc/swap! (search.index/indexes-handle) assoc-in [mdb/default-worktree-id :pending] pending-tbl)
          (with-redefs [specialization/batch-upsert!
                        (fn [conn table entries]
                          (if (= table pending-tbl)
                            (do
                              (swap! attempts inc)
                              ;; Cause a real PostgreSQL statement error, which leaves the transaction aborted unless
                              ;; safe-batch-upsert! rolls this attempt back to a savepoint.
                              (t2/query conn {:select [:*], :from [:search_index_intentionally_missing]}))
                            (real-upsert conn table entries)))]
            (let [result (search.lease/do-with-lease
                          (search.lease/coordinates :search.engine/appdb)
                          #(search.engine/update! :search.engine/appdb [document])
                          {:wait? false})]
              (is (:acquired? result) "the test acquired the reindex lease")))
          (is (= 1 @attempts) "the pending write ran and failed")
          (is (= 1 (t2/count active-tbl :model "card" :model_id "savepoint-regression"))
              "the successful active write commits despite the skipped pending write")
          (finally
            (mc/swap! (search.index/indexes-handle) update mdb/default-worktree-id dissoc :pending)
            (#'search.index/drop-table! pending-tbl)))))))

(deftest when-index-created
  (when (search/supports-index?)
    (with-temp-index-version "index-age-test"
      (let [table-name (search.index/gen-table-name)
            version (search.index/index-version)]
        (testing "Nil age if no active table"
          (is (nil? (#'search.index/when-index-created))))
        (testing "Returns age of active table"
          (let [update-time (t/truncate-to (t/minus (t/offset-date-time) (t/days 2)) :millis)]
            (search.index/create-table! table-name)
            (search-index-metadata/create-pending! :appdb version table-name)
            (t2/with-transaction [conn]
              (search-index-metadata/activate-named-pending! conn :appdb version table-name))
            (t2/update! :model/SearchIndexMetadata
                        :index_name  (name table-name)
                        {:created_at  update-time})
            (is (= update-time (t/truncate-to (#'search.index/when-index-created) :millis)))))))))

(deftest missing-index-table-does-not-abort-enclosing-transaction-test
  (when (search/supports-index?)
    (testing "Handling writes to a missing index table does not abort an enclosing transaction"
      (search.tu/with-temp-index-table
        (let [table-name (search.index/active-table)]
          (#'search.index/drop-table! table-name)
          (testing "delete!"
            (t2/with-transaction [_conn]
              (is (= {"card" 0} (search.engine/delete! :search.engine/appdb "card" [1])))
              (testing "\nthe enclosing transaction remains usable"
                (is (true? (t2/exists? :model/User))))))
          (testing "upsert"
            (t2/with-transaction [conn]
              ;; Include a non-key column so PostgreSQL reaches the missing-table failure instead of rejecting an empty
              ;; `DO UPDATE SET` clause.
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Currently tracked index does not exist"
                                    (#'search.index/safe-batch-upsert! conn :active table-name (constantly table-name)
                                                                       specialization/batch-upsert!
                                                                       [{:model "card" :model_id "1" :name "x"}])))
              (testing "\nthe enclosing transaction remains usable"
                (is (true? (t2/exists? :model/User)))))))))))

(deftest update-stops-tracking-missing-tables-test
  (search.tu/with-temp-index-table
    (let [handle (search.index/indexes-handle)]
      (mc/with-bindings {handle {mdb/default-worktree-id {:active :gone_active, :pending :gone_pending}}}
        (mt/with-log-messages-for-level [messages [metabase.search.appdb.index :warn]]
          (is (= {} (search.engine/update! :search.engine/appdb [(index-document "1" "One")])))
          (is (= {:active nil, :pending nil} (get @handle mdb/default-worktree-id)))
          (is (= ["Unable to find table :gone_active and no longer tracking it as active"
                  "Unable to find table :gone_pending and no longer tracking it as pending"]
                 (map :message (messages)))))))))

(defn- do-with-skipped-batches!
  "Call `f` with a function that returns the labels of the skipped batches counted so far."
  [f]
  (let [skipped (atom [])]
    (mt/with-dynamic-fn-redefs [analytics/inc! (fn [metric & [labels]]
                                                 (when (= :metabase-search/appdb-index-batches-skipped metric)
                                                   (swap! skipped conj labels)))]
      (f #(deref skipped)))))

(deftest update-survives-a-failed-write-to-one-table-test
  (doseq [failing [:active :pending]]
    (testing failing
      (search.tu/with-temp-index-table
        (let [pending (search.index/maybe-create-pending!)
              tables  {:active (search.index/active-table), :pending pending}
              upsert! specialization/batch-upsert!]
          (try
            (with-redefs [specialization/batch-upsert! (fn [conn table entries]
                                                         (when (= (tables failing) table)
                                                           ;; The table that is missing is not the index.
                                                           (throw (SQLException. "Other table missing" "42S02")))
                                                         (upsert! conn table entries))]
              (do-with-skipped-batches!
               (fn [skipped]
                 (mt/with-log-messages-for-level [messages [metabase.search.appdb.index :trace]]
                   (testing "the update counts the documents that reached the other table"
                     (is (= {"card" 1}
                            (search.engine/update! :search.engine/appdb [(index-document "1" "One")]))))
                   (is (= {failing 0, (if (= :active failing) :pending :active) 1}
                          (update-vals tables t2/count)))
                   (testing "the skipped batch is counted and logged"
                     (is (= [{:table-type failing}] (skipped)))
                     (is (= [(format "Error upserting search index batch into %s table %s; skipping batch and continuing: Other table missing"
                                     (name failing) (tables failing))
                             "indexed documents for  {card 1}"]
                            (map :message (messages)))))))))
            (finally
              (#'search.index/drop-table! pending))))))))

(defn- update-while-replaced!
  "Update the index while another node replaces its active table: the first write finds the table dropped, and
  `replacement` tracked instead. Calls `before-retry` before the write to `replacement`."
  [replacement before-retry]
  (let [retired (search.index/active-table)
        upsert! specialization/batch-upsert!]
    (with-redefs [specialization/batch-upsert! (fn [conn table entries]
                                                 (if (= retired table)
                                                   (do (#'search.index/drop-table! retired)
                                                       (mc/swap! (search.index/indexes-handle)
                                                                 assoc-in [mdb/default-worktree-id :active] replacement))
                                                   (before-retry))
                                                 (upsert! conn table entries))]
      (search.engine/update! :search.engine/appdb [(index-document "1" "One")]))))

(deftest update-retries-on-the-replacement-table-test
  (let [replacement (search.index/gen-table-name "_temp")]
    (testing "a replacement that is missing too fails the update, with both failures"
      (search.tu/with-temp-index-table
        (let [retired (search.index/active-table)
              error   (error-with-message "Failed retrying search index batch upsert"
                                          #(update-while-replaced! replacement (constantly nil)))]
          (is (=? {:table-type                :active
                   :table-name-before-refresh retired
                   :table-name-after-refresh  replacement
                   :initial-exception-class   some?
                   :initial-exception-message string?}
                  (ex-data error)))
          (is (some? (ex-cause error))))))
    (testing "a table that nothing replaced fails the update"
      (search.tu/with-temp-index-table
        (let [retired (search.index/active-table)
              error   (error-with-message "Currently tracked index does not exist"
                                          #(update-while-replaced! retired (constantly nil)))]
          (is (=? {:table-name retired} (ex-data error)))
          (is (some? (ex-cause error))))))
    (search.tu/with-temp-index-table
      (search.index/create-table! replacement)
      (try
        (testing "the batch is written to the replacement"
          (is (= {"card" 1} (update-while-replaced! replacement (constantly nil))))
          (is (= 1 (t2/count replacement))))
        (testing "a batch that the replacement rejects is skipped, counted and logged"
          (mc/with-bindings {(search.index/indexes-handle) nil}
            (let [retired (search.index/maybe-create-pending!)]
              (mc/swap! (search.index/indexes-handle) assoc mdb/default-worktree-id {:active retired})
              (do-with-skipped-batches!
               (fn [skipped]
                 (mt/with-log-messages-for-level [messages [metabase.search.appdb.index :error]]
                   (is (= {} (update-while-replaced! replacement #(throw (ex-info "Rejected" {})))))
                   (is (= [{:table-type :active}] (skipped)))
                   (is (= [(format "Error upserting search index batch into active table %s after refresh; skipping batch and continuing: Rejected"
                                   replacement)]
                          (map :message (messages))))))))))
        (finally
          (#'search.index/drop-table! replacement))))))

(deftest interrupted-update-stops-test
  (let [interrupt!   #(throw (ex-info "Wrapped" {} (InterruptedException. "Interrupted")))
        interrupted? (fn [thunk]
                       (let [error (error-with-message "Interrupted" thunk)]
                         ;; Clear the flag that the interruption restored.
                         (and (Thread/interrupted) (some? error))))]
    (testing "an interrupt during the first write is not skipped as a failed batch"
      (search.tu/with-temp-index-table
        (with-redefs [specialization/batch-upsert! (fn [& _] (interrupt!))]
          (is (interrupted? #(search.engine/update! :search.engine/appdb [(index-document "1" "One")]))))))
    (testing "nor is one during the retry on a replacement table"
      (search.tu/with-temp-index-table
        (is (interrupted? #(update-while-replaced! (search.index/gen-table-name "_temp") interrupt!)))))))

(deftest delete-index-rows-test
  (search.tu/with-temp-index-table
    (let [table (search.index/active-table)]
      (search.tu/index-labelled-documents! [[1 {:name "Orders"}]
                                            [2 {:name "Revenue"}]
                                            [4 {:name "Customers"}]
                                            [1 {:model "dashboard", :name "Overview"}]] identity)
      (testing "A separate lookup could miss a concurrent insert that hasn't committed yet"
        (t2/with-call-count [call-count]
          (is (= 2 (specialization/delete-rows! table "card" [1 "2" "3"])))
          (is (= 1 (call-count)))))
      (is (= 0 (specialization/delete-rows! table "card" [1])))
      (is (= #{["dashboard" "1"] ["card" "4"]} (t2/select-fn-set (juxt :model :model_id) table))))))

(deftest nullable-timestamps-stay-null-test
  (testing "A document without timestamps stores NULL, whether or not its batch has documents with them"
    (search.tu/with-temp-index-table
      (let [upsert! (fn [documents]
                      (#'specialization/batch-upsert! (search.index/active-table)
                                                      (map (comp #'search.index/document->entry
                                                                 #'search.ingestion/->document)
                                                           documents)))
            now     (t/offset-date-time)]
        (upsert! [{:model "card", :id 1, :name "viewed", :last_viewed_at now, :last_edited_at now}
                  {:model "card", :id 2, :name "unviewed beside viewed"}])
        (upsert! [{:model "card", :id 3, :name "unviewed alone"}])
        ;; JDBC reads MariaDB's zero date back as nil, so ask the database which values are NULL.
        (is (= {:last_viewed_at #{"2" "3"}
                :last_edited_at #{"2" "3"}}
               (into {}
                     (for [column [:last_viewed_at :last_edited_at]]
                       [column (t2/select-fn-set :model_id (search.index/active-table) column nil)]))))))))

(deftest mysql-upsert-splits-large-batches-test
  (when (= :mysql (mdb/db-type))
    (testing "A batch larger than the server's packet budget is sent as several statements, and every entry lands"
      (search.tu/with-temp-index-table
        (let [statements (atom 0)
              upsert!    (mt/original-fn #'search.db/mysql-batch-upsert!)]
          (mt/with-dynamic-fn-redefs [search.db/mysql-max-allowed-packet (constantly 8000)
                                      search.db/mysql-batch-upsert!      (fn [conn table entries since]
                                                                           (swap! statements inc)
                                                                           (upsert! conn table entries since))]
            (memoize/memo-clear! @#'search.mysql/max-allowed-packet)
            (try
              (t2/with-connection [conn]
                (#'specialization/batch-upsert! conn (search.index/active-table)
                                                (map (comp #'search.index/document->entry #'search.ingestion/->document)
                                                     (for [id (range 1 6)]
                                                       {:model "card", :id id, :name (apply str "card" (repeat 1000 "x"))}))))
              (finally
                (memoize/memo-clear! @#'search.mysql/max-allowed-packet))))
          (is (< 1 @statements))
          (is (= 5 (t2/count (search.index/active-table)))))))))

(deftest mysql-upsert-skips-only-a-row-larger-than-the-packet-test
  (when (= :mysql (mdb/db-type))
    (testing "A document whose row alone exceeds max_allowed_packet is skipped, and the documents after it still land"
      (search.tu/with-temp-index-table
        (let [upsert! (mt/original-fn #'search.db/mysql-batch-upsert!)]
          (mt/with-dynamic-fn-redefs [search.db/mysql-max-allowed-packet (constantly 8000)
                                      search.db/mysql-batch-upsert!      (fn [conn table entries since]
                                                                           (when (some #(= "2" (str (:model_id %))) entries)
                                                                             (throw (ex-info "Packet for query is too large. Change the 'max_allowed_packet' variable." {})))
                                                                           (upsert! conn table entries since))]
            (memoize/memo-clear! @#'search.mysql/max-allowed-packet)
            (try
              (t2/with-connection [conn]
                (#'specialization/batch-upsert! conn (search.index/active-table)
                                                (map (comp #'search.index/document->entry #'search.ingestion/->document)
                                                     (for [id (range 1 4)]
                                                       {:model "card", :id id, :name (apply str "card" (repeat 1000 "x"))}))))
              (finally
                (memoize/memo-clear! @#'search.mysql/max-allowed-packet))))
          (is (= #{"1" "3"} (t2/select-fn-set :model_id (search.index/active-table)))))))))

(deftest ^:synchronized abandoned-pending-index-is-recreated-test
  (when (= :mysql (mdb/db-type))
    (testing "A pending index left without some indexes is reused while young, and recreated once abandoned"
      (let [discard! (fn [table-name]
                       (search.db/drop-search-index-table-if-exists! table-name)
                       (t2/with-connection [conn (mdb/app-db)]
                         (search-index-metadata/delete-search-index-metadata-for-index! conn (name table-name))))]
        (mc/with-bindings {(search.index/indexes-handle) {}}
          (let [interrupted (search.index/maybe-create-pending!)]
            (try
              ;; As if the process creating it had not yet created its full-text indexes.
              (t2/query [(format "DROP INDEX %1$s_text_idx ON %1$s" (name interrupted))])
              (search.engine/reset-tracking! :search.engine/appdb)
              (is (= interrupted (search.index/maybe-create-pending!))
                  "a young table may still be in creation on another node")
              (search.engine/reset-tracking! :search.engine/appdb)
              (let [recreated (mt/with-dynamic-fn-redefs [search.db/mysql-table-older-than? (constantly true)]
                                (search.index/maybe-create-pending!))]
                (try
                  (is (= {:recreated?           true
                          :interrupted-exists?  false
                          :recreated-abandoned? false}
                         {:recreated?           (not= interrupted recreated)
                          :interrupted-exists?  (search.index/exists? interrupted)
                          :recreated-abandoned? (specialization/table-abandoned? recreated)}))
                  (finally
                    (discard! recreated))))
              (finally
                (discard! interrupted)))))))))

(deftest ^:synchronized incomplete-pending-index-is-not-activated-test
  (when (= :mysql (mdb/db-type))
    (testing "A pending index without some of its indexes is not activated"
      (mc/with-bindings {(search.index/indexes-handle) {}}
        (let [pending (search.index/maybe-create-pending!)]
          (try
            (t2/query [(format "DROP INDEX %1$s_text_idx ON %1$s" (name pending))])
            (search.engine/reset-tracking! :search.engine/appdb)
            (is (= {:activated? false, :pending pending}
                   {:activated? (search.index/activate-table!)
                    :pending    (#'search.index/pending-table)}))
            (finally
              (search.db/drop-search-index-table-if-exists! pending)
              (t2/with-connection [conn (mdb/app-db)]
                (search-index-metadata/delete-search-index-metadata-for-index! conn (name pending))))))))))

(deftest ^:synchronized in-place-reindex-uses-the-active-table-from-metadata-test
  (when (search/supports-index?)
    (testing "An unleased in-place rebuild targets the active table in the metadata, not a stale tracked table"
      (binding [search.ingestion/*force-sync* true]
        (search.index/ensure-ready!)
        (let [active (t2/with-connection [conn (mdb/app-db)]
                       (keyword (search.db/active-index-name conn :appdb (search.index/index-version)
                                                             (i18n/site-locale-string))))
              stale  (search.index/gen-table-name)]
          (search.index/create-table! stale)
          (try
            ;; A sync that is not due leaves the tracked table as it is.
            (mc/with-bindings {(search.index/indexes-handle)
                               {mdb/default-worktree-id {:active stale, :next-sync-at Long/MAX_VALUE}}}
              (search.engine/reindex! :search.engine/appdb {:in-place? true})
              (is (= active (search.index/active-table))))
            (finally
              (search.db/drop-search-index-table-if-exists! stale))))))))

(deftest ^:synchronized leased-reindex-records-its-commit-before-cleanup-test
  (when (search/supports-index?)
    (doseq [[label in-place? expected] [["a staged rebuild"    false [:activated :committed :cleaned]]
                                        ["an in-place rebuild" true  [:completed :committed]]]]
      (testing label
        (with-temp-index-version "reindex-commit-test"
          (mc/with-bindings {(search.index/indexes-handle) nil}
            (search.index/reset-index!)
            (let [steps (atom [])
                  spy   (fn [fn-var step]
                          (let [original (mt/original-fn fn-var)]
                            (fn [& args]
                              (u/prog1 (apply original args)
                                (swap! steps conj step)))))]
              (mt/with-dynamic-fn-redefs [;; Only what follows the population matters here.
                                          search.ingestion/searchable-documents
                                          (fn [& _] (reset! steps []) [])
                                          search.index/activate-table!
                                          (spy #'search.index/activate-table! :activated)
                                          search.index/complete-rebuild!
                                          (spy #'search.index/complete-rebuild! :completed)
                                          search.index/delete-obsolete-tables!
                                          (spy #'search.index/delete-obsolete-tables! :cleaned)
                                          search.deadline/committed!
                                          (spy #'search.deadline/committed! :committed)]
                (search.lease/do-with-lease (search.lease/coordinates :search.engine/appdb)
                                            #(search.engine/reindex! :search.engine/appdb {:in-place? in-place?}))
                (is (= expected @steps))))))))))

(deftest ^:synchronized reset-sweeps-replaced-pending-index-before-population-test
  (when (search/supports-index?)
    (with-temp-index-version "reset-sweep-test"
      (let [handle (search.index/indexes-handle)]
        (mc/with-bindings {handle nil}
          (search.index/reset-index!)
          (let [pending (search.index/maybe-create-pending!)
                calls   (atom 0)]
            (is (search.index/exists? pending))
            (mt/with-dynamic-fn-redefs [search.engine/active-engines (constantly [:search.engine/appdb])
                                        search.ingestion/searchable-documents
                                        (fn [& _]
                                          (swap! calls inc)
                                          (is (not (Thread/holdsLock (mc/slot-lock handle))))
                                          (is (not (search.index/exists? pending)))
                                          [])]
              (binding [search.ingestion/*force-sync* false]
                (search/init-index! {:force-reset? true})))
            (is (= 1 @calls))))))))

(deftest except-writes-skips-a-batch-it-cannot-write-test
  (search.tu/with-temp-index-table
    (mt/with-temp [:model/Card {unwritable :id} {}
                   :model/Card {writable :id}   {}]
      (let [table     (search.index/active-table)
            upsert!   specialization/batch-upsert-unless-newer!
            documents (for [id [unwritable writable]]
                        (#'search.ingestion/->document {:model "card", :id id, :name (str "Card " id)}))
            oversized (ex-info "MySQL rejected max_allowed_packet" {})
            index!    (fn [policy error]
                        (t2/delete! table)
                        ;; The specialization is a multimethod, which with-dynamic-fn-redefs cannot proxy.
                        (with-redefs [search.index/insert-batch-size               1
                                      specialization/batch-upsert-unless-newer!
                                      (fn [conn t entries since]
                                        (if (some #(= (str unwritable) (str (:model_id %))) entries)
                                          (throw error)
                                          (upsert! conn t entries since)))]
                          (try
                            (binding [search.ingestion/*fail-on-error* policy]
                              (search.index/index-docs! :search/reindexing
                                                        documents
                                                        (search.index/rebuild-context table)))
                            (t2/select-fn-set :model_id table)
                            (catch Exception e
                              (ex-message e)))))]
        (testing "a failed batch write is skipped, and later batches land"
          (is (= #{(str writable)} (index! :except-writes oversized))))
        (testing "a strict rebuild aborts on any failed write"
          (is (= (ex-message oversized) (index! true oversized))))))))

(deftest lenient-rebuild-write-failures-test
  (binding [search.ingestion/*fail-on-error* :except-writes]
    (testing "a batch that the app DB rejects is counted as skipped for the pending table"
      (search.tu/with-temp-index-table
        (let [rebuild (search.index/rebuild-context (search.index/active-table))]
          (with-redefs [specialization/batch-upsert-unless-newer! (fn [& _] (throw (ex-info "Rejected" {})))]
            (do-with-skipped-batches!
             (fn [skipped]
               (is (= {} (search.index/index-docs! :search/reindexing [(index-document "1" "One")] rebuild)))
               (is (= [{:table-type :pending}] (skipped)))))))))
    (testing "a missing destination fails the rebuild"
      (search.tu/with-temp-index-table
        (let [rebuild (search.index/rebuild-context :missing_rebuild_destination)]
          (is (some? (error-with-message
                      "Currently tracked index does not exist"
                      #(search.index/index-docs! :search/reindexing [(index-document "1" "One")] rebuild)))))))))

(deftest except-writes-fill-keeps-documents-past-the-failure-budget-test
  (let [records (for [id (range 160)] {:id id, :model "card"})
        build   (fn [m _]
                  (if (< (:id m) 11)
                    (throw (ex-info "bad document" {}))
                    {:model "card", :id (:id m), :name (str "document " (:id m)), :display_data {}, :legacy_input {},
                     :archived false}))
        fill!   (fn [policy]
                  (binding [search.ingestion/*fail-on-error* policy]
                    (search.index/index-docs! :search/reindexing (#'search.ingestion/query->documents records))))]
    (mt/with-dynamic-fn-redefs [search.ingestion/->document     build
                                search.ingestion/present-doc-ids every-id]
      (testing "filling an active table writes every document that built, though 11 of 160 failed"
        (search.tu/with-temp-index-table
          (fill! :except-writes)
          (is (= 149 (count (t2/select (search.index/active-table)))))))
      (testing "a strict rebuild still aborts over the budget"
        (search.tu/with-temp-index-table
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"failed to build 11 of 160 documents"
                                (fill! true))))))))

(deftest rebuild-keeps-writes-made-after-it-read-test
  ;; Another node can rename or delete a document between the rebuild reading it and writing it.
  (search.tu/with-temp-index-table
    ;; Commit, so the rebuild and the incremental writes use connections of their own, as in production.
    (mt/test-helpers-set-global-values!
      (mt/with-temp [:model/Collection {renamed :id}   {:name "Old name"}
                     :model/Collection {deleted :id}   {:name "Deleted"}
                     :model/Collection {refreshed :id} {:name "Indexed name"}]
        (let [table    (search.index/active-table)
              read     (into [] (#'search.ingestion/query->documents
                                 (#'search.ingestion/spec-index-reducible
                                  "collection" [:in :this.id [renamed deleted refreshed]])))
              by-id    #(some (fn [doc] (when (= % (:id doc)) doc)) read)
              ;; The index holds what each collection was before the rebuild started.
              _        (search.index/index-docs! :search/updating read)
              ;; The rebuild read a newer name than the index holds for this one.
              read     (mapv #(cond-> % (= refreshed (:id %)) (assoc :name "Rebuilt name" :view_count 7)) read)
              rebuild  (reify clojure.lang.IReduceInit
                         (reduce [_ rf init]
                           ;; Incremental updates, after the rebuild started and before it wrote.
                           (t2/update! :model/Collection :id renamed {:name "New name"})
                           (search.index/index-docs! :search/updating [(assoc (by-id renamed) :name "New name")])
                           (t2/delete! :model/Collection :id deleted)
                           (search.engine/delete! :search.engine/appdb "collection" [(str deleted)])
                           (reduce rf init read)))
              names    #(into {}
                              (map (juxt :model_id :name))
                              (t2/query {:select [:model_id :name] :from [table] :where [:= :model "collection"]}))]
          (search.index/index-docs! :search/reindexing rebuild (search.index/rebuild-context table))
          (is (= {(str renamed)   "New name"
                  (str refreshed) "Rebuilt name"}
                 (select-keys (names) (map str [renamed deleted refreshed]))))
          (testing "a column that sorts after updated_at takes the rebuild's value too"
            (is (= 7 (t2/select-one-fn :view_count table :model "collection" :model_id (str refreshed))))))))))

(deftest rebuild-rereads-a-document-whose-row-it-left-test
  ;; An incremental write can land after the rebuild read a document, carrying a version that write read earlier.
  ;; Under a lease, with no ingestion worker, the re-read runs on the rebuild's thread once the batch has committed.
  (search.tu/with-temp-index-table
    (mt/test-helpers-set-global-values!
      (mt/with-temp [:model/Collection {id :id} {:name "Second edit"}]
        (let [table   (search.index/active-table)
              read    (into [] (#'search.ingestion/query->documents
                                (#'search.ingestion/spec-index-reducible "collection" [:= :this.id id])))
              rebuild (reify clojure.lang.IReduceInit
                        (reduce [_ rf init]
                          (search.index/index-docs! :search/updating [(assoc (first read) :name "First edit")])
                          (reduce rf init read)))]
          (let [coordinate {:engine "appdb", :version (str (random-uuid)), :lang_code "en"}]
            (try
              (is (:acquired? (search.lease/do-with-lease
                               coordinate
                               #(search.index/index-docs! :search/reindexing rebuild
                                                          (search.index/rebuild-context table)))))
              (finally
                (t2/delete! :search_index_lease :version (:version coordinate)))))
          (is (= "Second edit" (t2/select-one-fn :name table :model "collection" :model_id (str id)))))))))

(deftest rebuild-row-not-yet-read-changes-during-the-scan-test
  ;; The scan can return a row as it was when its statement started, after an incremental write changed or deleted it.
  (search.tu/with-temp-index-table
    (mt/test-helpers-set-global-values!
      (mt/with-temp [:model/Collection {a :id} {:name "Collection A"}
                     :model/Collection {b :id} {:name "Collection B"}
                     :model/Collection {c :id} {:name "Collection C"}]
        (let [table   (search.index/active-table)
              upsert! specialization/batch-upsert-unless-newer!
              read    #(#'search.ingestion/query->documents
                        (#'search.ingestion/spec-index-reducible "collection" [:in :this.id %]))
              changed (promise)
              ;; Rename one collection the scan has not written yet and delete another, on connections of their own.
              change! (fn [entries]
                        (let [[renamed deleted] (remove (set (map :model_id entries)) [a b c])]
                          (t2/with-connection [_ (mdb/app-db)]
                            (t2/update! :model/Collection :id renamed {:name "New name"})
                            (search.index/index-docs! :search/updating (into [] (read [renamed])))
                            (t2/delete! :model/Collection :id deleted)
                            (search.engine/delete! :search.engine/appdb "collection" [(str deleted)]))
                          (deliver changed [(str renamed) (str deleted)])))]
          (with-redefs [search.index/insert-batch-size            1
                        specialization/batch-upsert-unless-newer! (fn [conn t entries since]
                                                                    (when-not (realized? changed)
                                                                      (change! entries))
                                                                    (upsert! conn t entries since))]
            (search.index/index-docs! :search/reindexing (read [a b c]) (search.index/rebuild-context table)))
          (let [[renamed deleted] (deref changed 1000 nil)]
            (is (= {renamed "New name"}
                   (select-keys (t2/select-fn->fn :model_id :name table :model "collection") [renamed deleted])))))))))

(deftest rebuild-queues-the-ids-of-the-rows-it-left-test
  (search.tu/with-temp-index-table
    (let [rebuild    (search.index/rebuild-context (search.index/active-table) (search.db/current-timestamp))
          documents  [(index-document "1" "Card") (index-document "10:1" "Entity" :model "indexed-entity")]
          upsert!    specialization/batch-upsert-unless-newer!
          index-keys (mt/original-fn #'search.db/index-keys)
          reread     (atom [])]
      (search.index/index-docs! :search/updating documents)
      (mt/with-dynamic-fn-redefs [search.ingestion/present-doc-ids     every-id
                                  search.ingestion/ingest-maybe-async! (fn [updates & _] (swap! reread into updates))
                                  search.db/index-keys                 (fn [conn & args]
                                                                         (is (ambient-connection? conn))
                                                                         (apply index-keys conn args))]
        (with-redefs [specialization/batch-upsert-unless-newer! (fn [conn & args]
                                                                  (is (ambient-connection? conn))
                                                                  (apply upsert! conn args))]
          (search.index/index-docs! :search/reindexing documents rebuild)))
      (testing "a numeric id is queued as a number, and a compound id as it is"
        (is (= #{(search.ingestion/reconcile "card" [1])
                 (search.ingestion/reconcile "indexed-entity" ["10:1"])}
               (set @reread)))))))

(deftest rebuild-rereads-nothing-when-it-left-no-row-test
  (search.tu/with-temp-index-table
    (mt/with-temp [:model/Collection {id :id} {}]
      (let [table  (search.index/active-table)
            docs   (into [] (#'search.ingestion/query->documents
                             (#'search.ingestion/spec-index-reducible "collection" [:= :this.id id])))
            reread (atom [])]
        (search.index/index-docs! :search/updating docs)
        (mt/with-dynamic-fn-redefs [search.ingestion/ingest-maybe-async! (fn [updates & _] (swap! reread into updates))]
          (is (= {"collection" 1}
                 (search.index/index-docs! :search/reindexing docs (search.index/rebuild-context table)))))
        (is (= [] @reread))))))

(deftest rebuild-keeps-an-uncommitted-incremental-write-test
  ;; The incremental write's statement runs before the rebuild's scan. It holds its row when the rebuild writes the same
  ;; document, and commits afterwards.
  ;; A strict rebuild writes a rejected batch again, document by document, which hides a key conflict that a lenient one
  ;; skips the batch for.
  (doseq [indexed? [true false]
          policy   [true :except-writes]]
    (testing (format "the index has %s row for the document, and the failure policy is %s"
                     (if indexed? "a" "no") policy)
      (search.tu/with-temp-index-table
        (mt/test-helpers-set-global-values!
          (mt/with-temp [:model/Collection {id :id} {:name "Old name"}]
            (let [table    (search.index/active-table)
                  read     (into [] (#'search.ingestion/query->documents
                                     (#'search.ingestion/spec-index-reducible "collection" [:= :this.id id])))
                  _        (when indexed?
                             (search.index/index-docs! :search/updating read))
                  rebuild  (search.index/rebuild-context table (search.db/current-timestamp))
                  upsert!  specialization/batch-upsert-unless-newer!
                  written  (promise)
                  writing  (promise)
                  writer   (future
                             (t2/with-transaction [conn]
                               ;; The rename commits with the index write, so the rebuild's re-read finds it.
                               (t2/query conn {:update :collection, :set {:name "New name"}, :where [:= :id id]})
                               (specialization/batch-upsert! conn table
                                                             [(#'search.index/document->entry
                                                               (assoc (first read) :name "New name"))])
                               (deliver written true)
                               (deref writing 10000 nil)
                               ;; Let the rebuild's statement reach the held row. Committing before it does gives the
                               ;; same result, only without the wait.
                               (Thread/sleep 300)))]
              (try
                (when-not (deref written 10000 false)
                  ;; Rethrow what stopped the writer.
                  (deref writer 0 nil)
                  (throw (ex-info "The incremental write did not run" {})))
                (with-redefs [specialization/batch-upsert-unless-newer! (fn [& args]
                                                                          (deliver writing true)
                                                                          (apply upsert! args))]
                  (binding [search.ingestion/*fail-on-error* policy]
                    (is (= {"collection" 1} (search.index/index-docs! :search/reindexing read rebuild)))))
                @writer
                (is (= "New name" (t2/select-one-fn :name table :model "collection" :model_id (str id))))
                (finally
                  (deliver writing true))))))))))

;; A document can come back, as when a table is unhidden, while the cleanup checks whether it is gone.
(deftest rebuild-keeps-a-document-restored-during-its-delete-check-test
  (search.tu/with-temp-index-table
    ;; Commit, so the check and the restoring write each use a connection of their own.
    (mt/test-helpers-set-global-values!
      (mt/with-temp [:model/Collection {id :id} {:name "Restored"}]
        (let [table    (search.index/active-table)
              docs     (into [] (#'search.ingestion/query->documents
                                 (#'search.ingestion/spec-index-reducible "collection" [:= :this.id id])))
              indexed? #(t2/exists? table :model "collection" :model_id (str id))
              rebuild! (fn [during-check!]
                         (mt/with-dynamic-fn-redefs [search.ingestion/present-doc-ids (fn [_model _ids]
                                                                                        (during-check!)
                                                                                        #{})]
                           (search.index/index-docs! :search/reindexing docs (search.index/rebuild-context table))))]
          (testing "the row of a document that stays deleted is removed"
            (rebuild! (constantly nil))
            (is (false? (indexed?))))
          (testing "the row that a restore writes after the check began is kept"
            (rebuild! #(search.index/index-docs! :search/updating docs))
            (is (true? (indexed?)))))))))

(deftest rebuild-delete-check-connection-test
  (letfn [(rebuild-in-transaction!
            ;; Rebuild inside a transaction that rolls back. Describes the delete check, and counts the rows kept.
            []
            (let [table   (search.index/active-table)
                  outer   (atom nil)
                  check   (atom {:isolated? false})
                  isolate (mt/original-fn #'search.index/isolate-read)]
              (mt/with-dynamic-fn-redefs [search.index/isolate-read        (fn [f]
                                                                             (swap! check assoc :isolated? true)
                                                                             (isolate f))
                                          search.ingestion/present-doc-ids (fn [_model ids]
                                                                             (swap! check assoc :callers-connection?
                                                                                    (ambient-connection? @outer))
                                                                             (set ids))]
                (t2/with-transaction [conn nil {:rollback-only true}]
                  (reset! outer conn)
                  (search.index/index-docs! :search/reindexing [(index-document "1" "One")]
                                            (search.index/rebuild-context table))))
              (assoc @check :rows-kept (t2/count table))))]
    (testing "a forced-synchronous rebuild joins the caller's transaction, and isolates its check there"
      (search.tu/with-temp-index-table
        (is (= {:isolated? true, :callers-connection? true, :rows-kept 0}
               (rebuild-in-transaction!)))))
    (testing "another rebuild commits each batch, and checks it, on a connection of its own"
      (search.tu/with-temp-index-table
        (binding [search.ingestion/*force-sync* false]
          (is (= {:isolated? false, :callers-connection? false, :rows-kept 1}
                 (rebuild-in-transaction!))))))
    (testing "so does a leased one, also when it is forced to be synchronous"
      (search.tu/with-temp-index-table
        (let [coordinate {:engine "appdb", :version (str (random-uuid)), :lang_code "en"}]
          (try
            (is (=? {:acquired? true
                     :result    {:isolated? false, :callers-connection? false, :rows-kept 1}}
                    (search.lease/do-with-lease coordinate rebuild-in-transaction!)))
            (finally
              (t2/delete! :search_index_lease :version (:version coordinate)))))))))

(deftest rebuild-logs-a-failed-delete-check-test
  (search.tu/with-temp-index-table
    (let [table (search.index/active-table)]
      (mt/with-dynamic-fn-redefs [search.ingestion/present-doc-ids (fn [& _] (throw (ex-info "Check failed" {})))]
        (mt/with-log-messages-for-level [messages [metabase.search.appdb.index :warn]]
          (binding [search.ingestion/*fail-on-error* :except-writes]
            (search.index/index-docs! :search/reindexing [(index-document "1" "One")]
                                      (search.index/rebuild-context table)))
          (is (= [(format "Could not remove deleted card documents from search index table %s: Check failed" table)]
                 (map :message (messages)))))))))

(deftest rebuild-survives-a-failed-delete-check-test
  (search.tu/with-temp-index-table
    (mt/with-temp [:model/Collection {coll-id :id} {:name "Gone"}
                   :model/Card       {card-id :id} {:name "Gone"}]
      (let [table    (search.index/active-table)
            ids      {"collection" coll-id, "card" card-id}
            docs     (into [] (mapcat (fn [[model id]]
                                        (#'search.ingestion/query->documents
                                         (#'search.ingestion/spec-index-reducible model [:= :this.id id]))))
                           ids)
            indexed? #(t2/exists? table :model % :model_id (str (ids %)))
            rebuild! #(search.index/index-docs! :search/reindexing docs (search.index/rebuild-context table))
            delete!  (mt/original-fn #'specialization/delete-rows!)
            ;; A real statement error, which aborts the enclosing transaction on PostgreSQL unless it is isolated.
            fail!    #(t2/query {:select [:*] :from [:search_index_intentionally_missing]})]
        ;; Each model fails in turn, so the failure comes both before and after the other model's cleanup.
        (doseq [step    [:check :delete]
                failing (keys ids)
                :let    [other  (first (remove #{failing} (keys ids)))
                         ;; Every document reads as deleted.
                         check  (fn [model _ids]
                                  (if (and (= failing model) (= :check step))
                                    (fail!)
                                    #{}))
                         ;; On H2 the batch write deletes the model's stale rows through the same function.
                         delete (fn [conn table model ids where]
                                  (if (and (= failing model) (= :delete step) (= := (first where)))
                                    (fail!)
                                    (delete! conn table model ids where)))]]
          (mt/with-dynamic-fn-redefs [search.ingestion/present-doc-ids check
                                      specialization/delete-rows!      delete]
            (testing (format "a lenient rebuild survives a failed %s for the %s and still cleans up the %s"
                             (name step) failing other)
              (t2/with-transaction [_]
                (binding [search.ingestion/*fail-on-error* :except-writes
                          search.ingestion/*force-sync*    true]
                  (rebuild!))
                (is (true? (indexed? failing)))
                (is (false? (indexed? other)))
                (testing "\nthe enclosing transaction remains usable"
                  (is (true? (t2/exists? :model/User))))))
            (testing (format "a strict rebuild propagates a failed %s" (name step))
              (binding [search.ingestion/*fail-on-error* true]
                (is (thrown-with-msg? Exception #"(?i)search_index_intentionally_missing" (rebuild!)))))))
        (testing "a lenient rebuild stops on an interrupt wrapped in another exception"
          (mt/with-dynamic-fn-redefs [search.ingestion/present-doc-ids
                                      (fn [_model _ids] (throw (ex-info "Wrapped" {} (InterruptedException.))))]
            ;; Toucan wraps what escapes a connection's body, so look for the interrupt among the causes.
            (let [error        (binding [search.ingestion/*fail-on-error* :except-writes]
                                 (try (rebuild!) nil (catch Exception e e)))
                  interrupted? (Thread/interrupted)]
              (is (some #(instance? InterruptedException %) (u/full-exception-chain error)))
              (is interrupted? "the thread's interrupt flag is restored"))))))))
