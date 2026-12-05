(ns metabase-enterprise.http-actions.parameter
  "The typed parameters of HTTP actions: checking a value against its parameter, the problems of a parameter itself,
  the parameters computed from a definition, how a template action narrows its template's, and the values of a call."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase.actions.core :refer [errors-summary]]
   [metabase.util :as u]
   [metabase.util.humanization :as u.humanization]
   [metabase.util.i18n :refer [tru]])
  (:import
   (java.time.format DateTimeFormatter DateTimeParseException)))

(set! *warn-on-reflection* true)

(def ^:private max-string-length
  "The most characters a string parameter without a `max_length` takes."
  65536)

(def ^:private max-list-items
  "The most items a list parameter without a `max_items` takes."
  100)

(defn- parses? [^DateTimeFormatter formatter value]
  (try
    (.parse formatter ^String value)
    true
    (catch DateTimeParseException _
      false)))

(defn value-error
  "What is wrong with `value`, which isn't nil, as a value of the typed `parameter`, or nil. The items of a list are
  checked as values of its `items`, a null item too, and the first item that fails is the one the message names."
  [{param-type :type lower :min upper :max :keys [max_length values items min_items max_items]} value]
  (let [range-error #(cond
                       (and lower (< value lower)) (tru "This value must be at least {0}." (str lower))
                       (and upper (> value upper)) (tru "This value must be at most {0}." (str upper)))]
    (case (u/qualified-name param-type)
      "string"   (let [limit (or max_length max-string-length)]
                   (cond
                     (not (string? value))   (tru "This value must be a string.")
                     (> (count value) limit) (tru "This value must be at most {0} characters long." (str limit))))
      "integer"  (if (integer? value) (range-error) (tru "This value must be an integer."))
      "number"   (if (number? value) (range-error) (tru "This value must be a number."))
      "boolean"  (when-not (boolean? value) (tru "This value must be true or false."))
      "date"     (when-not (and (string? value) (parses? DateTimeFormatter/ISO_LOCAL_DATE value))
                   (tru "This value must be a date, as YYYY-MM-DD."))
      "datetime" (when-not (and (string? value) (parses? DateTimeFormatter/ISO_DATE_TIME value))
                   (tru "This value must be an ISO 8601 date and time."))
      "enum"     (when-not (some #{value} values)
                   (tru "This value must be one of {0}." (str/join ", " values)))
      "list"     (if-not (sequential? value)
                   (tru "This value must be a list.")
                   (let [limit (or max_items max-list-items)]
                     (cond
                       (> (count value) limit)
                       (tru "This list can hold at most {0} items." (str limit))

                       (and min_items (< (count value) min_items))
                       (tru "This list must hold at least {0} items." (str min_items))

                       :else
                       (first (keep-indexed (fn [i item]
                                              (when-let [message (value-error items item)]
                                                (tru "Item {0}: {1}" (str (inc i)) message)))
                                            value))))))))

(defn parameter-problems
  "The problems, `[path message]`, of the typed `parameter` at `path` that its schema doesn't check: hidden without a
  `default`, which leaves it no value; a `min_items` more than its `max_items`, or than the most a list holds without
  one, so that no value could hold enough items; and a `default` that its own limits and values refuse."
  [path {:keys [hidden default min_items max_items] :as parameter}]
  (concat
   (when (and hidden (not (contains? parameter :default)))
     [[path (tru "A hidden parameter needs a default.")]])
   (when (and min_items (> min_items (or max_items max-list-items)))
     [[(conj path :min_items) (if max_items
                                (tru "min_items can''t be more than max_items.")
                                (tru "min_items can''t be more than {0} without max_items." (str max-list-items)))]])
   (when-let [message (and (some? default) (value-error parameter default))]
     [[(conj path :default) message]])))

(defn computed-parameters
  "The parameters of an Action with the `http_action` definition `http-action-map`, in the shape of the `:parameters` of
  every Action: one for each typed parameter that isn't hidden, whose id is its slug, whose name defaults to the slug
  humanized as a native query's template tag is (`deal_id` -> `Deal ID`), and whose type is the Metabase parameter
  type of its own, an enum taking its values from a static list. A list has the type of its items, and takes several
  values."
  [{:keys [parameters]}]
  (into []
        (comp (remove :hidden)
              (map (fn [{:keys [slug required items] param-type :type param-name :name :as parameter}]
                     (let [list?      (= "list" (u/qualified-name param-type))
                           value-type (u/qualified-name (if list? (:type items) param-type))
                           values     (:values (if list? items parameter))]
                       (cond-> {:id       slug
                                :slug     slug
                                :name     (or param-name (u.humanization/name->human-readable-name :simple slug))
                                :type     (:mb (http-actions.schema/parameter-types value-type))
                                :target   [:variable [:template-tag slug]]
                                :required (boolean required)}
                         list?                 (assoc :isMultiSelect true)
                         (= "enum" value-type) (assoc :values_source_type   :static-list
                                                      :values_source_config {:values values}))))))
        parameters))

;;; ------------------------------------------------- Narrowing ----------------------------------------------------

