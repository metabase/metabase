(ns metabase.util.recognitum.toucan
  "The guard of proven models: an insert or update of a model that [[proven-model!]] made a proven model fails unless
  the thread opened the model, through [[u.rec/with-proven-write]] or [[u.rec/with-unproven-write]]. It runs no
  statement of its own.

  The guard is against mistakes, and Toucan calls it when it builds the statement of a write that names the model. So
  it does not see:
  - a delete;
  - a write that names the table, or raw SQL;
  - an update of a model with a `before-update` hook that matches no row or changes no column, which builds no
    statement.
  The `before-update` hooks of a refused update have already run. An open model takes any row: the guard does not
  compare the row with the sealed value. Code that the write function starts on another thread with `future` or
  `bound-fn` finds the models open, also after the write function returns."
  (:require
   [metabase.util.recognitum :as u.rec]
   [methodical.core :as methodical]
   [toucan2.pipeline :as t2.pipeline]))

(set! *warn-on-reflection* true)

(defn proven-model!
  "Make `model` a proven model: only a function that opens it with [[u.rec/with-proven-write]], or a
  [[u.rec/with-unproven-write]], may insert into it or update it. Call it in the namespace that defines `model`."
  [model]
  (derive model ::u.rec/proven-model))

(defn- check-open!
  [query-type model]
  (when-not (u.rec/open? model)
    (throw (ex-info (format (str "%s is a proven model: insert or update it through the write functions of its model namespace, "
                                 "each of which takes a sealed value, or name the exception with u.rec/with-unproven-write")
                            model)
                    {:status-code 500
                     :model       model
                     :query-type  query-type}))))

(methodical/defmethod t2.pipeline/build :before [:toucan.query-type/insert.* ::u.rec/proven-model :default]
  [query-type model _parsed-args resolved-query]
  (check-open! query-type model)
  resolved-query)

(methodical/defmethod t2.pipeline/build :before [:toucan.query-type/update.* ::u.rec/proven-model :default]
  [query-type model _parsed-args resolved-query]
  (check-open! query-type model)
  resolved-query)
