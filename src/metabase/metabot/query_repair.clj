(ns metabase.metabot.query-repair
  "Repair of structured queries that lost their `:lib/*` keys.

  A query in conversation state persisted before the viewing context kept its `:lib/*` keys (BOT-2410), or one a
  client sends without them, has no `:lib/type` and no `:lib/uuid`s. Normalization gives each aggregation a fresh
  `:lib/uuid`, so a ref to an aggregation, such as an order-by on it, names a uuid that no aggregation carries. When
  the stage has one aggregation the ref can only mean that one, and it is pointed there.

  [[repair-stripped-query]] runs on every query of conversation state as it is normalized, so every tool reads a
  valid MBQL 5 query. [[normalize-query]] is the same repair for a query on its way to the frontend; see
  [[metabase.metabot.agent.links/->frontend-query]]."
  (:require
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.util.log :as log]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(defn normalize-query
  "Normalize `query` as MBQL 5 and repoint its dangling aggregation refs; see
  [[lib/repoint-dangling-aggregation-refs]]. Throws when `query` does not normalize. The result is not
  validated: a ref that could mean any of several aggregations stays dangling."
  [query]
  (lib/repoint-dangling-aggregation-refs (lib/normalize ::lib.schema/query query)))

(defn repair-stripped-query
  "Repair `query` for conversation state when it is a structured query without its `:lib/type`: normalize it and
  repoint its dangling aggregation refs. Any other value is returned unchanged, and so is a query whose repair is
  not a valid query, or does not normalize at all: state must read even when it holds a query no tool can run, and
  the tools' own guards word the refusal."
  [query]
  (if (and (map? query) (:stages query) (not (:lib/type query)))
    (try
      (let [repaired (normalize-query query)]
        (if (mr/validate ::lib.schema/query repaired)
          repaired
          query))
      (catch Exception e
        (log/warn e "Failed to repair a query without :lib/type in conversation state")
        query))
    query))