(def ^:private tighter
  "How a template action may move each limit: `[verb ok?]`, where `(ok? action-value template-value)`."
  {:max_length [:lower <=]
   :min        [:raise >=]
   :max        [:lower <=]
   :values     [:keep-some (fn [mine theirs] (every? (set theirs) mine))]
   :max_items  [:lower <=]
   :min_items  [:raise >=]})

(def ^:private default-limits
  "What a limit is when the template doesn't set it."
  {:max_length max-string-length
   :max_items  max-list-items})

(defn narrow
  "The typed `parameter` of a template narrowed by `override`, the `items` of a list merged into the template's."
  [parameter override]
  (cond-> (merge parameter override)
    (map? (:items override)) (assoc :items (merge (:items parameter) (:items override)))))

(defn- loosened
  "What `override`, a narrowing of the limits of the template's `template` parameter or items, which are of type
  `type-name`, loosens: a limit it raises or values it adds. `prefix` is what the messages put before the name of a
  limit: `items.` for those of a list's items."
  [prefix type-name template override]
  (for [[k [verb ok?]] tighter
        :when          (contains? (http-actions.schema/limit-keys type-name) k)
        :let           [mine (get override k) theirs (get template k (default-limits k))]
        :when          (and (some? mine) (some? theirs) (not (ok? mine theirs)))]
    (case verb
      :lower     (tru "{0}{1} can only lower the template''s {2}." prefix (name k) (str theirs))
      :raise     (tru "{0}{1} can only raise the template''s {2}." prefix (name k) (str theirs))
      :keep-some (tru "{0}values can only keep some of the template''s: {1}." prefix (str/join ", " theirs)))))

(defn loosening-messages
  "What `override` does to the template's typed `parameter` besides narrowing it: a limit for another type, a limit it
  loosens or values it adds, a list's items made more or fewer than the template allows, a required parameter made
  optional, or a hidden one shown or given a default."
  [{param-type :type :as parameter} override]
  (let [type-name (u/qualified-name param-type)]
    (concat
     (for [k     [:max_length :min :max :values :items :min_items :max_items]
           :when (and (contains? override k) (not (contains? (http-actions.schema/limit-keys type-name) k)))]
       (tru "{0} doesn''t apply to a parameter of type {1}." (name k) type-name))
     (loosened "" type-name parameter override)
     (when (map? (:items override))
       (loosened "items." (u/qualified-name (get-in parameter [:items :type])) (:items parameter) (:items override)))
     (when (and (:required parameter) (false? (:required override)))
       [(tru "The template requires this parameter.")])
     (when (and (:hidden parameter) (or (false? (:hidden override)) (contains? override :default)))
       [(tru "The template hides this parameter, which fixes its value.")]))))

;;; ---------------------------------------------- Values of a call ------------------------------------------------

(defn- value-problem
  "What is wrong with `value`, nil meaning none, as the value of `parameter`, or nil. `path-slugs` are the slugs of the
  parameters in the URL's path."
  [{:keys [slug required] :as parameter} value path-slugs]
  (if (nil? value)
    (when required (tru "This value is required."))
    (or (value-error parameter value)
        (when (and (or (= "" value) (and (sequential? value) (= "" (str/join "," value)))) (path-slugs slug))
          (tru "This value can''t be empty, as it goes in the URL''s path.")))))

(defn request-values
  "The values of the typed `parameters` of a definition, by slug: those of `request-parameters`, the caller's values by
  slug, a nil one counting as none, with defaults filled in. `path-slugs` are the slugs of the parameters in the URL's
  path.

  Throws a 400 `not-configured` naming each hidden parameter whose fixed value is wrong: missing though required, or
  refused by the same checks as a caller's value. Otherwise throws a 400 `invalid-parameters` whose `:errors` say, by
  slug, what is wrong: a key no parameter has, a value for a hidden parameter, a missing required value, a value its
  parameter refuses, or an empty string, an empty list or `[\"\"]` for a parameter in the URL's path, which would make
  an empty path segment."
  [parameters request-parameters path-slugs]
  (let [slugs    (into #{} (map :slug) parameters)
        unknown  (into {}
                       (keep #(when-not (slugs %) [% (tru "No parameter has this slug.")]))
                       (keys request-parameters))
        outcomes (for [{:keys [slug hidden] :as parameter} parameters
                       :let [sent  (get request-parameters slug)
                             value (if (or hidden (nil? sent)) (:default parameter) sent)
                             error (value-problem parameter value path-slugs)]]
                   (cond
                     (and hidden (contains? request-parameters slug)) [:errors slug (tru "This value is fixed and can''t be set.")]
                     (and hidden error)                               [:misconfigured slug error]
                     error                                            [:errors slug error]
                     (some? value)                                    [:values slug value]))
        {:keys [values errors misconfigured]} (reduce (fn [m [k slug v]] (assoc-in m [k slug] v))
                                                      {:errors unknown}
                                                      (remove nil? outcomes))]
    (when (seq misconfigured)
      (throw (ex-info (tru "The fixed values of hidden parameters are wrong: {0}" (errors-summary misconfigured))
                      {:status-code 400 :error-code "not-configured"})))
    (when (seq errors)
      (throw (ex-info (tru "The parameters are invalid: {0}" (errors-summary errors))
                      {:status-code 400 :error-code "invalid-parameters" :errors errors})))
    (or values {})))
