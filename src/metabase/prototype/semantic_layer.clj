(ns metabase.prototype.semantic-layer
  "Business definitions for the prototype dataset: segments, measures, metrics, saved questions, glossary terms, AI
  context and column descriptions. Some definitions are different from what an LLM guesses by default (for example, a recent customer
  signed up in the last 45 days, not 30), so that the AI prototypes can show if they use the definitions.

  The definitions need an admin as their creator, so Metabase adds them at startup when an admin exists, and after
  the setup. When you change a definition, increment [[version]]."
  (:require
   [metabase.events.core :as events]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metrics.core :as metrics]
   [metabase.prototype.dataset :as dataset]
   [metabase.prototype.db :as prototype.db]
   [metabase.prototype.settings :as prototype.settings]
   [metabase.util.log :as log]
   [metabase.util.quick-task :as quick-task]
   [methodical.core :as methodical]))

(def version
  "Version of the definitions. Increment it to make existing instances update them on their next start."
  4)

(def ^:private questions-collection-name
  "The top-level Collection that holds the saved questions."
  "Shop analytics")

(def ^:private glossary
  [["Key account"
    "A customer on the Enterprise or Business plan with a lifetime value of $1,000 or more."]
   ["Detractor"
    "A customer whose latest NPS score is 6 or lower."]
   ["Churn risk"
    "An active customer with a satisfaction score below 40 who was not seen in the last 30 days."]
   ["EMEA"
    "Europe, the Middle East and Africa. In our data, these are the continents Europe and Africa."]
   ["Big market"
    "A country with a population of 50 million or more."]])

(def ^:private field-descriptions
  {"customers" {"status"             "Account status. \"suspended\" means that the last payment failed."
                "plan"               "The current subscription plan."
                "source"             "The marketing channel of the first visit of the customer."
                "lifetime_value"     "All the revenue from the customer so far, in USD."
                "satisfaction_score" "The score of the latest satisfaction survey, from 0 to 100."
                "nps_score"          "The answer to the latest Net Promoter Score survey, from 0 to 10."
                "signed_up_at"       "When the customer made their account."
                "last_seen_at"       "The last time the customer used the app."}
   "stores"    {"rating" "The average Google rating of the store, from 1 to 5."}})

(defn- named
  "`aggregation` with `aggregation-name` as the name of its column."
  [aggregation-name aggregation]
  (lib/with-expression-name aggregation aggregation-name))

(defn- segments
  "Segment definitions: `[table-name segment-name description (fn [field] filters)]`. `field` gives the metadata
  of a column of the table by name."
  []
  [["customers" "Recent customers"
    "Customers who signed up in the last 45 days. This is the official definition of a recent or new customer."
    (fn [field] [(lib/time-interval (field "signed_up_at") -45 :day)])]
   ["customers" "Active paying customers"
    "Customers with an active account on a paid plan."
    (fn [field] [(lib/= (field "status") "active")
                 (lib/!= (field "plan") "Free")])]
   ["products" "Top rated products"
    "Products with a rating of 4.5 or more from at least 50 reviews."
    (fn [field] [(lib/>= (field "rating") 4.5)
                 (lib/>= (field "review_count") 50)])]
   ["stores" "Flagship stores"
    "Open stores of the Flagship type."
    (fn [field] [(lib/= (field "store_type") "Flagship")
                 (lib/= (field "is_open") true)])]
   ["orders" "Delivered orders" nil
    (fn [field] [(lib/= (field "status") "delivered")])]
   ["orders" "Digital orders" nil
    (fn [field] [(lib/in (field "channel") "Online" "Mobile App" "Marketplace")])]
   ["orders" "Gift orders" nil
    (fn [field] [(lib/= (field "is_gift") true)])]
   ["customers" "Churned customers" nil
    (fn [field] [(lib/= (field "status") "churned")])]
   ["customers" "Detractors" nil
    (fn [field] [(lib/<= (field "nps_score") 6)])]
   ["customers" "Key accounts" nil
    (fn [field] [(lib/in (field "plan") "Enterprise" "Business")
                 (lib/>= (field "lifetime_value") 1000)])]
   ["support_tickets" "Urgent open tickets" nil
    (fn [field] [(lib/= (field "priority") "urgent")
                 (lib/in (field "status") "open" "in_progress")])]
   ["reviews" "Negative reviews" nil
    (fn [field] [(lib/<= (field "rating") 2)])]
   ["web_events" "Human traffic" nil
    (fn [field] [(lib/= (field "is_bot") false)])]
   ["products" "Discontinued products" nil
    (fn [field] [(lib/not-empty (field "discontinued_at"))])]])

