(ns metabase-enterprise.data-complexity-score.complexity-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-complexity-score.complexity :as complexity]
   [metabase-enterprise.data-complexity-score.complexity-embedders :as embedders]
   ;; Load init for side-effect: exercises the transitive require of the task ns so
   ;; `scoring-task-registered-test` verifies init.clj's actual wiring path.
   [metabase-enterprise.data-complexity-score.init]
   [metabase-enterprise.data-complexity-score.metabot-scope :as metabot-scope]
   [metabase-enterprise.data-complexity-score.models.data-complexity-score :as data-complexity-score]
   [metabase-enterprise.data-complexity-score.settings :as settings]
   [metabase-enterprise.data-complexity-score.synonym-source :as synonym-source]
   [metabase-enterprise.data-complexity-score.task.complexity-score :as task.complexity-score]
   [metabase-enterprise.data-complexity-score.test-util :as test-util]
   [metabase-enterprise.search.embeddings.client :as embeddings]
   [metabase-enterprise.search.semantic.core :as semantic-search]
   [metabase-enterprise.search.semantic.db.datasource :as semantic.db.datasource]
   [metabase-enterprise.search.semantic.embedders :as ss.embedders]
   [metabase-enterprise.search.semantic.test-util :as semantic.tu]
   [metabase.analytics.core :as analytics]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.audit-app.core :as audit]
   [metabase.collections.core :as collections]
   [metabase.collections.test-utils :as collections.tu]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.search.embeddings.provider :as embeddings.provider]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private test-entity-ids (atom 0))

(def ^:private captured-translation-model
  "Descriptor the provider layer receives, captured by the dimension-translation test." (atom nil))

;; A capturing provider so the dimension-translation test can inspect the descriptor the client hands down.
(embeddings.provider/register-provider!
 "dimension-translation-test"
 {:embedding-spi-version embeddings.provider/embedding-spi-version
  :readiness             (constantly {:ready? true})
  :resolve-model         embeddings.provider/legacy-resolved-model
  :embed-texts           (fn [model texts _opts]
                           (reset! captured-translation-model model)
                           (mapv (fn [_] (vec (repeat (:vector-dimensions model) 0.0))) texts))})

(defn- entity
  "Build a fake entity map for scoring tests. Uses a monotonically-increasing counter for `:id`
  so every test entity is distinct (and so test failures print stable, readable ids)."
  [& {:keys [name kind field-count measure-names]
      :or   {kind :table field-count 0 measure-names []}}]
  {:id            (swap! test-entity-ids inc)
   :name          name
   :kind          kind
   :field-count   field-count
   :measure-names measure-names})

