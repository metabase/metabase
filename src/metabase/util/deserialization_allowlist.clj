(ns metabase.util.deserialization-allowlist
  "A composable allow-list for Java deserialization.

  `ObjectInputStream.readObject` will reconstruct any serializable class on the classpath, not just the
  ones a caller stores. JEP 290's `ObjectInputFilter` lets you declare which classes a stream is
  expected to contain and reject the rest before they're constructed. This namespace provides that for
  EDN-shaped data (keywords, strings, numbers, maps/sets/vectors), which serializes to a small fixed
  set of Clojure/JDK classes — [[clojure-data-prefixes]]. Callers that wrap their data (Quartz in a
  `JobDataMap`, say) add their own prefixes on top via [[allow-list-filter]].

  Apply the filter to a single `ObjectInputStream` you control — not process-wide — so it constrains
  only your reads. Leaf namespace (JDK only), usable from any module."
  (:import
   (java.io ByteArrayInputStream InputStream InvalidClassException ObjectInputFilter ObjectInputFilter$Status
            ObjectInputStream)))

(set! *warn-on-reflection* true)

(def clojure-data-prefixes
  "Class-name prefixes the EDN value space serializes to. By package, not exact class, because Clojure's
  collections use private inner classes (`PersistentHashMap$BitmapIndexedNode` and friends) not worth
  enumerating. Add your own wrapper prefixes on top when calling [[allow-list-filter]]."
  ["clojure.lang."   ; Keyword, Persistent{Array,Hash}Map/Set/Vector, BigInt, Ratio, … and inner nodes
   "java.lang."      ; String, Long, Integer, Double, Boolean, Character, …
   "java.util."      ; HashMap/ArrayList/… when a caller passes raw JDK collections
   "java.math."      ; BigDecimal, BigInteger
   "java.time."])    ; the java.time value types

(defn- element-class
  "Peel array dimensions off `c`, returning the ultimate element `Class`."
  ^Class [^Class c]
  (loop [^Class k c]
    (if (.isArray k) (recur (.componentType k)) k)))

(defn- allowed-name?
  "Whether the class named `class-name` falls under one of `prefixes`."
  [prefixes ^String class-name]
  (boolean (some #(.startsWith class-name ^String %) prefixes)))

(defn allow-list-filter
  "An `ObjectInputFilter` allowing only classes under one of `prefixes` (plus primitive array elements), rejecting
  everything else.
  The prefixes are the full allow-list, e.g. `(conj clojure-data-prefixes \"my.wrapper.\")`.
  Attach it via `.setObjectInputFilter` to one stream you control; it is not for process-wide use.
  When `on-reject` is given, the filter calls it with the name of each class it rejects."
  (^ObjectInputFilter [prefixes]
   (allow-list-filter prefixes nil))
  (^ObjectInputFilter [prefixes on-reject]
   (let [prefixes (vec prefixes)]
     (reify ObjectInputFilter
       (checkInput [_ info]
         (let [c (.serialClass info)]
           (if (nil? c)
             ObjectInputFilter$Status/ALLOWED        ; no class to check (array lengths, back-refs, …)
             (let [element (element-class c)
                   n       (.getName element)]
               (if (or (.isPrimitive element)
                       (allowed-name? prefixes n))
                 ObjectInputFilter$Status/ALLOWED
                 (do
                   (when on-reject
                     (on-reject n))
                   ObjectInputFilter$Status/REJECTED))))))))))

(def ^:private ^String refusal-reason
  "The reason in the `InvalidClassException` that [[read-object]] throws for a class outside the allow-list."
  "not in the deserialization allow-list")

(def ^:private ^String refusal-suffix
  "How the message of a refusal ends: `InvalidClassException` puts the class name, then a semicolon and a space, then
  the reason."
  (str "; " refusal-reason))

(defn- refusal
  "The `InvalidClassException` that [[read-object]] throws for `class-name`, outside the allow-list, caused by `cause`."
  ^InvalidClassException [^String class-name ^Throwable cause]
  (doto (InvalidClassException. class-name refusal-reason)
    (.initCause cause)))

(defn refused-class-name
  "The name of the class that `e` refused, when `e` is the exception [[read-object]] throws for a class outside the
  allow-list, or nil otherwise."
  [e]
  (when (instance? InvalidClassException e)
    (let [^String message (ex-message e)]
      (when (and message (.endsWith message refusal-suffix))
        (.-classname ^InvalidClassException e)))))

(defn- relabel-filter-rejection
  "`e`, an `InvalidClassException` thrown while reading, as a refusal of `rejected-name` when it is the JDK's own
  rejection by this stream's filter and the filter named a class, or `e` itself otherwise."
  ^InvalidClassException [^InvalidClassException e rejected-name]
  ;; A rejection by the filter carries only the JDK's message. Any other `InvalidClassException`, such as a
  ;; `serialVersionUID` mismatch thrown after a class's own `readObject` swallowed a rejection, keeps its own message
  ;; even when the filter named a class earlier.
  (if (and rejected-name (= "filter status: REJECTED" (ex-message e)))
    (refusal rejected-name e)
    e))

(defn- refuse-missing-class
  "`e`, the `ClassNotFoundException` for a class this JVM lacks, as a refusal when the class is outside
  `allowed-prefixes`, or `e` itself otherwise."
  ^Exception [^ClassNotFoundException e allowed-prefixes]
  ;; A class this JVM lacks never reaches the filter by name: the JDK passes the filter a nil class after the lookup
  ;; fails. The exception names the class, so one outside the allow-list is refused here instead, and every node gives
  ;; the same answer for the same bytes.
  (let [class-name (ex-message e)]
    (if (and class-name (not (allowed-name? allowed-prefixes class-name)))
      (refusal class-name e)
      e)))

(defn refusal?
  "Whether `e` is the exception [[read-object]] throws for a class outside the allow-list, and not another
  `InvalidClassException` such as a `serialVersionUID` mismatch or a JVM-wide filter's refusal."
  [e]
  (some? (refused-class-name e)))

(defn read-object
  "Read one object from `in` through an [[allow-list-filter]] of `allowed-prefixes`, closing the stream.
  A class outside the allow-list throws an `InvalidClassException` that [[refusal?]] recognizes, naming the class,
  rather than being constructed, whether or not this JVM has the class.
  Returns nil for a nil or empty stream."
  [^InputStream in allowed-prefixes]
  (when (and in
             (not (and (instance? ByteArrayInputStream in)
                       (zero? (.available ^ByteArrayInputStream in)))))
    (let [rejected (volatile! nil)]
      (try
        (with-open [ois (doto (ObjectInputStream. in)
                          (.setObjectInputFilter (allow-list-filter allowed-prefixes #(vreset! rejected %))))]
          (.readObject ois))
        (catch InvalidClassException e
          (throw (relabel-filter-rejection e @rejected)))
        (catch ClassNotFoundException e
          (throw (refuse-missing-class e allowed-prefixes)))))))

(defn read-object-bytes
  "Like [[read-object]] but from a byte array. Returns nil for nil or empty `ba`."
  [^bytes ba allowed-prefixes]
  (when (and ba (pos? (alength ba)))
    (read-object (ByteArrayInputStream. ba) allowed-prefixes)))
