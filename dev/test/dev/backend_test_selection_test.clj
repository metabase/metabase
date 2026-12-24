(ns dev.backend-test-selection-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [dev.backend-test-selection :as selection]))

(deftest ^:parallel transitive-consumers-test
  (let [fixture "test/metabase/example/fixture.cljc"
        base {fixture "(ns metabase.example.fixture) (def data 1)"
              "test/metabase/example/helper.cljc"
              "(ns metabase.example.helper #?@(:clj [(:require [metabase.example.fixture :as f])] :cljs [])) (def data f/data)"
              "enterprise/backend/test/metabase_enterprise/example/consumer_test.clj"
              "(ns metabase-enterprise.example.consumer-test (:require [metabase.classloader.core :as loader])) (defn lookup [] (loader/require 'metabase.example.helper) (resolve 'metabase.example.helper/data))"
              ".clj-kondo/test/hooks/example_test.clj"
              "(ns hooks.example-test (:require [metabase-enterprise.example.consumer-test :as consumer]))"
              "test/metabase/example/unrelated_test.clj"
              "(ns metabase.example.unrelated-test #?(:cljs (:require [metabase.example.fixture :as f]))) '(require unknown)"}
        result (selection/affected-namespaces base (assoc base fixture "(ns metabase.example.fixture) (def data 2)"))]
    (is (= '#{metabase.example.fixture metabase.example.helper metabase-enterprise.example.consumer-test hooks.example-test}
           (set (keys (:affected result)))))))

