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
   (java.io ByteArrayInputStream InputStream InvalidClassException ObjectInputFilter ObjectInputFilter$Config
            ObjectInputFilter$FilterInfo ObjectInputFilter$Status ObjectInputStream)))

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

(def ^:private max-array-length
  "The longest array [[allow-list-filter]] accepts."
  ;; Clojure's vectors, sets and hash maps serialize as arrays of at most 32 elements, so this is far above any real
  ;; value. A forged length would otherwise make the reader allocate the array, which can exhaust the heap.
  1000000)

(def ^:private max-depth
  "The deepest nesting of objects [[allow-list-filter]] accepts."
  ;; Each level of map or vector nesting adds about two, and job data measured 3 to 24 deep, a 100,000-key map
  ;; included. A list adds one level per element, so a 300-element list is 301 deep: job data must not hold long
  ;; lists. On a thread with a 512 KB stack, reading overflows the stack between 500 and 1,000 deep, so this refuses
  ;; first.
  200)

(defn- over-limit
  "What the filter `info` describes that is over [[max-array-length]] or [[max-depth]], or nil when nothing is."
  [^ObjectInputFilter$FilterInfo info]
  ;; The class is nil for an array of a class this JVM lacks.
  (let [c (.serialClass info)]
    (cond
      (> (.arrayLength info) max-array-length)
      (format "%s of %d elements" (if c (.getTypeName c) "an array") (.arrayLength info))

      (> (.depth info) max-depth)
      (format "%s nested %d deep" (if c (.getTypeName c) "an object") (.depth info)))))

(def ^:private ^String refusal-reason
  "The reason in the `InvalidClassException` that [[read-object]] throws for a class outside the allow-list."
  "not in the deserialization allow-list")

(def ^:private ^String over-limit-reason
  "The reason in the `InvalidClassException` that [[read-object]] throws for data over [[max-array-length]] or
  [[max-depth]]."
  "over the deserialization limits")

(defn- reporting-filter
  "An `ObjectInputFilter` that allows only classes under one of `prefixes`, plus primitive array elements, and
  nothing over [[max-array-length]] or [[max-depth]].
  It calls `on-reject`, when given, with the reason and the class name or the description of what was over a limit."
  ^ObjectInputFilter [prefixes on-reject]
  (let [prefixes (vec prefixes)
        reject   (fn [reason what]
                   (when on-reject
                     (on-reject reason what))
                   ObjectInputFilter$Status/REJECTED)]
    (reify ObjectInputFilter
      (checkInput [_ info]
        (let [c (.serialClass info)]
          (if-let [what (over-limit info)]
            (reject over-limit-reason what)
            (if (nil? c)
              ObjectInputFilter$Status/ALLOWED        ; no class to check (array lengths, back-refs, …)
              (let [element (element-class c)
                    n       (.getName element)]
                (if (or (.isPrimitive element)
                        (allowed-name? prefixes n))
                  ObjectInputFilter$Status/ALLOWED
                  (reject refusal-reason n))))))))))

(defn allow-list-filter
  "An `ObjectInputFilter` allowing only classes under one of `prefixes` (plus primitive array elements), rejecting
  everything else, and anything over [[max-array-length]] or [[max-depth]].
  The prefixes are the full allow-list, e.g. `(conj clojure-data-prefixes \"my.wrapper.\")`.
  Attach it via `.setObjectInputFilter` to one stream you control; it is not for process-wide use."
  ^ObjectInputFilter [prefixes]
  (reporting-filter prefixes nil))