(defn- measures
  "Measure definitions: `[table-name measure-name description (fn [field] aggregation)]`. `field` gives the
  metadata of a column of the table by name."
  []
  [["orders" "Revenue"
    "The total value of the orders, with tax, in USD."
    (fn [field] (lib/sum (field "total")))]
   ["orders" "Total discount" nil
    (fn [field] (lib/sum (field "discount")))]
   ["orders" "Tax collected" nil
    (fn [field] (lib/sum (field "tax")))]
   ["orders" "Average unit price" nil
    (fn [field] (lib/avg (field "unit_price")))]
   ["customers" "Total lifetime value" nil
    (fn [field] (lib/sum (field "lifetime_value")))]
   ["products" "Stock on hand" nil
    (fn [field] (lib/sum (field "stock_quantity")))]
   ["products" "Inventory value" nil
    (fn [field] (named "Inventory value" (lib/sum (lib/* (field "stock_quantity") (field "cost")))))]
   ["stores" "Total employees" nil
    (fn [field] (lib/sum (field "employee_count")))]
   ["stores" "Total monthly rent" nil
    (fn [field] (lib/sum (field "monthly_rent")))]
   ["support_tickets" "Median resolution time" nil
    (fn [field] (lib/median (field "resolution_hours")))]
   ["web_events" "Web revenue" nil
    (fn [field] (lib/sum (field "revenue")))]])

(defn- rate
  "The share of the rows that `condition` is true for."
  [condition]
  (lib// (lib/count-where condition) (lib/count)))

(defn- metrics
  "Metric definitions. To add a metric, add a map here and increment [[version]].

  - `:table` and `:name`: the table of the metric and its name
  - `:aggregation`: `(fn [field] aggregation)`. `field` gives the metadata of a column of the table by name
  - `:default`: `[column-name temporal-unit]` of the dimension the metric is shown by. Leave it out for a metric
    that is shown as one number, and leave the unit out for a column that is not a date
  - `:related`: dimensions from other tables, as `{fk-column-name [table-name [column-name ...]]}`
  - `:description`"
  []
  (let [by-month [:default ["ordered_at" :month]]
        orders   (fn [metric-name aggregation]
                   (into {:table "orders" :name metric-name :aggregation aggregation} [by-month]))]
    [(assoc (orders "Average discount" (fn [field] (lib/avg (field "discount"))))
            :description "Average discount on orders")
     (assoc (orders "Gross revenue" (fn [field] (lib/sum (field "total"))))
            :related {"customer_id" ["customers" ["country" "status" "state" "plan" "lifetime_value"]]
                      "product_id"  ["products" ["category" "brand"]]
                      "store_id"    ["stores" ["state" "square_feet" "monthly_rent"]]})
     (orders "Net revenue" (fn [field] (named "Net revenue" (lib/- (lib/sum (field "subtotal"))
                                                                   (lib/sum (field "discount"))))))
     (orders "Orders" (fn [_field] (lib/count)))
     (orders "Average order value" (fn [field] (lib/avg (field "total"))))
     (orders "Units sold" (fn [field] (lib/sum (field "quantity"))))
     (orders "Discounted order rate" (fn [field] (named "Discounted orders" (rate (lib/> (field "discount") 0)))))
     (orders "Return rate" (fn [field] (named "Returns" (rate (lib/= (field "status") "returned")))))
     (orders "Cancellation rate" (fn [field] (named "Cancellations" (rate (lib/= (field "status") "cancelled")))))
     (orders "Average delivery time" (fn [field] (lib/avg (field "delivery_hours"))))
     (orders "Active buyers" (fn [field] (named "Distinct customers" (lib/distinct (field "customer_id")))))
     {:table "customers" :name "New customers" :default ["signed_up_at" :month]
      :aggregation (fn [_field] (lib/count))}
     {:table "customers" :name "Churned customers" :default ["churned_at" :month]
      :aggregation (fn [field] (named "Churned" (lib/count-where (lib/not-null (field "churned_at")))))}
     {:table "customers" :name "Average lifetime value" :default ["signed_up_at" :quarter]
      :aggregation (fn [field] (lib/avg (field "lifetime_value")))}
     {:table "customers" :name "Net Promoter Score"
      :aggregation (fn [field]
                     (named "NPS" (lib/* (lib// (lib/- (lib/count-where (lib/>= (field "nps_score") 9))
                                                       (lib/count-where (lib/<= (field "nps_score") 6)))
                                                (lib/count))
                                         100)))}
     {:table "customers" :name "Average satisfaction"
      :aggregation (fn [field] (lib/avg (field "satisfaction_score")))}
     {:table "reviews" :name "Reviews" :default ["created_at" :month]
      :aggregation (fn [_field] (lib/count))}
     {:table "reviews" :name "Average rating" :default ["created_at" :month]
      :aggregation (fn [field] (lib/avg (field "rating")))}
     {:table "reviews" :name "Average sentiment" :default ["created_at" :month]
      :aggregation (fn [field] (lib/avg (field "sentiment")))}
     {:table "support_tickets" :name "Tickets created" :default ["created_at" :month]
      :aggregation (fn [_field] (lib/count))}
     {:table "support_tickets" :name "Average first response time" :default ["created_at" :month]
      :aggregation (fn [field] (lib/avg (field "first_response_minutes")))}
     {:table "support_tickets" :name "Average resolution time" :default ["created_at" :month]
      :aggregation (fn [field] (lib/avg (field "resolution_hours")))}
     {:table "support_tickets" :name "Urgent ticket share" :default ["created_at" :month]
      :aggregation (fn [field] (named "Urgent" (rate (lib/= (field "priority") "urgent"))))}
     {:table "web_events" :name "Sessions" :default ["occurred_at" :day]
      :aggregation (fn [field] (named "Count" (lib/distinct (field "session_id"))))}
     {:table "web_events" :name "Sign-ups" :default ["occurred_at" :week]
      :aggregation (fn [field] (named "Count" (lib/count-where (lib/= (field "event_type") "sign_up"))))}
     {:table "web_events" :name "Conversion rate" :default ["occurred_at" :week]
      :aggregation (fn [field] (named "CR" (lib// (lib/count-where (lib/= (field "event_type") "purchase"))
                                                  (lib/distinct (field "session_id")))))}
     {:table "products" :name "Average product margin" :default ["category"]
      :aggregation (fn [field] (lib/avg (field "gross_margin")))}
     {:table "stores" :name "Open stores"
      :aggregation (fn [field] (named "Count" (lib/count-where (field "is_open"))))}]))

(defn- questions
  "Saved question definitions. To add a question, add a map here and increment [[version]].

  - `:table` and `:name`: the table the question starts from, and its name
  - `:display`: the chart type, and `:settings` its visualization settings when the defaults do not fit
  - `:query`: `(fn [query field related] query)`. `query` is the query of the table and `field` gives the metadata
    of a column of the table by name. `(related fk-column-name column-name)` gives a column of the table that the
    foreign key points to, to group by
  - `:description`"
  []
  (let [by   (fn [column unit] (lib/with-temporal-bucket column unit))
        sums (fn [query & clauses] (reduce lib/aggregate query clauses))]
    [{:table "orders" :name "Revenue and orders by month" :display :combo
      :description "The revenue, the number of orders and the average order value of every month."
      :query (fn [query field _related]
               (-> (sums query
                         (named "Revenue" (lib/sum (field "total")))
                         (named "Orders" (lib/count))
                         (named "Average order value" (lib/avg (field "total"))))
                   (lib/breakout (by (field "ordered_at") :month))))}
     {:table "orders" :name "Revenue by sales channel" :display :bar
      :query (fn [query field _related]
               (-> (sums query
                         (named "Revenue" (lib/sum (field "total")))
                         (named "Discounts given" (lib/sum (field "discount"))))
                   (lib/breakout (field "channel"))))}
     {:table "orders" :name "Orders by status" :display :pie
      :query (fn [query field _related]
               (-> (lib/aggregate query (named "Orders" (lib/count)))
                   (lib/breakout (field "status"))))}
     {:table "orders" :name "Revenue by product category per quarter" :display :bar
      :settings {:stackable.stack_type "stacked"}
      :query (fn [query field related]
               (-> (sums query
                         (named "Revenue" (lib/sum (field "total")))
                         (named "Units sold" (lib/sum (field "quantity"))))
                   (lib/breakout (by (field "ordered_at") :quarter))
                   (lib/breakout (related "product_id" "category"))))}
     {:table "orders" :name "Revenue by US state" :display :map
      :settings {:map.type "region" :map.region "us_states"}
      :query (fn [query field _related]
               (-> (sums query
                         (named "Revenue" (lib/sum (field "total")))
                         (named "Orders" (lib/count)))
                   (lib/filter (lib/= (field "shipping_country") "US"))
                   (lib/breakout (field "shipping_state"))))}
     {:table "orders" :name "Delivery time by sales channel" :display :row
      :query (fn [query field _related]
               (-> (sums query
                         (named "Average delivery time" (lib/avg (field "delivery_hours")))
                         (named "Delivered orders" (lib/count)))
                   (lib/filter (lib/= (field "status") "delivered"))
                   (lib/breakout (field "channel"))))}
     {:table "customers" :name "Sign-ups and churn by month" :display :line
      :query (fn [query field _related]
               (-> (sums query
                         (named "Sign-ups" (lib/count))
                         (named "Churned later" (lib/count-where (lib/not-null (field "churned_at")))))
                   (lib/breakout (by (field "signed_up_at") :month))))}
     {:table "customers" :name "Customers and lifetime value by plan" :display :bar
      :query (fn [query field _related]
               (-> (sums query
                         (named "Customers" (lib/count))
                         (named "Average lifetime value" (lib/avg (field "lifetime_value")))
                         (named "Average satisfaction" (lib/avg (field "satisfaction_score"))))
                   (lib/breakout (field "plan"))))}
     {:table "support_tickets" :name "Support tickets by priority per month" :display :bar
      :settings {:stackable.stack_type "stacked"}
      :query (fn [query field _related]
               (-> (sums query
                         (named "Tickets" (lib/count))
                         (named "Average resolution time" (lib/avg (field "resolution_hours"))))
                   (lib/breakout (by (field "created_at") :month))
                   (lib/breakout (field "priority"))))}
     {:table "reviews" :name "Product ratings by month" :display :combo
      :query (fn [query field _related]
               (-> (sums query
                         (named "Average rating" (lib/avg (field "rating")))
                         (named "Reviews" (lib/count))
                         (named "Negative reviews" (lib/count-where (lib/<= (field "rating") 2))))
                   (lib/breakout (by (field "created_at") :month))))}
     {:table "web_events" :name "Web traffic by device per week" :display :area
      :settings {:stackable.stack_type "stacked"}
      :query (fn [query field _related]
               (-> (sums query
                         (named "Sessions" (lib/distinct (field "session_id")))
                         (named "Purchases" (lib/count-where (lib/= (field "event_type") "purchase"))))
                   (lib/filter (lib/= (field "is_bot") false))
                   (lib/breakout (by (field "occurred_at") :week))
                   (lib/breakout (field "device"))))}]))

(def ^:private segment-ai-contexts
  {"Recent customers" {:instructions "Use this segment for every request about recent or new customers, unless the user gives an explicit time range."
                       :synonyms     ["new customers" "newcomers" "recent signups" "new signups"]
                       :examples     []}})

(def ^:private table-ai-contexts
  {"customers" {:instructions "All money columns are in USD. A churned customer has the status \"churned\"; Churned At is when they churned."
                :synonyms     ["users" "accounts" "clients"]
                :examples     []}})

(defn- table-query [mp table-id]
  (lib/query mp (lib.metadata/table mp table-id)))

(defn- field-fn [mp table-id]
  (let [ids (prototype.db/field-ids-by-name table-id)]
    (fn [field-name]
      (lib.metadata/field mp (or (get ids field-name)
                                 (throw (ex-info "Unknown prototype field" {:field field-name})))))))

(defn- related-column-fn
  "A function that gives the column `column-name` of the table that the foreign key `fk-column-name` of the Table
  `table-id` points to, as a column that `query` can group by."
  [query table-id]
  (let [fk-ids (prototype.db/field-ids-by-name table-id)]
    (fn [fk-column-name column-name]
      (or (some (fn [column]
                  (when (and (= (:fk-field-id column) (get fk-ids fk-column-name))
                             (= (:name column) column-name))
                    column))
                (lib/breakoutable-columns query))
          (throw (ex-info "Unknown related prototype field" {:fk fk-column-name :field column-name}))))))

(defn- add-related-dimensions!
  "Add the dimensions of `related`, in the form of `:related` in [[metrics]], to the metric `metric-id` on the
  Table `table-id`. Does nothing for a dimension the metric already has."
  [table-ids table-id metric-id related]
  (let [fk-ids (prototype.db/field-ids-by-name table-id)]
    (doseq [[fk-column [related-table columns]] related
            :let [field-ids (prototype.db/field-ids-by-name (get table-ids related-table))]]
      (metrics/add-dimensions! :metadata/metric metric-id
                               (for [column columns]
                                 {:id             (str (random-uuid))
                                  :mapping_target [:field {:source-field (get fk-ids fk-column)}
                                                   (get field-ids column)]})))))

(defn- seed! [database-id admin-id]
  (let [mp        (lib-be/application-database-metadata-provider database-id)
        table-ids (prototype.db/table-ids-by-name database-id dataset/schema-name)]
    (doseq [[table-name segment-name description filters-fn] (segments)
            :let [table-id   (get table-ids table-name)
                  field      (field-fn mp table-id)
                  definition (reduce lib/filter (table-query mp table-id) (filters-fn field))
                  segment-id (prototype.db/upsert-segment! table-id segment-name {:description description
                                                                                  :definition  definition
                                                                                  :creator-id  admin-id})]]
      (when-let [ai-context (get segment-ai-contexts segment-name)]
        (prototype.db/upsert-ai-context! "segment" segment-id ai-context)))
    (doseq [[table-name measure-name description aggregation-fn] (measures)
            :let [table-id (get table-ids table-name)
                  field    (field-fn mp table-id)]]
      (prototype.db/upsert-measure! table-id measure-name
                                    {:description description
                                     :definition  (lib/aggregate (table-query mp table-id) (aggregation-fn field))
                                     :creator-id  admin-id}))
    (let [collection-id (prototype.db/library-metrics-collection-id!)]
      (doseq [{table-name :table, metric-name :name, :keys [description aggregation]
               [default-column default-unit] :default, :as metric} (metrics)
              :let [table-id   (get table-ids table-name)
                    field      (field-fn mp table-id)
                    definition (lib/aggregate (table-query mp table-id) (aggregation field))
                    metric-id  (prototype.db/upsert-metric! collection-id table-id metric-name
                                                            {:description description
                                                             :definition  definition
                                                             :creator-id  admin-id})]]
        ;; The app gives a metric its dimensions the first time somebody opens it. Do it now, so that the rest of
        ;; the dimension settings have something to change.
        (metrics/sync-dimensions! :metadata/metric [metric-id])
        (add-related-dimensions! table-ids table-id metric-id (:related metric))
        (let [dimension-id (some->> default-column (prototype.db/metric-dimension-id metric-id))]
          (metrics/set-default-dimension! :metadata/metric metric-id dimension-id)
          (when default-unit
            (metrics/update-dimension! :metadata/metric metric-id dimension-id
                                       {:default_temporal_unit default-unit})))))
    (let [collection-id (prototype.db/top-level-collection-id! questions-collection-name)]
      (doseq [{table-name :table, question-name :name, :keys [description display settings query]} (questions)
              :let [table-id    (get table-ids table-name)
                    table-query (table-query mp table-id)]]
        (prototype.db/upsert-question! collection-id question-name
                                       {:description description
                                        :definition  (query table-query
                                                            (field-fn mp table-id)
                                                            (related-column-fn table-query table-id))
                                        :display     display
                                        :settings    (or settings {})
                                        :creator-id  admin-id})))
    (doseq [[term definition] glossary]
      (prototype.db/upsert-glossary-entry! term definition admin-id))
    (doseq [[table-name ai-context] table-ai-contexts]
      (prototype.db/upsert-ai-context! "table" (get table-ids table-name) ai-context))
    (doseq [[table-name descriptions] field-descriptions
            :let [ids (prototype.db/field-ids-by-name (get table-ids table-name))]
            [field-name description] descriptions]
      (prototype.db/set-field-description! (get ids field-name) description))))

(defn ensure-semantic-layer!
  "Add or update the definitions when they are out of date. Does nothing when there is no prototype Database or no
  admin yet."
  []
  (let [database-id (prototype.db/prototype-database-id)
        admin-id    (prototype.db/first-admin-id)]
    (when (and database-id admin-id
               (< (or (prototype.settings/prototype-semantic-layer-version) 0) version))
      (log/info "Prototype data: adding the semantic layer")
      (seed! database-id admin-id)
      (prototype.settings/prototype-semantic-layer-version! version)
      (log/info "Prototype data: semantic layer ready"))))

(events/derive! ::user-joined :metabase/event)
(events/derive! :event/user-joined ::user-joined)

(methodical/defmethod events/publish-event! ::user-joined
  "The definitions need an admin, so add them after the setup makes the first one."
  [_topic _event]
  (quick-task/submit-task!
   (fn []
     (try
       (ensure-semantic-layer!)
       (catch Throwable e
         (log/error e "Prototype data: the semantic layer failed"))))))
