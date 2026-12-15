(ns mage.docs-cli-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [mage.docs-cli :as docs-cli]
   [mage.shell :as shell]))

(set! *warn-on-reflection* true)

(defn- write-files!
  "Write `files`, a map of path to text, under `dir`."
  [dir files]
  (doseq [[path text] files]
    (let [file (fs/path dir path)]
      (fs/create-dirs (fs/parent file))
      (spit (str file) text))))

(defn- tarball!
  "Pack `docs`, a map of path to text, into a tarball laid out like `npm pack`'s, in `dir`, and return its path."
  [dir docs]
  (write-files! (fs/path dir "src" "package" "dist" "docs") docs)
  (let [tarball (str (fs/path dir "cli.tgz"))]
    (shell/sh* {:quiet? true} "tar" "-czf" tarball "-C" (str (fs/path dir "src")) "package")
    tarball))

(defn- fake-sh
  "A [[mage.shell/sh*]] stand-in that runs each command in `checkout`, except `npm pack`, which copies `tarball` to
  its destination, or exits 1 when `tarball` is nil. Records each command in `calls`."
  [calls checkout tarball]
  (fn [& command]
    (swap! calls conj (vec command))
    (if (= ["npm" "pack"] (take 2 command))
      (if tarball
        (do (fs/copy tarball (fs/path (last command) "cli.tgz"))
            {:exit 0})
        {:exit 1})
      (apply shell/sh* {:dir checkout, :quiet? true} command))))

(defn- copy!
  "Run [[docs-cli/copy!]] on a checkout holding `existing` docs, with a package holding `package` docs, or with a
  failing `npm pack` when `package` is nil. Returns the exit code, the commands run, and the files in the docs
  folder afterward."
  [existing package]
  (fs/with-temp-dir [dir {}]
    (let [checkout (str (fs/path dir "checkout"))
          calls    (atom [])
          target   (fs/path checkout docs-cli/target-dir)]
      (write-files! target existing)
      (let [sh   (fake-sh calls checkout (some->> package (tarball! (str dir))))
            exit (binding [*out* (java.io.StringWriter.)]
                   (docs-cli/copy! sh))]
        {:exit  exit
         :calls @calls
         :files (into {}
                      (for [file (fs/glob target "**")
                            :when (fs/regular-file? file)]
                        [(str (fs/relativize target file)) (slurp (str file))]))}))))

(deftest replaces-the-docs-test
  (let [{:keys [exit calls files]} (copy! {"start.md" "old", "removed.md" "old"}
                                          {"start.md" "new", "guides/output.md" "guide"})]
    (is (= 0 exit))
    (testing "the docs are the package's, and a page the package dropped is gone"
      (is (= {"start.md" "new", "guides/output.md" "guide"} files)))
    (testing "the latest release is the default package"
      (is (= "@metabase/cli@latest" (get-in calls [0 2]))))))

(deftest package-without-reference-test
  (testing "a package with no landing page fails the suite and leaves the docs as they are"
    (let [{:keys [exit files]} (copy! {"start.md" "old"} {"index.md" "new"})]
      (is (= 1 exit))
      (is (= {"start.md" "old"} files)))))

(deftest package-name-test
  (let [package-name #'docs-cli/package-name]
    (testing "an unset or blank env var means the latest release"
      (is (= "@metabase/cli@latest" (package-name nil)))
      (is (= "@metabase/cli@latest" (package-name ""))))
    (testing "a set env var names the package"
      (is (= "@metabase/cli@1.2.0" (package-name "@metabase/cli@1.2.0"))))))

(deftest failed-download-test
  (testing "a failed `npm pack` fails the suite and leaves the docs as they are"
    (let [{:keys [exit calls files]} (copy! {"start.md" "old"} nil)]
      (is (= 1 exit))
      (is (= 1 (count calls)))
      (is (= {"start.md" "old"} files)))))
