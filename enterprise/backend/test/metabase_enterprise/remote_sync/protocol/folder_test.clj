(ns metabase-enterprise.remote-sync.protocol.folder-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase-enterprise.remote-sync.protocol.folder :as folder]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu])
  (:import
   (java.io File)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(set! *warn-on-reflection* true)

(defn- do-with-folder!
  "Calls `f` with the `file://` URL of a new folder whose only file is `collections/a.yaml`, holding `content`."
  [content f]
  (let [dir  ^File (.toFile (Files/createTempDirectory "remote-sync-folder-test" (make-array FileAttribute 0)))
        file (io/file dir "collections" "a.yaml")]
    (try
      (io/make-parents file)
      (spit file content)
      (f (str "file://" (.getAbsolutePath dir)))
      (finally
        (run! #(io/delete-file % true) (reverse (file-seq dir)))))))

(defn- version!
  "The version of the folder at `url`."
  [url]
  (remote-sync.tu/with-repository-settings [url]
    (with-open [repo (folder/repository)]
      (protocol/version repo nil))))

(deftest repository-keeps-creation-settings-test
  (do-with-folder!
   "a: 1\n"
   (fn [created-url]
     (do-with-folder!
      "a: 2\n"
      (fn [later-url]
        (is (not= (version! created-url) (version! later-url)))
        (with-open [repo (remote-sync.tu/with-repository-settings [created-url]
                           (folder/repository))]
          (testing "a repository reads the folder saved when it was created, after another folder is saved"
            (remote-sync.tu/with-repository-settings [later-url]
              (is (= (version! created-url) (protocol/version repo nil)))))))))))
