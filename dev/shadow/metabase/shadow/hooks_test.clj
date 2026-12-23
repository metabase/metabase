(ns metabase.shadow.hooks-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing]]
   [metabase.shadow.hooks :as hooks])
  (:import
   (java.io File)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(set! *warn-on-reflection* true)

(defn- delete-recursively! [^File f]
  (when (.exists f)
    (when (.isDirectory f)
      (doseq [child (.listFiles f)]
        (delete-recursively! child)))
    (.delete f)))

(defn- temp-dir ^File []
  (.toFile (Files/createTempDirectory "shadow-hooks-test" (make-array FileAttribute 0))))

(deftest entry-dts-content-test
  (let [cenv {:cljs.analyzer/namespaces
              {'demo.ns
               {:defs {'foo-bar {:name 'foo-bar, :fn-var true, :line 10, :meta {:export true}}
                       'my-val  {:name 'my-val, :fn-var false, :line 20, :meta {:export true}}
                       'custom  {:name 'custom, :fn-var true, :line 30, :meta {:export-as "customName"}}
                       'sym-as  {:name 'sym-as, :fn-var false, :line 35, :meta {:export-as 'symExport}}
                       'kw-res  {:name 'kw-res, :fn-var true, :line 40, :meta {:export-as "delete"}}
                       'priv    {:name 'priv, :fn-var true, :line 50, :meta {}}}}
               'empty.ns
               {:defs {}}}}]
    (testing "emits any-typed declarations for exports, :export-as, munged names, and reserved words"
      (is (= (str "export declare const foo_bar: any;\n"
                  "export declare const my_val: any;\n"
                  "export declare const customName: any;\n"
                  "export declare const symExport: any;\n"
                  "declare const _cljs_export_4: any;\n"
                  "export { _cljs_export_4 as \"delete\" };\n")
             (#'hooks/entry-dts-content cenv 'demo.ns))))
    (testing "emits `export {};` for namespaces with no exported vars"
      (is (= "export {};\n"
             (#'hooks/entry-dts-content cenv 'empty.ns))))))

(deftest emit-entry-dts-test
  (let [base-state {:compiler-env         {:cljs.analyzer/namespaces
                                           {'demo.core {:defs {'run-fn {:name 'run-fn, :line 1, :meta {:export true}}}}
                                            'demo.dev  {:defs {}}}}
                    :sources              {:a {:ns 'demo.core, :output-name "demo.core.js"}
                                           :b {:ns 'demo.dev, :output-name "demo.dev.js"}}
                    :shadow.build/config  {:target :npm-module, :entries ['demo.core 'demo.dev]}}]
    (testing "writes .d.ts files alongside entry outputs in :release :npm-module builds"
      (let [out-dir (temp-dir)]
        (try
          (let [state (assoc base-state
                             :shadow.build/mode :release
                             :build-options     {:output-dir out-dir})]
            (is (= state (hooks/emit-entry-dts state)))
            (is (= "export declare const run_fn: any;\n"
                   (slurp (io/file out-dir "demo.core.d.ts"))))
            (is (= "export {};\n"
                   (slurp (io/file out-dir "demo.dev.d.ts")))))
          (finally
            (delete-recursively! out-dir)))))
    (testing "is a no-op in :dev builds"
      (let [out-dir (temp-dir)]
        (try
          (let [state (assoc base-state
                             :shadow.build/mode :dev
                             :build-options     {:output-dir out-dir})]
            (is (= state (hooks/emit-entry-dts state)))
            (is (not (.exists (io/file out-dir "demo.core.d.ts"))))
            (is (not (.exists (io/file out-dir "demo.dev.d.ts")))))
          (finally
            (delete-recursively! out-dir)))))))
