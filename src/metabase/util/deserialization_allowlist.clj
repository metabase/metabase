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
                       (some #(.startsWith n ^String %) prefixes))
                 ObjectInputFilter$Status/ALLOWED
                 (do
                   (when on-reject
                     (on-reject n))
                   ObjectInputFilter$Status/REJECTED))))))))))

(def ^String refusal-reason
  "The reason in the `InvalidClassException` that [[read-object]] throws for a class outside the allow-list.
  The exception's message is the class name, a semicolon and a space, then this."
  "not in the deserialization allow-list")

(defn read-object
  "Read one object from `in` through an [[allow-list-filter]] of `allowed-prefixes`, closing the stream.
  A class outside the allow-list throws `InvalidClassException`, naming that class, rather than being
  constructed. Returns nil for a nil or empty stream."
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
          ;; The JDK's own message says only "filter status: REJECTED".
          (throw (if-let [class-name @rejected]
                   (doto (InvalidClassException. ^String class-name refusal-reason)
                     (.initCause e))
                   e)))))))

(defn read-object-bytes
  "Like [[read-object]] but from a byte array. Returns nil for nil or empty `ba`."
  [^bytes ba allowed-prefixes]
  (when (and ba (pos? (alength ba)))
    (read-object (ByteArrayInputStream. ba) allowed-prefixes)))
