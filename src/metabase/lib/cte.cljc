(ns metabase.lib.cte
  "Accessors for the `:ctes` key on a query — named, query-scoped common table expressions."
  (:refer-clojure :exclude [mapv])
  (:require
   [medley.core :as m]
   [metabase.lib.cte.view :as lib.cte.view]
   [metabase.lib.metadata.calculation :as lib.metadata.calculation]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.util :as lib.util]
   [metabase.util.i18n :as i18n]
   [metabase.util.malli :as mu]
   [metabase.util.performance :as perf :refer [mapv]]))

(mu/defn ctes :- [:maybe [:ref ::lib.schema/ctes]]
  "The CTEs declared on `query`."
  [query :- ::lib.schema/query]
  (:ctes query))

(mu/defn cte-by-name :- [:maybe [:ref ::lib.schema/cte-definition]]
  "The CTE with `cte-name`, or nil."
  [query    :- ::lib.schema/query
   cte-name :- :string]
  (perf/some #(when (= (:cte-name %) cte-name) %) (ctes query)))

(mu/defn find-cte :- [:maybe [:ref ::lib.schema/cte-definition]]
  "The CTE with `cte-uuid`, found by walking the tree rooted at `query-like`."
  [query-like :- [:maybe [:ref ::lib.util/query-like]]
   cte-uuid   :- :string]
  (lib.cte.view/find-cte-in-tree query-like cte-uuid))

(def ^{:arglists '([outer-query cte])} query-for-cte-body
  "A workable query whose shape is the body of `cte` executed in the scope of `outer-query`."
  lib.cte.view/query-for-cte-body)

(def ^{:arglists '([outer-query cte])} transitive-cte-deps
  "The set of CTE `:lib/uuid`s that `cte`'s body transitively references via `:source-cte`."
  lib.cte.view/transitive-cte-deps)

(def ^{:arglists '([query-like])} source-cte-uuids
  "The set of `:source-cte` UUIDs referenced anywhere inside `query-like`."
  lib.cte.view/source-cte-uuids)

(defn- cte-by-name-or-throw [query cte-name]
  (or (cte-by-name query cte-name)
      (throw (ex-info (i18n/tru "No CTE named {0} declared on query" (pr-str cte-name))
                      {:cte-name      cte-name
                       :declared-ctes (mapv :cte-name (:ctes query))}))))

(mu/defn cte-metadata :- [:ref ::lib.schema/cte-definition]
  "Return the CTE declared on `query` with name `cte-name`. The returned value can be used anywhere a source table or
  card is used — e.g. passed to [[metabase.lib.core/returned-columns]] or [[metabase.lib.core/join-clause]]."
  [query    :- ::lib.schema/query
   cte-name :- :string]
  (cte-by-name-or-throw query cte-name))

(mu/defn with-source-cte :- ::lib.schema/query
  "Replace stage 0 of `query` with a stage that reads from the CTE named `cte-name` (which must be declared on `query`),
  dropping any later stages."
  [query    :- ::lib.schema/query
   cte-name :- :string]
  (let [cte (cte-by-name-or-throw query cte-name)]
    (assoc query :stages [{:lib/type   :mbql.stage/mbql
                           :source-cte (:lib/uuid cte)}])))

(mu/defn wrap-as-cte :- ::lib.schema/query
  "Return a new query whose stage 0 reads from `query` registered as a CTE named `cte-name`.

  Pre-existing CTEs on `query` are carried forward on the result."
  [query    :- ::lib.schema/query
   cte-name :- :string]
  (let [cte-uuid (str (random-uuid))
        cte      {:lib/type :mbql/cte
                  :lib/uuid cte-uuid
                  :cte-name cte-name
                  :query    (dissoc query :ctes :lib/metadata :database)}]
    (-> {:lib/type :mbql/query
         :database (:database query)
         :ctes     (conj (vec (:ctes query)) cte)
         :stages   [{:lib/type   :mbql.stage/mbql
                     :source-cte cte-uuid}]}
        (m/assoc-some :lib/metadata (:lib/metadata query)))))

(mu/defmethod lib.metadata.calculation/returned-columns-method :mbql/cte :- ::lib.metadata.calculation/returned-columns
  [outer-query  :- ::lib.schema/query
   _stage-number :- :int
   cte          :- [:ref ::lib.schema/cte-definition]
   options      :- [:maybe ::lib.metadata.calculation/visible-columns.options]]
  (let [cte-name (:cte-name cte)]
    (mapv #(assoc % :lib/source :source/cte, :lib/cte-name cte-name)
          (lib.metadata.calculation/returned-columns
           (lib.cte.view/query-for-cte-body outer-query cte) -1 -1 options))))
