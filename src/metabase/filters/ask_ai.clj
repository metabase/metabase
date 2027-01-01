(ns metabase.filters.ask-ai
  "Ask AI for the filter bar: turn a natural-language request into filter clauses for one stage of a query."
  (:require
   [java-time.api :as t]
   [metabase.filters.ask-ai.clauses :as ask-ai.clauses]
   [metabase.filters.ask-ai.columns :as ask-ai.columns]
   [metabase.filters.ask-ai.glossary :as ask-ai.glossary]
   [metabase.filters.ask-ai.prompt :as ask-ai.prompt]
   [metabase.glossary.core :as glossary]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.schema.ref :as lib.schema.ref]
   [metabase.metabot.core :as metabot]
   [metabase.query-permissions.core :as query-perms]
   [metabase.query-processor.core :as qp]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:private max-prompt-chars
  "Limit the length of a request's natural-language prompt, in characters."
  500)

(def ^:private max-answer-tokens 2048)

(def ^:private timeout-ms
  "The deadline of the model call, from its start, in milliseconds."
  5000)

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

(defn- check-stage
  [query stage-number]
  (let [n (lib/stage-count query)]
    (when-not (<= (- n) stage-number (dec n))
      (throw (ex-info (tru "The query has no stage {0}." stage-number)
                      {:status-code 400, :errors {:stage (tru "not a stage of the query")}})))))

(mu/defn ask-ai! :- ::response
  "`{:filters clauses}`, the filter clauses that answer the request's `:prompt` for stage `:stage` of its `:query`, to
  be applied together. `audience` is the Metabot audience the request serves, `:internal` or `:embedded`.

  Throws the typed error of [[metabot/check-ai-feature!]] when the feature can't call its model for `audience`, and a
  403 when the current user may not run `:query`. Both checks run before any data is read for the prompt. Throws a 400
  when `:stage` is not a stage of `:query`, a 422 with the error code `no_filterable_columns` when none of `:columns`
  can go to the model, a 422 with `invalid_filters` when the model's answer has a filter that can't be built, and any
  typed error of [[metabot/call-llm!]]."
  [{:keys [prompt query stage columns]} :- ::request
   audience                             :- [:enum :internal :embedded]]
  ;; The usage-limit check caches its answer per request id. A fresh id gets the current limits, and the call reuses
  ;; the answer of this check.
  (let [request-id (str (random-uuid))]
    (metabot/check-ai-feature! :filters/ask-ai audience request-id)
    (query-perms/check-run-permissions-for-queries [query])
    (check-stage query stage)
    (let [prompt-columns (ask-ai.columns/prompt-columns query stage columns)]
      (when (empty? prompt-columns)
        (throw (ex-info (tru "Ask AI can''t filter on any of the columns of this question.")
                        {:status-code 422, :error-code "no_filterable_columns"})))
      (let [;; the zone the query runs in, so that "today" in the prompt and the dates counted back from it are the
            ;; warehouse's today
            now     (t/zoned-date-time (t/zone-id (qp/results-timezone-id (lib.metadata/database query))))
            entries (ask-ai.glossary/matching-entries (glossary/entries) prompt prompt-columns)
            answer  (metabot/call-llm! :filters/ask-ai
                                       {:audience   audience
                                        :prompt     (ask-ai.prompt/prompt prompt prompt-columns entries (t/local-date now))
                                        :response   {:schema      ask-ai.prompt/answer-schema
                                                     :max-tokens  max-answer-tokens
                                                     :temperature 0.0}
                                        :timeout-ms timeout-ms
                                        :request-id request-id})]
        {:filters (lib/prepare-for-serialization ::lib.schema/filters
                                                 (ask-ai.clauses/filter-clauses prompt-columns answer now))}))))
