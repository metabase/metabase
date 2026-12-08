(ns metabase-enterprise.data-testing.expectations.empty
  "The `empty` expectation: a query over the output of the query under test returns no rows.

  The query is the author's own SQL, rewritten so the tables it names resolve to the run's temp
  tables rather than to the real ones."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.expectations.protocol :as expectations.protocol]
   [metabase-enterprise.data-testing.expectations.report :as expectations.report]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

;;; ---------------------------------------------- Result schema -----------------------------------------

(def ^:private base
  "The shared result keys, pinned to this type."
  [:merge
   ::data-testing.schema/expectation-result.base
   [:map [:type [:= :empty]]]])

(def ^:private findings
  [:merge
   base
   [:map {:description "The rows the query returned, and the columns describing them."}
    [:columns   [:sequential ::data-testing.schema/result-column]]
    [:sample    [:sequential ::data-testing.schema/row]]
    [:truncated :int]]])

(mr/def ::result
  "What an `empty` expectation found.

  A pass carries nothing beyond the shared keys. A failure adds the rows the query returned as
  `:sample`, with `:columns` describing them. The sample holds at most `row-cap` rows. `:truncated`
  is 0 when the sample holds every row the query returned, and positive when it leaves rows out: a
  lower bound on how many, since the query is read one row past the cap."
  [:multi {:dispatch (comp keyword :status)}
   [:error  base]
   [:passed base]
   [:failed findings]])

(mu/defn- check-distinct-columns :- :nil
  "Throws `::data-testing.errors/expectation-failed`, naming the repeated names, when two of `column-names` are the
  same: a sample row names its cells by column, so it would keep one value for both."
  [column-names :- [:sequential :string]]
  (when-let [repeated (seq (for [[column-name times] (frequencies column-names)
                                 :when (> times 1)]
                             column-name))]
    (throw (data-testing.errors/ex
            ::data-testing.errors/expectation-failed
            (tru (str "The query of this expectation returned more than one column with the same name: {0}. "
                      "Give each column its own name, so that the rows can be shown.")
                 (str/join ", " (sort repeated)))
            {:columns (vec (sort repeated))}))))

(defrecord Empty [type name sql]
  expectations.protocol/Expectation
  (temp-tables [_this _context]
    {})

  (probes [_this {:keys [expectation-query]}]
    {:violations {:query    expectation-query
                  :params   []
                  :max-rows (inc expectations.report/row-cap)}})

  (interpret [_this _context results]
    (let [{:keys [rows columns]} (:violations results)
          rows                   (vec rows)
          [sample dropped]       (expectations.report/capped rows)
          column-names           (mapv :name columns)]
      (when (seq rows)
        (check-distinct-columns column-names))
      (cond-> {:name name :type :empty :status (if (empty? rows) :passed :failed)}
        (seq rows)
        (assoc :sample    (mapv #(zipmap column-names (map expectations.report/cell %)) sample)
               :columns   (vec columns)
               :truncated dropped)))))

(defmethod expectations.protocol/build :empty
  [m]
  (mu/validate-throw ::data-testing.schema/expectation m)
  ;; The linter forbids this constructor everywhere, so that an expectation is only ever built from a
  ;; value the schema has passed. This is the one place it is the right call.
  #_{:clj-kondo/ignore [:discouraged-var]}
  (->Empty :empty (:name m) (:sql m)))
