(ns metabase.util.malli.schema-size-test
  "In prod, `mu/defn` checks its arguments in `:instrument/args` and `:instrument/always` namespaces, and every endpoint
  checks its request.
  The first check of a schema compiles a validator for it, which stays cached.
  A bare registry keyword compiles a fresh copy of the schema it names, and `:map` and `:multi` compile every child up
  front, so a large schema repeated by bare keyword multiplies.
  The search index row once held over 400 MB this way, until it referred to its expressions with `[:ref ...]`."
  (:require
   [clojure.java.classpath :as classpath]
   [clojure.test :refer :all]
   [clojure.tools.namespace.file :as ns.file]
   [clojure.tools.namespace.find :as ns.find]
   [malli.core :as mc]
   [metabase.api.macros :as api.macros]
   [metabase.config.core :as config]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(def ^:private max-visits
  "How many schemas a walk that expands bare keywords may visit.
  The largest checked schemas visit about 7,000, and the search index row that held 400 MB visited over 100,000."
  50000)

(defn- schema-size
  "How much compiling `schema` builds up front, as `{:visits n, :expanded {registry-key [n schema]}}`.
  The `:visits` count is each schema a walk visits, expanding bare registry keywords but not `[:ref ...]`, whose
  targets compile lazily and once.
  The `:expanded` map gives each bare keyword expanded, how many times, and the schema it resolved to there.
  The walk stops past `max-visits`, so a schema over it reports `(inc max-visits)` visits."
  [schema]
  (let [visits   (volatile! 0)
        expanded (volatile! {})]
    (try
      (mc/walk schema
               (fn [s _path _children _options]
                 (when (> (vswap! visits inc) max-visits)
                   (throw (ex-info "over" {::over true})))
                 (when (and (= ::mc/schema (mc/type s)) (keyword? (mc/form s)))
                   (vswap! expanded update (mc/form s) (fn [[n _]] [(inc (or n 0)) s])))
                 s)
               {::mc/walk-schema-refs true})
      (catch clojure.lang.ExceptionInfo e
        (when-not (::over (ex-data e))
          (throw e))))
    {:visits @visits, :expanded @expanded}))

(defn- require-instrumented-namespaces!
  "Require and return the source namespaces whose `ns` form has `:instrument/args` or `:instrument/always` metadata.
  Some load only on demand in the app, so they are found from source rather than from what is loaded."
  []
  (let [ns-symbs (for [file  (mapcat ns.find/find-sources-in-dir (classpath/classpath-directories))
                       :let  [ns-symb (second (ns.file/read-file-ns-decl file))
                              attrs   (meta ns-symb)]
                       :when (or (:instrument/args attrs) (:instrument/always attrs))]
                   ns-symb)]
    (apply require ns-symbs)
    ns-symbs))

(defn- argument-schemas
  "The argument schemas of the `mu/defn`s in the namespaces named by `ns-symbs`, as their var metadata records them.
  Map varargs (`& {:keys [...]} :- ...`) record `[:* :any]` there, so their schemas go unchecked here."
  [ns-symbs]
  (for [ns-symb                ns-symbs
        [var-symb a-var]       (ns-interns ns-symb)
        :let                   [fn-schema (:schema (meta a-var))]
        :when                  (vector? fn-schema)
        [_ input _output]      (case (first fn-schema)
                                 :=>       [fn-schema]
                                 :function (rest fn-schema)
                                 [])
        :when                  (and (vector? input) (= :cat (first input)))
        [i schema]             (map-indexed vector (rest input))
        :when                  (not= schema :any)]
    {:checked [(symbol (str ns-symb) (str var-symb)) i]
     :schema  schema}))

(defn- endpoint-request-schemas
  "Each endpoint's route, query, body and request schema."
  []
  (for [nmspace            (all-ns)
        [_ {:keys [form]}] (api.macros/ns-routes nmspace)
        param              [:route :query :body :request]
        :let               [schema (get-in form [:params param :schema])]
        :when              schema]
    {:checked [(ns-name nmspace) (:method form) (get-in form [:route :path]) param]
     :schema  schema}))

(defn- load-everything!
  "Load what the app loads at startup, so every schema these checks name is registered."
  []
  (require 'metabase.core.init 'metabase.api-routes.core)
  (when config/ee-available?
    (require 'metabase-enterprise.core.init 'metabase-enterprise.api-routes.routes)))

(defn- largest-bare-keywords
  "The three registry keys in `expanded`, as [[schema-size]] returns it, whose expansions visit the most schemas."
  [expanded]
  (->> expanded
       (sort-by (fn [[_k [n schema]]] (* n (:visits (schema-size schema)))) >)
       (take 3)
       (map key)))

(defn- oversized
  "The entries of `checked-schemas` whose schema visits more than `max-visits` or fails to build.
  Each is `{:checked ..., :visits n, :largest-bare-keywords [...]}` or `{:checked ..., :error message}`."
  [checked-schemas]
  (into []
        (keep (fn [{:keys [checked schema]}]
                (try
                  (let [{:keys [visits expanded]} (schema-size schema)]
                    (when (> visits max-visits)
                      {:checked               checked
                       :visits                visits
                       :largest-bare-keywords (largest-bare-keywords expanded)}))
                  (catch Throwable e
                    {:checked checked, :error (ex-message e)}))))
        checked-schemas))

(mr/def ::leaf
  (into [:map] (for [k (range 200)] [(keyword (str "k" k)) :int])))

(mr/def ::cheap
  :int)

(deftest schema-size-test
  (testing "a bare keyword that repeats a large schema goes over the limit, and `[:ref ...]` does not"
    (let [row (fn [child] (into [:map] (for [k (range 300)] [(keyword (str "c" k)) child])))]
      (is (> (:visits (schema-size (row ::leaf))) max-visits))
      (is (< (:visits (schema-size (row [:ref ::leaf]))) 1000)))))

(deftest oversized-test
  (let [row (into [:map [:cheap (into [:tuple] (repeat 400 ::cheap))]]
                  (for [k (range 300)] [(keyword (str "c" k)) ::leaf]))]
    (testing "an oversized schema names first the bare keyword that expands most, not the most frequent"
      (is (= [{:checked :row, :visits (inc max-visits), :largest-bare-keywords [::leaf ::cheap]}]
             (oversized [{:checked :row, :schema row}
                         {:checked :small, :schema [:map [:a ::leaf]]}])))))
  (testing "a bare keyword from a local registry is ranked in that registry"
    (is (=? [{:checked :local, :largest-bare-keywords [::leaf ::local]}]
            (oversized [{:checked :local
                         :schema  [:schema {:registry {::local :int}}
                                   (into [:map [:l ::local]]
                                         (for [k (range 300)] [(keyword (str "c" k)) ::leaf]))]}]))))
  (testing "a schema that fails to build is reported"
    (is (=? [{:checked :broken, :error string?}]
            (oversized [{:checked :broken, :schema [:map [:a ::no-such-schema]]}])))))

(def ^:private oversized-message
  (str "Each of these compiles into a validator that prod keeps cached. Refer to a large schema that repeats with"
       " `[:ref ::x]` instead of a bare keyword, or fix the schema that fails to build. See \"Big or recursive"
       " schemas\" in .claude/skills/_shared/clojure-style-guide.md."))

(deftest argument-schemas-stay-small-test
  (load-everything!)
  (let [namespaces (require-instrumented-namespaces!)]
    (testing "the scan finds the namespaces it should"
      (is (some #{'metabase.search.db} namespaces)))
    (let [checked-schemas (argument-schemas namespaces)]
      (is (seq checked-schemas))
      (is (= [] (oversized checked-schemas)) oversized-message))))

(deftest endpoint-request-schemas-stay-small-test
  (load-everything!)
  (let [checked-schemas (endpoint-request-schemas)]
    (is (seq checked-schemas))
    (is (= [] (oversized checked-schemas)) oversized-message)))
