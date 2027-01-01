(ns metabase.filters.api
  "`/api/filter-bar` endpoints."
  (:require
   [metabase.api.macros :as api.macros]
   [metabase.filters.ask-ai :as ask-ai]
   [metabase.metabot.core :as metabot]))

(api.macros/defendpoint :post "/ask-ai" :- ::ask-ai/response
  "Turn the natural-language `prompt` into filter clauses for stage `stage` of `query`. `columns` are the stage's
  columns that the filter bar offers, each with the operators it offers."
  [_route-params
   _query-params
   body :- ::ask-ai/request
   request]
  (ask-ai/ask-ai! body (metabot/ai-feature-request-audience request)))
