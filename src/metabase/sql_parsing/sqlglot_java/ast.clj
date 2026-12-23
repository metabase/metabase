(ns metabase.sql-parsing.sqlglot-java.ast
  "Wrappers for the common node operations of the Java port of sqlglot (`com.metabase:sqlglot-core`): parse,
  generate, walk, read and set arguments, build nodes. Function names follow the sqlglot Python API they stand in for
  (`sql_tools.py` is the reference).

  The other `metabase.sql-parsing.sqlglot-java.*` namespaces use these and also call the port's `Scope` and
  expression classes directly. The boundary is that directory, as [[metabase.sql-parsing.sqlglot-java]]
  describes."
  (:require
   [clojure.string :as str]
   [metabase.util :as u])
  (:import
   (com.metabase.sqlglot CharOffsets Generator ParseError SourceToken SqlGlot Tokenizer)
   (com.metabase.sqlglot.dialects Dialect)
   (com.metabase.sqlglot.expressions Ast AstNode Expr Expressions$Identifier Expressions$Semicolon Expressions$Table)
   (java.util List Map)
   (java.util.stream Stream)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ parse and generate ------------------------------------------------

;; The port, like Python, gives offsets in code points with `end` inclusive. Clojure indexes strings in UTF-16 code
;; units, so the functions here change each offset to a UTF-16 index with `CharOffsets`. The two differ only after a
;; character outside the Basic Multilingual Plane, such as an emoji.

(defn- utf16-positions!
  "Change the offsets that the parser recorded on each node of `stmts` to UTF-16 indexes into `sql`."
  [^String sql stmts]
  (when (not= (.length sql) (.codePointCount sql 0 (.length sql)))
    (let [offsets (CharOffsets/of sql)]
      (doseq [^Expr stmt stmts
              :when stmt
              ^Expr node (iterator-seq (.iterator ^Stream (.walk stmt)))
              :let [meta  (.meta node)
                    start (get meta "start")
                    end   (get meta "end")]
              :when (and start end)]
        (.put meta "start" (int (.index offsets (int start))))
        (.put meta "end" (int (dec (.index offsets (inc (int end)))))))))
  stmts)

(defn parse
  "Every statement in `sql`, as `sqlglot.parse` returns them: nil for the empty statement a stray semicolon leaves."
  ^List [^String sql ^String dialect]
  (utf16-positions! sql (SqlGlot/parse sql dialect)))

(defn nonempty-statements
  "`stmts` from [[parse]] without the empty ones (`_nonempty_statements`): a stray semicolon parses as nil, and a
  comment after a semicolon as a bare `Semicolon`."
  [stmts]
  (into [] (remove #(or (nil? %) (instance? Expressions$Semicolon %))) stmts))

(defn parse-one
  "The single statement in `sql` (`sqlglot.parse_one`)."
  ^Expr [^String sql ^String dialect]
  (first (utf16-positions! sql [(SqlGlot/parseOne sql dialect)])))

(defn sql
  "`expr` as SQL in `dialect` (`Expression.sql`)."
  ^String [^Expr expr ^String dialect]
  (SqlGlot/generate expr dialect))

(defn pretty-sql
  "`expr` as pretty-printed SQL in `dialect` (`Dialect.generate(pretty=True)`). `sql_tools.py` passes `copy=False`,
  but this copies the tree first: in place, Python writes each Postgres function parameter mode twice
  (`IN a INT IN`)."
  ^String [^Expr expr ^String dialect]
  (.sqlPretty (Generator/forDialect dialect) expr))

(defn tokenize
  "`sql` as `[token-type text start end]` tuples (`sqlglot.tokenize`), `end` exclusive."
  [^String sql ^String dialect]
  (let [offsets (CharOffsets/of sql)]
    (mapv (fn [^SourceToken token]
            [(str (.tokenType token)) (.text token) (.start offsets token) (.end offsets token)])
          (.tokenize (Tokenizer. dialect) sql))))

(defn token-spans
  "The tokens of `sql` as a map from each token's start offset to `[text end]`, `end` the offset of the token's last
  character."
  [^String sql ^String dialect]
  (let [offsets (CharOffsets/of sql)]
    (into {}
          (map (fn [^SourceToken token] [(.start offsets token) [(.text token) (dec (.end offsets token))]]))
          (.tokenize (Tokenizer. dialect) sql))))

;;; ------------------------------------------------------- nodes -------------------------------------------------------

(defn position
  "`[start end]`, the offsets of the first and last characters the parser read `node` from (`node.meta`), or nil when
  it recorded none."
  [^Expr node]
  (let [meta (.meta node)
        start (get meta "start")
        end   (get meta "end")]
    (when (and start end)
      [(long start) (long end)])))

(defn arg
  "The value of `node`'s argument `k` (`node.args.get(k)`)."
  [^Expr node ^String k]
  (when node
    (.get node k)))

(defn text
  "The text of `node`'s argument `k`, or \"\" when it has none (`node.text(k)`, behind `.table`, `.db`, `.catalog`)."
  ^String [^Expr node ^String k]
  (.text node k))

(defn node-name
  "`node.name`."
  ^String [^Expr node]
  (.name node))

(defn node-alias
  "`node.alias`, \"\" when it has none."
  ^String [^Expr node]
  (.alias node))

(defn this
  "`node.this`."
  [^Expr node]
  (.get node "this"))

(defn expressions
  "`node.expressions`."
  [^Expr node]
  (vec (.expressions node)))

(defn parent
  "`node.parent`."
  ^Expr [^Expr node]
  (.parent node))

(defn args
  "`node.args`, as a map of argument name to value."
  ^Map [^Expr node]
  (.args node))

(defn set-arg!
  "Set `node`'s argument `k` to `value` (`node.set(k, value)`). Returns `node`."
  ^Expr [^Expr node ^String k value]
  (.set node k value))

(defn copy-comments!
  "Give `to` the comments attached to `from`, if any (`to.add_comments(from.comments)`). Returns `to`."
  ^Expr [^Expr from ^Expr to]
  (when-let [comments (some-> from .rawComments seq)]
    (.addComments to (vec comments) false))
  to)

(defn replace!
  "Replace `node` in its tree with `replacement` (`node.replace(replacement)`)."
  [^Expr node replacement]
  (.replace node replacement))

(defn copy
  "A deep copy of `node`."
  ^Expr [^Expr node]
  (.copy node))

(defn- stream-seq [^Stream stream]
  (iterator-seq (.iterator stream)))

(defn find-all
  "Every node of one of `classes` under `node`, `node` included, breadth first (`node.find_all(*classes)`)."
  [^Expr node & classes]
  (stream-seq (.findAll node true ^"[Ljava.lang.Class;" (into-array Class classes))))

(defn walk
  "Every node under `node`, `node` included, breadth first (`node.walk()`)."
  [^Expr node]
  (stream-seq (.walk node)))

(defn dfs
  "Every node under `node`, `node` included, depth first, each before its children (`node.dfs()`)."
  [^Expr node]
  (stream-seq (.dfs node)))

(defn iter-expressions
  "`node`'s child nodes (`node.iter_expressions()`)."
  [^Expr node]
  (vec (.iterExpressions node)))

(defn quoted?
  "Whether `node` is a quoted identifier."
  [node]
  (and (instance? Expressions$Identifier node)
       (boolean (arg node "quoted"))))

(defn sql-name
  "The SQL name of the function `node` is (`Func.sql_name()`)."
  ^String [^Expr node]
  (let [definition (.definition node)]
    (or (first (.sqlNames definition))
        (-> (.name definition)
            (str/replace #"([a-z0-9])([A-Z])" "$1_$2")
            u/upper-case-en))))

;;; ---------------------------------------------------- builders ----------------------------------------------------

(defn create
  "A new node of the expression type `type-name` with `args` (`exp.<type-name>(**args)`)."
  (^Expr [^String type-name]
   (Ast/create type-name))
  (^Expr [^String type-name ^Map args]
   (Ast/create type-name args)))

(defn identifier
  "An identifier node (`exp.Identifier(this=name, quoted=quoted?)`)."
  ^Expr [^String name quoted?]
  (Ast/identifier name (boolean quoted?)))

(defn to-identifier
  "`name` as an identifier, quoted unless it is safe bare (`exp.to_identifier`)."
  ^Expr [^String name]
  (identifier name (not (Dialect/safeIdentifier name))))

(defn normalize-identifier
  "The identifier node `identifier` with its name as `dialect` resolves it, changed in place
  (`Dialect.get_or_raise(dialect).normalize_identifier(identifier)`)."
  ^Expr [^Expr identifier ^String dialect]
  (.normalizeIdentifier (Dialect/getOrRaise dialect) identifier))

(defn to-table
  "`table-name` as a Table node (`exp.to_table`): parsed in the default dialect, or, when that fails, split on dots
  into catalog, schema and table identifiers."
  ^Expr [^String table-name]
  (try
    (SqlGlot/parseOne table-name nil Expressions$Table)
    (catch ParseError e
      (let [[catalog db this] (take-last 3 (concat [nil nil] (str/split table-name #"\." 3)))]
        (when (str/blank? this)
          (throw e))
        (create "Table" (cond-> {"this" (to-identifier this)}
                          db      (assoc "db" (to-identifier db))
                          catalog (assoc "catalog" (to-identifier catalog))))))))

;;; ------------------------------------------------------ errors ------------------------------------------------------

(defn python-error
  "An exception for a failure `sql_tools.py` raises itself, which [[metabase.sql-parsing.sqlglot-java/parser]] reports
  under the Python error name `error-type`, e.g. `\"ValueError\"`."
  [error-type message]
  (ex-info message {::python-error-type error-type}))

(defn python-error-type
  "The Python error name of an exception made by [[python-error]], else nil."
  [e]
  (::python-error-type (ex-data e)))

(defn lower
  "`s` lower-cased, nil for nil."
  [s]
  (some-> s u/lower-case-en))

(defn instance-of-any?
  "Whether `node` is an instance of one of `classes`."
  [classes node]
  (some #(instance? ^Class % node) classes))

(defn ast-class
  "The port's class for the expression type `type-name`, e.g. `\"Select\"`."
  ^Class [^String type-name]
  (Class/forName (str "com.metabase.sqlglot.expressions.Expressions$" type-name)))

(defn ast-node?
  "Whether `x` is one of the port's AST nodes, which must never leave the shim."
  [x]
  (instance? AstNode x))
