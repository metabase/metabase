(ns metabase.lib.parameters
  "TODO (Cam 10/10/25) -- all this code is only necessary because the `:dimension` 'clause' in a parameter/parameter
  mapping `:target` does not use standard MBQL 5 clause syntax. I avoided the change to avoid breaking all the
  existing code that manipulates MBQL 4 by hand. Most of the BE code in question has been ported, except for drivers
  parameter code. The FE code still creates these by hand. One of these days we'll want to go clean all this stuff up.

  See https://metaboat.slack.com/archives/C0645JP1W81/p1760128892249879"
  (:refer-clojure :exclude [get-in])
  (:require
   [metabase.lib.convert :as lib.convert]
   [metabase.lib.options :as lib.options]
   [metabase.lib.ref :as lib.ref]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.lib.schema.ref :as lib.schema.ref]
   [metabase.lib.schema.template-tag :as lib.schema.template-tag]
   [metabase.util.malli :as mu]
   [metabase.util.performance :refer [get-in]]))

(mu/defn- parameter-target-template-tag :- [:maybe ::lib.schema.parameter/template-tag]
  [target :- ::lib.schema.parameter/target]
  (case (first target)
    :dimension (let [[_tag dimension] target]
                 (case (first dimension)
                   :template-tag dimension
                   nil))
    :variable (let [[_tag variable] target]
                (case (first variable)
                  :template-tag variable
                  nil))
    nil))

(mu/defn parameter-target-template-tag-name :- [:maybe :string]
  "If parameter `:target` is a `:template-tag` psuedo-clause, return the name of the template tag it references."
  [target :- ::lib.schema.parameter/target]
  (when-let [[_tag tag-name] (parameter-target-template-tag target)]
    (cond
      (string? tag-name) tag-name
      (map? tag-name)    (:id tag-name))))

(mu/defn- template-tag-targets
  "The `:target`s that point to `tag`: `[:dimension ...]` for field filters and temporal units, `[:variable ...]` for
  other tags, each by tag name or by tag id."
  [tag :- ::lib.schema.template-tag/template-tag]
  (let [target-type (case (:type tag)
                      (:dimension :temporal-unit) :dimension
                      :variable)]
    #{[target-type [:template-tag (:name tag)]]
      [target-type [:template-tag {:id (:id tag)}]]}))

(defn template-tag-target-pred
  "Return a predicate that is true for a parameter `:target` that points to template `tag`. Parameter substitution
  uses this to give each tag its values, so anything that must agree with substitution should use it too."
  [tag]
  (let [targets (template-tag-targets tag)]
    (fn tag-target? [param-target]
      (and (vector? param-target)
           (> (count param-target) 1)
           (contains? targets (subvec param-target 0 2))
           ;; legacy dimension params come without stage-number, 0 is the default. Native queries have one stage,
           ;; so tags have no `:stage-number` yet; if that changes, it must match the target's.
           (= (get-in param-target [2 :stage-number] 0)
              (get tag :stage-number 0))))))

(mu/defn- parameter-target-legacy-field-ref :- [:maybe ::lib.schema.parameter/target.legacy-field-ref]
  [target :- ::lib.schema.parameter/target]
  (case (first target)
    :dimension (let [[_tag dimension] target]
                 (case (first dimension)
                   :field dimension
                   nil))
    :variable  (let [[_tag variable] target]
                 (case (first variable)
                   :field variable
                   nil))
    :field     target
    nil))

(mu/defn parameter-target-field-ref :- [:maybe :mbql.clause/field]
  "If a parameter `:target` wraps a legacy `:field` ref, find it, convert it to MBQL 5, and return it."
  [target :- ::lib.schema.parameter/target]
  (some-> target parameter-target-legacy-field-ref lib.convert/->mbql5))

(mu/defn parameter-target-field-id :- [:maybe ::lib.schema.id/field]
  "If a parameter `:target` wraps a field ID ref return the Field ID."
  [target :- ::lib.schema.parameter/target]
  (some-> target parameter-target-field-ref lib.ref/field-ref-id))

