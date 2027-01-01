(ns metabase.mcp.v2.query-test
  "Tests for keyset (seek) pagination of MBQL query results (GHY-4136)."
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.equality :as lib.equality]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.mcp.v2.queries :as queries]
   [metabase.mcp.v2.query :as q]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(defn- mp [] (lib-be/application-database-metadata-provider (mt/id)))

(defn- orders-query []
  (lib/query (mp) (lib.metadata/table (mp) (mt/id :orders))))

(defn- run-rows+cols [query]
  (let [r (qp/process-query query)]
    [(get-in r [:data :rows]) (get-in r [:data :cols])]))

(defn- col-index [cols col-name]
  (some (fn [[i c]] (when (= (:name c) col-name) i)) (map-indexed vector cols)))

(deftest next-page-cursor-pk-test
  (mt/with-current-user (mt/user->id :rasta)
    (mt/with-model-cleanup [:model/McpQueryHandle]
      (let [uid    (mt/user->id :rasta)
            sid    (str (random-uuid))
            ;; the executed query carries the total order — that is what makes it continuable
            query  (q/with-total-order (lib/prepare-for-serialization (lib/limit (orders-query) 3)))
            [rows cols] (run-rows+cols (lib/query (mp) query))
            cursor (q/next-page-cursor! sid uid query (last rows) {:result-cols cols})
            stage  (-> (queries/resolve-query-handle! sid uid cursor) :query :stages last)]
        (testing "a table-sourced query gets a keyset cursor: ORDER BY the PK, WHERE strictly past the boundary, LIMIT preserved"
          (is (some? cursor))
          (is (seq (:order-by stage)) "the next-page query carries a total order")
          (is (= ">" (ffirst (:filters stage))) "the next-page query filters strictly past the last row")
          (is (= 3 (:limit stage))))))))

