(ns metabase.util.deserialization-allowlist-test
  (:require
   [clojure.test :refer :all]
   [metabase.test :as mt]
   [metabase.util.deserialization-allowlist :as dal])
  (:import
   (java.io ByteArrayInputStream ByteArrayOutputStream ObjectInputFilter ObjectInputFilter$Config
            ObjectInputFilter$Status ObjectInputStream ObjectOutputStream)))

(set! *warn-on-reflection* true)

(defn- serialize-bytes ^bytes [obj]
  (let [baos (ByteArrayOutputStream.)]
    (with-open [oos (ObjectOutputStream. baos)]
      (.writeObject oos obj))
    (.toByteArray baos)))

(defn- read-through [filter ^bytes bytes]
  (with-open [ois (doto (ObjectInputStream. (ByteArrayInputStream. bytes))
                    (.setObjectInputFilter filter))]
    (.readObject ois)))

(defn- decision-for-class
  "The filter's own decision for `klass` alone — asked directly, independent of any ambient/process-wide
  filter, so these tests are robust in a JVM that already has a serial filter installed."
  [^ObjectInputFilter filter ^Class klass]
  (.checkInput filter (reify java.io.ObjectInputFilter$FilterInfo
                        (serialClass [_] klass)
                        (arrayLength [_] -1)
                        (depth [_] 1)
                        (references [_] 0)
                        (streamBytes [_] 0))))

