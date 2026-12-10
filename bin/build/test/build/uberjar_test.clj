(ns build.uberjar-test
  (:require
   [build.uberjar :as uberjar]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing]]
   [clojure.tools.namespace.dependency :as ns.deps]
   [clojure.tools.namespace.find :as ns.find]
   [clojure.tools.namespace.parse :as ns.parse]))

(set! *warn-on-reflection* true)

(def ^:private basis
  "EE basis — includes all drivers, which is where the worst conflicts live."
  (delay (#'uberjar/create-basis :ee)))

(defn- conflicting-prefixes
  "Return Java package paths that have class file conflicts.
   e.g. `com/google/gson/Gson.class` → `com/google/gson`"
  [conflicts]
  (into #{}
        (keep (fn [{:keys [path]}]
                (let [last-slash (.lastIndexOf ^String path "/")]
                  (when (pos? last-slash)
                    (subs path 0 last-slash)))))
        conflicts))

;; Known conflicting packages. The test asserts on *package prefix* (stable) rather than
;; *lib* (order-dependent — the conflict handler only sees the second writer).
;; As we fix these, remove entries — the goal is to shrink this to #{}.
(def ^:private known-conflicting-prefixes
  '#{"com/microsoft/schemas"        ;; poi-ooxml vs poi-ooxml-lite — same version, XML schema overlap
     "org/openxmlformats/schemas"   ;; poi-ooxml vs poi-ooxml-lite — same version
     "org/apache/poi/schemas"       ;; poi-ooxml vs poi-ooxml-lite — same version
     "org/w3/x2000"                 ;; poi-ooxml vs poi-ooxml-lite — XML digital signature schemas
     "org/etsi/uri"                 ;; poi-ooxml vs poi-ooxml-lite — digital signature schemas
     "jakarta/servlet"              ;; jetty-servlet vs jakarta.servlet-api — same API version
     "javax/annotation"             ;; jsr250-api vs jsr305 — annotation-only JARs
     "net/jcip/annotations"         ;; jcip-annotations vs stephenc jcip-annotations — same lib, two Maven coords
     "io/netty/buffer"              ;; databricks-jdbc-thin bundles custom Arrow netty buffers
     "org/apache/calcite/avatica"   ;; avatica vs avatica-core — Hive transitive dep
     ;; org/slf4j — handled by slf4j-conflict-handler (prefers org.slf4j/slf4j-api)
     "org/apache/hadoop"            ;; hadoop-common single-class overlap
     "org/apache/hive"})            ;; hive-common single-class overlap

(defn- prefix-matches?
  "True if `prefix` equals or is under any of the known prefixes."
  [prefix]
  (some (fn [known]
          (or (= prefix known)
              (.startsWith ^String prefix (str known "/"))))
        known-conflicting-prefixes))

(deftest class-file-conflicts-test
  (testing "No unexpected class file conflicts in the EE uberjar"
    ;; Builds an uberjar without AOT or resources, which takes a few seconds
    (let [conflicts    (uberjar/detect-class-conflicts @basis)
          prefixes     (conflicting-prefixes conflicts)
          unexpected   (sort (remove prefix-matches? prefixes))]
      (is (empty? unexpected)
          (str "Unexpected class file conflicts in packages:\n"
               (pr-str unexpected)
               "\nIf benign, add to known-conflicting-prefixes with a comment. "
               "If dangerous, add a conflict handler in build.uberjar.")))))

(deftest topo-sort-ns-decls-test
  (testing "matches `ns.deps/depend` + `ns.deps/topo-sort` order exactly"
    (let [decls      '[(ns app.top (:require [app.mid] [clojure.string]))
                       (ns app.mid (:require [app.base]))
                       (ns app.base (:require [some.external.lib]))
                       (ns app.orphan)]
          slow-graph (reduce (fn [g decl]
                               (let [n (ns.parse/name-from-ns-decl decl)]
                                 (reduce #(ns.deps/depend %1 n %2) g (ns.parse/deps-from-ns-decl decl))))
                             (ns.deps/graph)
                             decls)
          expected   (ns.deps/topo-sort slow-graph)
          actual     (#'uberjar/topo-sort-ns-decls decls)]
      (is (= expected actual))))
  (testing "circular dependencies throw"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Circular dependency"
         (#'uberjar/topo-sort-ns-decls '[(ns app.a (:require [app.b]))
                                         (ns app.b (:require [app.a]))])))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Circular dependency"
         (#'uberjar/topo-sort-ns-decls '[(ns app.self (:require [app.self]))]))))
  (testing "EE repo namespaces are sorted with every local dependency before its dependent"
    (let [paths    (#'uberjar/all-paths @basis)
          ns-decls (into [] (comp (map io/file) (mapcat ns.find/find-ns-decls-in-dir)) paths)
          sorted   (#'uberjar/metabase-namespaces-in-topo-order @basis)
          pos      (zipmap sorted (range))
          ns-set   (set (map ns.parse/name-from-ns-decl ns-decls))]
      (is (every? #(contains? pos %) ns-set))
      (is (empty? (for [decl ns-decls
                        :let [ns-sym (ns.parse/name-from-ns-decl decl)]
                        dep  (ns.parse/deps-from-ns-decl decl)
                        :when (and (contains? ns-set dep)
                                   (>= (pos dep) (pos ns-sym)))]
                    [ns-sym dep]))))))

(deftest assert-cached-classes-test
  (testing "fails loudly when required sentinel classes are missing"
    (let [tmp-path (java.nio.file.Files/createTempDirectory
                    "uberjar-classes-test"
                    (make-array java.nio.file.attribute.FileAttribute 0))
          tmp-dir  (str tmp-path)]
      (try
        (with-redefs [uberjar/class-dir tmp-dir]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"bootstrap__init\.class"
                                (#'uberjar/assert-cached-classes! :oss)))
          (let [bootstrap (io/file tmp-dir "metabase" "core" "bootstrap__init.class")]
            (io/make-parents bootstrap)
            (spit bootstrap "")
            (is (nil? (#'uberjar/assert-cached-classes! :oss)))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"dummy_namespace__init\.class"
                                  (#'uberjar/assert-cached-classes! :ee)))
            (let [ee-sentinel (io/file tmp-dir "metabase_enterprise" "core" "dummy_namespace__init.class")]
              (io/make-parents ee-sentinel)
              (spit ee-sentinel "")
              (is (string? (#'uberjar/assert-cached-classes! :ee))))))
        (finally
          (run! io/delete-file (reverse (file-seq (.toFile tmp-path)))))))))