(mu/defn parameter-target-field-name :- [:maybe :string]
  "If a parameter `:target` wraps a field name ref return the Field ID."
  [target :- ::lib.schema.parameter/target]
  (some-> target parameter-target-field-ref lib.ref/field-ref-name))

(mu/defn parameter-target-field-options :- [:maybe ::lib.schema.ref/field.options]
  "If a parameter `:target` wraps a `:field` ref return the ref options map."
  [target :- ::lib.schema.parameter/target]
  (some-> target parameter-target-field-ref lib.options/options))

(mu/defn- parameter-target-legacy-expression-ref :- [:maybe ::lib.schema.parameter/target.legacy-expression-ref]
  [target :- ::lib.schema.parameter/target]
  (case (first target)
    :dimension (let [[_tag dimension] target]
                 (case (first dimension)
                   :expression dimension
                   nil))
    nil))

(mu/defn parameter-target-expression-ref :- [:maybe :mbql.clause/expression]
  "If a parameter `:target` wraps a legacy `:expression` ref, find it, convert it to MBQL 5, and return it."
  [target :- ::lib.schema.parameter/target]
  (some-> target parameter-target-legacy-expression-ref lib.convert/->mbql5))

(mu/defn parameter-target-expression-name :- [:maybe :string]
  "If a parameter `:target` wraps an `:expression` ref return the expression name."
  [target :- ::lib.schema.parameter/target]
  (some-> target parameter-target-expression-ref lib.ref/expression-ref-name))

(mu/defn parameter-target-expression-options :- [:maybe ::lib.schema.ref/expression.options]
  "If a parameter `:target` wraps an `:expression` ref return the ref options map."
  [target :- ::lib.schema.parameter/target]
  (some-> target parameter-target-expression-ref lib.options/options))

(mu/defn parameter-target-is-dimension?
  "Whether a parameter `:target` is a `:dimension` psuedo-clause. (Generally, you don't want to check this because it's
  pretty meaningless) -- see thread https://metaboat.slack.com/archives/C0645JP1W81/p1760128892249879 for more
  details."
  [target :- ::lib.schema.parameter/target]
  (case (first target)
    :dimension true
    false))

(mu/defn parameter-target-dimension-options :- [:maybe ::lib.schema.parameter/dimension.options]
  "If parameter `:target` is a `:dimension` pseudo-clause, return the options map associated with it, if any."
  [target :- ::lib.schema.parameter/target]
  (case (first target)
    :dimension (let [[_tag _dimension opts] target]
                 opts)
    nil))

(mu/defn parameter-target-stage-number :- :int
  "Return the stage-number from a parameter target's dimension options,
   or 0 (first stage) if not specified."
  [target :- ::lib.schema.parameter/target]
  (or (some-> target parameter-target-dimension-options :stage-number)
      0))

(mu/defn update-parameter-target-field-ref :- ::lib.schema.parameter/target
  "If parameter `:target` wraps a legacy `:field` ref, convert it to MBQL 5, apply `(f field-ref)`, convert the result
  back to legacy, and place it back in the target. If there is no `:field` ref, returns target unchanged."
  [target :- ::lib.schema.parameter/target
   f      :- ifn?]
  (if-let [field-ref (parameter-target-field-ref target)]
    (let [new-legacy-ref (-> (f field-ref)
                             lib.convert/->legacy-MBQL-ref)]
      (case (first target)
        :dimension (let [[tag _ref opts] target]
                     (cond-> [tag new-legacy-ref]
                       opts (conj opts)))
        :variable  (let [[tag _ref] target]
                     [tag new-legacy-ref])
        :field     new-legacy-ref
        target))
    target))

(mu/defn update-parameter-target-dimension-options :- ::lib.schema.parameter/target
  "If parameter `:target` is a `:dimension` pseudo-clause, update the options map associated with it, if any. If it is
  not a `:dimension` psuedo-clause, this function no-ops."
  [target :- ::lib.schema.parameter/target
   f      :- ifn?]
  (case (first target)
    :dimension (let [[_tag dimension opts] target]
                 [:dimension dimension (f opts)])
    target))