(deftest ^:parallel enterprise-implementation-consumer-test
  (let [implementation "enterprise/backend/test/metabase_enterprise/example.clj"
        consumer "test/metabase/example_test.clj"
        base {implementation (str "(ns metabase-enterprise.example "
                                  "(:require [metabase.premium-features.core :refer [defenterprise]])) "
                                  "(defn- fallback [] :old) "
                                  "(defenterprise greeting \"Greeting.\" :feature :special :fallback fallback [] :ee)")}]
    (doseq [declaration ["(defenterprise greeting \"Greeting.\" metabase-enterprise.example [] :oss)"
                         "(defenterprise-schema greeting :- :keyword \"Greeting.\" metabase-enterprise.example [] :oss)"]]
      (let [base (assoc base consumer (str "(ns metabase.example-test "
                                           "(:require [metabase.premium-features.core :refer [defenterprise defenterprise-schema]])) "
                                           declaration))
            tested (update base implementation str/replace ":old" ":new")]
        (is (= 'metabase-enterprise.example
               (get-in (selection/affected-namespaces base tested) [:affected 'metabase.example-test :via])))))))

(deftest ^:parallel load-time-registration-test
  (let [path "test/metabase/example_test.clj"
        declaration (str "(ns metabase.example-test (:require [metabase.events.core :as events] "
                         "[metabase.settings.models.setting.multi-setting :as multi-setting])) ")]
    (doseq [form ["(doseq [topic [:before]] (events/derive! topic ::published))"
                  "(multi-setting/define-multi-setting setting \"Test setting.\" (constantly :before))"
                  "(multi-setting/define-multi-setting-impl setting :before :getter (constantly \"value\"))"]]
      (let [base {path (str declaration form)}
            tested (update base path str/replace ":before" ":after")]
        (is (= (str "Changed global registrations: " path)
               (:fallback (selection/affected-namespaces base tested)))
            form)))))

(deftest ^:parallel registration-inputs-test
  (let [fixture "test/metabase/health_inspector/fixture.clj"
        registrar "test/metabase/health_inspector/core_test.clj"
        base {fixture "(ns metabase.health-inspector.fixture) (def score 100)"
              registrar (str "(ns metabase.health-inspector.core-test "
                             "(:require [metabase.health-inspector.core :as hi] "
                             "[metabase.health-inspector.fixture :as fixture])) "
                             "(defn- test-check [] {:health fixture/score}) "
                             "(hi/register-check! :test-check test-check)")}]
    (doseq [tested [(update base registrar str/replace "fixture/score" "50")
                    (update base fixture str/replace "100" "50")]]
      (is (= (str "Changed inputs to global registrations: " registrar)
             (:fallback (selection/affected-namespaces base tested)))))))

(deftest ^:parallel registration-macros-test
  (doseq [[requires form] [["[metabase.util.malli.registry :as mr]" "(mr/def ::schema :before)"]
                           ["[metabase.models.interface :refer [define-simple-hydration-method]]"
                            "(define-simple-hydration-method hydrate-user :before [user] user)"]]]
    (let [path "test/metabase/example_test.clj"
          base {path (str "(ns metabase.example-test (:require " requires ")) " form)}
          tested (update base path str/replace ":before" ":after")]
      (is (= (str "Changed global registrations: " path)
             (:fallback (selection/affected-namespaces base tested)))))))

(deftest ^:parallel catalog-and-queue-registration-test
  (doseq [[requires form] [["[metabase.metabot.tools.error :as tools.error]"
                            (str "(tools.error/defrecoverable no-widget! \"Widget missing: before.\" "
                                 "{:payload [:map]} [_] {:message fixture/message :recovery []})")]
                           ["[metabase.mq.core :as mq]"
                            "(mq/def-queue! :queue/before {:transactional :try :max-batch-messages fixture/batch-size})"]
                           ["[metabase.mq.queue.registry :as q.registry]"
                            (str "(q.registry/def-queue! :queue/before "
                                 "{:transactional :try :max-batch-messages fixture/batch-size})")]]]
    (testing form
      (let [registrar "test/example/registration_test.clj"
            fixture "test/example/fixture.clj"
            other "test/example/other_test.clj"
            base {registrar (str "(ns example.registration-test (:require " requires " [example.fixture :as fixture])) "
                                 form)
                  fixture "(ns example.fixture) (def message \"Missing widget 2.\") (def batch-size 2)"
                  other "(ns example.other-test)"}
            form-change (update base registrar str/replace "before" "after")
            input-change (update base fixture str/replace "2" "3")
            unrelated-change (update base other str " (def n 1)")]
        (is (= (str "Changed global registrations: " registrar)
               (:fallback (selection/affected-namespaces base form-change))))
        (is (= (str "Changed inputs to global registrations: " registrar)
               (:fallback (selection/affected-namespaces base input-change))))
        (is (= '#{example.other-test}
               (set (keys (:affected (selection/affected-namespaces base unrelated-change))))))))))

(deftest ^:parallel test-inventory-consumer-test
  (let [schema "test/metabase/lib/schema_test.cljc"
        consumer "test/metabase/core/modules_consistency_test.clj"
        base {schema "(ns metabase.lib.schema-test)"
              consumer (str "(ns metabase.core.modules-consistency-test (:require [dev.deps-graph :as deps])) "
                            "(defn lookup [] (#'deps/module->test-files '{lib.schema {}} 'lib.schema))")}
        renamed (-> base (dissoc schema) (assoc "test/metabase/lib/schema/other_test.clj"
                                                "(ns metabase.lib.schema.other-test)"))]
    (doseq [tested [(dissoc base schema) renamed]]
      (is (= 'metabase.lib.schema-test
             (get-in (selection/affected-namespaces base tested)
                     [:affected 'metabase.core.modules-consistency-test :via]))))
    (is (= '#{metabase.lib.schema-test}
           (set (keys (:affected (selection/affected-namespaces base (update base schema str " (def n 1)")))))))))

(deftest ^:parallel static-edge-locations-test
  (let [fixture "test/example/fixture.clj"
        import-consumer "test/example/import_consumer.clj"
        require-consumer "test/example/require_consumer.cljc"
        base {fixture "(ns example.fixture) (defrecord Data [])"
              import-consumer "(ns example.import-consumer\n  (:import\n   (example.fixture Data)))"
              require-consumer "(ns example.require-consumer\n  #?@(:clj [(:require\n             ^:marked [example [fixture :as f]])]))"}
        affected (:affected (selection/affected-namespaces base (update base fixture str " (def changed true)")))]
    (is (= {:via 'example.fixture, :path import-consumer, :revision "tested", :line 3}
           (affected 'example.import-consumer)))
    (is (= {:via 'example.fixture, :path require-consumer, :revision "tested", :line 3}
           (affected 'example.require-consumer)))))

(deftest ^:parallel old-edges-test
  (let [fixture "test/metabase/example/fixture.clj"
        helper "test/metabase/example/helper.clj"
        consumer "test/metabase/example/consumer_test.clj"
        base {fixture "(ns metabase.example.fixture)"
              helper "(ns metabase.example.helper (:require [metabase.example.fixture]))"
              consumer "(ns metabase.example.consumer-test (:require [metabase.example.helper]))"}
        tested (-> base
                   (dissoc fixture)
                   (assoc helper "(ns metabase.example.helper)"))]
    (testing "deleted namespaces still lead to surviving consumers"
      (is (= '#{metabase.example.helper metabase.example.consumer-test}
             (set (keys (:affected (selection/affected-namespaces base tested)))))))
    (testing "moving a namespace keeps the old and new dependency evidence"
      (is (= '#{metabase.example.moved metabase.example.helper metabase.example.consumer-test}
             (set (keys (:affected (selection/affected-namespaces base (assoc tested "test/metabase/example/moved.clj"
                                                                              "(ns metabase.example.moved)"))))))))))

(deftest ^:parallel incomplete-input-restores-original-test
  (let [fixture "test/metabase/example/fixture.clj"
        consumer "test/metabase/example/consumer_test.clj"
        base {fixture "(ns metabase.example.fixture) (def data 1)"}
        changed (assoc base fixture "(ns metabase.example.fixture) (def data 2)")]
    (testing "an unchanged consumer has an unbounded lookup"
      (let [source "(ns metabase.example.consumer-test) (defn lookup [target] (requiring-resolve target))"]
        (is (re-find #"Unresolved namespace lookup"
                     (:fallback (selection/affected-namespaces (assoc base consumer source)
                                                               (assoc changed consumer source)))))))
    (testing "an unchanged consumer does not parse"
      (let [source "(ns metabase.example.consumer-test"]
        (is (string? (:fallback (selection/affected-namespaces (assoc base consumer source)
                                                               (assoc changed consumer source)))))))
    (testing "a changed file must declare a namespace"
      (is (re-find #"Changed file has no namespace"
                   (:fallback (selection/affected-namespaces base (assoc changed consumer "(def data 2)"))))))
    (testing "a mixed change keeps the original run"
      (is (re-find #"Not a backend test source"
                   (:fallback (selection/affected-namespaces base (assoc changed "src/metabase/example.clj"
                                                                         "(ns metabase.example)"))))))))

(deftest ^:parallel classpath-lookup-predicate-test
  (let [fixture "test/metabase/example/fixture.clj"
        consumer "test/metabase/example/consumer_test.clj"
        source (fn [suffix]
                 (str "(ns metabase.example.consumer-test (:require [clojure.java.classpath :as cp] "
                      "[clojure.string :as str] [clojure.tools.namespace.find :as ns.find])) "
                      "(doseq [nom (ns.find/find-namespaces (cp/system-classpath)) "
                      ":when (str/ends-with? nom " (pr-str suffix) ")] (require nom))"))
        base {fixture "(ns metabase.example.fixture) (def data 1)", consumer (source ".fixture")}
        changed (update base fixture str "\n(def more-data 2)")]
    (testing "a bounded unchanged lookup includes the consumer"
      (is (= 'metabase.example.fixture
             (get-in (selection/affected-namespaces base changed) [:affected 'metabase.example.consumer-test :via]))))
    (testing "an unchanged lookup still reaches the consumer when its only match is deleted"
      (let [result (selection/affected-namespaces base (dissoc base fixture))]
        (is (= {'metabase.example.consumer-test {:via 'metabase.example.fixture
                                                 :path consumer, :revision "base", :line 1}}
               (:affected result)))))
    (testing "a changed predicate needs a new bound"
      (let [rewritten (str/replace (source ".other") "str/ends-with?" "unknown-predicate")]
        (is (re-find #"Unresolved namespace lookup"
                     (:fallback (selection/affected-namespaces base (assoc changed consumer rewritten)))))))
    (testing "a predicate that excludes the fixture on both sides adds no edge"
      (is (= '#{metabase.example.fixture}
             (set (keys (:affected (selection/affected-namespaces (assoc base consumer (source ".other"))
                                                                  (assoc changed consumer (source ".other")))))))))))

(deftest ^:parallel surviving-old-edge-test
  (let [fixture "test/example/fixture.clj"
        consumer "test/example/consumer.clj"
        base {fixture "(ns example.fixture)"
              consumer "(ns example.consumer (:require [example.fixture]))"}
        tested (-> base (dissoc fixture) (assoc "test/example/moved.clj" "(ns example.moved)"))]
    (is (= '#{example.consumer example.moved}
           (set (keys (:affected (selection/affected-namespaces base tested))))))))

(deftest ^:parallel bounded-namespace-lookup-test
  (let [fixture "test/example/pages/fixture_test.clj"
        consumer "test/example/consumer.clj"
        source (fn [predicate extra-call]
                 (str "(ns example.consumer (:require [clojure.string :as str])) "
                      "(defn- query-types [] (into (sorted-set) "
                      "(filter (fn [dispatch] (when-let [nom (namespace dispatch)] " predicate "))) "
                      "(keys (methods query)))) "
                      "(defn- read-query [dispatch] (let [nom (symbol (namespace dispatch))] (the-ns nom))) "
                      "(defn- check-query [dispatch] (read-query dispatch)) "
                      "(doseq [dispatch (query-types)] (check-query dispatch)) " extra-call))
        prefix "(str/starts-with? nom \"example.pages.\")"
        restricted (str "(and " prefix " (not (str/ends-with? nom \"-test\")))")
        replay (fn [predicate extra-call]
                 (let [base {fixture "(ns example.pages.fixture-test)", consumer (source predicate extra-call)}]
                   (selection/affected-namespaces base (update base fixture str " (def changed true)"))))]
    (is (= '#{example.pages.fixture-test} (set (keys (:affected (replay restricted ""))))))
    (is (= 'example.pages.fixture-test
           (get-in (replay prefix "") [:affected 'example.consumer :via])))
    (is (re-find #"Unresolved namespace lookup" (:fallback (replay "(unknown? nom)" ""))))
    (is (re-find #"Unresolved namespace lookup" (:fallback (replay restricted "(check-query (unknown-target))"))))))

(deftest ^:parallel filtered-classpath-consumers-test
  (let [fixture "test/example/fixture_test.clj"
        consumer "test/example/consumer.clj"
        source (fn [predicate]
                 (str "(ns example.consumer (:require [clojure.java.classpath :as cp] "
                      "[clojure.string :as str] [clojure.tools.namespace.find :as find])) "
                      "(let [all (find/find-namespaces (cp/system-classpath)) "
                      "      matched (filter #(" predicate ") all)] "
                      "  (apply require matched) (doall (map ns-publics matched)))"))
        replay (fn [predicate]
                 (let [base {fixture "(ns example.fixture-test)", consumer (source predicate)}]
                   (selection/affected-namespaces base (update base fixture str " (def changed true)"))))]
    (is (= '#{example.fixture-test} (set (keys (:affected (replay "str/starts-with? % \"other.\""))))))
    (is (= 'example.fixture-test
           (get-in (replay "str/starts-with? % \"example.\"") [:affected 'example.consumer :via])))
    (is (re-find #"Unresolved namespace lookup" (:fallback (replay "unknown? %"))))))

(deftest ^:parallel namespace-resolve-target-test
  (let [fixture "test/example/fixture.clj"
        consumer "test/example/consumer.clj"
        base {fixture "(ns example.fixture) (def value 1)"
              consumer "(ns example.consumer) (ns-resolve 'clojure.core 'example.fixture/value)"}
        tested (update base fixture str " (def other-value 2)")]
    (is (= 'example.fixture
           (get-in (selection/affected-namespaces base tested) [:affected 'example.consumer :via])))
    (let [source "(ns example.consumer) (defn lookup [target] (ns-resolve 'clojure.core target))"]
      (is (re-find #"Unresolved namespace lookup"
                   (:fallback (selection/affected-namespaces (assoc base consumer source)
                                                             (assoc tested consumer source))))))))

(deftest ^:parallel discovered-namespace-consumer-test
  (let [fixture "test/example/fixture.clj"
        hook ".clj-kondo/test/hooks/example_test.clj"
        ee "enterprise/backend/test/example/ee_fixture.clj"
        consumer "test/example/consumer_test.clj"
        source (fn [input]
                 (str "(ns example.consumer-test) "
                      "(deftest check-tags (doseq [the-ns " input
                      " :let [tags (keys (meta the-ns))] [_ v] (ns-interns the-ns) :when (:test (meta v))]"
                      " (is (every? keyword? tags))))"))
        base {fixture "(ns example.fixture)", hook "(ns hooks.example-test (:require [example.fixture]))"
              ee "(ns example.ee-fixture)", consumer (source "(all-ns)")}
        replay #(selection/affected-namespaces %1 (update %1 %2 str " (def data 1)"))]
    (is (= '#{example.fixture hooks.example-test example.consumer-test}
           (set (keys (:affected (replay base fixture))))))
    (is (= '#{example.ee-fixture} (set (keys (:affected (replay base ee))))))
    (let [base (assoc base hook "(ns hooks.example-test (:require [example.ee-fixture]))")]
      (is (= '#{example.ee-fixture hooks.example-test example.consumer-test}
             (set (keys (:affected (replay base ee)))))))
    (is (re-find #"Unresolved namespace lookup"
                 (:fallback (selection/affected-namespaces base (assoc base consumer (source "(unknown-input)"))))))))

(deftest ^:parallel endpoint-route-consumer-test
  (let [fixture "test/example/route_test.clj"
        helper "test/example/schema.clj"
        scanner "enterprise/backend/test/example/scan_test.clj"
        unrelated "test/example/unrelated_test.clj"
        base {fixture (str "(ns example.route-test (:require [metabase.api.macros :as api] [example.schema :as s]))\n"
                           "(api/defendpoint :post \"/\" [_ _ body :- s/request] body)")
              helper "(ns example.schema) (def request [:map {:closed true}])"
              scanner (str "(ns example.scan-test (:require [metabase.api.macros :as api]))\n"
                           "(defn schemas [] (for [n (all-ns)]\n  (api/ns-routes n)))")
              unrelated "(ns example.unrelated-test)"}
        replay #(selection/affected-namespaces base (update base %1 str/replace %2 %3))]
    (is (= {:via 'example.route-test, :path scanner, :revision "tested", :line 3}
           (get-in (replay fixture "s/request" "[:map {:closed false}]") [:affected 'example.scan-test])))
    (is (= '#{example.schema example.route-test example.scan-test}
           (set (keys (:affected (replay helper "true" "false"))))))
    (let [result (replay unrelated ")" ") (def changed true)")]
      (is (= '#{example.unrelated-test} (set (keys (:affected result))))))))

(deftest ^:parallel re-export-watch-inspection-test
  (let [fixture "test/example/fixture.clj"
        helper "test/example/helper.clj"
        source (str "(ns example.helper) "
                    "(defn- watched-source ^Var [^Var a-var] "
                    " (let [watching (fn [vars] (some (fn [v] (when-let [watch (get (.getWatches v) a-var)] "
                    "                      (when (potemkin-link? watch) v))) vars)) "
                    "       meta-ns (:ns (meta a-var))] "
                    "   (or (.get sources a-var) "
                    "       (when (instance? Namespace meta-ns) (watching (vals (ns-interns meta-ns)))) "
                    "       (when-not (identical? meta-ns (.ns a-var)) (watching (mapcat (comp vals ns-interns) (all-ns)))) "
                    "       (.get sources a-var))))")
        replay (fn [source]
                 (let [base {fixture "(ns example.fixture)", helper source}]
                   (selection/affected-namespaces base (update base fixture str " (def updated true)"))))]
    (is (= '#{example.fixture} (set (keys (:affected (replay source))))))
    (is (re-find #"Unresolved namespace lookup" (:fallback (replay (str/replace source "(all-ns)" "(unknown-input)")))))))

(deftest ^:parallel macro-proxy-registration-lookup-test
  (let [fixture "test/example/fixture.clj"
        macro-path "test/example/redefs.clj"
        source (str "(ns example.redefs) "
                    "(defn- record-targets! [env syms] "
                    " (when-not (::proxy-on-first-redef (meta *ns*)) "
                    "   (swap! compiled-targets into (keep #(let [v (try (resolve env %) (catch Exception _ nil))] "
                    "                                        (when (var? v) v))) syms))) "
                    "(defmacro with-dynamic-fn-redefs [bindings & body] "
                    " (record-targets! &env (take-nth 2 bindings)) nil)")
        replay (fn [source]
                 (let [base {fixture "(ns example.fixture)", macro-path source}]
                   (selection/affected-namespaces base (update base fixture str " (def updated true)"))))]
    (is (= '#{example.fixture} (set (keys (:affected (replay source))))))
    (is (re-find #"Unresolved namespace lookup"
                 (:fallback (replay (str source " (record-targets! nil (unknown-targets))")))))
    (is (re-find #"Unresolved namespace lookup"
                 (:fallback (replay (str/replace source "(take-nth 2 bindings)" "(unknown-input)")))))))

(deftest ^:parallel generated-proxy-targets-test
  (let [fixture "test/example/fixture.clj"
        consumer "test/example/consumer.clj"
        source (str "(ns example.consumer (:require [metabase.test.util.dynamic-redefs :as dyn])) "
                    "(defn- fresh [metadata] (doto (create-ns (gensym \"example.consumer.fresh-\")) (alter-meta! merge metadata))) "
                    "(defn- compile-targets [a-ns syms] (binding [*ns* a-ns] "
                    " (eval `(fn [] (dyn/with-dynamic-fn-redefs [~@(mapcat (fn [s] [s '(clojure.core/constantly :redef)]) syms)] nil))))) "
                    "(deftest run-targets (let [a-ns (fresh {})] (compile-targets a-ns '[example.fixture/target])))")
        replay (fn [source]
                 (let [base {fixture "(ns example.fixture)", consumer source}]
                   (selection/affected-namespaces base (update base fixture str " (def updated true)"))))]
    (is (= 'example.fixture (get-in (replay source) [:affected 'example.consumer :via])))
    (is (re-find #"Unresolved namespace lookup"
                 (:fallback (replay (str/replace source "'[example.fixture/target]" "(unknown-targets)")))))
    (is (re-find #"Unresolved namespace lookup"
                 (:fallback (replay (str/replace source "(fresh {})" "(find-ns 'example.fixture)")))))))

(deftest ^:parallel fresh-probe-eval-test
  (let [fixture "test/example/fixture.clj"
        consumer "test/example/consumer.clj"
        source (str "(ns example.consumer (:require [metabase.test :as mt] [metabase.util.malli :as mu] "
                    "[metabase.util.malli.fn :as mu.fn])) "
                    "(defn- eval-in-fresh-ns! [ns-meta forms syms] "
                    " (let [n (doto ^clojure.lang.Namespace (create-ns (symbol (mt/random-name))) (.resetMeta ns-meta))] "
                    "  (binding [*ns* n] (refer-clojure) "
                    "   (require '[metabase.util.malli :as mu] '[metabase.util.malli.fn :as mu.fn]) "
                    "   (doseq [form forms] (eval form))) "
                    "  (into {} (map (fn [sym] [sym @(ns-resolve n sym)])) syms))) "
                    "(def ^:private probes '[(defn f [] example.fixture/target)]) "
                    "(deftest run-probes (eval-in-fresh-ns! {} probes '[f]))")
        replay (fn [source]
                 (let [base {fixture "(ns example.fixture)", consumer source}]
                   (selection/affected-namespaces base (update base fixture str " (def updated true)"))))]
    (is (= 'example.fixture (get-in (replay source) [:affected 'example.consumer :via])))
    (is (re-find #"Unresolved namespace lookup"
                 (:fallback (replay (str/replace source "{} probes '[f]" "{} (unknown-input) '[f]")))))
    (is (re-find #"Unresolved namespace lookup"
                 (:fallback (replay (str/replace source "'[(defn f [] example.fixture/target)]"
                                                 "'[(defn f [] (requiring-resolve (unknown-input)))]")))))))

(deftest ^:parallel dataset-lookup-consumer-test
  (let [fixture "test/example/fixture.clj"
        consumer "test/example/consumer.clj"
        source (str "(ns example.consumer (:require [metabase.test.data.impl :as impl])) "
                    "(defn lookup [] (impl/resolve-dataset-definition *ns* 'example.fixture/target))")
        replay (fn [source]
                 (let [base {fixture "(ns example.fixture)", consumer source}]
                   (selection/affected-namespaces base (update base fixture str " (def updated true)"))))]
    (is (= 'example.fixture (get-in (replay source) [:affected 'example.consumer :via])))
    (is (re-find #"Unresolved namespace lookup"
                 (:fallback (replay (str/replace source "*ns* 'example.fixture/target" "*ns* (unknown-target)")))))
    (is (re-find #"Unresolved namespace lookup"
                 (:fallback (replay (str/replace source "(impl/resolve-dataset-definition *ns* 'example.fixture/target)"
                                                 "(apply impl/resolve-dataset-definition (unknown-input))")))))))

(deftest ^:parallel registered-driver-extension-consumer-test
  (let [fixture "test/example/extension.clj"
        other "test/example/unrelated.clj"
        consumer "test/example/consumer.clj"
        source (str "(ns example.consumer (:require [metabase.driver :as driver] [metabase.classloader.core :as loader])) "
                    "(defn- require-extensions [driver & opts] "
                    " (let [expected-ns (symbol (or (namespace driver) (str \"metabase.test.data.\" (name driver))))] "
                    "   (apply loader/require expected-ns opts))) "
                    "(defn- load-extensions [driver] "
                    " (require-extensions driver) "
                    " (doseq [parent (parents driver/hierarchy driver)] (load-extensions parent)) "
                    " (require-extensions driver :reload)) "
                    "(defn load-driver [driver] "
                    " (let [driver (driver/the-initialized-driver driver)] (load-extensions driver)))")
        registration "(ns example.extension (:require [metabase.driver :as driver])) (driver/register! ::mock)"
        base {fixture registration, consumer source, other "(ns example.unrelated)"}]
    (is (= 'example.extension
           (get-in (selection/affected-namespaces base (update base fixture str " (def updated true)"))
                   [:affected 'example.consumer :via])))
    (is (= '#{example.unrelated}
           (set (keys (:affected (selection/affected-namespaces base (update base other str " (def updated true)")))))))
    (is (re-find #"Unresolved namespace lookup"
                 (:fallback (selection/affected-namespaces base (assoc base fixture (str/replace registration "::mock" "(unknown-id)"))))))
    (is (re-find #"Unresolved namespace lookup"
                 (:fallback (selection/affected-namespaces base (assoc base consumer (str/replace source "(parents driver/hierarchy driver)" "(unknown-parents)"))))))))

(deftest ^:parallel changed-proxy-registrations-test
  (let [path "test/metabase/example/card_test.clj"
        source #(str "(ns metabase.example.card-test (:require [metabase.test :as mt])) "
                     "(defn fixture [] " %1 "(mt/with-dynamic-fn-redefs [metabase.util/" %2 " (fn [])] :ok))")]
    (doseq [prefix ["" "#"]]
      (is (re-find #"Changed global proxy registrations"
                   (:fallback (selection/affected-namespaces {path (source prefix "before")}
                                                             {path (source prefix "after")})))))))

(deftest ^:parallel global-test-setup-fallback-test
  (let [test-path "test/example/consumer_test.clj"
        test-source "(ns example.consumer-test) (clojure.test/deftest observes-setup (clojure.test/is true))"
        base {test-path test-source
              "test/metabase/test.clj" "(ns metabase.test (:require [example.helper])) (alter-var-root #'clojure.test/test-var identity)"
              "test/metabase/test/redefs.clj" "(ns metabase.test.redefs) (alter-var-root #'clojure.core/with-redefs-fn identity)"
              "test/example/helper.clj" "(ns example.helper)"}]
    (doseq [path (remove #{test-path} (keys base))]
      (testing path
        (is (re-find #"global test initialization"
                     (:fallback (selection/affected-namespaces base (update base path str " (def changed true)")))))))
    (is (= '#{example.consumer-test}
           (set (keys (:affected (selection/affected-namespaces base (update base test-path str "\n;; unrelated")))))))))

(deftest ^:parallel load-time-registrations-fallback-test
  (let [path "test/example/registration.clj"
        consumer "test/example/consumer_test.clj"
        proxy "(defmacro with-parity [& body] `(mt/with-dynamic-fn-redefs [example.fixture/before identity] ~@body))"
        setting "(defsetting test-setting :type :boolean :default false)"
        derive "(events/derive! ::before :metabase/event)"
        prefer "(m/prefer-method! #'auth/authenticate :before :oidc)"
        base {path (str "(ns example.registration (:require [metabase.test :as mt] [metabase.settings.models.setting :refer [defsetting]] "
                        "[metabase.events.core :as events] [methodical.core :as m] [metabase.auth-identity.core :as auth])) "
                        proxy " " setting " " derive " " prefer)
              consumer "(ns example.consumer-test (:require [metabase.settings.models.setting :as setting])) (defn registered [] (setting/all-settings))"}]
    (doseq [[original replacement reason] [[proxy (str/replace proxy "fixture/before" "fixture/after") #"global proxy registrations"]
                                           [setting (str/replace setting "false" "true") #"global registrations"]
                                           [derive (str/replace derive "before" "after") #"global registrations"]
                                           [prefer (str/replace prefer "before" "after") #"global registrations"]]]
      (is (re-find reason (:fallback (selection/affected-namespaces base (update base path str/replace original replacement))))))
    (is (= '#{example.registration}
           (set (keys (:affected (selection/affected-namespaces base (update base path str "\n(defn unrelated [] true)")))))))))
