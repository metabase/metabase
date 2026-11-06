(ns hooks.metabase.toucan.proven-write
  "Lint that a Toucan 2 write of a proven model runs inside a gate, so it is reported as `:metabase/unproven-write`.

  A proven model is one in the `:models` set of the linter's config, a model whose rows production code writes only
  from sealed recognitum values. A gate is a `metabase.util.recognitum.malli/defn` with a recognitum-typed parameter;
  [[hooks.metabase.util.recognitum.malli/gate-defn]] marks its body with `[:context :metabase/gate]`. Only a call
  whose model argument is a literal `:model/X`, or `[:model/X & columns]`, is checked: `t2/save!` takes an instance,
  and a model in a variable could be any model.

  Kondo runs one `:analyze-call` hook per var, so this hook also runs
  [[hooks.metabase.toucan.db-ns/lint-query-call]]. A gated write of a proven model is exempt from that hook's
  `<module>.db` rule: the gate is where those writes are confined, and it must live where its types do."
  (:require
   [clj-kondo.hooks-api :as hooks]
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

(defn lint-write-call
  "Register a `:metabase/unproven-write` finding for a write of a proven model outside a gate, then run
  [[db-ns/lint-query-call]]. Returns `input` unchanged."
  [{:keys [node config context filename] :as input}]
  (let [model   (model node)
        proven? (contains? (set (get-in config [:linters :metabase/unproven-write :models])) model)
        gated?  (true? (:metabase/gate context))]
    (when (and proven? (not gated?) (not (db-ns/test-file? filename)))
      (let [fn-node (first (:children node))]
        (hooks/reg-finding!
         (assoc (meta fn-node)
                :message (format "`%s` writes %s, a proven model, outside a gate: write it in a `metabase.util.recognitum.malli/defn` that takes a sealed value"
                                 (hooks/sexpr fn-node) model)
                :type :metabase/unproven-write))))
    (db-ns/lint-query-call (cond-> input
                             (and proven? gated?) (assoc :metabase/gated-proven-write? true)))
    input))
