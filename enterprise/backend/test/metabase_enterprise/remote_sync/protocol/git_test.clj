(ns metabase-enterprise.remote-sync.protocol.git-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase-enterprise.remote-sync.protocol.git :as git]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu])
  (:import
   (java.io File)
   (org.eclipse.jgit.api Git)
   (org.eclipse.jgit.lib StoredConfig)))

(set! *warn-on-reflection* true)

(deftest branches-and-versions-test
  (remote-sync.tu/with-repository [url]
    (with-open [repo (doto (git/repository url nil) protocol/fetch!)]
      (testing "the repository has one branch, which is its default branch"
        (is (= ["main"] (protocol/branches repo)))
        (is (= "main" (protocol/default-branch repo))))
      (testing "the version of a branch is known, and a missing branch has none"
        (is (protocol/has-version? repo (protocol/version repo "main")))
        (is (nil? (protocol/version repo "missing"))))
      (testing "an unknown version is not known"
        (is (not (protocol/has-version? repo "0123456789abcdef0123456789abcdef01234567")))))))

(deftest commit-test
  (remote-sync.tu/with-repository [url]
    (with-open [repo (doto (git/repository url nil) protocol/fetch!)]
      (let [parent  (protocol/version repo "main")
            version (protocol/commit! repo "main" parent {"collections/b.yaml"     "b: 1\n"
                                                          "collections/c.yaml"     "c: 2\n"
                                                          "collections_old/e.yaml" "e: 3\n"
                                                          "c.yaml"                 "c: 2\n"}
                                      "Add files")]
        (testing "a commit adds files on top of its parent and pushes them"
          (is (= version (remote-sync.tu/tip! url "main")))
          (let [ids (protocol/file-ids repo version)]
            (testing "and only the files under the top-level folders of an export are listed"
              (is (= #{"collections/b.yaml" "collections/c.yaml"} (set (keys ids)))))
            (is (= {(ids "collections/b.yaml") "b: 1\n"} (protocol/read-blobs repo [(ids "collections/b.yaml")])))))
        (testing "files with the same content have the same id"
          (let [next-version (protocol/commit! repo "main" version {"snippets/d.yaml" "b: 1\n"} "Copy a file")
                ids          (protocol/file-ids repo next-version)]
            (is (= (ids "collections/b.yaml") (ids "snippets/d.yaml")))
            (testing "and a nil content deletes a file"
              (let [last-version (protocol/commit! repo "main" next-version {"collections/c.yaml" nil "snippets/d.yaml" nil}
                                                   "Delete files")]
                (is (= #{"collections/b.yaml"} (set (keys (protocol/file-ids repo last-version)))))))))
        (testing "a commit on top of a version that is no longer the tip of the branch is refused"
          (is (thrown? Exception (protocol/commit! repo "main" version {"d.yaml" "d: 3\n"} "Stale commit"))))))))

(deftest create-branch-test
  (remote-sync.tu/with-repository [url]
    (with-open [repo (doto (git/repository url nil) protocol/fetch!)]
      (let [version (protocol/version repo "main")]
        (protocol/create-branch! repo "feature" version)
        (testing "a new branch starts at the version it was created at"
          (is (= ["feature" "main"] (protocol/branches repo)))
          (is (= version (remote-sync.tu/tip! url "feature"))))))))

(defn- clone-dir
  "The directory the clone of the repository at `url` lives in."
  ^File [url]
  (with-open [repo (git/repository url nil)]
    (.getDirectory (.getRepository ^Git (:git repo)))))

(defn- branches!
  "The branches of the repository at `url`, fetched."
  [url]
  (with-open [repo (doto (git/repository url nil) protocol/fetch!)]
    (protocol/branches repo)))

(deftest open-damaged-clone-test
  (remote-sync.tu/with-repository [url]
    (testing "a healthy clone reads the branches"
      (is (= ["main"] (branches! url))))
    (testing "a clone without an origin remote is cloned again"
      (with-open [repo (git/repository url nil)]
        (let [config (.getConfig (.getRepository ^Git (:git repo)))]
          (.unsetSection config "remote" "origin")
          (.save ^StoredConfig config)))
      (is (= ["main"] (branches! url))))
    (testing "an empty clone directory is cloned again"
      (let [dir (clone-dir url)]
        (run! io/delete-file (reverse (rest (file-seq dir)))))
      (is (= ["main"] (branches! url))))))
