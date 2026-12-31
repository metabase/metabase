(ns build.uberjar-test
  (:require
   [build.uber :as uber]
   [build.uberjar :as uberjar]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing]]
   [metabuild-common.core :as u]))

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

(deftest ^:parallel hive-metastore-exclusions-test
  (let [patterns  (map re-pattern @#'uberjar/dependency-ignore-patterns)
        excluded? #(@#'uber/exclude-from-uber? patterns %)]
    (testing "Excludes unused server-side Hive Metastore gRPC and Thrift RPC stubs"
      (doseq [path ["org/apache/hadoop/hive/metastore/grpc/GrpcHiveMetastoreGrpc.class"
                    "org/apache/hadoop/hive/metastore/grpc/GrpcHiveMetastoreGrpc$GrpcHiveMetastoreBlockingStub.class"
                    "org/apache/hadoop/hive/metastore/api/ThriftHiveMetastore.class"
                    "org/apache/hadoop/hive/metastore/api/ThriftHiveMetastore$Client.class"
                    "org/apache/hadoop/hive/metastore/AbstractThriftHiveMetastore.class"]]
        (is (excluded? path) path)))
    (testing "Preserves Hive Metastore types referenced by hive-jdbc and hive-common"
      (doseq [path ["org/apache/hadoop/hive/metastore/api/FieldSchema.class"
                    "org/apache/hadoop/hive/metastore/api/Table.class"
                    "org/apache/hadoop/hive/metastore/TableType.class"
                    "org/apache/hadoop/hive/metastore/utils/SecurityUtils.class"
                    "org/apache/hadoop/hive/metastore/utils/FileUtils$RemoteIteratorWithFilter.class"]]
        (is (not (excluded? path)) path)))))

(deftest ^:parallel trimmed-driver-deps-test
  (let [libs (:libs @basis)]
    (testing "Heavy optional or duplicated driver deps stay out of the EE uberjar basis"
      (is (not (contains? libs 'org.conscrypt/conscrypt-openjdk-uber)))
      (is (not (contains? libs 'org.apache.calcite.avatica/avatica)))
      (is (contains? libs 'org.apache.calcite.avatica/avatica-core))
      (is (not (contains? libs 'org.apache.hive/hive-hplsql)))
      (is (not (contains? libs 'org.apache.hive/hive-llap-client))))
    (testing "druid-jdbc protobuf-java pin stays aligned with protobuf-java-util under :drivers"
      (let [druid-pin (get-in (edn/read-string
                               (slurp (io/file u/project-root-directory "modules/drivers/druid-jdbc/deps.edn")))
                              [:deps 'com.google.protobuf/protobuf-java :mvn/version])
            pb        (get-in libs ['com.google.protobuf/protobuf-java :mvn/version])
            pb-util   (get-in libs ['com.google.protobuf/protobuf-java-util :mvn/version])]
        (is (some? druid-pin))
        (is (= druid-pin pb pb-util))))))
