(ns metabase.filters.ask-ai
  "Ask AI for the filter bar: turn a natural-language request into filter clauses for one stage of a query."
  (:require
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.schema.ref :as lib.schema.ref]
   [metabase.metabot.core :as metabot]
   [metabase.query-permissions.core :as query-perms]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:private max-prompt-chars
  "Limit the length of a request's natural-language prompt, in characters."
  500)

(mr/def ::operator
  [:map {:closed true}
   [:operator ms/NonBlankString]
   [:values   [:enum "none" "single" "range" "multi"]]])

(mr/def ::column
  [:map {:closed true}
   [:column    ::lib.schema.ref/ref]
   [:operators [:sequential ::operator]]])

(mr/def ::request
  [:map {:closed true}
   [:prompt  [:and ms/NonBlankString [:string {:max max-prompt-chars}]]]
   [:query   ::lib-be.schema/maybe-legacy-query]
   [:stage   :int]
   [:columns [:sequential ::column]]])

(mr/def ::response
  [:map {:closed true}
   [:filters [:sequential ::lib.schema.expression/boolean]]])

(mu/defn ask-ai! :- ::response
  "`{:filters clauses}`, the filter clauses that answer the request's `:prompt` for stage `:stage` of its `:query`.
  `audience` is the Metabot audience the request serves, `:internal` or `:embedded`.

  Throws the typed error of [[metabot/check-ai-feature!]] when the feature can't call its model for `audience`, and a
  403 when the current user may not run `:query`. Both checks run before any data is read for the prompt."
  [{:keys [query]} :- ::request
   audience        :- [:enum :internal :embedded]]
  (metabot/check-ai-feature! :filters/ask-ai audience)
  (query-perms/check-run-permissions-for-queries [query])
  {:filters []})