(defn- mock-embedder
  "Build an embedder backed by a `{name -> vector-literal}` lookup table for tests."
  [name->vec-literal]
  (embedders/fn-embedder
   (fn [names]
     (mapv #(when-let [v (get name->vec-literal %)] (float-array v)) names))))

(defn- table-count-definition
  "A full query on `table-id` in database `db-id` with a count aggregation."
  [db-id table-id]
  (let [mp (lib-be/application-database-metadata-provider db-id)]
    (-> (lib/query mp (lib.metadata/table mp table-id))
        (lib/aggregate (lib/count)))))

;;; Navigation helpers into the score tree. :ambiguity is split into :name and :synonym sub-groups.
(defn- size [catalog]        (get-in catalog [:components :size :components]))
(defn- ambiguity [catalog]   (get-in catalog [:components :ambiguity :components]))
(defn- amb-name [catalog]    (get-in catalog [:components :ambiguity :components :name :components]))
(defn- amb-synonym [catalog] (get-in catalog [:components :ambiguity :components :synonym :components]))
(defn- metadata [catalog]    (get-in catalog [:components :metadata :components]))

(deftest ^:parallel score-catalog-pure-test
  (testing "empty catalog: :size and :ambiguity roll up to 0; :metadata is the full coverage gap"
    ;; v2: every measure is scored. An empty catalog has 0 size/ambiguity, but coverage is undefined
    ;; → treated as a full gap of 1.0 each (5 coverage measures × weight 10 = 50), so the total is 50.
    ;; Group/catalog totals mix int leaf scores with double 0.0 ratio scores, so use `==` predicates.
    (is (=? {:score #(== % 50)
             :components {:size      {:score      #(== % 0)
                                      :components {:entity-count {:measurement 0.0 :score 0}
                                                   :field-count  {:measurement 0.0 :score 0}}}
                          :ambiguity {:score      #(== % 0)
                                      :components {:name    {:score      #(== % 0)
                                                             :components {:collisions        {:measurement 0.0 :score 0}
                                                                          :repeated-measures {:measurement 0.0 :score 0}}}
                                                   :synonym {:score      #(== % 0)
                                                             :components {:pairs {:measurement 0.0 :score 0}}}}}
                          :metadata  {:score      #(== % 50)
                                      :components {:description-coverage {:measurement 1.0 :score 10.0}}}}}
            (#'complexity/score-catalog [] nil nil))))
  (testing "entity count contributes +10 per entity (lives under :size)"
    (let [es [(entity :name "orders")
              (entity :name "customers")
              (entity :name "products")]]
      (is (=? {:components {:size {:score      #(== % 30)
                                   :components {:entity-count {:measurement 3.0 :score 30}}}}}
              (#'complexity/score-catalog es nil nil)))))
  (testing "name collisions stack linearly: 3 identical names = +200 (lives under :ambiguity :name)"
    (let [es [(entity :name "orders")
              (entity :name "orders")
              (entity :name "orders")]]
      (is (=? {:components {:size      {:components {:entity-count {:measurement 3.0 :score 30}}}
                            :ambiguity {:components {:name {:components {:collisions {:measurement 2.0 :score 200}}}}}}}
              (#'complexity/score-catalog es nil nil)))))
  (testing "collision detection is case-insensitive and trims whitespace"
    (let [es [(entity :name "Orders")
              (entity :name " orders ")
              (entity :name "ORDERS")]]
      (is (=? {:collisions {:measurement 2.0 :score 200}}
              (amb-name (#'complexity/score-catalog es nil nil))))))
  (testing "field count contributes +1 per field (lives under :size, summed across entities)"
    (let [es [(entity :name "a" :field-count 10)
              (entity :name "b" :field-count 25)]]
      (is (=? {:components {:size {:components {:field-count {:measurement 35.0 :score 35}}}}}
              (#'complexity/score-catalog es nil nil)))))
  (testing "repeated measures contribute +2 per repeat (lives under :ambiguity :name)"
    (let [es [(entity :name "invoices"      :measure-names ["revenue" "discount"])
              (entity :name "subscriptions" :measure-names ["revenue"])
              (entity :name "products"      :measure-names ["price"])]]
      (is (=? {:repeated-measures {:measurement 1.0 :score 2}}
              (amb-name (#'complexity/score-catalog es nil nil))))))
  (testing "nil embedder still produces a zero :synonym sub-group"
    (let [es [(entity :name "customers") (entity :name "clients")]]
      (is (=? {:pairs {:measurement 0.0 :score 0}}
              (amb-synonym (#'complexity/score-catalog es nil nil)))))))

(deftest ^:parallel complexity-bands-well-formed-test
  (testing "every band list in the bands tree: last entry is unbounded; earlier entries have strictly ascending :max"
    (let [collect-bands (fn collect-bands [node]
                          (concat (when-let [bands (:bands node)] [bands])
                                  (mapcat collect-bands (vals (:components node)))))]
      (doseq [bands (collect-bands complexity/complexity-bands)
              :let  [bounded   (butlast bands)
                     unbounded (last bands)]]
        (testing (str "bands=" bands)
          (is (every? :max bounded))
          (is (not (contains? unbounded :max)))
          (when (next bounded)
            (is (apply < (map :max bounded)))))))))

(deftest ^:parallel rating-for-score-boundaries-test
  (let [root-lookup (:band-lookup @#'complexity/compiled-bands)
        cases       [[0     {:rating "low"    :rating-label "Low complexity"}]
                     [999   {:rating "low"    :rating-label "Low complexity"}]
                     [1000  {:rating "medium" :rating-label "Medium complexity"}]
                     [9999  {:rating "medium" :rating-label "Medium complexity"}]
                     [10000 {:rating "high"   :rating-label "High complexity"}]
                     [1e9   {:rating "high"   :rating-label "High complexity"}]
                     [nil   {:rating nil      :rating-label nil}]]]
    (testing "root band-lookup is populated (per-group/per-leaf bands land here once configured)"
      (is (some? root-lookup)))
    (doseq [[score expected] cases]
      (testing (str "root score=" score)
        (is (= expected (@#'complexity/rating-for-score root-lookup score))))))
  (testing "nil or empty band-lookup falls through to nil-rating"
    (is (= {:rating nil :rating-label nil} (@#'complexity/rating-for-score nil 12345)))
    (is (= {:rating nil :rating-label nil} (@#'complexity/rating-for-score {} 12345)))))

(deftest ^:parallel decorate-with-ratings-test
  (testing "every node (root catalog, group, leaf) gets rating keys; nodes without configured bands get nil ratings"
    (is (=? {:library  {:score        0
                        :rating       "low"
                        :rating-label "Low complexity"
                        :components   {:size {:score        0
                                              :rating       nil
                                              :rating-label nil
                                              :components   {:entity-count {:measurement  0.0
                                                                            :score        0
                                                                            :rating       nil
                                                                            :rating-label nil}}}}}
             :universe {:score        1500
                        :rating       "medium"
                        :rating-label "Medium complexity"}
             :metabot  {:score        nil
                        :rating       nil
                        :rating-label nil}}
            (complexity/decorate-with-ratings
             {:library  {:score      0
                         :components {:size {:score      0
                                             :components {:entity-count {:measurement 0.0
                                                                         :score       0}}}}}
              :universe {:score      1500
                         :components {}}
              :metabot  {:score      nil
                         :components {}}}))))
  (testing "missing catalogs are left alone (no rating fields injected)"
    (is (= {:meta {:formula-version 1}}
           (complexity/decorate-with-ratings {:meta {:formula-version 1}})))))

(deftest ^:parallel decorate-with-ratings*-component-bands-test
  (testing "bands at any depth get applied; nodes without bands cascade nil-rating"
    (let [bands   (@#'complexity/compile-bands
                   {:bands      [{:rating "small" :label "Small" :max 100}
                                 {:rating "big"   :label "Big"}]
                    :components {:size {:components {:entity-count
                                                     {:bands [{:rating "few"  :label "Few"  :max 5}
                                                              {:rating "many" :label "Many"}]}}}}})
          catalog {:score      150
                   :components {:size {:score      58
                                       :components {:entity-count {:measurement 8.0  :score 8}
                                                    :field-count  {:measurement 50.0 :score 50}}}}}]
      (is (=? {:score        150
               :rating       "big"
               :rating-label "Big"
               :components   {:size {:score        58
                                     :rating       nil
                                     :rating-label nil
                                     :components   {:entity-count {:measurement  8.0
                                                                   :score        8
                                                                   :rating       "many"
                                                                   :rating-label "Many"}
                                                    :field-count  {:measurement  50.0
                                                                   :score        50
                                                                   :rating       nil
                                                                   :rating-label nil}}}}}
              (@#'complexity/decorate-with-ratings* bands catalog))))))

(deftest ^:parallel score-from-entities-metabot-fallback-test
  (testing "score-from-entities marks :metabot as a universe fallback when no metabot-entities are passed"
    (let [library  []
          universe [(entity :name "orders") (entity :name "widgets")]]
      (testing "nil metabot-entities → :metabot reuses the :universe score and :meta flags the fallback"
        (let [result (complexity/score-from-entities library universe nil {})]
          (is (= :universe-fallback (get-in result [:meta :metabot-source]))
              "benchmark consumers need this marker to tell an approximated :metabot apart from a real one")
          (is (= (:universe result) (:metabot result))
              "fallback path must copy :universe verbatim — no second scoring pass")))
      (testing "non-nil metabot-entities → :metabot is scored separately and the marker is absent"
        (let [result (complexity/score-from-entities library universe nil
                                                     {:metabot-entities [(entity :name "orders")]})]
          (is (nil? (get-in result [:meta :metabot-source]))
              "real metabot score must not be stamped with the fallback marker")
          (is (not= (:universe result) (:metabot result))
              "pre-check: the metabot vector is smaller than universe so the scores should differ"))))))

(deftest ^:parallel synonym-scoring-test
  (testing "cosine similarity above threshold flags a synonym pair"
    (let [es       [(entity :name "customers") (entity :name "clients")]
          embedder (mock-embedder {"customers" [1.0 0.0 0.0]
                                   "clients"   [0.9 0.1 0.0]})]
      (is (=? {:pairs {:measurement 1.0 :score 50}}
              (amb-synonym (#'complexity/score-catalog es nil embedder))))))
  (testing "orthogonal embeddings produce no synonym pairs"
    (let [es       [(entity :name "customers") (entity :name "widgets")]
          embedder (mock-embedder {"customers" [1.0 0.0]
                                   "widgets"   [0.0 1.0]})]
      (is (=? {:pairs {:measurement 0.0 :score 0}}
              (amb-synonym (#'complexity/score-catalog es nil embedder))))))
  (testing "exact-name duplicates don't double-count as synonym pairs"
    (let [es       [(entity :name "orders") (entity :name "orders") (entity :name "tickets")]
          embedder (mock-embedder {"orders"  [1.0 0.0]
                                   "tickets" [0.0 1.0]})]
      (is (=? {:name    {:components {:collisions {:measurement 1.0 :score 100}}}
               :synonym {:components {:pairs      {:measurement 0.0 :score 0}}}}
              (ambiguity (#'complexity/score-catalog es nil embedder))))))
  (testing "entities without a vector from the embedder are simply skipped"
    (let [es       [(entity :name "customers") (entity :name "clients") (entity :name "ghost")]
          ;; "ghost" is missing → not considered. The remaining two are synonyms.
          embedder (mock-embedder {"customers" [1.0 0.0]
                                   "clients"   [0.99 0.01]})]
      (is (=? {:pairs {:measurement 1.0 :score 50}}
              (amb-synonym (#'complexity/score-catalog es nil embedder))))))
  (testing "embedder failure cascades nil through the catalog (no zero-fallback)"
    (let [es       [(entity :name "customers") (entity :name "clients")]
          embedder (fn [_] (throw (ex-info "boom" {})))]
      ;; The synonym leaf carries {:error ... :score nil} (cascade), which nils :synonym's score,
      ;; then :ambiguity's :score and the catalog total. Sibling sub-scores still compute their real
      ;; values — only aggregates that include the failed leaf cascade nil, so consumers can still
      ;; see the unaffected dimensions (:size rolls up its real 20; :ambiguity :name stays a number).
      (is (=? {:score nil
               :components {:ambiguity {:score      nil
                                        :components {:name    {:score      #(== % 0)
                                                               :components {:collisions {:measurement 0.0 :score 0}}}
                                                     :synonym {:score      nil
                                                               :components {:pairs {:error "boom" :score nil}}}}}
                            :size      {:score      #(== % 20)
                                        :components {:entity-count {:measurement 2.0 :score 20}
                                                     :field-count  {:measurement 0.0 :score 0}}}}}
              (#'complexity/score-catalog es nil embedder)))))
  (testing "throwable with a nil/blank message still records :error as a nonblank string"
    ;; Regression: we must keep :error present so an embedder failure is distinguishable from a
    ;; genuine zero-synonym result. Fall back to the exception class name.
    (let [es         [(entity :name "customers") (entity :name "clients")]
          synonym-of #(get-in (#'complexity/score-catalog es nil %)
                              [:components :ambiguity :components :synonym :components :pairs])]
      (doseq [[label embedder expected] [["nil message"   (fn [_] (throw (NullPointerException.)))
                                          "java.lang.NullPointerException"]
                                         ["blank message" (fn [_] (throw (RuntimeException. "   ")))
                                          "java.lang.RuntimeException"]]]
        (testing label
          (is (= {:error expected :score nil} (synonym-of embedder))
              (format ":error must be a nonblank string when the throwable's message is %s" label)))))))

;;; --------------------------- v2 measures (every measure scored) ---------------------------

(deftest ^:parallel collection-tree-size-scored-test
  (testing ":collection-tree-size scores the ctx :collection-count at weight 1 (and rolls into :size)"
    (let [es [(entity :name "orders") (entity :name "customers")]]
      ;; entity-count 20 + field-count 0 + collection-tree-size 7 + ratios 0 = 27
      (is (=? {:components {:size {:components {:collection-tree-size {:measurement 7.0 :score 7}}
                                   :score 27.0}}}
              (#'complexity/score-catalog es {:collection-count 7} nil)))))
  (testing "missing/nil :collection-count degrades gracefully to 0 (representation/CLI path)"
    (is (=? {:components {:size {:components {:collection-tree-size {:measurement 0.0 :score 0}}}}}
            (#'complexity/score-catalog [(entity :name "orders")] nil nil)))
    (is (=? {:components {:size {:components {:collection-tree-size {:measurement 0.0 :score 0}}}}}
            (#'complexity/score-catalog [(entity :name "orders")] {:collection-count nil} nil)))))

(deftest ^:parallel field-level-collisions-scored-test
  (testing "distinct field names on >1 table count once each, at weight 5"
    ;; "id" on tables 1+2, "ts" on tables 2+3 → 2 collisions × 5 = 10. "total" only on table 1.
    (let [es [{:id 1 :name "orders"   :kind :table :field-count 2 :measure-names []
               :fields [{:name "id"} {:name "total"}]}
              {:id 2 :name "invoices" :kind :table :field-count 2 :measure-names []
               :fields [{:name "ID"} {:name "ts"}]}        ; case-insensitive: "id" collides
              {:id 3 :name "events"   :kind :table :field-count 1 :measure-names []
               :fields [{:name " ts "}]}]]                 ; whitespace-trimmed: "ts" collides
      (is (=? {:field-collisions {:measurement 2.0 :score 10}}
              (amb-name (#'complexity/score-catalog es nil nil))))))
  (testing "a name on a single table is not a collision"
    (let [es [{:id 1 :name "orders" :kind :table :field-count 1 :measure-names [] :fields [{:name "id"}]}]]
      (is (=? {:field-collisions {:measurement 0.0 :score 0}}
              (amb-name (#'complexity/score-catalog es nil nil))))))
  (testing "entities with no :fields (Cards / representation path) degrade to 0, never throw"
    (let [es [(entity :name "orders") (entity :name "invoices")]]
      (is (=? {:field-collisions {:measurement 0.0 :score 0}}
              (amb-name (#'complexity/score-catalog es nil nil)))))))

(deftest ^:parallel size-ratio-measures-test
  (testing ":fields-per-entity = field-count / entity-count (scored, weight 1); undefined → 0"
    (is (=? {:fields-per-entity {:measurement 5.0 :score 5.0}}
            (size (#'complexity/score-catalog [(entity :name "a" :field-count 4)
                                               (entity :name "b" :field-count 6)] nil nil))))
    (is (=? {:measurement 0.0 :score 0} (:fields-per-entity (size (#'complexity/score-catalog [] nil nil))))
        "no entities → undefined ratio → measurement 0, score 0"))
  (testing ":measure-to-dim-ratio = (named-measures + metric-cards) / fields (scored, weight 1)"
    ;; 1 measure on the table + 1 metric card = 2; fields = 4 → 0.5
    (let [es [{:id 1 :name "orders" :kind :table :field-count 4 :measure-names ["revenue"] :fields []}
              {:id 2 :name "Rev"    :kind :metric :field-count 0 :measure-names [] :fields []}]]
      (is (=? {:measure-to-dim-ratio {:measurement 0.5 :score 0.5}} (size (#'complexity/score-catalog es nil nil)))))
    (is (=? {:measurement 0.0 :score 0} (:measure-to-dim-ratio (size (#'complexity/score-catalog [(entity :name "a")] nil nil))))
        "no fields → undefined ratio → 0")))

(deftest ^:parallel nominal-density-measures-test
  (testing ":name :collisions-density = collisions / entity-count × 100 (scored, weight 1); undefined → 0"
    ;; 3 "orders" → 2 collisions over 3 entities → 66.67
    (let [es [(entity :name "orders") (entity :name "orders") (entity :name "orders")]]
      (is (=? {:collisions-density {:measurement #(< 66.6 % 66.7) :score #(< 66.6 % 66.7)}}
              (amb-name (#'complexity/score-catalog es nil nil)))))
    (is (=? {:measurement 0.0 :score 0} (:collisions-density (amb-name (#'complexity/score-catalog [] nil nil))))))
  (testing ":name :concentration (scored, weight 10): 0 when names unique, higher when concentrated, 0 when none"
    (is (=? {:concentration {:measurement 0.0 :score 0.0}}
            (amb-name (#'complexity/score-catalog [(entity :name "a") (entity :name "b")] nil nil))))
    (let [skewed [(entity :name "x") (entity :name "x") (entity :name "x") (entity :name "y")]]
      (is (pos? (:measurement (:concentration (amb-name (#'complexity/score-catalog skewed nil nil)))))
          "a dominant name concentrates the distribution"))
    (is (=? {:measurement 0.0 :score 0.0} (:concentration (amb-name (#'complexity/score-catalog [] nil nil)))))))

(deftest ^:parallel synonym-graph-analytics-test
  (testing "a 3-clique (a,b,c all mutually similar) yields the expected scored graph analytics"
    ;; 3 edges, 1 component of size 3, clustering 1.0, avg-degree 2. Weights: components 1,
    ;; largest-component 2, avg-component 1, clustering 10, avg-degree 5, edge-density 1, degree 1 each.
    (let [es       [(entity :name "a") (entity :name "b") (entity :name "c")]
          embedder (mock-embedder {"a" [1.0 0.0] "b" [0.99 0.01] "c" [0.995 0.005]})
          syn      (amb-synonym (#'complexity/score-catalog es nil embedder))]
      ;; Scores are numerically exact; use `==` predicates so an int-vs-double score (e.g. a count
      ;; weight gives an int, a ratio weight gives a double) doesn't spuriously fail the match.
      (is (=? {:pairs             {:measurement 3.0   :score #(== % 150)}
               :components        {:measurement 1.0   :score #(== % 1)}
               :largest-component {:measurement 3.0   :score #(== % 6)}    ; 3 × weight 2
               :avg-component     {:measurement 3.0   :score #(== % 3)}
               :clustering-coef   {:measurement 1.0   :score #(== % 10)}   ; 1.0 × weight 10
               :avg-degree        {:measurement 2.0   :score #(== % 10)}   ; 2.0 × weight 5
               :edge-density      {:measurement 100.0 :score #(== % 100)}
               ;; degree percentiles are a nested sub-group, rolled up to its own :score (2+2+2)
               :degree            {:score #(== % 6)
                                   :components {:p50 {:measurement 2.0 :score #(== % 2)}
                                                :p90 {:measurement 2.0 :score #(== % 2)}
                                                :max {:measurement 2.0 :score #(== % 2)}}}}
              syn))))
  (testing "two disjoint pairs → 2 edges, 2 components of size 2, no triangles (clustering 0)"
    (let [es       [(entity :name "a") (entity :name "b") (entity :name "c") (entity :name "d")]
          embedder (mock-embedder {"a" [1.0 0.0 0.0 0.0] "b" [0.99 0.01 0.0 0.0]
                                   "c" [0.0 0.0 1.0 0.0] "d" [0.0 0.0 0.99 0.01]})
          syn      (amb-synonym (#'complexity/score-catalog es nil embedder))]
      (is (=? {:pairs             {:measurement 2.0 :score #(== % 100)}
               :components        {:measurement 2.0 :score #(== % 2)}
               :largest-component {:measurement 2.0 :score #(== % 4)}
               :avg-component     {:measurement 2.0 :score #(== % 2)}
               ;; no triangles → clustering coefficient is undefined → scored 0 (v2: every leaf scored)
               :clustering-coef   {:measurement 0.0 :score #(== % 0)}}
              syn))))
  (testing "no embedded names (n=0): pairs 0, all analytics scored 0"
    (let [syn (amb-synonym (#'complexity/score-catalog [(entity :name "a")] nil (mock-embedder {})))]
      (is (=? {:pairs        {:measurement 0.0 :score #(== % 0)}
               :edge-density {:measurement 0.0 :score #(== % 0)}
               :components   {:measurement 0.0 :score #(== % 0)}
               :degree       {:score #(== % 0) :components {:p50 {:measurement 0.0 :score #(== % 0)}}}}
              syn))))
  (testing "singleton (n=1): one trivial component, 0 everywhere"
    (let [syn (amb-synonym (#'complexity/score-catalog [(entity :name "a")] nil (mock-embedder {"a" [1.0 0.0]})))]
      (is (=? {:pairs        {:measurement 0.0 :score #(== % 0)}
               :edge-density {:measurement 0.0 :score #(== % 0)}
               :components   {:measurement 1.0 :score #(== % 1)}
               :avg-degree   {:measurement 0.0 :score #(== % 0)}}
              syn)))))

(deftest ^:parallel metadata-grouping-test
  (testing ":metadata is now a SCORED grouping that sums into the catalog total; coverage scores the GAP"
    (let [es     [{:id 1 :name "orders" :kind :table :field-count 2 :measure-names ["revenue"]
                   :description "Customer purchase orders with one row per line item placed."
                   :fields [{:name "id" :semantic-type :type/PK :description "primary key"}
                            {:name "total" :semantic-type nil :description nil}]}]
          result (#'complexity/score-catalog es nil nil)]
      (is (contains? (get-in result [:components :metadata]) :score)
          ":metadata now carries a :score (every measure is scored in v2)")
      ;; Gap = 1 - coverage, weight 10 on each coverage measure; description-quality is raw, weight 1.
      (is (=? {:description-coverage       {:measurement 0.0 :score 0.0}    ; full coverage → 0 gap
               :field-description-coverage {:measurement 0.5 :score 5.0}    ; 0.5 covered → 0.5 gap × 10
               :semantic-type-coverage     {:measurement 0.5 :score 5.0}
               :curated-metric-coverage    {:measurement 0.0 :score 0.0}    ; the one table has a measure
               :description-quality        {:measurement #(== % 10) :score #(== % 10)}}  ; 10-word description
              (metadata result)))
      ;; The catalog total now sums ALL three groupings including :metadata.
      (let [scored-sum (+ (get-in result [:components :size :score])
                          (get-in result [:components :ambiguity :score])
                          (get-in result [:components :metadata :score]))]
        (is (= scored-sum (:score result))
            "catalog :score = :size + :ambiguity + :metadata"))))
  (testing "short (<20 char) description → full coverage gap, but a one-word one still scores quality raw"
    (let [es [{:id 1 :name "t" :kind :table :field-count 0 :measure-names [] :fields []
               :description "too short"}]]
      (is (=? {:description-coverage {:measurement 1.0 :score 10.0}      ; 0 coverage → full gap × 10
               :description-quality  {:measurement 2.0 :score #(== % 2)}} ; "too short" = 2 words
              (metadata (#'complexity/score-catalog es nil nil)))))))

(deftest ^:parallel embedding-coverage-test
  (testing ":embedding-coverage scores the GAP (1 - fraction of names embedded); full gap on embedder error"
    (let [es       [(entity :name "orders") (entity :name "customers") (entity :name "ghost")]
          embedder (mock-embedder {"orders" [1.0 0.0] "customers" [0.0 1.0]})]   ; ghost has no vector
      ;; 2 of 3 names covered → coverage ≈ 0.667 → gap ≈ 0.333 × weight 10 ≈ 3.33
      (is (=? {:embedding-coverage {:measurement #(< 0.33 % 0.34) :score #(< 3.3 % 3.4)}}
              (metadata (#'complexity/score-catalog es nil embedder)))))
    (testing "embedder error → coverage undefined → full gap of 1.0 (× weight 10 = 10)"
      (let [es [(entity :name "orders")]]
        (is (=? {:measurement 1.0 :score 10.0}
                (:embedding-coverage (metadata (#'complexity/score-catalog es nil (fn [_] (throw (ex-info "boom" {}))))))))))))

(deftest ^:parallel rollup-rule-test
  (testing "every leaf is scored now: a grouping sums all its children's :score"
    (let [tree   {:g1 {:a {:measurement 1.0 :score 4} :b {:measurement 2.0 :score 6}}
                  :g2 {:c {:measurement 2.0 :score 5}}}
          rolled (#'complexity/rollup-node tree)]
      (is (= 10 (get-in rolled [:components :g1 :score])) "g1 sums its two scored leaves")
      (is (= 5  (get-in rolled [:components :g2 :score])))
      (is (= 15 (:score rolled)) "the root sums all groupings")))
  (testing "a nested sub-group rolls up arbitrarily deep"
    (let [tree   {:g {:leaf {:measurement 1.0 :score 1}
                      :sub  {:p50 {:measurement 2.0 :score 2} :max {:measurement 3.0 :score 3}}}}
          rolled (#'complexity/rollup-node tree)]
      (is (= 6 (get-in rolled [:components :g :score])) "g = leaf(1) + sub(5)")
      (is (= 5 (get-in rolled [:components :g :components :sub :score]))
          "the :sub sub-group rolls up to 2+3")))
  (testing "an errored scored child cascades nil up through its scored ancestors"
    (let [tree   {:g {:c {:error "x" :score nil} :d {:measurement 1.0 :score 3}}}
          rolled (#'complexity/rollup-node tree)]
      (is (nil? (get-in rolled [:components :g :score])))
      (is (nil? (:score rolled))))))

(deftest ^:parallel cost-tier-level-test
  (testing "level 0: each catalog is just {:components {}} (scoring skipped, embedder never called)"
    (let [called? (atom false)
          es      [(entity :name "orders")]]
      (is (= {:components {}}
             (#'complexity/score-catalog es {:level 0} (fn [_] (reset! called? true) {}))))
      (is (false? @called?) "level 0 must not invoke the embedder")))
  (testing "level 1: cheap :name sub-group present; the :synonym sub-group + embedding-coverage OMITTED"
    (let [called? (atom false)
          es      [(entity :name "customers") (entity :name "clients")]
          result  (#'complexity/score-catalog es {:level 1} (fn [_] (reset! called? true) {}))]
      (is (false? @called?) "level 1 must not invoke the embedder")
      (is (contains? (size result) :entity-count))
      (is (contains? (ambiguity result) :name) ":name sub-group is always present")
      (is (contains? (amb-name result) :collisions))
      (is (contains? (amb-name result) :field-collisions))
      (testing "no :synonym sub-group at level 1"
        (is (not (contains? (ambiguity result) :synonym))))
      (testing ":metadata present and scored but without :embedding-coverage"
        (is (contains? (get-in result [:components :metadata]) :score))
        (is (not (contains? (metadata result) :embedding-coverage))))
      (testing "every grouping total sums its scored children (nil cascade only on error)"
        (doseq [group [:size :ambiguity :metadata]]
          (is (= (reduce + 0 (keep :score (vals (get-in result [:components group :components]))))
                 (get-in result [:components group :score])))))))
  (testing "level 2 (default): :synonym sub-group + embedding-coverage present"
    (let [es       [(entity :name "customers") (entity :name "clients")]
          embedder (mock-embedder {"customers" [1.0 0.0] "clients" [0.99 0.01]})
          result   (#'complexity/score-catalog es {:level 2} embedder)]
      (is (contains? (ambiguity result) :synonym))
      (is (contains? (amb-synonym result) :pairs))
      (is (contains? (amb-synonym result) :clustering-coef))
      (is (contains? (amb-synonym result) :degree))
      (is (contains? (metadata result) :embedding-coverage))))
  (testing "omitting :level defaults to 2 (everything computed)"
    (let [es [(entity :name "a")]]
      (is (contains? (ambiguity (#'complexity/score-catalog es nil nil)) :synonym)))))

(deftest ^:parallel meta-includes-level-test
  (testing "complexity-scores publishes :level in :meta and defaults it to 2"
    (mt/with-dynamic-fn-redefs [complexity/enumerate-catalogs
                                (constantly {:library [] :universe [] :metabot []})]
      (is (= 2 (get-in (complexity/complexity-scores :embedder nil) [:meta :level])))
      (is (= 1 (get-in (complexity/complexity-scores :embedder nil :level 1) [:meta :level]))))))

(deftest ^:synchronized current-fingerprint-includes-level-test
  (testing "current-fingerprint embeds the effective level so a level change forces a re-score"
    (mt/with-temporary-setting-values [semantic-complexity-level 2]
      (let [fp-2 (task.complexity-score/current-fingerprint)]
        (is (str/includes? fp-2 ":level 2"))
        (mt/with-temporary-setting-values [semantic-complexity-level 1]
          (let [fp-1 (task.complexity-score/current-fingerprint)]
            (is (str/includes? fp-1 ":level 1"))
            (is (not= fp-1 fp-2) "a level change must change the fingerprint")))))))

(deftest ^:synchronized complexity-scores-metabot-scope-opt-test
  (testing ":curated-only? true flows the caller's metabot-scope through to enumerate-catalogs"
    (let [captured-scope (atom nil)]
      (mt/with-dynamic-fn-redefs [complexity/enumerate-catalogs
                                  (fn [scope]
                                    (reset! captured-scope scope)
                                    {:library  []
                                     :universe [(entity :name "orders") (entity :name "widgets")]
                                     :metabot  [(entity :name "orders")]})]
        (let [{:keys [universe metabot]} (complexity/complexity-scores
                                          :embedder nil
                                          :metabot-scope {:curated-only? true :collection-id nil})]
          (is (= {:curated-only? true :collection-id nil} @captured-scope)
              "enumerate-catalogs was invoked with the caller's scope")
          (is (= 1.0 (get-in metabot  [:components :size :components :entity-count :measurement])))
          (is (= 2.0 (get-in universe [:components :size :components :entity-count :measurement])))))))
  (testing ":collection-id alone also flows through to enumerate-catalogs (no curated flag required)"
    (let [captured-scope (atom nil)]
      (mt/with-dynamic-fn-redefs [complexity/enumerate-catalogs
                                  (fn [scope]
                                    (reset! captured-scope scope)
                                    {:library  []
                                     :universe [(entity :name "orders") (entity :name "widgets")]
                                     :metabot  [(entity :name "orders")]})]
        (let [{:keys [metabot]} (complexity/complexity-scores
                                 :embedder nil
                                 :metabot-scope {:curated-only? false :collection-id 42})]
          (is (= {:curated-only? false :collection-id 42} @captured-scope))
          (is (= 1.0 (get-in metabot [:components :size :components :entity-count :measurement])))))))
  (testing "empty scope (or no :metabot-scope opt) still runs enumerate-catalogs with that scope so metabot's table-visibility filter still narrows the catalog"
    ;; Regression: we used to reuse the :universe score verbatim when scope was empty. That hid the
    ;; fact that Metabot's table visibility (not hidden, non-routed DB) already narrows
    ;; the catalog even before Card scoping kicks in.
    (doseq [scope [nil {} {:curated-only? false :collection-id nil}]]
      (let [captured-scope (atom ::not-called)]
        (mt/with-dynamic-fn-redefs [complexity/enumerate-catalogs
                                    (fn [s]
                                      (reset! captured-scope s)
                                      {:library  []
                                       :universe [(entity :name "orders") (entity :name "widgets")]
                                       :metabot  [(entity :name "orders")]})]
          (let [{:keys [universe metabot]} (complexity/complexity-scores
                                            :embedder nil
                                            :metabot-scope scope)]
            (is (= scope @captured-scope)
                (format "enumerate-catalogs was invoked with the caller's (possibly empty) scope=%s"
                        (pr-str scope)))
            (is (= 1.0 (get-in metabot  [:components :size :components :entity-count :measurement])))
            (is (= 2.0 (get-in universe [:components :size :components :entity-count :measurement])))))))))

(deftest ^:synchronized metabot-catalog-excludes-hidden-tables-test
  (testing ":metabot tables filter out hidden and routed-DB tables so the
           catalog matches what Metabot/search can actually surface"
    ;; Regression: `:metabot` used to count every active non-audit table, which overcounted on
    ;; instances with hidden tables or routed-database tables — Metabot never surfaces those.
    (mt/with-temp
      [:model/Database {router-db :id} {:name "Router DB"}
       :model/Database {routed-db :id} {:name "Routed DB" :router_database_id router-db}
       :model/Database {plain-db :id}  {:name "Plain DB"}
       :model/Table    {visible :id}   {:db_id plain-db  :name "visible_table"
                                        :active true}
       :model/Table    {hidden :id}    {:db_id plain-db  :name "hidden_table"
                                        :active true :data_layer :hidden}]
      ;; A table can't exist on a routed (destination) db in production (destinations aren't synced),
      ;; so a normal `with-temp :model/Table` trips the destination-permission guard. Insert it
      ;; directly to fabricate the routed table this exclusion test needs.
      (let [routed           (t2/insert-returning-pk! (t2/table-name :model/Table)
                                                      {:db_id      routed-db
                                                       :name       "routed_table"
                                                       :active     true
                                                       :created_at [:now]
                                                       :updated_at [:now]})
            metabot-entities (:metabot (#'complexity/enumerate-catalogs nil))
            ids              (into #{} (comp (filter #(= :table (:kind %))) (map :id)) metabot-entities)]
        (testing "visible non-routed table is included"
          (is (contains? ids visible)))
        (testing "hidden tables are excluded"
          (is (not (contains? ids hidden))
              "tables with data_layer=hidden are filtered out"))
        (testing "tables on a routed database are excluded"
          (is (not (contains? ids routed))
              "tables whose db has router_database_id are filtered out"))))))

(deftest ^:synchronized metabot-catalog-curated-scope-test
  (testing "{:curated-only? true} restricts the :metabot catalog to curated Cards AND Tables,
           mirroring the `curated` filter Metabot search applies when use_verified_content is on"
    (collections.tu/with-library [{:keys [metrics]}]
      (mt/with-temp
        [:model/Database   {db-id :id}    {:name "Curated Scope DB"}
         :model/Collection {official :id} {:name "Curated Scope Official" :authority_level "official"}
         :model/Card {verified-card :id}  {:database_id db-id :type :model :archived false
                                           :name "curated_scope_verified_card"}
         :model/ModerationReview _        {:moderated_item_id   verified-card
                                           :moderated_item_type "card"
                                           :moderator_id        (mt/user->id :crowberto)
                                           :status              "verified"
                                           :most_recent         true}
         :model/Card {official-card :id}  {:database_id db-id :type :model :archived false
                                           :collection_id official
                                           :name "curated_scope_official_card"}
         :model/Card {library-card :id}   {:database_id db-id :type :metric :archived false
                                           :collection_id (:id metrics)
                                           :name "curated_scope_library_card"}
         :model/Card {plain-card :id}     {:database_id db-id :type :model :archived false
                                           :name "curated_scope_plain_card"}
         :model/Table {ingested :id}      {:db_id db-id :active true :name "curated_scope_ingested"
                                           :data_authority :ingested}
         :model/Table {pub-final :id}     {:db_id db-id :active true :name "curated_scope_published_final"
                                           :data_layer :final}
         :model/TableUserSettings _ {:table_id pub-final :is_published true}
         :model/Table {pub-internal :id}  {:db_id db-id :active true :name "curated_scope_published_internal"
                                           :data_layer :internal}
         :model/TableUserSettings _ {:table_id pub-internal :is_published true}
         :model/Table {plain-table :id}   {:db_id db-id :active true :name "curated_scope_plain_table"}
         :model/Table {hidden-pub :id}    {:db_id db-id :active true :name "curated_scope_hidden_published"
                                           :data_layer :hidden}
         :model/TableUserSettings _ {:table_id hidden-pub :is_published true}]
        (let [metabot (:metabot (#'complexity/enumerate-catalogs {:curated-only? true :collection-id nil}))
              in?     (comp boolean (into #{} (map (juxt :kind :id)) metabot) vector)]
          (is (= {:verified-card      true
                  :official-card      true
                  :library-card       true
                  :plain-card         false
                  :ingested-table     false
                  :published-final    true
                  :published-internal false
                  :plain-table        false
                  :hidden-published   false}
                 {:verified-card      (in? :model  verified-card)
                  :official-card      (in? :model  official-card)
                  :library-card       (in? :metric library-card)
                  :plain-card         (in? :model  plain-card)
                  :ingested-table     (in? :table  ingested)
                  :published-final    (in? :table  pub-final)
                  :published-internal (in? :table  pub-internal)
                  :plain-table        (in? :table  plain-table)
                  :hidden-published   (in? :table  hidden-pub)})
              "curated Cards (verified / official / library) and published-final Tables are in; uncurated
               entities, a table's data authority, and hidden tables don't count"))))))

(deftest ^:synchronized metabot-collection-scope-ids-test
  (testing "nil collection-id returns nil (no Metabot collection scope configured)"
    (is (nil? (#'complexity/metabot-collection-scope-ids nil))))
  (testing "valid collection-id returns the id plus its descendants"
    (mt/with-temp [:model/Collection {parent :id} {:name "Scope parent" :location "/"}
                   :model/Collection {child  :id} {:name "Scope child"  :location (format "/%d/" parent)}]
      (is (= #{parent child}
             (#'complexity/metabot-collection-scope-ids parent)))))
  (testing "invalid/deleted collection-id still returns a singleton set with the raw id"
    ;; The live `metabot-metrics-and-models-query` filters on the raw `collection_id` even when
    ;; the collection row is missing (stale Metabot scope value). If we dropped the filter here,
    ;; the :metabot catalog would overcount and drift back toward :universe.
    (let [ghost-id Integer/MAX_VALUE]
      (is (nil? (t2/select-one :model/Collection :id ghost-id))
          "pre-check: the phantom id isn't actually a real collection")
      (is (= #{ghost-id}
             (#'complexity/metabot-collection-scope-ids ghost-id))))))

(deftest ^:parallel fn-embedder-test
  (testing "normalizes names, dedupes, zips vectors by position, and omits entries with no vector"
    (let [known-vectors {"foo" (float-array [1.0 0.0])
                         "bar" (float-array [0.0 1.0])
                         "baz" (float-array [0.5 0.5])}
          embedder      (embedders/fn-embedder (partial mapv known-vectors))
          result        (embedder [{:name "Foo"}
                                   {:name " BAR"}
                                   {:name " Foo  \t \n"}
                                   {:name "missing"}])]
      (is (=? {"foo" (known-vectors "foo")
               "bar" (known-vectors "bar")}
              result)))))

(deftest ^:synchronized library-empty-when-no-library-collection-test
  (testing "on an instance with no Library collection, the library score is zero and universe still reports"
    (collections.tu/without-library
     (mt/with-temp [:model/Database {db-id :id} {:name "No-library Test DB"}
                    :model/Table    _           {:db_id db-id :name "contributes_to_universe" :active true}]
       (let [{:keys [library universe]} (complexity/complexity-scores :embedder nil)]
         (testing "library is empty (no collection tree): size/ambiguity roll up 0; :metadata is the full gap"
           ;; v2: every measure is scored. An empty library has no curation to cover, so the 5
           ;; coverage measures each score the full gap of 1.0 × weight 10 = 50 → catalog total 50.
           (is (=? {:score #(== % 50)
                    :components {:size      {:score      #(== % 0)
                                             :components {:entity-count         {:measurement 0.0 :score 0}
                                                          :field-count          {:measurement 0.0 :score 0}
                                                          :collection-tree-size {:measurement 0.0 :score 0}}}
                                 :ambiguity {:score      #(== % 0)
                                             :components {:name    {:score      #(== % 0)
                                                                    :components {:collisions       {:measurement 0.0 :score 0}
                                                                                 :field-collisions {:measurement 0.0 :score 0}}}
                                                          :synonym {:score      #(== % 0)
                                                                    :components {:pairs {:measurement 0.0 :score 0}}}}}
                                 :metadata  {:score      #(== % 50)
                                             :components {:description-coverage {:measurement 1.0 :score 10.0}}}}}
                   library)))
         (testing "universe still enumerates appdb content (our temp table + whatever else is there)"
           (is (pos? (:score universe)))))))))

(deftest ^:synchronized library-excludes-audit-content-test
  (testing "published audit-db content in the Library tree is excluded so :library stays a subset of :universe"
    ;; Regression: library-entities previously didn't filter on audit/audit-db-id while universe/metabot did.
    ;; An audit card/table placed in the Library could push :library past :universe and break the new
    ;; subset invariant (the hermetic tests below assume library ⊆ universe on every component).
    (mt/with-temp [:model/Collection {lib-id :id}   {:type     collections/library-collection-type
                                                     :name     "Library"
                                                     :location "/"}
                   :model/Collection {data-id :id}  {:type     collections/library-data-collection-type
                                                     :name     "Data"
                                                     :location (format "/%d/" lib-id)}
                   :model/Collection {mets-id :id}  {:type     collections/library-metrics-collection-type
                                                     :name     "Metrics"
                                                     :location (format "/%d/" lib-id)}
                   :model/Database   {audit-db :id} {:name "Fake Audit DB"}
                   :model/Database   {real-db :id}  {:name "Non-audit DB"}
                   ;; Audit-db tables published into the Library tree — MUST be excluded.
                   :model/Table      {audit-table :id} {:db_id        audit-db :name "audit_events"
                                                        :active       true}
                   :model/TableUserSettings _ {:table_id audit-table :is_published true :collection_id data-id}
                   ;; Audit-db metric card in the Library — MUST be excluded.
                   :model/Card       _              {:database_id  audit-db :type :metric :name "Audit Revenue"
                                                     :archived     false    :collection_id mets-id}
                   ;; Non-audit table in the Library — must still count.
                   :model/Table      {real-table :id} {:db_id        real-db  :name "orders"
                                                       :active       true}
                   :model/TableUserSettings _ {:table_id real-table :is_published true :collection_id data-id}
                   ;; Non-audit metric card in the Library — must still count.
                   :model/Card       _              {:database_id  real-db  :type :metric :name "Real Revenue"
                                                     :archived     false    :collection_id mets-id}]
      (with-redefs [audit/audit-db-id audit-db]
        (let [{:keys [library]} (complexity/complexity-scores :embedder nil)]
          (is (= 2.0 (get-in library [:components :size :components :entity-count :measurement]))
              "only the two non-audit entities count (audit table + audit metric card excluded)"))))))

;; We're only reading the method table via `methods`, not calling the impure `!` fn — safe in parallel.
#_{:clj-kondo/ignore [:metabase/validate-deftest]}
(deftest ^:parallel scoring-task-registered-test
  (testing "loading the data-complexity-score init namespace registers the scoring task's `task/init!` method"
    (is (contains? (methods task/init!)
                   :metabase-enterprise.data-complexity-score.task.complexity-score/DataComplexityScoring))))

(deftest ^:parallel search-index-embedder-degrades-gracefully-test
  (testing "returns {} when semantic-search index isn't available (no throw)"
    (is (= {} (semantic-search/search-index-embedder
               [(entity :name "orders" :kind :table)])))))

(deftest ^:synchronized complexity-scores-with-real-search-index-embedder-test
  (testing "complexity-scores drives the real search-index-embedder + pgvector end-to-end"
    ;; Self-gated on MB_PGVECTOR_DB_URL — CI without semantic-search infra skips this;
    ;; locally with pgvector running it exercises the pgvector read path that all other
    ;; embedder tests in this ns stub out (via mt/with-dynamic-fn-redefs on try-active-index-state /
    ;; fetch-batch). Uses `:mock-indexed` so the *embedding model* is a lookup-table — but
    ;; the resulting vectors are real rows in the index table that search-index-embedder
    ;; queries via SQL.
    ;;
    ;; :meta.embedding-model is intentionally *not* asserted: the search-index embedder is no
    ;; longer the default, and only the default path advertises a model descriptor. Passing it
    ;; explicitly (as this test does) means the caller owns the model narrative, not us.
    (when semantic.db.datasource/db-url
      (let [captured (atom nil)]
        (mt/with-premium-features #{:semantic-search}
          (mt/as-admin
            (semantic.tu/with-test-db! {:mode :mock-indexed}
              (reset! captured (complexity/complexity-scores
                                :embedder semantic-search/search-index-embedder)))))
        (is (=? {:universe {:components {:ambiguity {:components {:synonym {:components {:pairs {:measurement number?
                                                                                                 :score       nat-int?}}}}}}}}
                @captured)
            "embedder returned vectors from pgvector and the synonym axis produced a real measurement")))))

(deftest ^:synchronized search-index-embedder-propagates-read-failures-test
  (testing "pgvector read failures propagate so the caller can flag a degraded synonym axis"
    ;; Regression guard: before this, the embedder swallowed read exceptions and returned {}, which
    ;; looked indistinguishable from \"no synonym matches.\" A transient search-index failure
    ;; silently underreported complexity with no `:error` on the Snowplow payload.
    (mt/with-dynamic-fn-redefs [ss.embedders/try-active-index-state
                                (constantly {:pgvector :mock :table-name "t" :model nil})
                                ss.embedders/fetch-batch
                                (fn [& _] (throw (ex-info "pgvector read failed" {})))]
      (testing "the embedder itself throws rather than swallowing the failure"
        (is (thrown-with-msg? Throwable #"pgvector read failed"
                              (semantic-search/search-index-embedder
                               [{:id 1 :name "orders" :kind :table}]))))
      (testing "score-synonym-pairs converts the propagated failure into :error on the sub-score"
        (let [es [(entity :name "customers") (entity :name "clients")]]
          (is (=? {:pairs {:error string?}}
                  (amb-synonym (#'complexity/score-catalog es nil semantic-search/search-index-embedder)))))))))

(defn- stub-fetch-batch
  "Build a `fetch-batch` stub backed by a map of expected pair-sets -> rows. Each
  invocation looks up rows by the incoming `(model, model_id)` pairs, so the stub
  validates the real batching contract (which pair-sets are requested) without
  coupling to call order. Unknown or duplicate pair-sets throw. Returns
  `{:unseen <atom>, :stub <fn>}`; after the call under test, assert
  `(empty? @unseen)` to catch missing invocations."
  [expected]
  (let [unseen (atom (set (keys expected)))]
    {:unseen unseen
     :stub   (fn [_ _ pairs]
               (let [k (mapv vec pairs)]
                 (if (contains? @unseen k)
                   (do (swap! unseen disj k)
                       (get expected k))
                   (throw (ex-info (format "fetch-batch called with unexpected or duplicate pairs: %s (remaining expected: %s)"
                                           (pr-str k) (pr-str @unseen))
                                   {:pairs k :remaining @unseen})))))}))

(deftest ^:synchronized search-index-embedder-global-dedup-test
  (testing "global dedup picks lowest numeric model_id regardless of batch boundaries"
    ;; Stub at fetch-batch so the real batching path executes. With batch-size 1, each entity
    ;; pair lands in its own SQL batch, so the two duplicates come back from separate partitions
    ;; and must be merged by the fold. The stub keys expected batches by `(model, model_id)`
    ;; pair-seq, so a regression in `entity-type->search-model` or any missing batch fails here.
    (let [winner-vec (float-array [1.0 0.0 0.0])
          loser-vec  (float-array [0.0 1.0 0.0])
          {:keys [unseen stub]}
          (stub-fetch-batch
           {;; table with model_id "10" (loser — higher id)
            [["table" "10"]] [{:name "Orders" :model_id "10" :model "table" :embedding loser-vec}]
            ;; table with model_id "2" (winner — lower id)
            [["table" "2"]]  [{:name "orders" :model_id "2"  :model "table" :embedding winner-vec}]})]
      (with-redefs [ss.embedders/fetch-batch-size 1]
        (mt/with-dynamic-fn-redefs [ss.embedders/try-active-index-state
                                    (constantly {:pgvector :mock :table-name "t" :model nil})
                                    ss.embedders/fetch-batch stub]
          (let [result (semantic-search/search-index-embedder
                        [{:id 10 :name "Orders" :kind :table}
                         {:id 2  :name "orders" :kind :table}])]
            (is (= 1 (count result)) "duplicate normalized names collapse to one entry")
            (is (= (seq winner-vec) (seq (get result "orders")))
                "the row with the lowest numeric model_id wins")
            (is (empty? @unseen)
                "every expected fetch-batch pair-set must be requested"))))))
  (testing "cross-model duplicates: lowest model_id wins, model is secondary tie-break"
    ;; :kind :question maps to "card" and :kind :table maps to "table" via entity-type->search-model,
    ;; so the real (model, model_id) query contract is exercised. Both have id 5, so model_ids tie
    ;; and the lexicographically smaller model ("card" < "table") must win. The stub is keyed by
    ;; pairs so a regression in entity-type->search-model (e.g. :question no longer mapping to
    ;; "card") throws from the stub instead of passing silently.
    (let [card-vec  (float-array [1.0 0.0])
          table-vec (float-array [0.0 1.0])
          {:keys [unseen stub]}
          (stub-fetch-batch
           {;; card (from :question entity)
            [["card" "5"]]  [{:name "Revenue" :model_id "5" :model "card"  :embedding card-vec}]
            ;; table (from :table entity)
            [["table" "5"]] [{:name "revenue" :model_id "5" :model "table" :embedding table-vec}]})]
      (with-redefs [ss.embedders/fetch-batch-size 1]
        (mt/with-dynamic-fn-redefs [ss.embedders/try-active-index-state
                                    (constantly {:pgvector :mock :table-name "t" :model nil})
                                    ss.embedders/fetch-batch stub]
          (let [result (semantic-search/search-index-embedder
                        [{:id 5 :name "Revenue" :kind :question}
                         {:id 5 :name "revenue" :kind :table}])]
            (is (= 1 (count result)))
            (is (= (seq card-vec) (seq (get result "revenue")))
                "when model_ids tie, the lexicographically smaller model wins (card < table)")
            (is (empty? @unseen)
                "every expected fetch-batch pair-set must be requested")))))))

(deftest ^:synchronized search-index-embedder-cross-batch-dedup-test
  (testing "duplicates split across separate fetch batches are resolved globally"
    ;; Mock at fetch-batch so the real partition-all fold executes. With batch-size 1, each entity
    ;; pair lands in its own SQL batch. The stub is keyed by the expected `(model, model_id)`
    ;; pair-seq, so it validates the batching contract — `entity-type->search-model` mapping
    ;; (`:question` → "card", `:table` → "table") is exercised, not assumed.
    (let [winner-vec (float-array [1.0 0.0 0.0])
          loser-vec  (float-array [0.0 1.0 0.0])
          other-vec  (float-array [0.0 0.0 1.0])
          {:keys [unseen stub]}
          (stub-fetch-batch
           {;; table with model_id "7"
            [["table" "7"]] [{:name "Orders" :model_id "7" :model "table" :embedding loser-vec}]
            ;; card with model_id "3" — should win globally
            [["card" "3"]]  [{:name "orders" :model_id "3" :model "card" :embedding winner-vec}]
            ;; different entity, no collision
            [["table" "1"]] [{:name "Products" :model_id "1" :model "table" :embedding other-vec}]})]
      (with-redefs [ss.embedders/fetch-batch-size 1]
        (mt/with-dynamic-fn-redefs [ss.embedders/try-active-index-state
                                    (constantly {:pgvector :mock :table-name "t" :model nil})
                                    ss.embedders/fetch-batch stub]
          (let [result (semantic-search/search-index-embedder
                        [{:id 7 :name "Orders"   :kind :table}
                         {:id 3 :name "orders"   :kind :question}
                         {:id 1 :name "Products" :kind :table}])]
            (is (= 2 (count result)) "two distinct normalized names survive dedup")
            (is (= (seq winner-vec) (seq (get result "orders")))
                "lowest model_id wins across batch boundaries")
            (is (some? (get result "products"))
                "non-colliding entity is retained")
            (is (empty? @unseen)
                "every expected fetch-batch pair-set must be requested")))))))

(deftest ^:synchronized search-index-embedder-cross-batch-dedup-test-2
  (testing "cross-batch, cross-model duplicates: model_id primary, model secondary"
    ;; Same normalized name from three different batches and three different model types.
    ;; model_id "5" appears twice (card + dataset); model_id "12" is in a third batch.
    ;; Expected winner: model_id "5", model "card" (lowest id, then lexicographic: "card" < "dataset").
    ;; Entity kinds cover :table → "table", :model → "dataset", :question → "card".
    (let [winner-vec          (float-array [1.0 0.0])
          same-id-other-model (float-array [0.0 1.0])
          higher-id-vec       (float-array [0.5 0.5])
          {:keys [unseen stub]}
          (stub-fetch-batch
           {;; high model_id, model "table"
            [["table" "12"]]  [{:name "Revenue" :model_id "12" :model "table" :embedding higher-id-vec}]
            ;; low model_id, model "dataset"
            [["dataset" "5"]] [{:name "revenue" :model_id "5" :model "dataset" :embedding same-id-other-model}]
            ;; low model_id, model "card" — card < dataset so this wins
            [["card" "5"]]    [{:name "REVENUE" :model_id "5" :model "card" :embedding winner-vec}]})]
      (with-redefs [ss.embedders/fetch-batch-size 1]
        (mt/with-dynamic-fn-redefs [ss.embedders/try-active-index-state
                                    (constantly {:pgvector :mock :table-name "t" :model nil})
                                    ss.embedders/fetch-batch stub]
          (let [result (semantic-search/search-index-embedder
                        [{:id 12 :name "Revenue" :kind :table}
                         {:id 5  :name "revenue" :kind :model}
                         {:id 5  :name "REVENUE" :kind :question}])]
            (is (= 1 (count result)) "all three collapse to one normalized name")
            (is (= (seq winner-vec) (seq (get result "revenue")))
                "model_id 5 + model card wins (lowest id, then lexicographic: card < dataset)")
            (is (empty? @unseen)
                "every expected fetch-batch pair-set must be requested")))))))

(deftest ^:parallel prefer-new-row-test
  (let [prefer? #'ss.embedders/prefer-new-row?]
    (are [expected? new-row prior-row]
         (expected? (prefer? new-row prior-row))
      ;; lower numeric model_id wins
      true?  {:mid 2  :model_id "2"  :model "card"}   {:mid 10 :model_id "10" :model "card"}
      false? {:mid 10 :model_id "10" :model "card"}   {:mid 2  :model_id "2"  :model "card"}
      ;; equal model_ids tie-break on model name
      true?  {:mid 5  :model_id "5"  :model "card"}   {:mid 5  :model_id "5"  :model "table"}
      false? {:mid 5  :model_id "5"  :model "table"}  {:mid 5  :model_id "5"  :model "card"}
      ;; same parsed number but different raw strings → tie-break on raw model_id before model
      true?  {:mid 2  :model_id "02" :model "card"}   {:mid 2  :model_id "2"  :model "card"}
      false? {:mid 2  :model_id "2"  :model "card"}   {:mid 2  :model_id "02" :model "card"}
      ;; numeric always beats non-numeric
      true?  {:mid 99 :model_id "99" :model "card"}   {:mid nil :model_id "abc" :model "card"}
      false? {:mid nil :model_id "abc" :model "card"}  {:mid 1  :model_id "1"   :model "card"}
      ;; both non-numeric: lexicographic on model_id string
      true?  {:mid nil :model_id "abc" :model "card"}  {:mid nil :model_id "xyz" :model "card"}
      false? {:mid nil :model_id "xyz" :model "card"}  {:mid nil :model_id "abc" :model "card"})))

(deftest ^:synchronized meta-passes-through-caller-supplied-model-and-variant-test
  (mt/with-dynamic-fn-redefs [complexity/enumerate-catalogs
                              (constantly {:library [] :universe [] :metabot []})]
    (testing ":embedding-model and :text-variant are published in :meta when the caller passes them"
      (let [{:keys [meta]} (complexity/complexity-scores
                            :embedder             (embedders/fn-embedder (fn [_] []))
                            :embedding-model-meta {:provider "test" :model-name "fake" :model-dimensions 4}
                            :text-variant         :names-split)]
        (is (= {:provider "test" :model-name "fake" :model-dimensions 4} (:embedding-model meta)))
        (is (= :names-split (:text-variant meta)))))
    (testing ":embedding-model and :text-variant are omitted when the caller doesn't pass them"
      (let [{:keys [meta]} (complexity/complexity-scores :embedder (embedders/fn-embedder (fn [_] [])))]
        (is (not (contains? meta :embedding-model)))
        (is (not (contains? meta :text-variant)))))
    (testing ":embedding-model and :text-variant are omitted when synonym scoring is disabled (embedder is nil)"
      (let [{:keys [meta]} (complexity/complexity-scores :embedder nil)]
        (is (not (contains? meta :embedding-model)))
        (is (not (contains? meta :text-variant)))))))

(deftest ^:synchronized synonym-source-default-opts-pin-minilm-via-ai-service-test
  (testing "at default settings, synonym-source produces the MiniLM-L6-v2 ai-service descriptor + names-split text variant"
    (test-util/with-synonym-source []
      (let [{:keys [embedder embedding-model-meta text-variant]} (synonym-source/complexity-scores-opts)]
        (is (= {:provider         "ai-service"
                :model-name       "sentence-transformers/all-MiniLM-L6-v2"
                :model-dimensions 384}
               embedding-model-meta))
        (is (= :names-split text-variant))
        (is (fn? embedder)
            "synonym-source returns a fresh provider-embedder for the descriptor")))))

(deftest ^:synchronized synonym-source-in-process-opts-pin-bundled-minilm-test
  (testing "the in-process synonym provider selects the bundled MiniLM model, not Library retrieval's Arctic model"
    (test-util/with-synonym-source [:provider "in-process"]
      (let [{:keys [embedder embedding-model-meta text-variant]} (synonym-source/complexity-scores-opts)
            bundled-minilm {:provider         "in-process"
                            :model-name       "sentence-transformers/all-MiniLM-L6-v2"
                            :model-dimensions 384}
            captured       (atom nil)]
        (is (= bundled-minilm embedding-model-meta))
        (is (= :names-split text-variant))
        (mt/with-dynamic-fn-redefs [embeddings/get-embeddings-batch
                                    (fn [model texts & _opts]
                                      (reset! captured model)
                                      (repeat (count texts) [1.0]))]
          (embedder [{:id 1 :name "orders" :kind :table}]))
        (is (= bundled-minilm @captured)
            "the embedder asks the provider SPI for the bundled MiniLM model")))))

(deftest ^:synchronized provider-embedder-suppresses-token-tracking-test
  (testing "provider-embedder always passes :record-tokens? false to get-embeddings-batch"
    ;; Complexity scoring isn't user-driven search traffic; the score itself is the analytics
    ;; signal, so embedding calls here shouldn't write to `semantic_search_token_tracking`
    ;; — regardless of caller (CLI, Quartz cron, API).
    (let [captured (atom nil)
          embedder (embedders/provider-embedder {:provider "ai-service" :model-name "fake" :model-dimensions 4})]
      (mt/with-dynamic-fn-redefs [embeddings/get-embeddings-batch
                                  (fn [_model texts & {:as opts}]
                                    (reset! captured opts)
                                    (repeat (count texts) [1.0]))]
        (embedder [{:id 1 :name "orders" :kind :table}])
        (is (false? (:record-tokens? @captured)))))))

(deftest ^:parallel embeddings-client-translates-neutral-dimension-key-test
  (embeddings/get-embeddings-batch
   {:provider "dimension-translation-test", :model-name "fake", :model-dimensions 384}
   ["orders"])
  (is (= 384 (:vector-dimensions @captured-translation-model))))

(deftest ^:synchronized provider-embedder-splits-names-before-calling-provider-test
  (testing "provider-embedder splits names on _, -, ., and camelCase before sending to get-embeddings-batch"
    (let [captured (atom nil)
          embedder (embedders/provider-embedder {:provider "ai-service" :model-name "fake" :model-dimensions 4})]
      (mt/with-dynamic-fn-redefs [embeddings/get-embeddings-batch
                                  (fn [_model texts & _opts]
                                    (reset! captured (vec texts))
                                    (repeat (count texts) [1.0]))]
        (embedder
         [{:id 1 :name "monthly_active_users" :kind :table}
          {:id 2 :name "dim-date"             :kind :table}
          {:id 3 :name "pageViews"            :kind :card}
          {:id 4 :name "metabase.v2_foo"      :kind :table}])
        (is (= ["monthly active users"
                "dim date"
                "page views"
                "metabase v2 foo"]
               @captured))))))

(deftest ^:synchronized provider-embedder-propagates-provider-errors-test
  (testing "provider errors bubble up so score-synonym-pairs can report nil measurements + :error"
    (let [embedder (embedders/provider-embedder {:provider "ai-service" :model-name "fake" :model-dimensions 4})]
      (mt/with-dynamic-fn-redefs [embeddings/get-embeddings-batch
                                  (fn [& _] (throw (ex-info "ai-service down" {})))]
        (is (thrown-with-msg? Throwable #"ai-service down"
                              (embedder [{:id 1 :name "orders" :kind :table}])))))))

(deftest ^:synchronized provider-embedder-zips-by-position-test
  (testing "vectors come back keyed by the normalized name; nil slots are dropped"
    (let [embedder (embedders/provider-embedder {:provider "ai-service" :model-name "fake" :model-dimensions 2})]
      (mt/with-dynamic-fn-redefs [embeddings/get-embeddings-batch
                                  (fn [_ texts & _opts]
                                    (for [t texts] (when-not (= t "drop me") [1.0 0.0])))]
        (let [result (embedder
                      [{:id 1 :name "keep me"  :kind :table}
                       {:id 2 :name "drop_me"  :kind :table}
                       {:id 3 :name "another"  :kind :card}])]
          (is (= #{"keep me" "another"} (set (keys result))))
          (is (every? #(instance? (Class/forName "[F") %) (vals result))))))))

(deftest ^:synchronized active-embedding-model-reads-from-active-index-test
  (testing "active-embedding-model returns the model from the active index, not the configured setting"
    (let [active-model {:provider "openai" :model-name "text-embedding-ada-002" :vector-dimensions 1536}]
      (mt/with-dynamic-fn-redefs [ss.embedders/try-active-index-state
                                  (constantly {:pgvector   :mock
                                               :table-name "mock_table"
                                               :model      active-model})]
        (is (= {:provider "openai" :model-name "text-embedding-ada-002" :model-dimensions 1536}
               (semantic-search/active-embedding-model))))))
  (testing "active-embedding-model returns nil when the index state has no model"
    (mt/with-dynamic-fn-redefs [ss.embedders/try-active-index-state
                                (constantly {:pgvector   :mock
                                             :table-name "mock_table"
                                             :model      nil})]
      (is (nil? (semantic-search/active-embedding-model)))))
  (testing "active-embedding-model returns nil when the index is unreachable"
    (mt/with-dynamic-fn-redefs [ss.embedders/try-active-index-state (constantly nil)]
      (is (nil? (semantic-search/active-embedding-model))))))

(defn- complexity-events!
  "Drain the fake Snowplow collector and return only complexity events."
  []
  (->> (snowplow-test/pop-event-data-and-user-id!)
       (map :data)
       (filter #(= "data_complexity_scoring" (get % "event")))))

(defn- snake [k] (-> k name (str/replace "-" "_")))

(defn- expected-keys-for-catalog
  "For a catalog result, return `#{[wire-key score], ...}` matching what emit-snowplow! should emit:
   a grand `total`, a `<path>.total` for every internal node, and a `<path>` for every leaf (the
   `total` suffix is a Snowplow wire-format convention — the in-memory node uses `:score`). Walks the
   score tree recursively so arbitrary depth (e.g. the nested `:synonym-degree` sub-group) is
   exercised by the helper and the production walk together."
  [catalog]
  (letfn [(walk [path {:keys [score components] :as node}]
            (let [internal? (contains? node :components)
                  k         (str/join "." (map snake (if internal? (conj path :total) path)))
                  k         (if (empty? path) "total" k)]
              (cons [k score]
                    (mapcat (fn [[child-k child]] (walk (conj path child-k) child)) components))))]
    (set (walk [] catalog))))

(deftest ^:synchronized emit-snowplow-publishes-total-and-each-subscore-test
  (testing "one event per (catalog × key) — grand total, group rollups, and leaves — with correct scores"
    (snowplow-test/with-fake-snowplow-collector
      (mt/with-dynamic-fn-redefs [complexity/enumerate-catalogs
                                  (constantly {:library  [(entity :name "orders")
                                                          (entity :name "customers")]
                                               :universe [(entity :name "orders")
                                                          (entity :name "customers")
                                                          (entity :name "widgets")]
                                               :metabot  []})]
        ;; Drain any startup/setting events so we only assert on emissions from the call below.
        (snowplow-test/pop-event-data-and-user-id!)
        (let [{:keys [library universe metabot]} (complexity/complexity-scores :embedder nil)
              events   (complexity-events!)
              expected (into #{}
                             (for [[catalog result] {"library"  library
                                                     "universe" universe
                                                     "metabot"  metabot}
                                   [k score]        (expected-keys-for-catalog result)]
                               [catalog k score]))
              actual   (into #{}
                             (map (fn [e] [(get e "catalog") (get e "key") (get e "score")]) events))]
          (is (= (count expected) (count events))
              "every (catalog, key) is emitted exactly once — no duplicates")
          (is (= expected actual)
              "every (catalog, key) pair carries the matching score from the result")
          (testing "every event carries the event name, formula version, and parameters map"
            (is (every? (fn [e]
                          (and (= "data_complexity_scoring" (get e "event"))
                               (integer? (get e "formula_version"))
                               (map?     (get e "parameters"))
                               (number?  (get-in e ["parameters" "synonym_threshold"]))))
                        events))))))))

(deftest ^:synchronized emit-snowplow-includes-measurement-for-sub-components-test
  (testing "each leaf event carries the raw pre-score measurement; totals and group-totals do not"
    (snowplow-test/with-fake-snowplow-collector
      ;; Library: 3 entities, one collision pair, 5 fields total.
      (mt/with-dynamic-fn-redefs [complexity/enumerate-catalogs
                                  (constantly {:library  [(entity :name "orders"  :field-count 2)
                                                          (entity :name "orders"  :field-count 0)
                                                          (entity :name "widgets" :field-count 3)]
                                               :universe []
                                               :metabot  []})]
        (snowplow-test/pop-event-data-and-user-id!)
        (complexity/complexity-scores :embedder nil)
        (let [by-key (->> (complexity-events!)
                          (filter #(= "library" (get % "catalog")))
                          (into {} (map (juxt #(get % "key") identity))))]
          (testing "aggregate totals (grand and per-group) have no measurement key"
            (is (not (contains? (get by-key "total")           "measurement")))
            (is (not (contains? (get by-key "size.total")      "measurement")))
            (is (not (contains? (get by-key "ambiguity.total") "measurement"))))
          (testing "size leaves carry raw counts"
            (is (= 3.0 (get-in by-key ["size.entity_count" "measurement"])))
            (is (= 5.0 (get-in by-key ["size.field_count"  "measurement"]))))
          (testing "ambiguity sub-group leaves carry their respective measurements"
            (is (= 1.0 (get-in by-key ["ambiguity.name.collisions"        "measurement"])))
            (is (= 0.0 (get-in by-key ["ambiguity.synonym.pairs"          "measurement"])))
            (is (= 0.0 (get-in by-key ["ambiguity.name.repeated_measures" "measurement"])))))))))

(deftest ^:synchronized emit-snowplow-cascades-nil-on-embedder-failure-test
  (testing "embedder failure cascades nil through aggregates without skipping any events"
    (snowplow-test/with-fake-snowplow-collector
      (mt/with-dynamic-fn-redefs [complexity/enumerate-catalogs
                                  (constantly {:library  [(entity :name "customers")
                                                          (entity :name "clients")]
                                               :universe []
                                               :metabot  []})]
        (snowplow-test/pop-event-data-and-user-id!)
        (complexity/complexity-scores :embedder (fn [_] (throw (ex-info "embedder boom" {}))))
        (let [by-key (->> (complexity-events!)
                          (filter #(= "library" (get % "catalog")))
                          (into {} (map (juxt #(get % "key") identity))))]
          (testing ":error from the synonym-pair scorer reaches the Snowplow leaf event"
            (is (= "embedder boom" (get-in by-key ["ambiguity.synonym.pairs" "error"]))))
          (testing ":error is only present on the originating leaf — aggregates use null score instead"
            (is (not-any? #(contains? % "error")
                          (vals (dissoc by-key "ambiguity.synonym.pairs")))))
          (testing "the failed leaf omits :score entirely (schema flags it non-nullable but optional, no zero-fallback)"
            (is (not (contains? (get by-key "ambiguity.synonym.pairs") "score"))))
          (testing "aggregates that include the failed leaf omit :score (cascade)"
            (is (not (contains? (get by-key "ambiguity.synonym.total") "score")))
            (is (not (contains? (get by-key "ambiguity.total")         "score")))
            (is (not (contains? (get by-key "total")                   "score"))))
          (testing "unaffected aggregates keep their numeric :score (cascade is leaf-scoped, not catalog-wide)"
            ;; size group has no synonym dependency, so its rollup must still be a real number even
            ;; when ambiguity falls through. Catches a regression where the cascade goes too far.
            (is (number? (get-in by-key ["size.total" "score"])))))))))

(deftest ^:synchronized emit-snowplow-truncates-error-to-schema-max-test
  (testing "a pathologically long exception message is truncated so it doesn't fail schema validation"
    (snowplow-test/with-fake-snowplow-collector
      (mt/with-dynamic-fn-redefs [complexity/enumerate-catalogs
                                  (constantly {:library  [(entity :name "customers")
                                                          (entity :name "clients")]
                                               :universe []
                                               :metabot  []})]
        (snowplow-test/pop-event-data-and-user-id!)
        (let [huge (apply str (repeat 5000 "x"))]
          (complexity/complexity-scores :embedder (fn [_] (throw (ex-info huge {}))))
          (let [err (->> (complexity-events!)
                         (filter #(= "ambiguity.synonym.pairs" (get % "key")))
                         first
                         (#(get % "error")))]
            (is (= 1024 (count err))
                "error is clipped to the schema's maxLength of 1024")))))))

(deftest ^:synchronized emit-snowplow-includes-embedding-model-and-text-variant-meta-test
  (testing "every event's parameters carry the nested embedding_model + text_variant from synonym-source"
    (snowplow-test/with-fake-snowplow-collector
      (mt/with-dynamic-fn-redefs [embeddings/get-embeddings-batch (fn [& _] [])
                                  complexity/enumerate-catalogs
                                  (constantly {:library  [(entity :name "orders")]
                                               :universe [(entity :name "orders")]
                                               :metabot  []})]
        (snowplow-test/pop-event-data-and-user-id!)
        (complexity/complexity-scores (synonym-source/complexity-scores-opts))
        (let [events         (complexity-events!)
              expected-model {"provider"         "ai-service"
                              "model_name"       "sentence-transformers/all-MiniLM-L6-v2"
                              "model_dimensions" 384}]
          (is (seq events) "sanity: events were emitted")
          (is (every? #(= expected-model (get-in % ["parameters" "embedding_model"])) events))
          (is (every? #(= "names_split"  (get-in % ["parameters" "text_variant"])) events)))))))

(deftest ^:synchronized emit-snowplow-batch-id-test
  (testing "scoring stamps every event with a UUID batch_id, constant within a pass and fresh between passes"
    (snowplow-test/with-fake-snowplow-collector
      (mt/with-dynamic-fn-redefs [complexity/enumerate-catalogs
                                  (constantly {:library  [(entity :name "orders")]
                                               :universe [(entity :name "orders")]
                                               :metabot  [(entity :name "orders")]})]
        (snowplow-test/pop-event-data-and-user-id!)
        (letfn [(drain-and-check-pass! []
                  (let [events     (complexity-events!)
                        batch-ids  (set (map #(get % "batch_id") events))
                        catalogs   (frequencies (map #(get % "catalog") events))
                        event-keys (set (map (juxt #(get % "catalog") #(get % "key")) events))]
                    ;; Per catalog: 1 grand total + :size (total + 5) + :metadata (total + 6) +
                    ;; :ambiguity (total + :name sub-group (total + 5) + :synonym sub-group (total +
                    ;; 7 scalar leaves + :degree sub-group's total + its 3 leaves))
                    ;; = 1 + 6 + 7 + [1 + 6 + (1 + 7 + 1 + 3)] = 1 + 6 + 7 + 19 = 33 events.
                    (is (= {"library" 33 "universe" 33 "metabot" 33} catalogs))
                    (is (= (count events) (count event-keys)))
                    (is (= 1 (count batch-ids)))
                    (is (every? parse-uuid batch-ids))
                    (first batch-ids)))]
          (complexity/complexity-scores :embedder nil)
          (let [batch-1 (drain-and-check-pass!)]
            (complexity/complexity-scores :embedder nil)
            (let [batch-2 (drain-and-check-pass!)]
              (is (not= batch-1 batch-2)))))))))

(deftest ^:synchronized emit-snowplow-failure-is-swallowed-test
  (testing "emission failure is caught; complexity-scores still returns the score and logs a warning"
    (mt/with-dynamic-fn-redefs [complexity/enumerate-catalogs
                                (constantly {:library  [(entity :name "orders")]
                                             :universe [(entity :name "orders")]
                                             :metabot  []})
                                analytics/track-event!       (fn [& _] (throw (RuntimeException. "snowplow down")))]
      (mt/with-log-messages-for-level [messages [metabase-enterprise.data-complexity-score.complexity :warn]]
        (let [result (complexity/complexity-scores :embedder nil)]
          ;; 1 entity, no fields/description: size 10, ambiguity 0, metadata 50 (full coverage gap) = 60.
          (is (=? {:library  {:score #(== % 60)
                              :components {:size {:score      #(== % 10)
                                                  :components {:entity-count {:measurement 1.0 :score 10}}}}}
                   :universe {:score #(== % 60)
                              :components {:size {:score      #(== % 10)
                                                  :components {:entity-count {:measurement 1.0 :score 10}}}}}}
                  result))
          (is (some #(re-find #"Failed to publish complexity score" (:message %))
                    (messages))
              "a warning about the publish failure was logged"))))))

(deftest ^:synchronized complexity-scores-emit-snowplow-false-skips-publish-test
  (testing ":emit-snowplow? false bypasses Snowplow entirely and stamps ::snowplow-published? false"
    ;; Pins the CLI/appdb path: the standalone scorer disables telemetry, so we must not call
    ;; into the analytics tracker at all (catching failures upstream isn't enough — the cost is
    ;; the syscall + the misleading WARN). The accompanying metadata flag lets callers tell
    ;; intentional skip apart from a successful publish, so they can avoid advancing fingerprints
    ;; or otherwise treating the run as observed.
    (let [tracked? (atom false)]
      (mt/with-dynamic-fn-redefs [complexity/enumerate-catalogs
                                  (constantly {:library  [(entity :name "orders")]
                                               :universe [(entity :name "orders")]
                                               :metabot  []})
                                  analytics/track-event! (fn [& _] (reset! tracked? true))]
        (let [result (complexity/complexity-scores :embedder nil :emit-snowplow? false)]
          (is (false? @tracked?)
              "analytics/track-event! must not be called when :emit-snowplow? false")
          (is (false? (::complexity/snowplow-published? (meta result)))
              "result metadata reflects that nothing was published"))))))

(deftest ^:synchronized complexity-score-library-hermetic-test
  (testing "library score is computed over exactly the Library collection tree — known inputs produce known scores"
    ;; The library tree gets a fixed set of tables, fields, measures, and metric cards. One extra
    ;; collection + table + card sit outside the library so the universe is a strict superset.
    (mt/with-temp
      [:model/Collection {lib-id :id}     {:type     collections/library-collection-type
                                           :name     "Library"
                                           :location "/"}
       :model/Collection {data-id :id}    {:type     collections/library-data-collection-type
                                           :name     "Data"
                                           :location (format "/%d/" lib-id)}
       :model/Collection {metrics-id :id} {:type     collections/library-metrics-collection-type
                                           :name     "Metrics"
                                           :location (format "/%d/" lib-id)}
       :model/Collection {other-id :id}   {:name "Outside" :location "/"}
       :model/Database {db-id :id}        {:name "Hermetic Library DB"}
       ;; Library tables. clients + customers are a synonym pair for the mock embedder below.
       :model/Table    {t1 :id}           {:db_id db-id :name "orders"
                                           :active true}
       :model/TableUserSettings _ {:table_id t1 :is_published true :collection_id data-id}
       :model/Table    {t2 :id}           {:db_id db-id :name "subscriptions"
                                           :active true}
       :model/TableUserSettings _ {:table_id t2 :is_published true :collection_id data-id}
       :model/Table    {t3 :id}           {:db_id db-id :name "clients"
                                           :active true}
       :model/TableUserSettings _ {:table_id t3 :is_published true :collection_id data-id}
       :model/Table    {t4 :id}           {:db_id db-id :name "customers"
                                           :active true}
       :model/TableUserSettings _ {:table_id t4 :is_published true :collection_id data-id}
       ;; Non-library tables: active (→ in universe) but not published into the library tree.
       ;; audit_events + audit_log are another synonym pair via the mock embedder.
       :model/Table    {t-audit :id}      {:db_id db-id :name "audit_events"
                                           :active true}
       :model/Table    _                  {:db_id db-id :name "audit_log"
                                           :active true}
       ;; Library fields: 2 on orders, 1 on subscriptions.
       :model/Field _                     {:table_id t1 :name "id"    :active true :base_type :type/Integer}
       :model/Field _                     {:table_id t1 :name "total" :active true :base_type :type/Float}
       :model/Field _                     {:table_id t2 :name "id"    :active true :base_type :type/Integer}
       ;; Non-library fields on audit_events → bumps universe field-count above library.
       :model/Field _                     {:table_id t-audit :name "audit_id"
                                           :active true :base_type :type/Integer}
       :model/Field _                     {:table_id t-audit :name "audit_ts"
                                           :active true :base_type :type/DateTime}
       ;; Library measures: "revenue" on two library tables → one repeated-measure pair in library.
       :model/Measure _                   {:name "revenue"
                                           :creator_id (mt/user->id :rasta)
                                           :definition (table-count-definition db-id t1) :archived false}
       :model/Measure _                   {:name "revenue"
                                           :creator_id (mt/user->id :rasta)
                                           :definition (table-count-definition db-id t2) :archived false}
       ;; Non-library measure with the same name → bumps universe repeated-measures above library.
       :model/Measure _                   {:name "revenue"
                                           :creator_id (mt/user->id :rasta)
                                           :definition (table-count-definition db-id t-audit) :archived false}
       ;; Two library metric cards named "Revenue" → one name-collision pair in library.
       :model/Card _                      {:database_id db-id :type :metric :name "Revenue"
                                           :archived false :collection_id metrics-id}
       :model/Card _                      {:database_id db-id :type :metric :name "Revenue"
                                           :archived false :collection_id metrics-id}
       ;; Non-library card also named "Revenue" → 3 "Revenue" entities in universe → 2 collision pairs.
       :model/Card _                      {:database_id db-id :type :model :name "Revenue"
                                           :archived false :collection_id other-id}]
      ;; Each name gets its own orthogonal dimension so only the intended pairs cluster.
      (let [embedder (mock-embedder {"orders"        [1.0  0.0  0.0  0.0 0.0 0.0 0.0]
                                     "subscriptions" [0.0  1.0  0.0  0.0 0.0 0.0 0.0]
                                     "clients"       [0.0  0.0  1.0  0.0 0.0 0.0 0.0]
                                     "customers"     [0.0  0.0  0.99 0.1 0.0 0.0 0.0]   ; ≈ clients (library)
                                     "revenue"       [0.0  0.0  0.0  0.0 1.0 0.0 0.0]   ; "Revenue" cards normalize here
                                     "audit_events"  [0.0  0.0  0.0  0.0 0.0 1.0 0.0]
                                     "audit_log"     [0.0  0.0  0.0  0.0 0.0 0.99 0.1]}) ; ≈ audit_events (universe-only)
            {:keys [library universe]} (complexity/complexity-scores :embedder embedder)]
        (testing "library reflects exactly what we put in the Library collection tree"
          ;; Library: 4 tables + 2 metric cards = 6 entities; 3 library collections (Library/Data/Metrics).
          ;; We assert the primary scored leaves (the v2 ratio/analytics/metadata leaves also contribute
          ;; to the grouping totals, so we don't pin the grouping :score exactly here — the superset
          ;; invariants below cover relative monotonicity):
          ;;  size.entity-count                6 × 10 = 60
          ;;  size.field-count                 orders(2) + subscriptions(1) + others(0) = 3 × 1 = 3
          ;;  size.collection-tree-size        3 collections × 1 = 3
          ;;  ambiguity.name.collisions        "revenue" (2 metric cards) = 1 pair × 100 = 100
          ;;  ambiguity.synonym.pairs          clients ↔ customers = 1 × 50 = 50
          ;;  ambiguity.name.repeated-measures "revenue" on orders + subscriptions = 1 × 2 = 2
          ;;  ambiguity.name.field-collisions  "id" on orders + subscriptions = 1 × 5 = 5
          (is (=? {:components {:size      {:components {:entity-count         {:measurement 6.0 :score 60}
                                                         :field-count          {:measurement 3.0 :score 3}
                                                         :collection-tree-size {:measurement 3.0 :score 3}}}
                                :ambiguity {:components {:name    {:components {:collisions        {:measurement 1.0 :score 100}
                                                                                :repeated-measures {:measurement 1.0 :score 2}
                                                                                :field-collisions  {:measurement 1.0 :score 5}}}
                                                         :synonym {:components {:pairs {:measurement 1.0 :score 50}}}}}
                                ;; :metadata now also carries a :score and sums into the catalog total
                                :metadata  {:score number?}}}
                  library))
          (is (= (+ (get-in library [:components :size :score])
                    (get-in library [:components :ambiguity :score])
                    (get-in library [:components :metadata :score]))
                 (:score library))
              "catalog total sums all three scored groupings"))
        (testing "universe is a strict superset of library on every primary leaf: measurement and score higher"
          ;; Note: synonym pairs are monotonic on this fixture but not in general — synonym-block
          ;; dedupes by normalized name and picks one embedding per name, so a universe-only entity
          ;; sharing a normalized name with a library entity could in theory flip which vector wins and
          ;; decrease the pair count/score. Our fixture doesn't hit that case; if this assertion ever
          ;; flakes, that's the reason. Paths reach into the :name/:synonym sub-groups.
          (doseq [path-tail [[:size      :components :entity-count]
                             [:ambiguity :components :name    :components :collisions]
                             [:ambiguity :components :synonym :components :pairs]
                             [:size      :components :field-count]
                             [:ambiguity :components :name    :components :repeated-measures]]
                  k                 [:measurement :score]
                  :let              [path  (conj (into [:components] path-tail) k)
                                     lib-v (get-in library  path)
                                     uni-v (get-in universe path)]]
            (is (> uni-v lib-v)
                (format "universe %s %s (%s) should be strictly > library (%s)"
                        path-tail k uni-v lib-v))))
        (testing "universe total is strictly higher than library total"
          (is (> (:score universe) (:score library))))))))

(defn- stub-result
  "Build a `complexity/complexity-scores` stand-in whose metadata records whether publishing worked."
  [published?]
  (with-meta
   {:library {:score 0 :components {}} :universe {:score 0 :components {}}
    :metabot {:score 0 :components {}}
    :meta    {:formula-version 1 :format-version 1 :synonym-threshold 0.8 :weights complexity/weights}}
   {:metabase-enterprise.data-complexity-score.complexity/snowplow-published? published?}))

(def ^:private zero-leaf
  "A minimal, schema-valid `::data-complexity-score.leaf`."
  {:measurement 0.0 :score 0})

(def ^:private zero-catalog
  "A minimal, schema-valid `::data-complexity-score.catalog` with all sub-scores zeroed out, as level 1 computes it (no
  `:synonym` sub-group or `:embedding-coverage`)."
  {:score 0
   :components {:size      {:score      0
                            :components {:entity-count         zero-leaf
                                         :field-count          zero-leaf
                                         :collection-tree-size zero-leaf
                                         :fields-per-entity    zero-leaf
                                         :measure-to-dim-ratio zero-leaf}}
                :ambiguity {:score      0
                            :components {:name {:score      0
                                                :components {:collisions         zero-leaf
                                                             :collisions-density zero-leaf
                                                             :concentration      zero-leaf
                                                             :field-collisions   zero-leaf
                                                             :repeated-measures  zero-leaf}}}}
                :metadata  {:score      0
                            :components {:description-coverage       zero-leaf
                                         :field-description-coverage zero-leaf
                                         :semantic-type-coverage     zero-leaf
                                         :curated-metric-coverage    zero-leaf
                                         :description-quality        zero-leaf}}}})

(defn- labeled-score
  "A full, valid `score-data` map carrying `label` in `:text-variant` so a test can tell rows apart."
  [label]
  {:library  zero-catalog
   :universe zero-catalog
   :metabot  zero-catalog
   :meta     {:formula-version   1
              :format-version    1
              :synonym-threshold 0.8
              :weights           complexity/weights
              :text-variant      (keyword label)}})

(deftest ^:synchronized latest-score-filters-by-fingerprint-test
  (testing "the overview cache only returns scores matching the current scoring fingerprint"
    (mt/initialize-if-needed! :db)
    (let [other-fingerprint "latest-score-test/other"
          fingerprint       "latest-score-test/current"]
      (try
        (t2/delete! :model/DataComplexityScore :fingerprint [:in [other-fingerprint fingerprint]])
        (data-complexity-score/record-score! other-fingerprint "appdb" (labeled-score "other"))
        (data-complexity-score/record-score! fingerprint "appdb" (labeled-score "older"))
        (data-complexity-score/record-score! fingerprint "appdb" (labeled-score "newer"))
        (let [score (data-complexity-score/latest-score fingerprint)]
          (is (= :newer (get-in score [:meta :text-variant])))
          (is (some? (get-in score [:meta :calculated-at]))))
        (finally
          (t2/delete! :model/DataComplexityScore :fingerprint [:in [other-fingerprint fingerprint]]))))))

(deftest ^:synchronized record-score-persists-an-appdb-score-test
  (testing "the score `complexity-scores` computes against the app DB persists"
    (mt/initialize-if-needed! :db)
    (let [fingerprint "record-score-appdb-test/current"]
      (try
        (t2/delete! :model/DataComplexityScore :fingerprint fingerprint)
        (let [result (complexity/complexity-scores :embedder nil :emit-snowplow? false)
              stored (data-complexity-score/record-score! fingerprint "appdb" result)]
          (is (= (select-keys result [:library :universe :metabot])
                 (select-keys stored [:library :universe :metabot])))
          (is (= (:meta result) (dissoc (:meta stored) :calculated-at))))
        (finally
          (t2/delete! :model/DataComplexityScore :fingerprint fingerprint))))))

(deftest ^:synchronized latest-score-filters-by-source-test
  (testing "passing source filters out representation-derived rows that share the cron's fingerprint"
    ;; The CLI's representation mode writes under the same `task.complexity-score/current-fingerprint`
    ;; as the cron/API so that an admin re-running the cron after a CLI scoring still benefits from
    ;; the fingerprint short-circuit. Provenance is encoded in `source` ("appdb" vs
    ;; "representation:<digest>"). Read paths that should only surface authoritative rows must pass
    ;; the source filter — otherwise the most-recent representation row would shadow the appdb row.
    (mt/initialize-if-needed! :db)
    (let [fingerprint "latest-score-source-test/shared"]
      (try
        (t2/delete! :model/DataComplexityScore :fingerprint fingerprint)
        (data-complexity-score/record-score! fingerprint "appdb"                (labeled-score "appdb-row"))
        (data-complexity-score/record-score! fingerprint "representation:abcd"  (labeled-score "representation-row"))
        (is (= :appdb-row
               (get-in (data-complexity-score/latest-score fingerprint) [:meta :text-variant]))
            "default source=\"appdb\" skips past the newer representation-tagged row")
        (is (= :representation-row
               (get-in (data-complexity-score/latest-score fingerprint "representation:abcd") [:meta :text-variant]))
            "an explicit representation source still resolves its own row")
        (finally
          (t2/delete! :model/DataComplexityScore :fingerprint fingerprint))))))

(deftest ^:synchronized scored-within-cooldown-uses-db-time-test
  (testing "scored-within-cooldown? counts only same-fingerprint, same-source rows inside the window"
    ;; created_at defaults to the DB's current_timestamp, so the cutoff is computed in DB time. We
    ;; seed rows relative to real wall-clock (H2's clock ≈ the JVM's) with 1h/13h offsets — far from
    ;; the 12h boundary so there's no flake window.
    (mt/initialize-if-needed! :db)
    (let [fp      "scored-within-test/fp"
          other   "scored-within-test/other"
          recent  (.minusHours (java.time.LocalDateTime/now) 1)
          stale   (.minusHours (java.time.LocalDateTime/now) 13)
          insert! (fn [f source created-at]
                    (t2/insert! :model/DataComplexityScore
                                {:fingerprint f :source source :score_data {} :created_at created-at}))]
      (try
        (t2/delete! :model/DataComplexityScore :fingerprint [:in [fp other]])
        (insert! other "appdb" recent)
        (is (not (data-complexity-score/scored-within-cooldown? fp "appdb" 12))
            "a fresh row for a different fingerprint doesn't count")
        (insert! fp "appdb" stale)
        (is (not (data-complexity-score/scored-within-cooldown? fp "appdb" 12))
            "a same-fingerprint row older than the window doesn't count")
        (insert! fp "representation:abcd" recent)
        (is (not (data-complexity-score/scored-within-cooldown? fp "appdb" 12))
            "a fresh row from another source doesn't count")
        (insert! fp "appdb" recent)
        (is (data-complexity-score/scored-within-cooldown? fp "appdb" 12)
            "a fresh same-fingerprint appdb row counts")
        (finally
          (t2/delete! :model/DataComplexityScore :fingerprint [:in [fp other]]))))))

(deftest ^:synchronized run-scoring-persists-latest-score-snapshot-test
  (testing "every successful computation persists a fresh snapshot for the overview endpoint"
    (mt/initialize-if-needed! :db)
    (mt/with-dynamic-fn-redefs [metabot-scope/internal-metabot-scope (constantly {})]
      (let [before-id (some-> (data-complexity-score/latest-entry "persist-test-fp") :id)
            result    (stub-result false)]
        (mt/with-temporary-setting-values [data-complexity-scoring-enabled true]
          (mt/with-dynamic-fn-redefs [complexity/complexity-scores (fn [& _] result)]
            (#'task.complexity-score/run-scoring! "persist-test-fp")
            (let [{:keys [id fingerprint score_data source]} (data-complexity-score/latest-entry "persist-test-fp")]
              (is (= result score_data))
              (is (= "persist-test-fp" fingerprint))
              (is (= "appdb" source)
                  "cron-path rows must be stamped with source=\"appdb\"")
              (when before-id
                (is (> id before-id)
                    "a new append-only snapshot should be written for each run")))))))))

(deftest ^:synchronized run-scoring-advances-fingerprint-only-on-confirmed-publish-test
  (testing "fingerprint advances only when Snowplow accepted the event; any other outcome leaves it stale to retry"
    (mt/with-dynamic-fn-redefs [metabot-scope/internal-metabot-scope (constantly {})]
      (testing "successful publish → fingerprint advances to the claim's fingerprint"
        (mt/with-temporary-setting-values [data-complexity-scoring-enabled        true
                                           data-complexity-scoring-last-fingerprint "stale"]
          (mt/with-dynamic-fn-redefs [complexity/complexity-scores (fn [& _] (stub-result true))]
            (#'task.complexity-score/run-scoring! "fresh-fp")
            (is (= "fresh-fp" (settings/data-complexity-scoring-last-fingerprint))
                "fingerprint stamped from the claim fingerprint, not re-sampled at commit time"))))
      (testing "failed publish → fingerprint stays at the stale value for the next retry"
        (mt/with-temporary-setting-values [data-complexity-scoring-enabled        true
                                           data-complexity-scoring-last-fingerprint "stale"]
          (mt/with-dynamic-fn-redefs [complexity/complexity-scores (fn [& _] (stub-result false))]
            (#'task.complexity-score/run-scoring! "fresh-fp")
            (is (= "stale" (settings/data-complexity-scoring-last-fingerprint))
                "fingerprint preserved — next boot / cron will retry the emission"))))
      (testing "persistence throws → fingerprint stays stale so the failed cache write is retried"
        (mt/with-temporary-setting-values [data-complexity-scoring-enabled        true
                                           data-complexity-scoring-last-fingerprint "stale"]
          (mt/with-dynamic-fn-redefs [complexity/complexity-scores       (fn [& _] (stub-result true))
                                      data-complexity-score/record-score! (fn [& _]
                                                                            (throw (RuntimeException. "db boom")))]
            (#'task.complexity-score/run-scoring! "fresh-fp")
            (is (= "stale" (settings/data-complexity-scoring-last-fingerprint))
                "fingerprint preserved so the next boot / cron retries the failed cache write")))))))

(deftest ^:synchronized scoring-gate-matrix-test
  (testing "scoring runs iff :data-complexity-score premium feature OR deprecated setting is on"
    (mt/with-dynamic-fn-redefs [metabot-scope/internal-metabot-scope (constantly {})]
      (doseq [[label premium-features setting-value should-run?]
              [["both gates on → run"           #{:data-complexity-score} true  true]
               ["feature on, setting off → run" #{:data-complexity-score} false true]
               ["feature off, setting on → run" #{}                       true  true]
               ["both gates off → skip"         #{}                       false false]]]
        (testing label
          (mt/with-premium-features premium-features
            (mt/with-temporary-setting-values [data-complexity-scoring-enabled         setting-value
                                               data-complexity-scoring-last-fingerprint "stale"
                                               data-complexity-scoring-claim            ""]
              (testing "run-scoring! direct path"
                (let [scoring-ran? (atom false)]
                  (mt/with-dynamic-fn-redefs [complexity/complexity-scores
                                              (fn [& _]
                                                (reset! scoring-ran? true)
                                                (stub-result true))]
                    (#'task.complexity-score/run-scoring! "gate-matrix-test-fp")
                    (is (= should-run? @scoring-ran?)
                        (format "run-scoring! should %sinvoke complexity-scores for [%s]"
                                (if should-run? "" "NOT ") label)))))
              (testing "with-scoring-claim! cron/boot path"
                (let [inner-ran? (atom false)]
                  (#'task.complexity-score/with-scoring-claim!
                   {}
                   (fn [_fp] (reset! inner-ran? true)))
                  (is (= should-run? @inner-ran?)
                      (format "with-scoring-claim! should %sacquire a claim for [%s]"
                              (if should-run? "" "NOT ") label)))))))))))

(deftest ^:synchronized maybe-emit-boot-score-only-advances-fingerprint-on-successful-publish-test
  (testing "boot-time emission never advances the last-successful fingerprint on failure — the
           success fingerprint is separate from the in-progress scoring claim, so a scoring/publish
           failure (or a crash mid-run) leaves the fingerprint stale and the next boot retries"
    (mt/with-dynamic-fn-redefs [metabot-scope/internal-metabot-scope (constantly {})]
      (testing "publish failure → fingerprint stays at the stale value (and claim is cleared)"
        (mt/with-temporary-setting-values [data-complexity-scoring-enabled        true
                                           data-complexity-scoring-last-fingerprint "stale"
                                           data-complexity-scoring-claim          ""]
          (mt/with-dynamic-fn-redefs [complexity/complexity-scores (fn [& _] (stub-result false))]
            (task.complexity-score/maybe-emit-boot-score!)
            (is (= "stale" (settings/data-complexity-scoring-last-fingerprint))
                "fingerprint unchanged — next boot/cron will retry the emission")
            (is (= "" (settings/data-complexity-scoring-claim))
                "scoring claim released so other paths can proceed without waiting for TTL"))))
      (testing "publish success → fingerprint advances to the new value (and claim is cleared)"
        (mt/with-temporary-setting-values [data-complexity-scoring-enabled        true
                                           data-complexity-scoring-last-fingerprint "stale"
                                           data-complexity-scoring-claim          ""]
          (mt/with-dynamic-fn-redefs [complexity/complexity-scores (fn [& _] (stub-result true))]
            (task.complexity-score/maybe-emit-boot-score!)
            (is (not= "stale" (settings/data-complexity-scoring-last-fingerprint))
                "fingerprint advanced to reflect the confirmed publish")
            (is (= "" (settings/data-complexity-scoring-claim))
                "scoring claim released after successful run")))))))

(deftest ^:synchronized maybe-emit-boot-score-claim-protocol-test
  (testing "the shared scoring claim serializes boot-time emission against sibling nodes and cron ticks"
    (mt/with-dynamic-fn-redefs [metabot-scope/internal-metabot-scope (constantly {})]
      (testing "a fresh claim (sibling node or concurrent cron tick) blocks duplicate emission even when last-fp is stale"
        (let [current-fp   (#'task.complexity-score/current-fingerprint)
              ;; Serialize a sibling/cron claim for the same fingerprint, timestamped just now so
              ;; it's well inside the TTL.
              active-claim (pr-str {:fingerprint current-fp :claimed-at (#'task.complexity-score/now-ms)})
              scoring-ran? (atom false)]
          (mt/with-temporary-setting-values [data-complexity-scoring-enabled          true
                                             data-complexity-scoring-last-fingerprint "stale"
                                             data-complexity-scoring-claim            active-claim]
            (mt/with-dynamic-fn-redefs [complexity/complexity-scores
                                        (fn [& _] (reset! scoring-ran? true) (stub-result true))]
              (task.complexity-score/maybe-emit-boot-score!)
              (is (false? @scoring-ran?)
                  "scoring skipped because another path already claimed the current fingerprint")
              (is (= "stale" (settings/data-complexity-scoring-last-fingerprint))
                  "fingerprint untouched when the claim is skipped")
              (is (= active-claim (settings/data-complexity-scoring-claim))
                  "other path's claim is preserved (we never took it, so we don't clear it)")))))
      (testing "an expired (TTL-exceeded) claim is treated as orphaned — scoring re-claims and proceeds"
        (let [current-fp    (#'task.complexity-score/current-fingerprint)
              ;; 1 hour ago — older than the 30-minute TTL, so this claim is treated as orphaned.
              expired-claim (pr-str {:fingerprint current-fp
                                     :claimed-at (- (#'task.complexity-score/now-ms)
                                                    (* 60 60 1000))})
              scoring-ran?  (atom false)]
          (mt/with-temporary-setting-values [data-complexity-scoring-enabled          true
                                             data-complexity-scoring-last-fingerprint "stale"
                                             data-complexity-scoring-claim            expired-claim]
            (mt/with-dynamic-fn-redefs [complexity/complexity-scores
                                        (fn [& _] (reset! scoring-ran? true) (stub-result true))]
              (task.complexity-score/maybe-emit-boot-score!)
              (is (true? @scoring-ran?)
                  "scoring ran because the prior claim had aged past the TTL")
              (is (not= "stale" (settings/data-complexity-scoring-last-fingerprint))
                  "fingerprint advanced on successful publish after re-claim")))))
      (testing "a sibling re-claim during our run is not wiped by our release (compare-and-clear on :owner)"
        ;; Stub scoring so that while this node is mid-run the persisted claim is replaced with a
        ;; sibling's fresh claim (different :owner). This simulates: our run hung past the 30-min
        ;; TTL → sibling saw an expired claim → sibling wrote its own → our run finally returns.
        (let [sibling-claim (pr-str {:fingerprint (#'task.complexity-score/current-fingerprint)
                                     :claimed-at  (System/currentTimeMillis)
                                     :owner       "sibling-node-owner-token"})]
          (mt/with-temporary-setting-values [data-complexity-scoring-enabled          true
                                             data-complexity-scoring-last-fingerprint "stale"
                                             data-complexity-scoring-claim            ""]
            (mt/with-dynamic-fn-redefs [complexity/complexity-scores
                                        (fn [& _]
                                          (settings/data-complexity-scoring-claim! sibling-claim)
                                          (stub-result true))]
              (task.complexity-score/maybe-emit-boot-score!)
              (is (= sibling-claim (settings/data-complexity-scoring-claim))
                  "replacement claim preserved — our release was a compare-and-clear and the owners didn't match"))))))))

(deftest ^:synchronized claim-scoring-run-mode-selection-test
  (testing "the cron cooldown gate resolves to :skip / :republish / :recompute by publish state"
    (mt/with-dynamic-fn-redefs [metabot-scope/internal-metabot-scope (constantly {})]
      (let [current (#'task.complexity-score/current-fingerprint)]
        (testing "within cooldown AND already published (last-fp = current) → :skip, no claim acquired"
          (mt/with-temporary-setting-values [data-complexity-scoring-enabled          true
                                             data-complexity-scoring-last-fingerprint current
                                             data-complexity-scoring-claim            ""]
            (mt/with-dynamic-fn-redefs [data-complexity-score/scored-within-cooldown? (constantly true)]
              (is (nil? (#'task.complexity-score/claim-scoring-run! {:cooldown-hours 12}))))))
        (testing "within cooldown but publish lagged (last-fp ≠ current) → :republish"
          (mt/with-temporary-setting-values [data-complexity-scoring-enabled          true
                                             data-complexity-scoring-last-fingerprint "stale"
                                             data-complexity-scoring-claim            ""]
            (mt/with-dynamic-fn-redefs [data-complexity-score/scored-within-cooldown? (constantly true)]
              (is (=? {:mode :republish :fingerprint current}
                      (#'task.complexity-score/claim-scoring-run! {:cooldown-hours 12}))))))
        (testing "outside the cooldown → :recompute"
          (mt/with-temporary-setting-values [data-complexity-scoring-enabled          true
                                             data-complexity-scoring-last-fingerprint "stale"
                                             data-complexity-scoring-claim            ""]
            (mt/with-dynamic-fn-redefs [data-complexity-score/scored-within-cooldown? (constantly false)]
              (is (=? {:mode :recompute :fingerprint current}
                      (#'task.complexity-score/claim-scoring-run! {:cooldown-hours 12}))))))))))

(deftest ^:synchronized republish-cached-score-test
  (testing "the re-publish path re-emits the cached snapshot without recomputing"
    (mt/initialize-if-needed! :db)
    (mt/with-dynamic-fn-redefs [metabot-scope/internal-metabot-scope (constantly {})]
      (testing "cached snapshot + confirmed publish → fingerprint advances, no recompute"
        (mt/with-temporary-setting-values [data-complexity-scoring-enabled          true
                                           data-complexity-scoring-last-fingerprint "stale"]
          (try
            (data-complexity-score/record-score! "republish-fp" "appdb" (stub-result false))
            (let [recompute? (atom false)
                  handed     (atom nil)]
              (mt/with-dynamic-fn-redefs [complexity/complexity-scores (fn [& _] (reset! recompute? true) (stub-result true))
                                          complexity/republish-score!  (fn [s]
                                                                         (reset! handed s)
                                                                         (with-meta s {::complexity/snowplow-published? true}))]
                (#'task.complexity-score/republish-cached-score! "republish-fp")
                (is (false? @recompute?) "must re-publish the cached score, never recompute")
                (is (some? @handed) "cached snapshot handed to republish-score!")
                (is (= "republish-fp" (settings/data-complexity-scoring-last-fingerprint))
                    "fingerprint advances on a confirmed re-publish")))
            (finally
              (t2/delete! :model/DataComplexityScore :fingerprint "republish-fp")))))
      (testing "failed re-publish leaves the fingerprint stale for the next retry"
        (mt/with-temporary-setting-values [data-complexity-scoring-enabled          true
                                           data-complexity-scoring-last-fingerprint "stale"]
          (try
            (data-complexity-score/record-score! "republish-fail-fp" "appdb" (stub-result false))
            (mt/with-dynamic-fn-redefs [complexity/republish-score! (fn [s] (with-meta s {::complexity/snowplow-published? false}))]
              (#'task.complexity-score/republish-cached-score! "republish-fail-fp")
              (is (= "stale" (settings/data-complexity-scoring-last-fingerprint))
                  "fingerprint preserved when the re-publish fails"))
            (finally
              (t2/delete! :model/DataComplexityScore :fingerprint "republish-fail-fp")))))
      (testing "cooldown saw a row that's since gone → falls back to a full recompute"
        (mt/with-temporary-setting-values [data-complexity-scoring-enabled          true
                                           data-complexity-scoring-last-fingerprint "stale"]
          (let [recompute? (atom false)]
            (mt/with-dynamic-fn-redefs [data-complexity-score/latest-score (constantly nil)
                                        complexity/complexity-scores      (fn [& _] (reset! recompute? true) (stub-result true))]
              (#'task.complexity-score/republish-cached-score! "missing-fp")
              (is (true? @recompute?) "a missing snapshot must trigger a recompute"))))))))

(deftest ^:synchronized cron-run-claim-path-test
  (testing "the cron path — with-scoring-claim! + run-claim!, exactly what the Quartz job body calls"
    (mt/initialize-if-needed! :db)
    (mt/with-dynamic-fn-redefs [metabot-scope/internal-metabot-scope (constantly {})]
      (testing "skips when a boot-time run already holds an active claim for the current fingerprint"
        (let [current-fp   (#'task.complexity-score/current-fingerprint)
              boot-claim   (pr-str {:fingerprint current-fp
                                    :claimed-at  (#'task.complexity-score/now-ms)
                                    :owner       "boot-path-owner-token"})
              scoring-ran? (atom false)]
          (mt/with-temporary-setting-values [data-complexity-scoring-enabled          true
                                             data-complexity-scoring-last-fingerprint "stale"
                                             data-complexity-scoring-claim            boot-claim]
            (mt/with-dynamic-fn-redefs [complexity/complexity-scores
                                        (fn [& _] (reset! scoring-ran? true) (stub-result true))]
              (#'task.complexity-score/with-scoring-claim! {} #'task.complexity-score/run-claim!)
              (is (false? @scoring-ran?)
                  "cron tick skipped because the boot run holds the scoring claim")
              (is (= boot-claim (settings/data-complexity-scoring-claim))
                  "boot's claim preserved — cron never took it, so it doesn't clear it")))))
      (testing "regression: a scored-but-unpublished snapshot within the cooldown re-publishes instead of skipping for a week"
        (let [current      (#'task.complexity-score/current-fingerprint)
              recompute?   (atom false)
              republished? (atom false)]
          (mt/with-temporary-setting-values [data-complexity-scoring-enabled          true
                                             ;; publish lagged — last-fp never advanced to the scored fingerprint
                                             data-complexity-scoring-last-fingerprint "stale"
                                             data-complexity-scoring-claim            ""]
            (try
              (data-complexity-score/record-score! current "appdb" (stub-result false))
              (mt/with-dynamic-fn-redefs [data-complexity-score/scored-within-cooldown? (constantly true)
                                          complexity/complexity-scores (fn [& _] (reset! recompute? true) (stub-result true))
                                          complexity/republish-score!  (fn [s]
                                                                         (reset! republished? true)
                                                                         (with-meta s {::complexity/snowplow-published? true}))]
                (#'task.complexity-score/with-scoring-claim! {:cooldown-hours 12} #'task.complexity-score/run-claim!)
                (is (true? @republished?) "re-published the cached snapshot")
                (is (false? @recompute?) "did not recompute")
                (is (= current (settings/data-complexity-scoring-last-fingerprint))
                    "fingerprint advanced after the re-publish — telemetry no longer stalled for a week"))
              ;; The row is written under the *real* current-fingerprint with created_at=now — delete it
              ;; so a later :sequential test exercising the real cooldown path doesn't see a spurious row.
              (finally
                (t2/delete! :model/DataComplexityScore :fingerprint current :source "appdb")))))))))

(deftest ^:synchronized publish-tagging-test
  (testing "::snowplow-published? metadata records publish success/failure for schedule/boot callers"
    (testing "complexity-scores (fresh compute + publish)"
      (mt/with-dynamic-fn-redefs [complexity/enumerate-catalogs
                                  (constantly {:library [] :universe [] :metabot []})]
        (testing "successful publish → ::snowplow-published? true"
          (snowplow-test/with-fake-snowplow-collector
            (let [result (complexity/complexity-scores :embedder nil)]
              (is (true? (:metabase-enterprise.data-complexity-score.complexity/snowplow-published?
                          (meta result)))))))
        (testing "publish throw → ::snowplow-published? false (and the result is still returned)"
          (mt/with-dynamic-fn-redefs [analytics/track-event! (fn [& _] (throw (RuntimeException. "snowplow down")))]
            (let [result (complexity/complexity-scores :embedder nil)]
              (is (false? (:metabase-enterprise.data-complexity-score.complexity/snowplow-published?
                           (meta result)))))))
        (testing "snowplow disabled → ::snowplow-published? false so the fingerprint stays unadvanced"
          ;; `track-event!` no-ops when anon-tracking is off; without a real-delivery signal it would
          ;; look indistinguishable from a successful publish and the fingerprint would advance,
          ;; silently suppressing the boot-time retry once tracking is turned back on.
          (mt/with-temporary-setting-values [anon-tracking-enabled false]
            (let [result (complexity/complexity-scores :embedder nil)]
              (is (false? (:metabase-enterprise.data-complexity-score.complexity/snowplow-published?
                           (meta result)))))))))
    (testing "republish-score! (re-emit cached, no recompute) mirrors that tagging"
      (let [score {:library  {:score 0 :components {}}
                   :universe {:score 0 :components {}}
                   :metabot  {:score 0 :components {}}
                   :meta     {:formula-version 1 :format-version 1 :synonym-threshold 0.8 :weights complexity/weights}}]
        (testing "publish succeeds → tagged true"
          (snowplow-test/with-fake-snowplow-collector
            (is (true? (::complexity/snowplow-published? (meta (complexity/republish-score! score)))))))
        (testing "publish throws → tagged false, score still returned unchanged"
          (mt/with-dynamic-fn-redefs [analytics/track-event! (fn [& _] (throw (RuntimeException. "snowplow down")))]
            (let [result (complexity/republish-score! score)]
              (is (false? (::complexity/snowplow-published? (meta result))))
              (is (= score result) "the score value is returned untouched"))))))))

(deftest ^:synchronized republish-from-cached-snapshot-round-trip-test
  (testing "the real latest-score → republish-score! → emit-snowplow! round-trip emits events from a cached snapshot"
    (mt/initialize-if-needed! :db)
    (let [fingerprint "republish-round-trip-test/fp"
          ;; :meta carries keyword values (:text-variant and nested :embedding-model) that JSON storage
          ;; round-trips back as strings — the fragile bit emit-snowplow! must keep tolerating, and the
          ;; whole point of the republish-from-cache path this commit adds.
          score       {:library  {:score 1 :components {}}
                       :universe {:score 2 :components {}}
                       :metabot  {:score 3 :components {}}
                       :meta     {:formula-version   1
                                  :format-version    1
                                  :synonym-threshold 0.8
                                  :weights           complexity/weights
                                  :text-variant      :names-split
                                  :embedding-model   {:provider :ai-service :model-name "minilm" :model-dimensions 384}}}]
      (try
        (t2/delete! :model/DataComplexityScore :fingerprint fingerprint)
        (data-complexity-score/record-score! fingerprint "appdb" score)
        (snowplow-test/with-fake-snowplow-collector
          (snowplow-test/pop-event-data-and-user-id!)   ; drain startup/setting events
          (let [cached (data-complexity-score/latest-score fingerprint "appdb")
                result (complexity/republish-score! cached)
                events (complexity-events!)]
            (is (true? (::complexity/snowplow-published? (meta result)))
                "publish reported success")
            (is (= 3 (count events))
                "library, universe, and metabot totals re-emitted from the cached snapshot")
            (is (= "names_split" (get-in (first events) ["parameters" "text_variant"]))
                "keyword :meta values survive the JSON round-trip into the emitted parameters")
            ;; Round-tripped :embedding-model flows through the recursive snake-keys walk. Its
            ;; `:provider` value comes back as the string "ai-service", so it stays "ai-service" — a
            ;; fresh in-memory `:ai-service` keyword would instead snake to "ai_service".
            (is (= {"provider" "ai-service" "model_name" "minilm" "model_dimensions" 384}
                   (get-in (first events) ["parameters" "embedding_model"]))
                "nested :embedding-model survives the recursive snake-keys walk over round-tripped data")))
        (finally
          (t2/delete! :model/DataComplexityScore :fingerprint fingerprint))))))
