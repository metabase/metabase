(ns metabase.util.files-test
  (:require
   [clojure.test :refer :all]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.files :as u.files])
  (:import
   (com.google.common.jimfs Configuration Jimfs)
   (java.io FileOutputStream)
   (java.net URI URL URLClassLoader)
   (java.nio.file ClosedFileSystemException FileSystem Files)
   (java.util.zip ZipEntry ZipOutputStream)))

(set! *warn-on-reflection* true)

(deftest is-regular-file-test
  (mt/with-temp-file [file "temp-file"]
    (testing (format "file = %s" (pr-str file))
      (spit file "abc")
      (is (u.files/regular-file? (u.files/get-path file)))))
  (mt/with-temp-dir [dir "temp-dir"]
    (testing (format "dir = %s" (pr-str dir))
      (let [file-in-dir (str (u.files/get-path dir "file"))]
        (testing (format "file = %s" (pr-str file-in-dir))
          (spit file-in-dir "abc")        ; create a file in the dir to make sure it exists
          (is (u.files/regular-file? (u.files/get-path file-in-dir))))))
    (is (not (u.files/regular-file? (u.files/get-path dir))))))

(defn- write-test-zip!
  "Write a minimal zip file at `path` containing a single entry, `hello.txt` by default, with content `hi`."
  [^String path & [entry-name]]
  (with-open [zos (ZipOutputStream. (FileOutputStream. path))]
    (.putNextEntry zos (ZipEntry. (str (or entry-name "hello.txt"))))
    (.write zos (.getBytes "hi"))
    (.closeEntry zos)))

(defn- read-hello [^FileSystem fs]
  (Files/readString (.getPath fs "/hello.txt" (u/varargs String))))

(deftest nio-fs-bypasses-uri-cache-test
  (testing "nio-fs returns independent filesystems for the same zip — closing one cannot kill another"
    (mt/with-temp-file [zip-path]
      (write-test-zip! zip-path)
      (with-open [fs1 (u.files/nio-fs zip-path)
                  fs2 (u.files/nio-fs zip-path)]
        ;; Both filesystems read the entry — distinguishes Path-based (works) from URI-based (would throw
        ;; FileSystemAlreadyExistsException on the second open since the cache entry would still be live).
        (is (= "hi" (read-hello fs1)))
        (is (= "hi" (read-hello fs2)))
        ;; Closing fs1 must not affect fs2.
        (.close fs1)
        (is (thrown? ClosedFileSystemException (read-hello fs1)))
        (is (= "hi" (read-hello fs2))))
      ;; Subsequent opens still work after previous instance closes — not in a permanently-broken state.
      (with-open [fs (u.files/nio-fs zip-path)]
        (is (= "hi" (read-hello fs)))))))

(deftest ^:parallel code-location->path-test
  (testing "%-escapes decode to native paths"
    (is (= "/tmp/jar location/x.jar"
           (u.files/code-location->path (URI. "file:/tmp/jar%20location/x.jar")))))
  (testing "windows-semantics filesystems yield drive-letter native form (#81733)"
    (with-open [fs (Jimfs/newFileSystem (Configuration/windows))]
      (let [uri (.toUri (.getPath fs "C:\\jar location\\x.jar" (u/varargs String)))]
        (is (= "C:\\jar location\\x.jar"
               (u.files/code-location->path uri)))))))

(deftest get-jar-path-test
  (testing "the jar's path is where the class loader reads the jar's resources from, not the code source of a class"
    (mt/with-temp-dir [dir "jar location"]
      (let [jar    (str (u.files/get-path dir "app.jar"))
            thread (Thread/currentThread)
            loader (.getContextClassLoader thread)]
        (write-test-zip! jar ".keep-me")
        ;; No parent, so `.keep-me` is found in the jar and not in the resources directory of the test run.
        (with-open [jar-loader (URLClassLoader. (into-array URL [(.toURL (.toUri (u.files/get-path jar)))]) nil)]
          (try
            (.setContextClassLoader thread jar-loader)
            (is (= jar (u.files/get-jar-path)))
            (finally
              (.setContextClassLoader thread loader))))))))