(deftest with-total-order-test
  ;; The seam this closes: a page served under a partial order broke its ties however the engine
  ;; happened to, while a keyset built afterwards imposes its own tie order — around a boundary
  ;; inside a tie group the two disagree, dropping rows and repeating others. An unordered query
  ;; is the extreme case (the whole result is one tie group), and it is what an agent writes by
  ;; default. So the order goes on before execution, and the mint refuses anything else.
  (mt/with-current-user (mt/user->id :rasta)
    (let [uid        (mt/user->id :rasta)
          sid        (str (random-uuid))
          unordered  (lib/prepare-for-serialization (lib/limit (orders-query) 3))
          ordered    (q/with-total-order unordered)
          last-stage #(-> % :stages last)]
      (testing "GHY-4142: an unordered query comes back ordered by the PK — a total order"
        (is (empty? (:order-by (last-stage unordered))))
        (is (= 1 (count (:order-by (last-stage ordered))))))
      (testing "GHY-4142: idempotent — a second pass finds the tiebreakers already ordered"
        (is (= ordered (q/with-total-order ordered))))
      (testing "GHY-4142: a query whose own order is already total is left alone"
        (let [by-pk (lib/prepare-for-serialization
                     (-> (orders-query)
                         (lib/order-by (lib.metadata/field (mp) (mt/id :orders :id)) :asc)
                         (lib/limit 3)))]
          (is (= by-pk (q/with-total-order by-pk)))))
      (testing "GHY-4142: only the ordered query is continuable — a page served unordered has no continuation to seek"
        (let [[rows cols] (run-rows+cols (lib/query (mp) unordered))]
          (is (nil? (q/next-page-cursor! sid uid unordered (last rows) {:result-cols cols}))))
        (let [[rows cols] (run-rows+cols (lib/query (mp) ordered))]
          (mt/with-model-cleanup [:model/McpQueryHandle]
            (is (some? (q/next-page-cursor! sid uid ordered (last rows) {:result-cols cols})))))))))

(deftest next-page-cursor-bails-test
  (mt/with-current-user (mt/user->id :rasta)
    (let [uid (mt/user->id :rasta)
          sid (str (random-uuid))]
      (testing "no cursor for a native query (keyset can't be built over opaque SQL — caller falls back to limit-only)"
        (is (nil? (q/next-page-cursor! sid uid
                                       {:database (mt/id) :stages [{:lib/type "mbql.stage/native" :native "SELECT 1"}]}
                                       [1] {}))))
      (testing "no cursor for an unusable query shape"
        (is (nil? (q/next-page-cursor! sid uid {:stages []} [1] {})))
        (is (nil? (q/next-page-cursor! sid uid {:database (mt/id)} [1] {})))
        (is (nil? (q/next-page-cursor! sid uid "not-a-map" [1] {})))))))

(defn- products-orders-fanout-query
  "Products fanned out 1:many onto their Orders: the same source-table PK spans many result
   rows, ordered by a non-unique column (TITLE) so page boundaries land inside a PK group.
   The projection is restricted to keyset-safe columns — Products.ID, Products.TITLE, and the
   joined Orders.ID, which is unique per result row and so serves as the completeness check."
  []
  (let [provider (mp)
        orders   (lib.metadata/table provider (mt/id :orders))
        p-id     (lib.metadata/field provider (mt/id :products :id))
        p-title  (lib.metadata/field provider (mt/id :products :title))
        o-id     (lib.metadata/field provider (mt/id :orders :id))
        o-pid    (lib.metadata/field provider (mt/id :orders :product_id))]
    (-> (lib/query provider (lib.metadata/table provider (mt/id :products)))
        (lib/join (-> (lib/join-clause orders [(lib/= p-id o-pid)])
                      (lib/with-join-fields [o-id])))
        (lib/filter (lib/<= p-id 2))
        (lib/order-by p-title :asc)
        (lib/with-fields [p-id p-title]))))

(deftest next-page-query-appended-stage-stays-continuable-test
  ;; GHY-4363: the stage next-page-query appends for an aggregated page must stay a pass-through
  ;; — no :fields, no joins — because the uniqueness proof for every later page looks back
  ;; through it to the aggregating stage. A :fields on that stage could drop a breakout column
  ;; and silently un-prove the tuple, so pin its shape here rather than only through the chain.
  (mt/with-current-user (mt/user->id :rasta)
    (let [aggregated (-> (orders-query)
                         (lib/aggregate (lib/count))
                         (lib/breakout (lib.metadata/field (mp) (mt/id :orders :user_id)))
                         lib/prepare-for-serialization
                         q/with-total-order)
          page-of    (fn [serialized] (run-rows+cols (lib/query (mp) serialized)))
          [rows cols] (page-of aggregated)
          page-2     (#'q/next-page-query aggregated cols (nth rows 2))]
      (testing "GHY-4363: the appended stage carries the order and the keyset, and nothing that could drop a column"
        (is (some? page-2))
        (is (= 2 (count (:stages page-2))))
        (let [appended (last (:stages page-2))]
          (is (seq (:order-by appended)))
          (is (seq (:filters appended)))
          (is (nil? (:fields appended)) "a :fields here could drop a breakout column and un-prove the tuple")
          (is (nil? (:joins appended)))))
      (testing "GHY-4363: and the page it mints is itself continuable — the chain does not die at page 2"
        (let [[rows-2 cols-2] (page-of page-2)]
          (is (some? (#'q/next-page-query page-2 cols-2 (nth rows-2 2)))))))))

(deftest next-page-query-temporal-breakout-stays-continuable-test
  ;; The appended stage of page 2 sees the bucketed breakout as a column of the previous stage, which carries its unit
  ;; as `:inherited-temporal-unit` instead of a temporal bucket.
  (mt/with-current-user (mt/user->id :rasta)
    (let [by-month (-> (orders-query)
                       (lib/aggregate (lib/count))
                       (lib/breakout (lib/with-temporal-bucket
                                       (lib.metadata/field (mp) (mt/id :orders :created_at))
                                       :month))
                       lib/prepare-for-serialization
                       q/with-total-order)
          page-of  (fn [serialized] (run-rows+cols (lib/query (mp) serialized)))
          all-rows (first (page-of by-month))]
      (testing "a count by month is paged to its last row, without gaps or repeats"
        (is (= all-rows
               (loop [query by-month, served []]
                 (let [[rows cols] (page-of query)
                       page        (into [] (take 5) rows)
                       served      (into served page)]
                   (if (<= (count rows) 5)
                     served
                     (if-let [next-page (#'q/next-page-query query cols (peek page))]
                       (recur next-page served)
                       (conj served ::no-cursor)))))))))))

(deftest next-page-cursor-fan-out-join-test
  ;; The contract pinned here is "no silent gaps": whenever a cursor IS minted, following the
  ;; chain must serve exactly the unpaged result set — and when that can't be guaranteed, the
  ;; mechanism must mint nothing (the caller then sees a truncated page with no cursor: an
  ;; explicit dead end, not a gap). Imposing the total order before execution — what makes an
  ;; unjoined page continuable — doesn't rescue this one: the source-table PK repeats across
  ;; result rows, so ordering by it still leaves ties, and the full-tuple fallback can't break
  ;; them either since fanned-out rows can be wholly identical.
  (mt/with-current-user (mt/user->id :rasta)
    (let [query     (products-orders-fanout-query)
          o-id-of   (fn [row] (nth row 2))
          reference (let [[rows _] (run-rows+cols query)] (mapv o-id-of rows))
          page-size 50
          {:keys [paged refused?]}
          (loop [q     (q/with-total-order (lib/prepare-for-serialization (lib/limit query page-size)))
                 acc   []
                 pages 1]
            (let [[rows cols] (run-rows+cols (lib/query (mp) q))
                  acc' (into acc (map o-id-of) rows)]
              (if (or (< (count rows) page-size) (> pages 10))
                {:paged acc' :refused? false}
                (if-let [nxt (#'q/next-page-query q cols (last rows))]
                  (recur (q/with-total-order nxt) acc' (inc pages))
                  {:paged acc' :refused? true}))))]
      (testing "GHY-4142: paging a 1:many join must either serve every result row exactly once or mint no cursor at all"
        (is (> (count reference) page-size)
            "fixture must span multiple pages, or no boundary is exercised")
        (is (= (count paged) (count (distinct paged)))
            "no row served twice")
        (when-not refused?
          (is (= (count reference) (count paged))
              "rows served across a completed cursor chain equal the unpaged run — a shortfall means a page boundary dropped fan-out rows")
          (is (= [] (->> reference (remove (set paged)) sort vec))
              "every unpaged row appears on some page — ids listed here were dropped at a boundary")))
      (testing "GHY-4142: a fan-out page refuses the cursor — no order derivable from metadata is total when the PK repeats across rows"
        (is (true? refused?)))
      (testing "GHY-4142: and it is refused the imposed order too — sorting by a repeating PK buys nothing"
        (let [joined (lib/prepare-for-serialization (lib/limit query page-size))]
          (is (= joined (q/with-total-order joined))))))))

(deftest next-page-cursor-sourced-card-fan-out-test
  ;; The join that fans the result out need not be in the payload: a query sourcing a saved
  ;; question inherits that question's joins, and the payload shows only `:source-card`. The
  ;; refusal has to follow the source through, or the hole reopens one indirection away.
  (mt/with-current-user (mt/user->id :rasta)
    (let [joined  (-> (lib/query (mp) (lib.metadata/table (mp) (mt/id :products)))
                      (lib/join (lib/join-clause (lib.metadata/table (mp) (mt/id :orders))
                                                 [(lib/= (lib.metadata/field (mp) (mt/id :products :id))
                                                         (lib.metadata/field (mp) (mt/id :orders :product_id)))])))
          plain   (lib/query (mp) (lib.metadata/table (mp) (mt/id :products)))]
      (mt/with-temp [:model/Card {joined-id :id} {:dataset_query joined}
                     :model/Card {plain-id :id}  {:dataset_query plain}]
        (let [sourcing  (fn [card-id]
                          (-> (lib/query (mp) (lib.metadata/card (mp) card-id))
                              (lib/limit 5)
                              lib/prepare-for-serialization))
              page-of   (fn [serialized] (run-rows+cols (lib/query (mp) serialized)))]
          (testing "GHY-4142: sourcing a saved question that joins refuses the cursor, same as an inline join"
            (let [serialized  (sourcing joined-id)
                  [rows cols] (page-of serialized)]
              (is (true? (#'q/fan-out-join? (mp) serialized)))
              (is (nil? (#'q/next-page-query serialized cols (last rows))))))
          ;; asserted on the guard rather than end-to-end: a card-sourced query has no projected
          ;; source-table PK, so it falls to the full-tuple tiebreaker and bails for its own
          ;; reasons (PRODUCTS.CREATED_AT doesn't round-trip). What matters here is that the
          ;; fan-out refusal follows the source through instead of blanket-refusing every card.
          (testing "GHY-4142: sourcing a join-free saved question is not a fan-out"
            (is (false? (#'q/fan-out-join? (mp) (sourcing plain-id))))))))))

(defn- page-chain
  "Page `serialized` through [[next-page-query]] `n` times at `page-size` rows a page, returning the
   serialized query for each page, starting with `serialized` itself. The boundary handed to
   [[next-page-query]] is the last row of the served page, the way a truncated tool response
   reports it — the run itself is not capped, so an aggregated stage stays free of the `:limit`
   that would (rightly) refuse the cursor. Stops early if the result runs out or a page mints
   nothing."
  [serialized n page-size]
  (loop [query serialized, acc [serialized]]
    (if (>= (count acc) n)
      acc
      (let [[rows cols] (run-rows+cols (lib/query (mp) query))]
        (if (< (count rows) page-size)
          acc
          (if-let [nxt (#'q/next-page-query query cols (nth rows (dec page-size)))]
            (recur nxt (conj acc nxt))
            acc))))))

(defn- last-stage-filters [serialized]
  (:filters (last (:stages serialized))))

(deftest next-page-query-replaces-the-previous-keyset-test
  ;; GHY-4363: each page's keyset predicate supersedes the last one — every row it admits is
  ;; strictly past a boundary the previous predicate already admitted. Appending instead of
  ;; replacing leaves a chain of dead predicates that grows linearly and without bound: the
  ;; stored handle payload, the emitted WHERE, and the warehouse's parse/plan cost all grow with
  ;; page depth, on a query whose meaning never changes.
  (mt/with-current-user (mt/user->id :rasta)
    (testing "GHY-4363: an unaggregated chain carries exactly one keyset predicate at every depth"
      (let [pages (page-chain (q/with-total-order
                                (lib/prepare-for-serialization (lib/limit (orders-query) 2)))
                              6 2)]
        (is (= 6 (count pages)) "the chain must actually reach depth 6 for this to prove anything")
        (is (= [0 1 1 1 1 1] (mapv (comp count last-stage-filters) pages)))))
    (testing "GHY-4363: an aggregated chain carries exactly one on its appended stage too"
      (let [aggregated (-> (orders-query)
                           (lib/aggregate (lib/count))
                           (lib/breakout (lib.metadata/field (mp) (mt/id :orders :user_id)))
                           lib/prepare-for-serialization
                           q/with-total-order)
            pages      (page-chain aggregated 5 3)]
        (is (= 5 (count pages)))
        (is (= [0 1 1 1 1] (mapv (comp count last-stage-filters) pages)))))))

(deftest next-page-query-keeps-caller-filters-test
  ;; GHY-4363: only the predicate this namespace minted may be superseded. A filter the caller
  ;; wrote has to survive every page verbatim and keep being applied — dropping it would widen the
  ;; result past what the caller asked for.
  (mt/with-current-user (mt/user->id :rasta)
    (let [total-col   (lib.metadata/field (mp) (mt/id :orders :total))
          caller      (-> (orders-query)
                          (lib/filter (lib/> total-col 50))
                          (lib/limit 2)
                          lib/prepare-for-serialization
                          q/with-total-order)
          caller-clause (first (last-stage-filters caller))
          pages       (page-chain caller 5 2)]
      (is (= 5 (count pages)) "the chain must actually reach depth 5 for this to prove anything")
      (testing "GHY-4363: the caller's filter stays, and only one keyset rides alongside it"
        (is (= [1 2 2 2 2] (mapv (comp count last-stage-filters) pages)))
        (doseq [page (rest pages)]
          (is (some #(lib.equality/= caller-clause %) (last-stage-filters page))
              "the caller's own clause must survive verbatim")))
      (testing "GHY-4363: and it is still enforced — no page returns a row the caller excluded"
        (doseq [page pages]
          (let [[rows cols] (run-rows+cols (lib/query (mp) page))
                idx         (col-index cols "TOTAL")]
            (is (seq rows))
            (is (every? #(> (nth % idx) 50) rows))))))))

(deftest next-page-cursor-pages-without-gaps-or-dups-test
  ;; Proves the keyset seek is correct across page boundaries: for a unique-key (PK) source, paging
  ;; returns strictly increasing, distinct PKs — no row skipped, none repeated. (The non-unique-key
  ;; case, where the full-tuple tiebreaker can drop duplicate rows split across a boundary, is the
  ;; known gap tracked as review finding #2.)
  (mt/with-current-user (mt/user->id :rasta)
    (let [page-size 4
          n-pages   4
          ids (loop [query (q/with-total-order
                             (lib/prepare-for-serialization (lib/limit (orders-query) page-size)))
                     acc   []
                     pages 0]
                (let [[rows cols] (run-rows+cols (lib/query (mp) query))
                      id-idx (col-index cols "ID")
                      acc'   (into acc (map #(nth % id-idx) rows))
                      pages' (inc pages)]
                  (if (or (>= pages' n-pages) (< (count rows) page-size))
                    acc'
                    (if-let [nxt (#'q/next-page-query query cols (last rows))]
                      (recur nxt acc' pages')
                      acc'))))]
      (testing "keyset paging yields strictly increasing, distinct PKs across boundaries"
        (is (= (* page-size n-pages) (count ids)))
        (is (apply < ids) "strictly increasing => no boundary repeats and no rows skipped backwards")
        (is (= (count ids) (count (distinct ids))))))))

(deftest with-total-order-preserves-parameters-test
  ;; GHY-4363: `:parameters` are a real filter on an MBQL query — the QP's parameter middleware ANDs
  ;; them on — but `lib/prepare-for-serialization` strips them as runtime-only. Both rewrite paths
  ;; round-trip through serialization, so both have to put them back or the rewritten query asks a
  ;; wider question than the caller did.
  (mt/with-current-user (mt/user->id :rasta)
    (let [params    [{:type   :number/=
                      :value  [2]
                      :target [:dimension [:field (mt/id :orders :quantity) nil]]}]
          ;; deliberately unordered so `with-total-order` actually rewrites — the pre-existing
          ;; coverage used an already-PK-ordered query, which only exercises the short-circuit
          unordered (-> (orders-query)
                        (lib/limit 5)
                        lib/prepare-for-serialization
                        (assoc :parameters params))
          ordered   (q/with-total-order unordered)]
      (is (not= (:stages unordered) (:stages ordered))
          "the rewrite must actually fire, or this test proves nothing")
      (testing "with-total-order keeps :parameters"
        (is (= params (:parameters ordered))))
      (testing "and the parameter is still enforced against the warehouse"
        (let [[rows cols] (run-rows+cols (lib/query (mp) ordered))
              idx         (col-index cols "QUANTITY")]
          (is (seq rows))
          (is (every? #(= 2 (nth % idx)) rows)
              "every row must satisfy the parameter filter the caller supplied")))
      (testing "next-page-query keeps :parameters too, so the cursor stays as narrow as page 1"
        (let [[rows cols] (run-rows+cols (lib/query (mp) ordered))]
          (when-let [nxt (#'q/next-page-query ordered cols (last rows))]
            (is (= params (:parameters nxt)))))))))

(deftest caller-cannot-forge-the-keyset-marker-test
  ;; GHY-4363: the keyset marker means "this namespace minted this predicate". A tool's `:query` is
  ;; an open [:map] and a namespaced option key rides through JSON decode and serialization intact,
  ;; so without stripping, a caller could stamp its own filter and have it silently dropped from the
  ;; saved handle (and from every later page) while the visible first page still looked narrow.
  (mt/with-current-user (mt/user->id :rasta)
    (let [total-col (lib.metadata/field (mp) (mt/id :orders :total))
          forged    (-> (orders-query)
                        (lib/filter (-> (lib/> total-col 50)
                                        (assoc-in [1 :metabase.mcp.v2.query/keyset] true)))
                        lib/prepare-for-serialization)
          cleaned   (q/strip-caller-keyset-markers forged)]
      (testing "the forged marker survives serialization untouched (this is the hazard)"
        (is (some #(get-in % [1 :metabase.mcp.v2.query/keyset])
                  (last-stage-filters forged))))
      (testing "stripping removes it"
        (is (not-any? #(get-in % [1 :metabase.mcp.v2.query/keyset])
                      (last-stage-filters cleaned))))
      (testing "so the caller's filter now survives into the handle instead of vanishing"
        (is (= 0 (count (last-stage-filters (q/without-page-boundary forged))))
            "unstripped: without-page-boundary eats the caller's own filter")
        (is (= 1 (count (last-stage-filters (q/without-page-boundary cleaned))))
            "stripped: the caller's filter is part of the question and stays")))))

(deftest no-cursor-for-a-nullable-key-column-test
  ;; GHY-4363: a keyset predicate is all comparisons, and under three-valued logic every term is
  ;; NULL — never true — for a row whose key column is NULL. Those rows are never served, and the
  ;; response still says truncated:false. ORDERS.DISCOUNT is NULL for 16845 of 18760 rows, so a
  ;; DISCOUNT-keyed cursor would silently serve about a tenth of the table and call it complete.
  (mt/with-current-user (mt/user->id :rasta)
    (let [disc     (lib.metadata/field (mp) (mt/id :orders :discount))
          nullable (-> (orders-query)
                       (lib/order-by disc :desc)
                       lib/prepare-for-serialization
                       q/with-total-order)
          [rows cols] (run-rows+cols (lib/query (mp) (lib/limit (lib/query (mp) nullable) 5)))]
      (testing "a nullable key column gets no cursor at all, rather than one with silent gaps"
        (is (nil? (#'q/next-page-query nullable cols (last rows)))))
      (testing "while a NOT NULL key (the PK) still pages normally"
        (let [pk-q (q/with-total-order (lib/prepare-for-serialization (orders-query)))
              [pk-rows pk-cols] (run-rows+cols (lib/query (mp) (lib/limit (lib/query (mp) pk-q) 5)))]
          (is (some? (#'q/next-page-query pk-q pk-cols (last pk-rows)))))))))
