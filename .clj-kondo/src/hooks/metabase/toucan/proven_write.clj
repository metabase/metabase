(ns hooks.metabase.toucan.proven-write
  "Report as `:metabase/unproven-write` a Toucan 2 write of a proven model outside the namespace that writes it, a
  public var in such a namespace, and an exception to the rule in a namespace the config does not allow.

  The linter's `:models` config maps each proven model to its write namespace, where `metabase.util.recognitum/Write`
  is extended to the types whose values prove the model. A write of the model is reported anywhere else, unless it is
  inside a `metabase.util.recognitum/with-unproven-write` form, which names the exception and its reason. Production
  code may open such a form only in a namespace of the config's `:opening-namespaces` set. Only a call whose model
  argument is a literal `:model/X`, or `[:model/X & columns]`, is checked: `t2/save!` takes an instance, and a model in
  a variable could be any model. The run-time guard of `metabase.util.recognitum` sees those.

  Kondo runs one `:analyze-call` hook per var, so [[lint-write-call]] also runs
  [[hooks.metabase.toucan.db-ns/lint-query-call]]."
  (:require
   [clj-kondo.hooks-api :as hooks]
   [clojure.string :as str]
   [hooks.metabase.toucan.db-ns :as db-ns]))

(defn- model
  "The literal model keyword of a write call `node`, or nil."
  [node]
  (let [arg (second (:children node))
        arg (if (hooks/vector-node? arg) (first (:children arg)) arg)]
    (when (hooks/keyword-node? arg)
      (let [k (hooks/sexpr arg)]
        (when (= "model" (namespace k))
          k)))))

(defn- write-namespaces
  [config]
  (get-in config [:linters :metabase/unproven-write :models]))

(defn lint-write-call
  "Register a `:metabase/unproven-write` finding for a write of a proven model outside its write namespace and outside
  an opening, then run [[db-ns/lint-query-call]]. Returns `input` unchanged."
  [{:keys [node config context filename ns] :as input}]
  (let [model     (model node)
        write-ns  (get (write-namespaces config) model)
        opened?   (true? (:metabase/unproven-write-opening context))]
    (when (and write-ns (not= write-ns ns) (not opened?) (not (db-ns/test-file? filename)))
      (let [fn-node (first (:children node))]
        (hooks/reg-finding!
         (assoc (meta fn-node)
                :message (format "`%s` writes %s, a proven model, outside %s: extend `metabase.util.recognitum/Write` there, or name the exception with `u.rec/with-unproven-write`"
                                 (hooks/sexpr fn-node) model write-ns)
                :type :metabase/unproven-write))))
    (db-ns/lint-query-call input)
    input))

(defn unproven-write-opening
  "Mark the body of a `metabase.util.recognitum/with-unproven-write` form with `[:context
  :metabase/unproven-write-opening]`, which [[lint-write-call]] reads. Report a reason that is not a literal string,
  and a form in production code outside the config's `:opening-namespaces`."
  [{:keys [node config ns filename] :as input}]
  (let [[head _models reason] (:children node)]
    (when-not (and reason (string? (hooks/sexpr reason)))
      (hooks/reg-finding!
       (assoc (meta (or reason node))
              :message "`with-unproven-write` takes the reason for the exception as a literal string"
              :type :metabase/unproven-write)))
    (when-not (or (contains? (set (get-in config [:linters :metabase/unproven-write :opening-namespaces])) ns)
                  (db-ns/test-file? filename))
      (hooks/reg-finding!
       (assoc (meta head)
              :message (format "%s may not open proven models with `with-unproven-write`: write through `u.rec/write!`, or add the namespace to `:opening-namespaces` of `:metabase/unproven-write` in the linter's config"
                               ns)
              :type :metabase/unproven-write))))
  (assoc-in input [:context :metabase/unproven-write-opening] true))

(defn- private?
  [head name-node]
  (or (str/ends-with? (name (hooks/sexpr head)) "-")
      (some (fn [m]
              (let [v (hooks/sexpr m)]
                (or (= :private v) (and (map? v) (true? (:private v))))))
            (:meta name-node))))

(defn lint-public-def
  "Register a `:metabase/unproven-write` finding for a public var in a write namespace, whatever form defines it: only
  the methods of `metabase.util.recognitum/Write` may reach its writes."
  [{:keys [node config ns]}]
  (let [[head name-node] (:children node)]
    (when (and (contains? (set (vals (write-namespaces config))) ns)
               (hooks/token-node? head)
               (symbol? (hooks/sexpr head))
               (not (private? head name-node)))
      (hooks/reg-finding!
       (assoc (meta name-node)
              :message (format "%s is a write namespace: make `%s` private; callers write through `metabase.util.recognitum/write!`"
                               ns (hooks/sexpr name-node))
              :type :metabase/unproven-write)))))
