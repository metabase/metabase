(ns metabase.test.test-runner-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojure.tools.namespace.find :as ns.find]
   [metabase.test-runner :as test-runner]
   [rewrite-clj.node :as n]
   [rewrite-clj.parser :as r.parser])
  (:import
   (java.io File)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(set! *warn-on-reflection* true)

(defn- delete-temp-tree
  [^File root]
  (when (.exists root)
    (doseq [^File f (reverse (file-seq root))]
      (.delete f))))

(defn- call-with-temp-dir
  [prefix f]
  (let [dir (.toFile (Files/createTempDirectory prefix (make-array FileAttribute 0)))]
    (try
      (f dir)
      (finally
        (delete-temp-tree dir)))))

(defn- temp-file
  ^File [^File dir rel-path content]
  (let [f (io/file dir rel-path)]
    (.mkdirs (.getParentFile f))
    (spit f content)
    f))

(defn- found-test-symbols
  [options]
  (into #{} (map symbol) (test-runner/find-tests options)))

(deftest ^:parallel skip-tests-file-test
  (testing "names in :skip-tests-file join the ignored vars, and the option itself is not passed on"
    (let [file (doto (File/createTempFile "skip-tests" ".txt") .deleteOnExit)]
      (spit file "metabase.a-test/alpha-test\n\n  metabase.b-test/beta->gamma-test  \n")
      (is (=? {:ignored         {:vars #{"metabase.a-test/alpha-test"
                                         "metabase.b-test/beta->gamma-test"
                                         "metabase.c-test/kept-test"}}
               :skip-tests-file (symbol "nil #_\"key is not present.\"")}
              (test-runner/parse-options {:ignored         {:vars #{"metabase.c-test/kept-test"}}
                                          :skip-tests-file (str file)}))))))

(def ^:private ci-only-tags
  "The tags that CI jobs give to `:only-tags`."
  [:mb/app-db-migrations-test :mb/driver-tests :mb/transforms-python-test :mb/upload-tests])

(def ^:private ci-only-tags-set
  (set ci-only-tags))

(def ^:private ci-tag-names
  (set (map name ci-only-tags)))

(deftest ^:parallel may-have-only-tags?-test
  (let [file (doto (File/createTempFile "tagged" ".clj") .deleteOnExit)]
    (spit file "(ns a-test)\n\n(deftest ^:mb/driver-tests b-test)\n")
    (is (test-runner/may-have-only-tags? file [:mb/driver-tests]))
    (is (not (test-runner/may-have-only-tags? file [:mb/driver-tests :mb/transforms-python-test :mb/upload-tests])))))

(deftest find-tests-only-directory-prefilters-only-tags-test
  (call-with-temp-dir
   "test-runner-only-tags"
   (fn [root]
     (let [expected-test 'metabase.app-db.force-migration-test/force-migration-test
           dir           (io/file root "standard")
           non-test-dir  (io/file root "non_test_suffix")]
       (temp-file dir "tagged_test.clj"
                  "(ns ^:mb/app-db-migrations-test metabase.app-db.force-migration-test)\n")
       (temp-file dir "untagged_test.clj"
                  "(ns metabase.not-on-classpath-untagged-test)\n")
       (temp-file non-test-dir "schema_migrations_test/impl.clj"
                  "(ns ^:mb/app-db-migrations-test metabase.app-db.force-migration-test)\n")
       (temp-file non-test-dir "helper/impl.clj"
                  "(ns metabase.not-on-classpath-untagged-helper)\n")
       (testing "control: without :only-tags, an untagged namespace in :only directory is loaded"
         (is (thrown? java.io.FileNotFoundException
                      (doall (test-runner/find-tests {:only (str dir)})))))
       (testing ":only directory string skips files lacking the text of :only-tags and returns matching test vars"
         (is (= #{expected-test}
                (found-test-symbols {:only      (str dir)
                                     :only-tags [:mb/app-db-migrations-test]}))))
       (testing ":only java.io.File directory skips files lacking the text of :only-tags"
         (is (= #{expected-test}
                (found-test-symbols {:only      dir
                                     :only-tags [:mb/app-db-migrations-test]}))))
       (testing ":only collection of directories skips files lacking the text of :only-tags"
         (is (= #{expected-test}
                (found-test-symbols {:only      [(str dir)]
                                     :only-tags [:mb/app-db-migrations-test]}))))
       (testing ":only directory skips files that only contain a subset of multiple :only-tags"
         (is (empty? (test-runner/find-tests {:only      (str dir)
                                              :only-tags [:mb/app-db-migrations-test :mb/upload-tests]}))))
       (testing "non-_test.clj files are discovered when tagged and skipped when untagged"
         (is (thrown? java.io.FileNotFoundException
                      (doall (test-runner/find-tests {:only (str non-test-dir)}))))
         (is (= #{expected-test}
                (found-test-symbols {:only      (str non-test-dir)
                                     :only-tags [:mb/app-db-migrations-test]}))))))))

(deftest find-tests-single-file-bypasses-tag-text-prefilter-and-respects-filters-test
  (call-with-temp-dir
   "test-runner-single-file"
   (fn [root]
     (let [expected-test        'metabase.app-db.force-migration-test/force-migration-test
           excluded-dir         (io/file root "src")
           sibling-dir          (io/file root "src_extra")
           macro-tagged-file    (temp-file sibling-dir "macro_tagged_test.clj"
                                           "(ns metabase.app-db.force-migration-test)\n")
           untagged-real-file   (temp-file sibling-dir "untagged_real_test.clj"
                                           "(ns metabase.test.test-runner-test)\n")
           excluded-single-file (temp-file
                                 excluded-dir "excluded_single_test.clj"
                                 "(ns ^:mb/app-db-migrations-test metabase.not-on-classpath-excluded-single-test)\n")
           non-matching-ns-file (temp-file sibling-dir "other_ns_test.clj"
                                           "(ns other.not-on-classpath-test)\n")]
       (testing "control: directory mode skips a file lacking literal tag text"
         (is (empty? (test-runner/find-tests {:only                (str sibling-dir)
                                              :only-tags           [:mb/app-db-migrations-test]
                                              :exclude-directories [(str excluded-dir)]}))))
       (testing "explicit single file with :only-tags bypasses text pre-filtering so macro-tagged tests still run"
         (is (= #{expected-test}
                (found-test-symbols {:only                (str macro-tagged-file)
                                     :only-tags           [:mb/app-db-migrations-test]
                                     :exclude-directories [(str excluded-dir)]}))))
       (testing "explicit single file still applies real Hawk :only-tags metadata filtering"
         (is (empty? (test-runner/find-tests {:only                (str untagged-real-file)
                                              :only-tags           [:mb/app-db-migrations-test]
                                              :exclude-directories [(str excluded-dir)]}))))
       (testing "explicit single file inside an excluded directory is excluded (including unnormalized paths)"
         (is (empty? (test-runner/find-tests {:only                (str excluded-single-file)
                                              :exclude-directories [(str excluded-dir)]})))
         (is (empty? (test-runner/find-tests {:only                (str excluded-dir "/./excluded_single_test.clj")
                                              :exclude-directories [(str excluded-dir)]})))
         (is (empty? (test-runner/find-tests {:only                (str sibling-dir "/../src/excluded_single_test.clj")
                                              :exclude-directories [(str excluded-dir)]}))))
       (testing "explicit single file respects :namespace-pattern"
         (is (empty? (test-runner/find-tests {:only                (str non-matching-ns-file)
                                              :exclude-directories [(str excluded-dir)]})))
         (is (empty? (test-runner/find-tests {:only                (str macro-tagged-file)
                                              :namespace-pattern   #"^metabase\.other\..*"
                                              :exclude-directories [(str excluded-dir)]})))
         (testing "control: matching :namespace-pattern loads the single file"
           (is (= #{expected-test}
                  (found-test-symbols {:only                (str macro-tagged-file)
                                       :only-tags           [:mb/app-db-migrations-test]
                                       :namespace-pattern   #"^metabase\.app-db\..*"
                                       :exclude-directories [(str excluded-dir)]})))))))))

(deftest find-tests-excluded-directory-boundaries-and-normalization-test
  (call-with-temp-dir
   "test-runner-excluded-dirs"
   (fn [root]
     (let [expected-test   'metabase.app-db.force-migration-test/force-migration-test
           excluded-dir    (io/file root "src")
           sibling-dir     (io/file root "src_extra")
           gitlibs-dir     (io/file root ".gitlibs/libs/some-lib/test")
           not-gitlibs-dir (io/file root ".gitlibs/libs_extra/test")]
       (temp-file excluded-dir "excluded_test.clj"
                  "(ns ^:mb/app-db-migrations-test metabase.not-on-classpath-in-excluded-dir-test)\n")
       (temp-file gitlibs-dir "gitlibs_test.clj"
                  "(ns ^:mb/app-db-migrations-test metabase.not-on-classpath-in-gitlibs-test)\n")
       (temp-file sibling-dir "sibling_test.clj"
                  "(ns ^:mb/app-db-migrations-test metabase.app-db.force-migration-test)\n")
       (temp-file not-gitlibs-dir "libs_extra_test.clj"
                  "(ns ^:mb/app-db-migrations-test metabase.app-db.force-migration-test)\n")
       (testing "excluded directory is skipped with exact, trailing-dot, and parent-segment paths"
         (doseq [target [(str excluded-dir)
                         (str excluded-dir "/.")
                         (str sibling-dir "/../src")]]
           (testing target
             (is (empty? (test-runner/find-tests {:only                target
                                                  :exclude-directories [(str excluded-dir)]})))
             (is (empty? (test-runner/find-tests {:only                target
                                                  :only-tags           [:mb/app-db-migrations-test]
                                                  :exclude-directories [(str excluded-dir)]}))))))
       (testing "sibling directory sharing a string prefix (src_extra vs src) is not excluded"
         (is (= #{expected-test}
                (found-test-symbols {:only                (str sibling-dir)
                                     :exclude-directories [(str excluded-dir)]})))
         (is (= #{expected-test}
                (found-test-symbols {:only                (str sibling-dir)
                                     :only-tags           [:mb/app-db-migrations-test]
                                     :exclude-directories [(str excluded-dir)]}))))
       (testing "scanning a parent directory skips nested excluded subdirectories while discovering siblings"
         (is (= #{expected-test}
                (found-test-symbols {:only                (str root)
                                     :exclude-directories [(str excluded-dir)
                                                           (str not-gitlibs-dir)]})))
         (is (= #{expected-test}
                (found-test-symbols {:only                (str root)
                                     :only-tags           [:mb/app-db-migrations-test]
                                     :exclude-directories [(str excluded-dir)
                                                           (str not-gitlibs-dir)]}))))
       (testing ".gitlibs/libs is excluded while .gitlibs/libs_extra is not excluded"
         (is (empty? (test-runner/find-tests {:only                (str gitlibs-dir)
                                              :exclude-directories []})))
         (is (= #{expected-test}
                (found-test-symbols {:only                (str not-gitlibs-dir)
                                     :exclude-directories []}))))
       (testing "default relative :exclude-directories excludes ./test_config and absolute test_config paths"
         (doseq [target ["./test_config"
                         (.getAbsolutePath (io/file "test_config"))]]
           (testing target
             (let [out (with-out-str
                         (is (empty? (test-runner/find-tests {:only target}))))]
               (is (re-find #"(?m)^Excluding directory " out))
               (is (not (re-find #"(?m)^Looking for test namespaces in directory " out)))))))))))

(deftest find-tests-directory-discovery-prints-via-println-test
  (call-with-temp-dir
   "test-runner-stdout"
   (fn [root]
     (let [excluded-dir (io/file root "excluded")
           included-dir (io/file root "included")
           gitlibs-dir  (io/file root ".gitlibs/libs/foo/test")]
       (.mkdirs excluded-dir)
       (.mkdirs included-dir)
       (.mkdirs gitlibs-dir)
       (testing "excluded directory prints a bare 'Excluding directory' line to stdout for bin/test-agent filtering"
         (let [out (with-out-str
                     (test-runner/find-tests {:only                (str excluded-dir)
                                              :exclude-directories [(str excluded-dir)]}))]
           (is (re-find #"(?m)^Excluding directory " out))))
       (testing "included directory prints a bare 'Looking for test namespaces in directory' line to stdout"
         (let [out (with-out-str
                     (test-runner/find-tests {:only                (str included-dir)
                                              :exclude-directories [(str excluded-dir)]}))]
           (is (re-find #"(?m)^Looking for test namespaces in directory " out))))
       (testing ".gitlibs/libs is excluded silently without printing 'Excluding directory'"
         (let [out (with-out-str
                     (test-runner/find-tests {:only                (str gitlibs-dir)
                                              :exclude-directories []}))]
           (is (not (re-find #"(?m)^Excluding directory " out)))
           (is (not (re-find #"(?m)^Looking for test namespaces in directory " out)))))))))

(defn- ignored-node?
  [node]
  (or (n/whitespace-or-comment? node)
      (= (n/tag node) :uneval)))

(defn- significant-children
  [node]
  (remove ignored-node? (n/children node)))

(defn- safe-sexpr
  [node]
  (try (n/sexpr node)
       (catch Exception _ nil)))

(defn- token-string
  [node]
  (when (and node (= (n/tag node) :token))
    (n/string node)))

(defn- comment-form?
  [node]
  (and (= (n/tag node) :list)
       (= "comment" (token-string (first (significant-children node))))))

(defn- namespaced-map-ci-tags
  [node]
  (let [[qualifier-node map-node] (significant-children node)]
    (when (and qualifier-node
               map-node
               (= (n/tag qualifier-node) :map-qualifier)
               (= (n/string qualifier-node) ":mb")
               (= (n/tag map-node) :map))
      (for [k     (take-nth 2 (significant-children map-node))
            :let  [v (safe-sexpr k)]
            :when (and (keyword? v) (nil? (namespace v)))
            :let  [qualified (keyword "mb" (name v))]
            :when (ci-only-tags-set qualified)]
        qualified))))

(defn- keyword-call-ci-tags
  [node children]
  (when (and (= (n/tag node) :list)
             (#{"keyword" "clojure.core/keyword"} (token-string (first children)))
             (= 3 (count children)))
    (let [ns-arg   (safe-sexpr (second children))
          name-arg (safe-sexpr (nth children 2))]
      (when (and (= ns-arg "mb") (string? name-arg))
        (when-let [tag (ci-only-tags-set (keyword "mb" name-arg))]
          [tag])))))

(defn- node-ci-tags
  "All [[ci-only-tags]] referenced in non-comment AST `node`, including `#:mb{...}` maps and `(keyword \"mb\" ...)`."
  [node]
  (when-not (or (ignored-node? node) (comment-form? node))
    (case (n/tag node)
      :token
      (when-let [tag (ci-only-tags-set (safe-sexpr node))]
        [tag])
      :namespaced-map
      (let [[_ map-node] (significant-children node)]
        (concat (namespaced-map-ci-tags node)
                (when map-node (node-ci-tags map-node))))
      (when (n/inner? node)
        (let [children (significant-children node)]
          (concat (keyword-call-ci-tags node children)
                  (mapcat node-ci-tags children)))))))

(defn- dynamic-tag-introducing-forms
  "Find `defmacro` or `alter-meta!` forms inside `node` that reference any tag in [[ci-only-tags]]."
  [node]
  (when (and (not (ignored-node? node))
             (not (comment-form? node))
             (n/inner? node))
    (let [children (significant-children node)
          head-str (when (= (n/tag node) :list) (token-string (first children)))]
      (if (#{"defmacro" "clojure.core/defmacro" "alter-meta!" "clojure.core/alter-meta!"} head-str)
        (let [tags (into [] (distinct) (node-ci-tags node))]
          (when (seq tags)
            [{:form head-str, :tags tags}]))
        (mapcat dynamic-tag-introducing-forms children)))))

(defn- self-test-file?
  [^File file]
  (str/ends-with? (str/replace (.getPath file) "\\" "/")
                  "metabase/test/test_runner_test.clj"))

(defn- file-ci-tag-report
  [^File file]
  (let [text (slurp file)]
    (when (some #(str/includes? text %) ci-tag-names)
      (let [tree      (r.parser/parse-string-all text)
            tags      (into [] (distinct) (node-ci-tags tree))
            missing   (into [] (remove #(test-runner/text-has-only-tags? text [%])) tags)
            dyn-forms (vec (dynamic-tag-introducing-forms tree))]
        {:file       file
         :tags       tags
         :missing    missing
         :dyn-forms  dyn-forms
         :self-file? (self-test-file? file)}))))

(defn- record-file-report
  [acc {:keys [file tags missing dyn-forms self-file?]}]
  (cond-> acc
    (not self-file?)
    (update :tag-counts #(reduce (fn [m tag] (update m tag (fnil inc 0))) % tags))
    (seq missing)
    (update :violations conj {:file (str file), :reason :missing-tag-text, :tags missing})
    (seq dyn-forms)
    (update :violations conj {:file (str file), :reason :dynamic-tag-form, :forms dyn-forms})))

(defn- scan-files-for-ci-tag-violations
  "Scan Clojure source `files` and return `{:tag-counts {...} :violations [...]}`. Reports any file that references a
  tag in [[ci-only-tags]] without containing its literal text, or defines a `defmacro` or `alter-meta!` referencing
  one."
  [files]
  (reduce (fn [acc file]
            (if-let [report (file-ci-tag-report file)]
              (record-file-report acc report)
              acc))
          {:tag-counts {}, :violations []}
          files))

(defn- repo-test-directories
  []
  (let [drivers-dir (io/file "modules/drivers")]
    (filter #(.isDirectory ^File %)
            (concat [(io/file "test")
                     (io/file "enterprise/backend/test")]
                    (when (.isDirectory drivers-dir)
                      (for [^File d (.listFiles drivers-dir)
                            :when   (.isDirectory d)]
                        (io/file d "test")))))))

(deftest ^:parallel scan-files-for-ci-tag-violations-test
  (call-with-temp-dir
   "test-runner-tag-guard"
   (fn [dir]
     (let [valid-file        (temp-file
                              dir "valid_test.clj"
                              (str "(ns ^:mb/app-db-migrations-test metabase.valid-test)\n"
                                   "(deftest ^:mb/driver-tests a-test)\n"))
           comment-only-file (temp-file
                              dir "comment_only_test.clj"
                              (str "(ns metabase.comment-only-test)\n"
                                   "(comment (defmacro bad [n] `(deftest ^:mb/driver-tests ~n)))\n"
                                   "#_(alter-meta! *ns* assoc :mb/upload-tests true)\n"))
           ns-map-file       (temp-file
                              dir "ns_map_test.clj"
                              "(ns ^#:mb{:app-db-migrations-test true} metabase.ns-map-test)\n")
           kw-call-file      (temp-file
                              dir "kw_call_test.clj"
                              "(ns metabase.kw-call-test)\n(def k (keyword \"mb\" \"upload-tests\"))\n")
           macro-file        (temp-file
                              dir "macro_helper.clj"
                              (str "(ns metabase.macro-helper)\n"
                                   "(defmacro def-mig-test [n & body]\n"
                                   "  `(deftest ^:mb/app-db-migrations-test ~n ~@body))\n"))
           alter-meta-file   (temp-file
                              dir "alter_meta_helper.clj"
                              (str "(ns metabase.alter-meta-helper)\n"
                                   "(defn tag-ns! [] (alter-meta! *ns* assoc :mb/driver-tests true))\n"))
           uneval-ns-map     (temp-file
                              dir "uneval_ns_map_test.clj"
                              "(ns ^#:mb{#_:x :driver-tests true} metabase.uneval-ns-map-test)\n")
           uneval-kw-call    (temp-file
                              dir "uneval_kw_call_test.clj"
                              "(ns metabase.uneval-kw-call-test)\n(def k (#_x keyword \"mb\" \"upload-tests\"))\n")]
       (testing "positive control: literal CI tags and commented-out forms pass with zero violations"
         (is (= {:tag-counts {:mb/app-db-migrations-test 1, :mb/driver-tests 1}
                 :violations []}
                (scan-files-for-ci-tag-violations [valid-file comment-only-file]))))
       (testing "catches namespaced-map metadata (^#:mb{...}) lacking literal tag text"
         (is (=? {:violations [{:file   (str ns-map-file)
                                :reason :missing-tag-text
                                :tags   [:mb/app-db-migrations-test]}]}
                 (scan-files-for-ci-tag-violations [ns-map-file]))))
       (testing "catches (keyword \"mb\" ...) lacking literal tag text"
         (is (=? {:violations [{:file   (str kw-call-file)
                                :reason :missing-tag-text
                                :tags   [:mb/upload-tests]}]}
                 (scan-files-for-ci-tag-violations [kw-call-file]))))
       (testing "catches defmacro introducing a CI tag"
         (is (=? {:violations [{:file   (str macro-file)
                                :reason :dynamic-tag-form
                                :forms  [{:form "defmacro", :tags [:mb/app-db-migrations-test]}]}]}
                 (scan-files-for-ci-tag-violations [macro-file]))))
       (testing "catches alter-meta! introducing a CI tag"
         (is (=? {:violations [{:file   (str alter-meta-file)
                                :reason :dynamic-tag-form
                                :forms  [{:form "alter-meta!", :tags [:mb/driver-tests]}]}]}
                 (scan-files-for-ci-tag-violations [alter-meta-file]))))
       (testing "catches namespaced-map metadata and keyword calls containing #_ uneval forms"
         (is (=? {:violations [{:file   (str uneval-ns-map)
                                :reason :missing-tag-text
                                :tags   [:mb/driver-tests]}]}
                 (scan-files-for-ci-tag-violations [uneval-ns-map])))
         (is (=? {:violations [{:file   (str uneval-kw-call)
                                :reason :missing-tag-text
                                :tags   [:mb/upload-tests]}]}
                 (scan-files-for-ci-tag-violations [uneval-kw-call]))))))))

(deftest ^:parallel loaded-tagged-tests-have-tag-text-test
  (testing "Every test source file across all test directories with a CI tag must contain its literal tag text"
    (let [files                           (mapcat ns.find/find-sources-in-dir (repo-test-directories))
          {:keys [tag-counts violations]} (scan-files-for-ci-tag-violations files)]
      (testing "premise: whole-suite scan finds real test files for every CI tag"
        (doseq [tag ci-only-tags]
          (testing (str tag)
            (is (pos? (get tag-counts tag 0))))))
      (testing "no test file hides a CI tag behind namespaced-map metadata, keyword, defmacro, or alter-meta!"
        (is (= [] violations)))))
  (testing "Each loaded test with a CI tag must also have that text in its file"
    (doseq [the-ns (all-ns)
            :let   [ns-tags (set (keys (meta the-ns)))]
            [_ v]  (ns-interns the-ns)
            :when  (:test (meta v))
            :let   [tags (filter (into ns-tags (keys (meta v))) ci-only-tags)]
            :when  (seq tags)
            :let   [file (some-> (:file (meta v)) io/resource)]
            :when  file]
      (testing (str v)
        (is (test-runner/may-have-only-tags? file tags))))))