(deftest missing-array-component-class-test
  (testing "An array follows the allow-list entry for its component class"
    (let [classify (fn [e] (#'dal/refuse-missing-class e dal/clojure-data-prefixes))]
      (doseq [class-name ["[Ljava.lang.FutureType;" "[[Ljava.lang.FutureType;"]]
        (let [missing-class (ClassNotFoundException. class-name)]
          (is (identical? missing-class (classify missing-class)))))
      (let [missing-class (ClassNotFoundException. "[[Lexample.FutureType;")]
        (is (= "example.FutureType" (dal/refused-class-name (classify missing-class))))))))

(deftest clojure-data-round-trips-test
  (testing "the Clojure-data allow-list permits the EDN value space and nothing else"
    (let [f (dal/allow-list-filter dal/clojure-data-prefixes)]
      (is (= {:foo 1 :bar #{:x :y} :nested {:a [1 2 3]} :s "hi" :n 4.5M}
             (read-through f (serialize-bytes {:foo 1 :bar #{:x :y} :nested {:a [1 2 3]} :s "hi" :n 4.5M})))
          "keywords, maps, sets, vectors, strings, and numbers all round-trip")
      (is (= "bare-string" (read-through f (serialize-bytes "bare-string")))))))

(deftest extra-prefixes-compose-test
  (testing "a caller splashes its own allowed prefixes on top of the Clojure-data base"
    (let [data-only (dal/allow-list-filter dal/clojure-data-prefixes)
          with-awt  (dal/allow-list-filter (conj dal/clojure-data-prefixes "java.awt."))
          pt-bytes  (serialize-bytes (java.awt.Point. 1 2))]
      (is (thrown? java.io.InvalidClassException (read-through data-only pt-bytes))
          "java.awt.Point is not in the base vocabulary")
      (is (= (java.awt.Point. 1 2) (read-through with-awt pt-bytes))
          "adding the java.awt. prefix admits it — without touching the base"))))

(deftest rejects-unlisted-class-test
  (testing "the filter allows a listed data class and refuses an unlisted one, decided per-class"
    ;; Ask the filter directly (via checkInput) rather than round-tripping through a stream, so the
    ;; assertions hold even in a JVM that already has a process-wide serial filter installed. c3p0's
    ;; PoolBackedDataSource is a serializable class on the classpath that stands in for "anything not in
    ;; the EDN value space".
    (let [f (dal/allow-list-filter dal/clojure-data-prefixes)]
      (is (= ObjectInputFilter$Status/ALLOWED
             (decision-for-class f clojure.lang.PersistentHashMap))
          "a Clojure data class is allowed")
      (is (= ObjectInputFilter$Status/REJECTED
             (decision-for-class f com.mchange.v2.c3p0.PoolBackedDataSource))
          "an unlisted class is rejected")))
  (testing "and end-to-end, an unlisted class throws from the filter during readObject"
    (let [f              (dal/allow-list-filter dal/clojure-data-prefixes)
          unlisted-bytes (serialize-bytes (com.mchange.v2.c3p0.PoolBackedDataSource.))]
      (is (thrown-with-msg? java.io.InvalidClassException #"(?i)filter"
                            (read-through f unlisted-bytes))))))

(deftest ^:parallel read-object-names-the-rejected-class-test
  (testing "read-object-bytes names the class the allow-list refused, so a log of the failure says what to look at"
    (is (thrown-with-msg? java.io.InvalidClassException
                          #"com\.mchange\.v2\.c3p0\.PoolBackedDataSource; not in the deserialization allow-list"
                          (dal/read-object-bytes (serialize-bytes {:pool (com.mchange.v2.c3p0.PoolBackedDataSource.)})
                                                 dal/clojure-data-prefixes)))))

(defn- rename-class
  "`bs`, serialized data, with the class name `from` replaced by `to` of the same length, standing in for data written
  by a JVM that has a class this one lacks."
  ^bytes [^bytes bs ^String from ^String to]
  (.getBytes (.replace (String. bs "ISO-8859-1") from to) "ISO-8859-1"))

(deftest ^:parallel read-object-refuses-an-absent-class-by-name-test
  (testing "an unlisted class is refused by name even when absent; an absent class under a listed prefix is not"
    (let [point-bytes (serialize-bytes {:p (java.awt.Point. 1 2)})
          read-it     (fn [bs prefixes]
                        (try
                          (dal/read-object-bytes bs prefixes)
                          (catch Exception e
                            {:type     (.getSimpleName (class e))
                             :refusal? (dal/refusal? e)
                             :refused  (dal/refused-class-name e)})))]
      (is (= {:unlisted-absent {:type "InvalidClassException", :refusal? true, :refused "java.awt.Poinx"}
              :listed-absent   {:type "ClassNotFoundException", :refusal? false, :refused nil}}
             {:unlisted-absent (read-it (rename-class point-bytes "java.awt.Point" "java.awt.Poinx")
                                        dal/clojure-data-prefixes)
              :listed-absent   (read-it (rename-class point-bytes "java.awt.Point" "java.awt.Poinx")
                                        (conj dal/clojure-data-prefixes "java.awt."))})))))

(deftest ^:parallel refusal?-test
  (testing "only the reader's own refusal counts, not another InvalidClassException"
    (is (= {:refusal true, :jvm-wide-filter false, :serial-version false, :other-exception false}
           {:refusal         (dal/refusal? (#'dal/refusal "java.awt.Point" @#'dal/refusal-reason (Exception.)))
            :jvm-wide-filter (dal/refusal? (java.io.InvalidClassException. "filter status: REJECTED"))
            :serial-version  (dal/refusal? (java.io.InvalidClassException. "x.Y" "local class incompatible"))
            :other-exception (dal/refusal? (Exception. "java.awt.Point; not in the deserialization allow-list"))}))))

(deftest ^:parallel relabel-filter-rejection-test
  (testing "only the JDK's own filter rejection becomes a refusal, so a later exception keeps its own message"
    (let [relabel  #'dal/relabel-filter-rejection
          rejected (java.io.InvalidClassException. "filter status: REJECTED")
          mismatch (java.io.InvalidClassException. "x.Y" "local class incompatible")]
      (is (= {:rejection  "java.awt.Point"
              :stale-name nil
              :no-name    nil}
             {:rejection  (dal/refused-class-name (relabel rejected [@#'dal/refusal-reason "java.awt.Point"]))
              :stale-name (dal/refused-class-name (relabel mismatch [@#'dal/refusal-reason "java.awt.Point"]))
              :no-name    (dal/refused-class-name (relabel rejected nil))})))))

(defn- forge-int-array-length
  "`bs`, serialized data holding one `int[]` whose first element is `0x5A5A5A5A`, with that array's length set to
  `n`, as corrupt or forged bytes would claim."
  ^bytes [^bytes bs n]
  (let [bs     (aclone bs)
        marker (String. (byte-array (repeat 4 0x5A)) "ISO-8859-1")
        at     (- (.indexOf (String. bs "ISO-8859-1") marker) 4)]
    (doseq [i (range 4)]
      (aset-byte bs (+ at i) (unchecked-byte (bit-shift-right n (* 8 (- 3 i))))))
    bs))

(defn- forge-point-array-length
  "`bs`, serialized data holding one `java.awt.Point[]` of 3 elements, with that array's length set to `n`."
  ^bytes [^bytes bs n]
  (let [bs   (aclone bs)
        text (String. bs "ISO-8859-1")
        ;; the length follows the array's class descriptor, which ends with TC_ENDBLOCKDATA and a null superclass
        at   (+ (.indexOf text "\u0078\u0070\u0000\u0000\u0000\u0003" (.indexOf text "[Ljava.awt.Point;")) 2)]
    (doseq [i (range 4)]
      (aset-byte bs (+ at i) (unchecked-byte (bit-shift-right n (* 8 (- 3 i))))))
    bs))

(defn- nested-vectors
  "A vector nested `n` levels deep around 1."
  [n]
  (reduce (fn [acc _] [acc]) 1 (range n)))

(deftest ^:parallel read-object-refuses-over-limit-data-test
  (testing "an array longer than the limit is refused before it is allocated, and so is nesting deeper than the limit"
    (let [array-bytes (serialize-bytes {:a (int-array [0x5A5A5A5A 2 3])})
          read-it     (fn [bs]
                        (try
                          (dal/read-object-bytes bs dal/clojure-data-prefixes)
                          :read
                          (catch java.io.InvalidClassException e
                            (dal/refused-class-name e))))]
      (is (=? {:array-at-limit  :read
               :forged-length   #"int\[\] of 2147483632 elements"
               :absent-class    #"an array of 2147483632 elements"
               :nested-at-limit :read
               :nested-too-deep #".* nested 201 deep"}
              {:array-at-limit  (read-it (serialize-bytes {:a (int-array @#'dal/max-array-length)}))
               :forged-length   (read-it (forge-int-array-length array-bytes 0x7FFFFFF0))
               ;; an array of a class this JVM lacks reaches the filter without its class
               :absent-class    (read-it (-> {:a (into-array java.awt.Point (repeat 3 (java.awt.Point.)))}
                                             serialize-bytes
                                             (forge-point-array-length 0x7FFFFFF0)
                                             (rename-class "java.awt.Point" "java.awt.Poinx")))
               :nested-at-limit (read-it (serialize-bytes (nested-vectors 90)))
               :nested-too-deep (read-it (serialize-bytes (nested-vectors 150)))}))))
  (testing "an over-limit refusal gives its own reason, not a missing allow-list entry"
    (is (= {:refusal? true, :message "int[] of 2147483632 elements; over the deserialization limits"}
           (try
             (-> (serialize-bytes {:a (int-array [0x5A5A5A5A 2 3])})
                 (forge-int-array-length 0x7FFFFFF0)
                 (dal/read-object-bytes dal/clojure-data-prefixes))
             (catch java.io.InvalidClassException e
               {:refusal? (dal/refusal? e), :message (ex-message e)}))))))

(deftest ^:parallel read-object-applies-the-jvm-wide-filter-test
  (testing "an operator's JVM-wide filter still applies, and what only it rejects is not an allow-list refusal"
    (let [read-it (fn [obj]
                    (try
                      (dal/read-object-bytes (serialize-bytes obj) dal/clojure-data-prefixes)
                      :read
                      (catch java.io.InvalidClassException e
                        (if (dal/refusal? e) [:refused (dal/refused-class-name e)] :jvm-filter))))
          cases   (fn []
                    {:allowed    (read-it {:k [1 2]})
                     :array-list (read-it {:k (doto (java.util.ArrayList.) (.add 1) (.add 2))})
                     ;; above the filter's limit of 40, which leaves room for Clojure's arrays of 32
                     :long-array (read-it {:k (int-array 50)})
                     :unlisted   (read-it {:k (java.awt.Point. 1 2)})})]
      (is (= {:without-jvm-filter {:allowed    :read
                                   :array-list :read
                                   :long-array :read
                                   :unlisted   [:refused "java.awt.Point"]}
              :with-jvm-filter    {:allowed    :read
                                   :array-list :jvm-filter
                                   :long-array :jvm-filter
                                   :unlisted   [:refused "java.awt.Point"]}}
             {:without-jvm-filter (mt/with-dynamic-fn-redefs [dal/jvm-serial-filter (constantly nil)]
                                    (cases))
              :with-jvm-filter    (mt/with-dynamic-fn-redefs [dal/jvm-serial-filter
                                                              (constantly (ObjectInputFilter$Config/createFilter
                                                                           "maxarray=40;!java.util.ArrayList"))]
                                    (cases))})))))
