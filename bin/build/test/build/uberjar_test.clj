(ns build.uberjar-test
  (:require
   [build.uberjar :as uberjar]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [clojure.tools.build.api :as b]
   [clojure.tools.namespace.dependency :as ns.deps]
   [clojure.tools.namespace.parse :as ns.parse])
  (:import
   (java.io File)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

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

(defn- slow-dependencies-graph [ns-decls]
  (reduce (fn [graph ns-decl]
            (let [ns-symbol (ns.parse/name-from-ns-decl ns-decl)]
              (reduce (fn [g dep] (ns.deps/depend g ns-symbol dep))
                      graph
                      (ns.parse/deps-from-ns-decl ns-decl))))
          (ns.deps/graph)
          ns-decls))

(deftest ^:parallel dependencies-graph-and-topo-sort-test
  (let [ns-decls ['(ns a.orphan)
                  '(ns b.base (:require [clojure.string :as str]))
                  '(ns c.mid-1 (:require [b.base]))
                  '(ns c.mid-2 (:require [b.base]))
                  '(ns d.top (:require [c.mid-1] [c.mid-2]))]]
    (testing "produces the exact same dependency graph as edge-by-edge ns.deps/depend"
      (is (= (slow-dependencies-graph ns-decls)
             (#'uberjar/dependencies-graph ns-decls))))
    (testing "returns orphans and topologically ordered namespaces"
      (let [ordered (vec (#'uberjar/topo-sorted-namespaces ns-decls))
            pos     (zipmap ordered (range))]
        (is (= (count ns-decls) (count ordered)))
        (is (= #{'a.orphan 'b.base 'c.mid-1 'c.mid-2 'd.top} (set ordered)))
        (is (< (pos 'b.base) (pos 'c.mid-1)))
        (is (< (pos 'b.base) (pos 'c.mid-2)))
        (is (< (pos 'c.mid-1) (pos 'd.top)))
        (is (< (pos 'c.mid-2) (pos 'd.top))))))
  (testing "rejects self-cycles and multi-node cycles"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Circular dependency"
                          (#'uberjar/topo-sorted-namespaces ['(ns self.loop (:require [self.loop]))])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Circular dependency"
                          (#'uberjar/topo-sorted-namespaces ['(ns ok.ns (:require [clojure.string]))
                                                             '(ns cyc.a (:require [cyc.b]))
                                                             '(ns cyc.b (:require [cyc.c]))
                                                             '(ns cyc.c (:require [cyc.a]))])))))

(deftest compile-clj-direct-test
  (let [^File root (.toFile (Files/createTempDirectory "uberjar-compile-test-" (make-array FileAttribute 0)))
        src-dir    (doto (io/file root "src") .mkdirs)
        class-dir  (io/file root "classes")
        out-file   (io/file root "compile.out.log")
        err-file   (io/file root "compile.err.log")]
    (try
      (spit (doto (io/file src-dir "sample" "dep.clj") io/make-parents)
            "(ns sample.dep)\n(defn greeting [] \"hi\")\n")
      (spit (doto (io/file src-dir "sample" "main.clj") io/make-parents)
            "(ns sample.main (:require [sample.dep :as dep]))\n(println \"COMPILED:\" (dep/greeting))\n")
      (let [test-basis (binding [b/*project-root* (.getAbsolutePath root)]
                         (b/create-basis {:project {:paths ["src"]
                                                    :deps  {'org.clojure/clojure {:mvn/version (clojure-version)}}}}))]
        (testing "compiles namespaces directly into class-dir and writes child output to out-file"
          (binding [b/*project-root* (.getAbsolutePath root)]
            (#'uberjar/compile-clj-direct! {:basis      test-basis
                                            :class-dir  (.getAbsolutePath class-dir)
                                            :ns-compile '[sample.dep sample.main]
                                            :out-file   (.getAbsolutePath out-file)
                                            :err-file   (.getAbsolutePath err-file)}))
          (is (.isFile (io/file class-dir "sample" "dep__init.class")))
          (is (.isFile (io/file class-dir "sample" "main__init.class")))
          (is (str/includes? (slurp out-file) "COMPILED: hi")))
        (testing "throws on compilation failure and writes diagnostics to err-file"
          (spit (doto (io/file src-dir "sample" "broken.clj") io/make-parents)
                "(ns sample.broken)\n(def x (no-such-fn 1))\n")
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Clojure compilation failed"
                                (binding [b/*project-root* (.getAbsolutePath root)]
                                  (#'uberjar/compile-clj-direct! {:basis      test-basis
                                                                  :class-dir  (.getAbsolutePath class-dir)
                                                                  :ns-compile '[sample.broken]
                                                                  :out-file   (.getAbsolutePath out-file)
                                                                  :err-file   (.getAbsolutePath err-file)}))))
          (is (str/includes? (slurp err-file) "no-such-fn"))))
      (finally
        (b/delete {:path (.getPath root)})))))