(def ^:private refusal-suffixes
  "How the message of a refusal ends: `InvalidClassException` puts the class name, then a semicolon and a space, then
  the reason."
  (mapv #(str "; " %) [refusal-reason over-limit-reason]))

(defn- refusal
  "The `InvalidClassException` that [[read-object]] throws for `what`, a class name or what was over a limit, with
  `reason`, caused by `cause`."
  ^InvalidClassException [^String what ^String reason ^Throwable cause]
  (doto (InvalidClassException. what reason)
    (.initCause cause)))

(defn refused-class-name
  "The name of the class that `e` refused, or a description of what was over a limit, when `e` is the exception
  [[read-object]] throws for what its filter rejects, or nil otherwise."
  [e]
  (when (instance? InvalidClassException e)
    (let [^String message (ex-message e)]
      (when (and message (some #(.endsWith message ^String %) refusal-suffixes))
        (.-classname ^InvalidClassException e)))))

(defn- relabel-filter-rejection
  "`e`, an `InvalidClassException` thrown while reading, as a refusal of what this stream's filter last rejected when
  `e` is the JDK's own rejection by that filter, or `e` itself otherwise.
  `rejected` is `[reason what]`, or nil when the filter rejected nothing."
  ^InvalidClassException [^InvalidClassException e rejected]
  ;; A rejection by the filter carries only the JDK's message. Any other `InvalidClassException`, such as a
  ;; `serialVersionUID` mismatch thrown after a class's own `readObject` swallowed a rejection, keeps its own message
  ;; even when the filter named a class earlier.
  (if-let [[reason what] (when (= "filter status: REJECTED" (ex-message e)) rejected)]
    (refusal what reason e)
    e))

(defn- refuse-missing-class
  "`e`, the `ClassNotFoundException` for a class this JVM lacks, as a refusal when the class is outside
  `allowed-prefixes`, or `e` itself otherwise."
  ^Exception [^ClassNotFoundException e allowed-prefixes]
  ;; A class this JVM lacks never reaches the filter by name: the JDK passes the filter a nil class after the lookup
  ;; fails. The exception names the class, so one outside the allow-list is refused here instead, and every node gives
  ;; the same answer for the same bytes.
  (if-let [class-name (ex-message e)]
    (let [[_ component-name] (re-matches #"\[+L([^;]+);" class-name)
          element-name       (or component-name class-name)]
      (if (allowed-name? allowed-prefixes element-name)
        e
        (refusal element-name refusal-reason e)))
    e))

(defn refusal?
  "Whether `e` is the exception [[read-object]] throws for a class outside the allow-list or data over its limits,
  and not another `InvalidClassException` such as a `serialVersionUID` mismatch or a JVM-wide filter's refusal."
  [e]
  (some? (refused-class-name e)))

(defn- jvm-serial-filter
  "The JVM-wide deserialization filter an operator set, such as with `jdk.serialFilter`, or nil when there is none."
  ^ObjectInputFilter []
  (ObjectInputFilter$Config/getSerialFilter))

(defn- stream-filter
  "The filter for one stream: an [[allow-list-filter]] of `allowed-prefixes` that calls `on-reject` with the reason
  and what it rejects, merged with the JVM-wide filter when there is one, so the stream rejects what either rejects."
  ^ObjectInputFilter [allowed-prefixes on-reject]
  ;; Setting a stream's filter replaces the JVM-wide one the stream started with, which would drop an operator's limits
  ;; and rejected classes.
  (let [ours (reporting-filter allowed-prefixes on-reject)]
    (if-let [jvm (jvm-serial-filter)]
      (ObjectInputFilter/merge ours jvm)
      ours)))

(defn read-object
  "Read one object from `in` through an [[allow-list-filter]] of `allowed-prefixes`, closing the stream.
  A class outside the allow-list throws an `InvalidClassException` that [[refusal?]] recognizes, naming the class,
  rather than being constructed, whether or not this JVM has the class.
  So does an array longer than [[max-array-length]] or nesting deeper than [[max-depth]], naming what was over and
  giving its own reason.
  A JVM-wide filter, when an operator set one, applies too; what only it rejects throws the JDK's own
  `InvalidClassException`, which [[refusal?]] does not recognize.
  Returns nil for a nil or empty stream."
  [^InputStream in allowed-prefixes]
  (when (and in
             (not (and (instance? ByteArrayInputStream in)
                       (zero? (.available ^ByteArrayInputStream in)))))
    (let [rejected (volatile! nil)]
      (try
        (with-open [ois (doto (ObjectInputStream. in)
                          (.setObjectInputFilter (stream-filter allowed-prefixes #(vreset! rejected [%1 %2]))))]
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
