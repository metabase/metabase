(ns metabase.notification.payload.impl.dashboard-integration-test
  "Tests that send stored dashboard notifications through the SendNotification job's path and check what static-viz
  renders into the email: formatting, metadata, skip-if-empty and channel failures."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.notification.payload.impl.dashboard-integration-test]}}}}}}
  (:require
   [clojure.data.csv :as csv]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [hickory.core :as hik]
   [hickory.select :as hik.s]
   [metabase.channel.core :as channel]
   [metabase.channel.settings :as channel.settings]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.dashboard-test-util :as dashboard.tu]
   [metabase.notification.task.send :as notification.task.send]
   [metabase.notification.test-util :as notification.tu]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.util :as u]
   [metabase.util.humanization :as u.humanization]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk]
                      (notification.tu/with-send-notification-sync
                        (thunk))))

;;; ------------------------------------------------ Helpers ------------------------------------------------

(defn- do-with-email-notification
  "Create a stored dashboard notification of the existing Dashboard `dashboard-id`, created by Rasta and emailed to
  Rasta, sending `dashcards` (each `{:card_id :dashboard_card_id}` plus attachment options), with the payload options
  `notification-dashboard`, and call `(thunk notification)`."
  [dashboard-id dashcards notification-dashboard thunk]
  (notification.tu/with-dashboard-notification
    [notification {:dashboard-id           dashboard-id
                   :notification-dashboard (merge {:dashboard_subscription_dashcards (vec dashcards)}
                                                  notification-dashboard)
                   :notification           {:creator_id (mt/user->id :rasta)}
                   :subscriptions          [notification.tu/default-cron-subscription]
                   :handlers               [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
    (thunk notification)))

(defmacro ^:private with-email-notification
  [[binding dashboard-id dashcards & [notification-dashboard]] & body]
  `(do-with-email-notification ~dashboard-id ~dashcards ~notification-dashboard (fn [~binding] ~@body)))

(defn- subscription-id [notification]
  (-> notification :subscriptions first :id))

(defn- send-and-capture!
  "Send `notification` as the SendNotification job does, and return the messages captured per channel."
  [notification]
  (mt/with-dynamic-fn-redefs [channel.settings/bcc-enabled? (constantly false)]
    (mt/with-test-user nil
      (notification.tu/send-dashboard-notification! notification))))

(defn- send-and-return-rasta-email-body!
  "Send `notification` as the SendNotification job does, through real channels into a fake inbox, and return the body
  parts of the first email Rasta got, or nil."
  [notification]
  (mt/with-fake-inbox
    (mt/with-dynamic-fn-redefs [channel.settings/bcc-enabled? (constantly false)]
      (mt/with-test-user nil
        (#'notification.task.send/send-notification* (subscription-id notification))))
    (get-in @mt/inbox ["rasta@metabase.com" 0 :body])))

(defn- html-data-tables
  "The `pulse-body` elements of the HTML email body `html-body`, parsed."
  [html-body]
  (hik.s/select (hik.s/class "pulse-body") (-> html-body hik/parse hik/as-hickory)))

(defn- send-and-return-last-data-columns!
  "Send the notification, then return the last column of each pulse-body table of the email. In our test cases that's
  the Tax Rate column."
  [notification]
  (let [html-body (-> (send-and-capture! notification) :channel/email first :message first :content)]
    (map
     (fn [data-table]
       (->> (hik.s/select
             (hik.s/child
              (hik.s/tag :tbody)
              (hik.s/tag :tr)
              hik.s/last-child)
             data-table)
            (map (comp first :content))))
     (html-data-tables html-body))))

(defn- strip-timestamp
  "Remove the timestamp portion of attachment filenames, e.g. test_card_2024-03-05T22:30:24.077306Z.csv -> test_card.csv"
  [fname]
  (let [ext (last (str/split fname #"\."))
        name-parts (butlast (str/split fname #"_"))]
    (format "%s.%s" (str/join "_" name-parts) ext)))

(defn- send-and-return-attached-csv-data!
  "Send the notification, and parse the CSV attachments of the email into a map of attachment name -> column name ->
  column data."
  [notification]
  (->> (send-and-capture! notification)
       :channel/email
       first
       :message
       (keep
        (fn [{:keys [type content-type file-name content]}]
          (when (and
                 (= :attachment type)
                 (= "text/csv" content-type))
            [(strip-timestamp file-name)
             (let [[h & r] (csv/read-csv (u/strip-bom (slurp content)))]
               (zipmap h (apply mapv vector r)))])))
       (into {})))

(defn- send-and-return-scalars!
  "Send the notification, and return the first value of each pulse-body element of the email."
  [notification]
  (mapcat
   (fn [data-table]
     (->> (hik.s/select hik.s/first-child data-table)
          (map (comp first :content))))
   (html-data-tables (-> (send-and-return-rasta-email-body! notification) first :content))))

(defn- send-and-return-data-tables!
  "Send the notification and return the inlined html tables of the email as data. Empty tables are []. Nil when no email
  is sent."
  [notification]
  (when-some [html-body (-> (send-and-return-rasta-email-body! notification) first :content)]
    (mapv
     (fn [data-table]
       (->> (hik.s/select
             (hik.s/child
              (hik.s/tag :tbody)
              (hik.s/tag :tr))
             data-table)
            (mapv (comp (partial mapv (comp first :content)) :content))))
     (html-data-tables html-body))))

(def ^:private all-pct-2d?
  "Is every element in the sequence percent formatted with 2 significant digits?"
  (partial every? (partial re-matches #"\d+\.\d{2}%")))

(def ^:private all-float?
  "Is every element in the sequence a float with leading digits, a period, and trailing digits"
  (partial every? (partial re-matches #"\d+\.\d+")))

;;; ------------------------------------------------ Tests ------------------------------------------------

(deftest result-metadata-preservation-in-html-static-viz-for-dashboard-test
  (testing "In a dashboard, results metadata applied to a model or query based on a model should be used in the HTML rendering of the email."
    ;; kondo can't see that with-metadata-data-cards binds the three card-id symbols
    #_{:clj-kondo/ignore [:unresolved-symbol]}
    (dashboard.tu/with-metadata-data-cards [base-card-id model-card-id question-card-id]
      (mt/with-temp [:model/Dashboard {dash-id :id} {:name "just dash"}
                     :model/DashboardCard {base-dash-card-id :id} {:dashboard_id dash-id
                                                                   :card_id      base-card-id}
                     :model/DashboardCard {model-dash-card-id :id} {:dashboard_id dash-id
                                                                    :card_id      model-card-id}
                     :model/DashboardCard {question-dash-card-id :id} {:dashboard_id dash-id
                                                                       :card_id      question-card-id}]
        (with-email-notification [notification dash-id [{:card_id base-card-id :dashboard_card_id base-dash-card-id}
                                                        {:card_id model-card-id :dashboard_card_id model-dash-card-id}
                                                        {:card_id question-card-id :dashboard_card_id question-dash-card-id}]]
          (let [[base-data-row
                 model-data-row
                 question-data-row] (send-and-return-last-data-columns! notification)]
            (testing "The data from the first question is just numbers."
              (is (all-float? base-data-row)))
            (testing "The data from the second question (a model) is percent formatted"
              (is (all-pct-2d? model-data-row)))
            (testing "The data from the last question (based on the above model) is percent formatted"
              (is (all-pct-2d? question-data-row)))))))))

(deftest apply-formatting-in-csv-dashboard-test
  (testing "An exported dashboard should preserve the formatting specified in the column metadata (#36320)"
    ;; kondo can't see that with-metadata-data-cards binds the three card-id symbols
    #_{:clj-kondo/ignore [:unresolved-symbol]}
    (dashboard.tu/with-metadata-data-cards [base-card-id model-card-id question-card-id]
      (mt/with-temp [:model/Dashboard {dash-id :id} {:name "just dash"}
                     :model/DashboardCard {base-dash-card-id :id} {:dashboard_id dash-id
                                                                   :card_id      base-card-id}
                     :model/DashboardCard {model-dash-card-id :id} {:dashboard_id dash-id
                                                                    :card_id      model-card-id}
                     :model/DashboardCard {question-dash-card-id :id} {:dashboard_id dash-id
                                                                       :card_id      question-card-id}]
        (with-email-notification [notification dash-id [{:card_id           base-card-id
                                                         :dashboard_card_id base-dash-card-id
                                                         :include_csv       true}
                                                        {:card_id           model-card-id
                                                         :dashboard_card_id model-dash-card-id
                                                         :include_csv       true}
                                                        {:card_id           question-card-id
                                                         :dashboard_card_id question-dash-card-id
                                                         :include_csv       true}]]
          (let [parsed-data (send-and-return-attached-csv-data! notification)]
            (testing "Each card is attached as a CSV with a Tax Rate column"
              (is (= #{"Base question - no special metadata.csv"
                       "Model with percent semantic type.csv"
                       "Query based on model.csv"}
                     (set (keys parsed-data))))
              (is (every? #(seq (get % "Tax Rate")) (vals parsed-data))))
            (testing "The base model has no special formatting"
              (is (all-float? (get-in parsed-data ["Base question - no special metadata.csv" "Tax Rate"]))))
            (testing "The model with metadata formats the Tax Rate column with the user-defined semantic type"
              (is (all-pct-2d? (get-in parsed-data ["Model with percent semantic type.csv" "Tax Rate"]))))
            (testing "The query based on the model uses the model's semantic typ information for formatting"
              (is (all-pct-2d? (get-in parsed-data ["Query based on model.csv" "Tax Rate"]))))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;; Consistent Date Formatting ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- sql-time-query
  "Generate a SQL query that produces N identical rows of data, each row containing a variety of different presentations
  of the input date string. The intent is to provide a wide variety for testing of different row data formats. The
  reason for the duplication of rows is that some logic (e.g. subscriptions) may not trigger if N is under a certain
  threshold (e.g. no attachments if less than 10 rows for an email)."
  [date-str n]
  (format
   "WITH T AS (SELECT CAST('%s' AS TIMESTAMP) AS example_timestamp),
          \"SAMPLE\" AS (SELECT T.example_timestamp                                   AS full_datetime_utc,
                            T.example_timestamp AT TIME ZONE 'US/Pacific'         AS full_datetime_pacific,
                            CAST(T.example_timestamp AS TIMESTAMP)                AS example_timestamp,
                            CAST(T.example_timestamp AS TIMESTAMP WITH TIME ZONE) AS example_timestamp_with_time_zone,
                            CAST(T.example_timestamp AS DATE)                     AS example_date,
                            CAST(T.example_timestamp AS TIME)                     AS example_time,
                            EXTRACT(YEAR FROM T.example_timestamp)                AS example_year,
                            EXTRACT(MONTH FROM T.example_timestamp)               AS example_month,
                            EXTRACT(DAY FROM T.example_timestamp)                 AS example_day,
                            EXTRACT(WEEK FROM T.example_timestamp)                AS example_week_number,
                            T.example_timestamp                                   AS example_week,
                            EXTRACT(HOUR FROM T.example_timestamp)                AS example_hour,
                            EXTRACT(MINUTE FROM T.example_timestamp)              AS example_minute,
                            EXTRACT(SECOND FROM T.example_timestamp)              AS example_second
                     FROM T)
     SELECT *
     FROM \"SAMPLE\"
              CROSS JOIN
          generate_series(1, %s);"
   date-str n))

(defn- model-query [base-card-id]
  {:fields       [[:field "FULL_DATETIME_UTC" {:base-type :type/DateTimeWithLocalTZ}]
                  [:field "FULL_DATETIME_PACIFIC" {:base-type :type/DateTimeWithLocalTZ}]
                  [:field "EXAMPLE_TIMESTAMP" {:base-type :type/DateTime}]
                  [:field "EXAMPLE_TIMESTAMP_WITH_TIME_ZONE" {:base-type :type/DateTimeWithLocalTZ}]
                  [:field "EXAMPLE_DATE" {:base-type :type/Date}]
                  [:field "EXAMPLE_TIME" {:base-type :type/Time}]
                  [:field "EXAMPLE_YEAR" {:base-type :type/Integer}]
                  [:field "EXAMPLE_MONTH" {:base-type :type/Integer}]
                  [:field "EXAMPLE_DAY" {:base-type :type/Integer}]
                  [:field "EXAMPLE_WEEK_NUMBER" {:base-type :type/Integer}]
                  [:field "EXAMPLE_WEEK" {:base-type :type/DateTime, :temporal-unit :week}]
                  [:field "EXAMPLE_HOUR" {:base-type :type/Integer}]
                  [:field "EXAMPLE_MINUTE" {:base-type :type/Integer}]
                  [:field "EXAMPLE_SECOND" {:base-type :type/Integer}]]
   :source-table (format "card__%s" base-card-id)})

;; one native->model->metamodel card chain asserted consistent across the CSV attachment renders
#_{:clj-kondo/ignore [:metabase/i-like-making-cams-eyes-bleed-with-horrifically-long-tests]}
(deftest consistent-date-formatting-test
  (mt/with-temporary-setting-values [custom-formatting nil]
    (let [q (sql-time-query "2023-12-11 15:30:45.123" 20)]
      (letfn [(model-metadata-fn [col]
                (assoc col :display_name (u.humanization/name->human-readable-name :simple (:name col))))
              (metamodel-metadata-fn [{column-name :name :as col}]
                (let [settings (case column-name
                                 "EXAMPLE_TIMESTAMP_WITH_TIME_ZONE"
                                 {:date_separator "-"
                                  :date_style     "YYYY/M/D"
                                  :time_style     "HH:mm"}

                                 "EXAMPLE_TIMESTAMP"
                                 {:time_enabled "seconds"}

                                 nil)]
                  (cond-> col
                    settings (assoc :settings settings))))]
        (mt/with-temp [:model/Card {native-card-id :id} (-> (mt/card-with-source-metadata-for-query
                                                             (mt/native-query {:query q}))
                                                            (assoc :name "NATIVE"))
                       :model/Card {model-card-metadata :result_metadata
                                    model-card-id  :id} (-> (mt/card-with-source-metadata-for-query
                                                             {:database (mt/id)
                                                              :type     :query
                                                              :query    (model-query native-card-id)})
                                                            (merge {:name "MODEL"
                                                                    :type :model})
                                                            (update :result_metadata
                                                                    #(mapv model-metadata-fn %)))
                       :model/Card {meta-model-card-metadata :result_metadata
                                    meta-model-card-id :id} (-> (mt/card-with-source-metadata-for-query
                                                                 (mt/mbql-query nil
                                                                   {:source-table (format "card__%s" model-card-id)}))
                                                                (assoc :name "METAMODEL"
                                                                       :type :model
                                                                       :visualization_settings
                                                                       {:column_settings {"[\"name\",\"FULL_DATETIME_UTC\"]"
                                                                                          {:date_abbreviate true
                                                                                           :time_enabled    "milliseconds"
                                                                                           :time_style      "HH:mm"}
                                                                                          "[\"name\",\"EXAMPLE_TIMESTAMP\"]"
                                                                                          {:time_enabled "milliseconds"}
                                                                                          "[\"name\",\"EXAMPLE_TIME\"]"
                                                                                          {:time_enabled nil}
                                                                                          "[\"name\",\"FULL_DATETIME_PACIFIC\"]"
                                                                                          {:time_enabled nil}}})
                                                                (update :result_metadata #(mapv metamodel-metadata-fn %)))
                       :model/Dashboard {dash-id :id} {:name "The Dashboard"}
                       :model/DashboardCard {base-dash-card-id :id} {:dashboard_id dash-id
                                                                     :card_id      native-card-id}
                       :model/DashboardCard {model-dash-card-id :id} {:dashboard_id dash-id
                                                                      :card_id      model-card-id}
                       :model/DashboardCard {metamodel-dash-card-id :id} {:dashboard_id dash-id
                                                                          :card_id      meta-model-card-id}]
          (with-email-notification [notification dash-id [{:card_id           native-card-id
                                                           :dashboard_card_id base-dash-card-id
                                                           :include_csv       true}
                                                          {:card_id           model-card-id
                                                           :dashboard_card_id model-dash-card-id
                                                           :include_csv       true}
                                                          {:card_id           meta-model-card-id
                                                           :dashboard_card_id metamodel-dash-card-id
                                                           :include_csv       true}]]
            (let [attached-data     (send-and-return-attached-csv-data! notification)
                  get-res           #(-> (get attached-data %)
                                         (update-vals first)
                                         (dissoc "X"))
                  native-results    (get-res "NATIVE.csv")
                  model-results     (get-res "MODEL.csv")
                  metamodel-results (get-res "METAMODEL.csv")]
              (testing "Sanity check: metadata should have correct display names"
                (testing "model card"
                  (is (= ["Full Datetime Utc"
                          "Full Datetime Pacific"
                          "Example Timestamp"
                          "Example Timestamp With Time Zone"
                          "Example Date"
                          "Example Time"
                          "Example Year"
                          "Example Month"
                          "Example Day"
                          "Example Week Number"
                          "Example Week"
                          "Example Hour"
                          "Example Minute"
                          "Example Second"]
                         (map :display_name model-card-metadata))))
                (testing "metamodel card — QP adds temporal suffix since it computes display names fresh"
                  (is (= ["Full Datetime Utc"
                          "Full Datetime Pacific"
                          "Example Timestamp"
                          "Example Timestamp With Time Zone"
                          "Example Date"
                          "Example Time"
                          "Example Year"
                          "Example Month"
                          "Example Day"
                          "Example Week Number"
                          "Example Week: Week"
                          "Example Hour"
                          "Example Minute"
                          "Example Second"]
                         (map :display_name meta-model-card-metadata))))
                (testing "metamodel results"
                  (is (= (sort (map :display_name meta-model-card-metadata))
                         (sort (keys metamodel-results))))))
              ;; Note that these values are obtained by inspection since the UI formats are in the FE code.
              ;;
              ;; TODO (Cam 6/18/25) -- these fail for me locally with `Dec` instead of `December` -- see #59803
              (testing "The default export formats conform to the default UI formats"
                (is (= {"FULL_DATETIME_UTC"                "December 11, 2023, 3:30 PM"
                        "FULL_DATETIME_PACIFIC"            "December 11, 2023, 3:30 PM"
                        "EXAMPLE_TIMESTAMP"                "December 11, 2023, 3:30 PM"
                        "EXAMPLE_TIMESTAMP_WITH_TIME_ZONE" "December 11, 2023, 3:30 PM"
                        "EXAMPLE_DATE"                     "December 11, 2023"
                        "EXAMPLE_TIME"                     "3:30 PM"
                        ;; NOTE -- We don't have a type in our type system for year so this is just an integer.
                        ;; It might be worth looking into fixing this so that it displays without a comma
                        "EXAMPLE_YEAR"                     "2,023"
                        "EXAMPLE_MONTH"                    "12"
                        "EXAMPLE_DAY"                      "11"
                        "EXAMPLE_WEEK_NUMBER"              "50"
                        "EXAMPLE_HOUR"                     "15"
                        "EXAMPLE_MINUTE"                   "30"
                        "EXAMPLE_SECOND"                   "45"}
                       ;; the EXAMPLE_WEEK is a normal timestamp.
                       ;; We care about it in the context of the Model, not the native results
                       ;; so dissoc it here.
                       (dissoc native-results "EXAMPLE_WEEK"))))
              (testing "An exported model retains the base format, but does use display names for column names."
                (is (= {"Full Datetime Utc"                "December 11, 2023, 3:30 PM"
                        "Full Datetime Pacific"            "December 11, 2023, 3:30 PM"
                        "Example Timestamp"                "December 11, 2023, 3:30 PM"
                        "Example Timestamp With Time Zone" "December 11, 2023, 3:30 PM"
                        "Example Date"                     "December 11, 2023"
                        "Example Time"                     "3:30 PM"
                        "Example Year"                     "2,023"
                        "Example Month"                    "12"
                        "Example Day"                      "11"
                        "Example Week Number"              "50"
                        "Example Week"                     "December 10, 2023 - December 16, 2023"
                        "Example Hour"                     "15"
                        "Example Minute"                   "30"
                        "Example Second"                   "45"}
                       model-results)))
              (testing "Visualization settings are applied"
                (is (= "Dec 11, 2023, 15:30:45.123"
                       (metamodel-results "Full Datetime Utc"))))
              (testing "Custom column metadata settings are applied"
                (is (= "2023-12-11, 15:30"
                       (metamodel-results "Example Timestamp With Time Zone"))))
              (testing "Visualization settings overwrite custom metadata column settings"
                (is (= "December 11, 2023, 3:30:45.123 PM"
                       (metamodel-results "Example Timestamp"))))
              (testing "Setting time-enabled to nil for a date time column results in only showing the date"
                (is (= "December 11, 2023"
                       (metamodel-results "Full Datetime Pacific"))))
              (testing "Setting time-enabled to nil for a time column just returns an empty string"
                (is (= ""
                       (metamodel-results "Example Time"))))
              (testing "Week Units Are Displayed as a Date Range"
                (is (= "December 10, 2023 - December 16, 2023"
                       (metamodel-results "Example Week: Week")))))))))))

(deftest renamed-column-names-are-applied-test
  (testing "CSV attachments should have the same columns as displayed in Metabase (#18572)"
    (mt/with-temporary-setting-values [custom-formatting nil]
      (let [query        (mt/mbql-query orders
                           {:fields       [$id $tax $total $discount $quantity [:expression "Tax Rate"]]
                            :expressions  {"Tax Rate" [:/ $tax $total]},
                            :limit        10})
            viz-settings {:table.cell_column "TAX",
                          :column_settings   {(format "[\"ref\",[\"field\",%s,null]]" (mt/id :orders :id))
                                              {:column_title "THE_ID"}
                                              (format "[\"ref\",[\"field\",%s,{\"base-type\":\"type/Float\"}]]"
                                                      (mt/id :orders :tax))
                                              {:column_title "ORDER TAX"}
                                              (format "[\"ref\",[\"field\",%s,{\"base-type\":\"type/Float\"}]]"
                                                      (mt/id :orders :total))
                                              {:column_title "Total Amount"},
                                              (format "[\"ref\",[\"field\",%s,{\"base-type\":\"type/Float\"}]]"
                                                      (mt/id :orders :discount))
                                              {:column_title "Discount Applied"}
                                              (format "[\"ref\",[\"field\",%s,{\"base-type\":\"type/Integer\"}]]"
                                                      (mt/id :orders :quantity))
                                              {:column_title "Amount Ordered"}
                                              "[\"ref\",[\"expression\",\"Tax Rate\"]]"
                                              {:column_title "Effective Tax Rate"}}}]
        (mt/with-temp [:model/Card {base-card-name :name
                                    base-card-id   :id} {:name                   "RENAMED"
                                                         :dataset_query          query
                                                         :visualization_settings viz-settings}
                       :model/Card {model-card-name :name
                                    model-card-id   :id
                                    model-metadata  :result_metadata} (mt/card-with-metadata
                                                                       {:name          "MODEL"
                                                                        :type          :model
                                                                        :dataset_query {:database (mt/id)
                                                                                        :type     :query
                                                                                        :query    {:source-table
                                                                                                   (format "card__%s" base-card-id)}}})
                       :model/Card {meta-model-card-name :name
                                    meta-model-card-id   :id} {:name            "MODEL_WITH_META"
                                                               :type            :model
                                                               :dataset_query   {:database (mt/id)
                                                                                 :type     :query
                                                                                 :query    {:source-table
                                                                                            (format "card__%s" model-card-id)}}
                                                               :result_metadata (mapv
                                                                                 (fn [{column-name :name :as col}]
                                                                                   (cond-> col
                                                                                     (= "DISCOUNT" column-name)
                                                                                     (assoc :display_name "Amount of Discount")
                                                                                     (= "TOTAL" column-name)
                                                                                     (assoc :display_name "Grand Total")
                                                                                     (= "QUANTITY" column-name)
                                                                                     (assoc :display_name "N")))
                                                                                 model-metadata)}
                       :model/Card {question-card-name :name
                                    question-card-id   :id} {:name                   "FINAL_QUESTION"
                                                             :dataset_query          {:database (mt/id)
                                                                                      :type     :query
                                                                                      :query    {:source-table
                                                                                                 (format "card__%s" meta-model-card-id)}}
                                                             :visualization_settings {:table.pivot_column "DISCOUNT",
                                                                                      :table.cell_column  "TAX",
                                                                                      :column_settings    {(format
                                                                                                            "[\"ref\",[\"field\",%s,{\"base-type\":\"type/Integer\"}]]"
                                                                                                            (mt/id :orders :quantity))
                                                                                                           {:column_title "Count"}
                                                                                                           (format
                                                                                                            "[\"ref\",[\"field\",%s,{\"base-type\":\"type/BigInteger\"}]]"
                                                                                                            (mt/id :orders :id))
                                                                                                           {:column_title "IDENTIFIER"}}}}
                       :model/Dashboard {dash-id :id} {:name "The Dashboard"}
                       :model/DashboardCard {base-dash-card-id :id} {:dashboard_id dash-id
                                                                     :card_id      base-card-id}
                       :model/DashboardCard {model-dash-card-id :id} {:dashboard_id dash-id
                                                                      :card_id      model-card-id}
                       :model/DashboardCard {meta-model-dash-card-id :id} {:dashboard_id dash-id
                                                                           :card_id      meta-model-card-id}
                       :model/DashboardCard {question-dash-card-id :id} {:dashboard_id dash-id
                                                                         :card_id      question-card-id}]
          (with-email-notification [notification dash-id [{:card_id           base-card-id
                                                           :dashboard_card_id base-dash-card-id
                                                           :include_csv       true}
                                                          {:card_id           model-card-id
                                                           :dashboard_card_id model-dash-card-id
                                                           :include_csv       true}
                                                          {:card_id           meta-model-card-id
                                                           :dashboard_card_id meta-model-dash-card-id
                                                           :include_csv       true}
                                                          {:card_id           question-card-id
                                                           :dashboard_card_id question-dash-card-id
                                                           :include_csv       true}]]
            (let [attachment-name->cols (->> (send-and-return-rasta-email-body! notification)
                                             (keep
                                              (fn [{:keys [type content-type file-name content]}]
                                                (when (and
                                                       (= :attachment type)
                                                       (= "text/csv" content-type))
                                                  [(strip-timestamp file-name)
                                                   (first (csv/read-csv (u/strip-bom (slurp content))))])))
                                             (into {}))]
              (testing "Renaming columns via viz settings is correctly applied to the CSV export"
                (is (= ["THE_ID" "ORDER TAX" "Total Amount" "Discount Applied ($)" "Amount Ordered" "Effective Tax Rate"]
                       (attachment-name->cols (format "%s.csv" base-card-name)))))
              (testing "A question derived from another question does not bring forward any renames"
                (is (= ["ID" "Tax" "Total" "Discount ($)" "Quantity" "Tax Rate"]
                       (attachment-name->cols (format "%s.csv" model-card-name)))))
              (testing "A model with custom metadata shows the renamed metadata columns"
                (is (= ["ID" "Tax" "Grand Total" "Amount of Discount ($)" "N" "Tax Rate"]
                       (attachment-name->cols (format "%s.csv" meta-model-card-name)))))
              (testing "A question based on a model retains the curated metadata column names but overrides these with any existing visualization_settings"
                (is (= ["IDENTIFIER" "Tax" "Grand Total" "Amount of Discount ($)" "Count" "Tax Rate"]
                       (attachment-name->cols (format "%s.csv" question-card-name))))))))))))

(deftest number-viz-shows-correct-value
  (testing "Static Viz. Render of 'Number' Visualization shows the correct column's first value #32362."
    (mt/dataset test-data
      (let [;; test card 1 'narrows' the query to a single column (the "TAX" field)
            test-card1 {:visualization_settings {:scalar.field "TAX"}
                        :display                :scalar
                        :dataset_query          {:database (mt/id)
                                                 :type     :query
                                                 :query    {:source-table (mt/id :orders)
                                                            :fields       [[:field (mt/id :orders :tax) {:base-type :type/Float}]]}}}
            ;; test card 2's query returns all cols/rows of the table, but still has 'Number' viz settings `{:scalar.field "TAX"}`
            test-card2 {:visualization_settings {:scalar.field "TAX"}
                        :display                :scalar
                        :dataset_query          {:database (mt/id)
                                                 :type     :query
                                                 :query    {:source-table (mt/id :orders)}}}]
        (mt/with-temp [:model/Card          {card-id1 :id} test-card1
                       :model/Card          {card-id2 :id} test-card2
                       :model/Dashboard     {dash-id :id} {:name "just dash"}
                       :model/DashboardCard {dash-card-id1 :id} {:dashboard_id dash-id
                                                                 :card_id      card-id1}
                       :model/DashboardCard {dash-card-id2 :id} {:dashboard_id dash-id
                                                                 :card_id      card-id2}]
          (with-email-notification [notification dash-id [{:card_id card-id1 :dashboard_card_id dash-card-id1}
                                                          {:card_id card-id2 :dashboard_card_id dash-card-id2}]]
            ;; First value is the scalar returned from card1 (specified "TAX" field directly in the query)
            ;; Second value is the scalar returned from card2 (scalar field specified only in viz-settings, not the query)
            (is (= ["2.07" "2.07"]
                   (send-and-return-scalars! notification)))))))))

(defmacro ^:private with-skip-if-empty-result!
  "Run body with `result` bound to the data tables of the email of a stored dashboard notification with
  `:skip_if_empty` `skip-if-empty?`, of a Dashboard holding two Cards with the MBQL `query1` and `query2`, both
  attached as CSV. `result` is nil when no email is sent."
  [[result skip-if-empty? query1 query2] & body]
  `(mt/with-temp [:model/Card {base-card-id# :id} {:name          "Card1"
                                                   :dataset_query {:database (mt/id)
                                                                   :type     :query
                                                                   :query    ~query1}}
                  :model/Card {empty-card-id# :id} {:name          "Card2"
                                                    :dataset_query {:database (mt/id)
                                                                    :type     :query
                                                                    :query    ~query2}}
                  :model/Dashboard {dash-id# :id} {:name "The Dashboard"}
                  :model/DashboardCard {base-dash-card-id# :id} {:dashboard_id dash-id#
                                                                 :card_id      base-card-id#}
                  :model/DashboardCard {empty-dash-card-id# :id} {:dashboard_id dash-id#
                                                                  :card_id      empty-card-id#}]
     (with-email-notification [notification# dash-id# [{:card_id           base-card-id#
                                                        :dashboard_card_id base-dash-card-id#
                                                        :include_csv       true}
                                                       {:card_id           empty-card-id#
                                                        :dashboard_card_id empty-dash-card-id#
                                                        :include_csv       true}]
                               {:skip_if_empty ~skip-if-empty?}]
       (let [~result (send-and-return-data-tables! notification#)]
         ~@body))))

(deftest skip-if-empty-test
  ;; with-skip-if-empty-result! binds result; invisible to kondo
  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (testing "Only send non-empty cards when 'Don't send if there aren't results is enabled' (#34777)"
    (mt/dataset test-data
      (let [query       {:source-table (mt/id :orders)
                         :fields       [[:field (mt/id :orders :id) {:base-type :type/BigInteger}]
                                        [:field (mt/id :orders :tax) {:base-type :type/Float}]]
                         :limit        2}
            query2      (merge query {:limit 3})
            empty-query (merge query
                               {:filter [:= [:field (mt/id :orders :tax) {:base-type :type/Float}] -1]})]
        (testing "Cases for when 'Don't send if there aren't results is enabled' is false"
          (let [skip-if-empty? false]
            (testing "Everything has results"
              (with-skip-if-empty-result! [result skip-if-empty? query query2]
                (testing "Show all the data"
                  (is (= [[["1" "2.07"] ["2" "6.1"]]
                          [["1" "2.07"] ["2" "6.1"] ["3" "2.9"]]]
                         result)))))
            (testing "Not everything has results"
              (with-skip-if-empty-result! [result skip-if-empty? query empty-query]
                (testing "The second table is empty since there are no results"
                  (is (= [[["1" "2.07"] ["2" "6.1"]] []] result)))))
            (testing "No results"
              (with-skip-if-empty-result! [result skip-if-empty? empty-query empty-query]
                (testing "We send the email anyways, despite everything being empty due to no results"
                  (is (= [[] []] result)))))))
        (testing "Cases for when 'Don't send if there aren't results is enabled' is true"
          (let [skip-if-empty? true]
            (testing "Everything has results"
              (with-skip-if-empty-result! [result skip-if-empty? query query2]
                (testing "When everything has results, we see everything"
                  (is (= 2 (count result))))
                (testing "Show all the data"
                  (is (= [[["1" "2.07"] ["2" "6.1"]]
                          [["1" "2.07"] ["2" "6.1"] ["3" "2.9"]]]
                         result)))))
            (testing "Not everything has results"
              (with-skip-if-empty-result! [result skip-if-empty? query empty-query]
                (testing "We should only see a single data table in the result"
                  (is (= 1 (count result))))
                (testing "The single result should contain the card with data in it"
                  (is (= [[["1" "2.07"] ["2" "6.1"]]] result)))))
            (testing "No results"
              (with-skip-if-empty-result! [result skip-if-empty? empty-query empty-query]
                (testing "Don't send an email if no results at all"
                  (is (nil? result)))))))))))

(deftest text-cards-are-not-skipped-when-empty-data-is-skipped-test
  (testing "Do not skip text cards when filtering out cards with empty results (#39190)"
    (let [card-text "THIS IS TEXT THAT SHOULD NOT GO AWAY"]
      (mt/dataset test-data
        ;; If we don't skip empty cards, we expect 2 cards.
        ;; If we do skip empty cards, we expect 1 card.
        (doseq [[skip? expected-count] [[false 2] [true 1]]]
          (mt/with-temp
            [:model/Card {base-card-id :id} {:name          "Card1"
                                             :dataset_query {:database (mt/id)
                                                             :type     :query
                                                             :query    {:source-table (mt/id :orders)
                                                                        :fields       [[:field (mt/id :orders :id) {:base-type :type/BigInteger}]
                                                                                       [:field (mt/id :orders :tax) {:base-type :type/Float}]]
                                                                        :limit        2}}}
             :model/Card {empty-card-id :id} {:name          "Card1"
                                              :dataset_query {:database (mt/id)
                                                              :type     :query
                                                              :query    {:source-table (format "card__%s" base-card-id)
                                                                         :filter       [:= [:field "TAX" {:base-type :type/Float}] -1]}}}
             :model/Dashboard {dash-id :id} {:name "The Dashboard"}
             :model/DashboardCard _ {:dashboard_id dash-id
                                     :visualization_settings
                                     {:virtual_card {:display :text}
                                      :text         card-text}}
             :model/DashboardCard {base-dash-card-id :id} {:dashboard_id dash-id
                                                           :card_id      base-card-id}
             :model/DashboardCard {empty-dash-card-id :id} {:dashboard_id dash-id
                                                            :card_id      empty-card-id}]
            (with-email-notification [notification dash-id [{:card_id           base-card-id
                                                             :dashboard_card_id base-dash-card-id
                                                             :include_csv       true}
                                                            {:card_id           empty-card-id
                                                             :dashboard_card_id empty-dash-card-id
                                                             :include_csv       true}]
                                      {:skip_if_empty skip?}]
              (let [html-body   (-> (send-and-return-rasta-email-body! notification) first :content)
                    data-tables (html-data-tables html-body)]
                (testing "The expected count will change if empty tables are skipped."
                  (is (= expected-count (count data-tables))))
                (testing "The text card should always be present"
                  (is (true? (str/includes? html-body card-text))))))))))))

(deftest ^:synchronized xray-dashboards-work-test
  (testing "Dashboards produced by generated by X-Rays should not produce bad results (#38350)"
    ;; Disable search index, as the way the database is reset at the end can flake somehow.
    ;; This test has nothing to do with search, so not wasting more time on understanding it.
    (search.tu/with-index-disabled
      (mt/dataset test-data
        (mt/test-helpers-set-global-values!
          (let [collection-ids      (t2/select-pks-set :model/Collection)
                generated-dashboard (mt/user-http-request :crowberto :get 200 (format "automagic-dashboards/table/%d" (mt/id :orders)))
                saved-dashboard     (mt/user-http-request :crowberto :post 200 "dashboard/save" generated-dashboard)
                {dash-id   :id
                 title     :name
                 dashcards :dashcards} (mt/user-http-request :crowberto :get 200 (format "dashboard/%d" (u/the-id saved-dashboard)))]
            (try
              (testing "Make sure our content was generated and saved"
                (is (= 11 (count dashcards)))
                (is (= "A look at Orders" title)))
              (with-email-notification [notification dash-id []]
                (let [html-body (-> (send-and-return-rasta-email-body! notification) first :content)]
                  (is (false? (str/includes? html-body "An error occurred while displaying this card.")))))
              (finally
                (t2/delete! :model/Dashboard :id dash-id)
                ;; dashboard/save creates the "Automatically Generated Dashboards" collection; a leftover one gives
                ;; All Users perms that break collection graph tests run later
                (when-let [new-ids (seq (remove collection-ids (t2/select-pks-set :model/Collection)))]
                  (t2/delete! :model/Collection :id [:in new-ids]))))))))))

(deftest geographic-coordinates-formatting-test
  (testing "Longitude and latitude columns should format correctly on export (#38419)"
    (mt/dataset airports
      (let [query     (mt/mbql-query airport
                        {:fields   [$id $longitude $latitude]
                         :order-by [[:asc $id]]
                         :limit    5})
            base-card {:dataset_query query}
            model-eid (u/generate-nano-id)
            model     {:dataset_query   query
                       :type            :model
                       :entity_id       model-eid
                       :result_metadata [{:name         "ID"
                                          :display_name "ID"
                                          :id           (mt/id :airport :id)
                                          :base_type    :type/Integer}
                                         {:semantic_type :type/Longitude
                                          :name          "LONGITUDE"
                                          :display_name  "Longitude"
                                          :base_type     :type/Float}
                                         {:semantic_type :type/Latitude
                                          :name          "LATITUDE"
                                          :display_name  "Latitude"
                                          :base_type     :type/Float}]}]
        (mt/with-temp [:model/Card {card-id :id} base-card
                       :model/Card {model-id :id} model
                       :model/Dashboard {dash-id :id} {}
                       :model/DashboardCard {dash-card-id :id} {:dashboard_id dash-id
                                                                :card_id      card-id}
                       :model/DashboardCard {model-card-id :id} {:dashboard_id dash-id
                                                                 :card_id      model-id}]
          (with-email-notification [notification dash-id [{:card_id card-id :dashboard_card_id dash-card-id}
                                                          {:card_id model-id :dashboard_card_id model-card-id}]]
            (testing "The html output renders the table cells as geographic coordinates"
              (is (= [[["1" "9.85" "57.09"]
                       ["2" "39.22" "-6.22"]
                       ["3" "-2.2" "57.2"]
                       ["4" "-89.68" "39.84"]
                       ["5" "54.65" "24.43"]]
                      [["1" "9.84924316° E" "57.09275891° N"]
                       ["2" "39.22489900° E" "6.22202000° S"]
                       ["3" "2.19777989° W" "57.20190048° N"]
                       ["4" "89.67790222° W" "39.84410095° N"]
                       ["5" "54.65110016° E" "24.43300056° N"]]]
                     (send-and-return-data-tables! notification))))))))))

(deftest empty-dashboard-test
  (testing "A completely empty dashboard should still send an email"
    (notification.tu/with-notification-testing-setup!
      (mt/dataset test-data
        (mt/with-temp [:model/Dashboard {dash-id :id} {:name "Completely empty dashboard"}]
          (with-email-notification [notification dash-id []]
            (is (string? (-> (send-and-return-rasta-email-body! notification) first :content)))))))))

;; Array values come back as JDBC Arrays, which the :sql-jdbc ARRAY column reader turns into vectors (#53151).
(deftest ^:mb/driver-tests array-query-can-be-emailed-test
  (mt/test-drivers (conj (mt/normal-drivers-with-feature :test/arrays) :h2)
    (testing "a dashboard whose card returns an array value still emails"
      (let [;; H2 and Postgres get distinctive elements, since single letters match anywhere in the email
            distinctive? (#{:h2 :postgres} driver/*driver*)
            query        (if distinctive?
                           "select array['alpha', 'beta', 'gamma'] as arr"
                           (tx/native-array-query driver/*driver*))]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/native-query {:query query})}
                       :model/Dashboard {dash-id :id} {:name "Array dashboard"}
                       :model/DashboardCard {dashcard-id :id} {:card_id      card-id
                                                               :dashboard_id dash-id}]
          (with-email-notification [notification dash-id [{:card_id card-id :dashboard_card_id dashcard-id}]]
            (let [emails (:channel/email (send-and-capture! notification))
                  body   (-> emails first :message first :content)]
              (is (=? [{:subject "Array dashboard"}] emails))
              (is (str/includes? body "Array dashboard"))
              (when distinctive?
                (testing "each element of the array is in the email"
                  (doseq [element ["alpha" "beta" "gamma"]]
                    (is (str/includes? body element) element)))))))))))

(deftest simple-pivot-table-is-pivoted-test
  (testing "a Table card with the \"Pivot table\" toggle on arrives pivoted, as in the browser (#76931)"
    (mt/dataset test-data
      (mt/with-temp [:model/Card {card-id :id} {:name                   "Orders by category and source"
                                                :display                :table
                                                :dataset_query          (mt/mbql-query orders
                                                                          {:aggregation [[:count]]
                                                                           :breakout    [$product_id->products.category
                                                                                         $user_id->people.source]})
                                                :visualization_settings {:table.pivot        true
                                                                         :table.pivot_column "SOURCE"
                                                                         :table.cell_column  "count"}}
                     :model/Dashboard {dash-id :id} {:name "Simple pivot dashboard"}
                     :model/DashboardCard {pivoted-dashcard-id :id} {:dashboard_id dash-id
                                                                     :card_id      card-id}
                     ;; the dashcard can turn the toggle off again; the email must follow the dashcard
                     :model/DashboardCard {flat-dashcard-id :id} {:dashboard_id           dash-id
                                                                  :card_id                card-id
                                                                  :visualization_settings {:table.pivot false}}]
        (with-email-notification [notification dash-id [{:card_id card-id :dashboard_card_id pivoted-dashcard-id}
                                                        {:card_id card-id :dashboard_card_id flat-dashcard-id}]]
          (let [[[header & pivoted-rows] flat-rows] (send-and-return-data-tables! notification)]
            (testing "the pivoted dashcard: sources across, categories down, one count per cell"
              (is (= ["Product → Category" "Affiliate" "Facebook" "Google" "Organic" "Twitter"]
                     header))
              (is (= ["Doohickey" "Gadget" "Gizmo" "Widget"]
                     (map first pivoted-rows)))
              (is (every? #(= 6 (count %)) pivoted-rows)))
            (testing "the dashcard with the toggle off: the flat three-column table"
              (is (= 20 (count flat-rows)))
              (is (every? #(= 3 (count %)) flat-rows)))))))))

(deftest self-join-with-remapped-fk-renders-in-dashboard-subscription-test
  (testing "A question joining a table to itself, with an FK remapped in both copies, renders in a dashboard subscription (#64480)"
    (mt/dataset test-data
      (mt/with-column-remappings [orders.user_id people.name]
        (let [mp       (mt/metadata-provider)
              orders   (lib.metadata/table mp (mt/id :orders))
              order-id (lib.metadata/field mp (mt/id :orders :id))
              user-id  (lib.metadata/field mp (mt/id :orders :user_id))
              query    (-> (lib/query mp orders)
                           (lib/with-fields [order-id user-id])
                           (lib/join (-> (lib/join-clause orders [(lib/= order-id user-id)])
                                         (lib/with-join-fields [user-id])))
                           (lib/filter (lib/= order-id 3))
                           (lib/limit 1))]
          (mt/with-temp [:model/Card {card-id :id} {:name          "Orders joined to their users' orders"
                                                    :display       :table
                                                    :dataset_query query}
                         :model/Dashboard {dash-id :id} {:name "Self join dashboard"}
                         :model/DashboardCard {dash-card-id :id} {:dashboard_id dash-id
                                                                  :card_id      card-id}]
            (with-email-notification [notification dash-id [{:card_id card-id :dashboard_card_id dash-card-id}]]
              (testing "each copy of the FK shows the name its own row references"
                (is (= [[["3" "Hudson Borer" "Lina Heaney"]]]
                       (send-and-return-data-tables! notification)))))))))))

;;; ------------------------------------------------ Channel failures ------------------------------------------------

(defn- do-with-email-and-slack-notification
  "Create a stored dashboard notification of an empty Dashboard with an email handler to foo@metabase.com and a Slack
  handler to #general, and call `(thunk notification)`."
  [thunk]
  (notification.tu/with-dashboard-notification
    [notification {:dashcards     []
                   :subscriptions [notification.tu/default-cron-subscription]
                   :handlers      [(notification.tu/email-handler ["foo@metabase.com"])
                                   (notification.tu/slack-handler)]}]
    (thunk notification)))

(deftest partial-channel-failure-will-deliver-all-that-success-test
  (testing "if a notification sends to several channels and one of them fails, the other channels should still receive the message"
    (do-with-email-and-slack-notification
     (fn [notification]
       (let [original-render-noti (mt/original-fn #'channel/render-notification)]
         (with-redefs [channel/render-notification (fn [& args]
                                                     (if (= :channel/slack (first args))
                                                       (throw (ex-info "Slack failed" {}))
                                                       (apply original-render-noti args)))]
           ;; slack failed but email should still be sent; the synchronous caller then learns that slack
           ;; failed (GDGT-3144)
           (is (= {:channel/email 1}
                  (update-vals
                   (notification.tu/with-captured-channel-send!
                     (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                           #"Failed to deliver to channel/slack$"
                                           (#'notification.task.send/send-notification* (subscription-id notification)))))
                   count)))))))))

(deftest failure-on-several-channels-names-each-channel-test
  (testing "a synchronous send that fails on several channels names each channel in one exception (GDGT-3144)"
    (do-with-email-and-slack-notification
     (fn [notification]
       (with-redefs [channel/render-notification (fn [channel-type & _]
                                                   (throw (ex-info (str (name channel-type) " failed") {})))]
         (let [e (is (thrown? clojure.lang.ExceptionInfo
                              (#'notification.task.send/send-notification* (subscription-id notification))))]
           ;; the channels come in the handlers' order, which the test does not fix
           (is (re-matches #"Failed to deliver to (channel/email, channel/slack|channel/slack, channel/email)"
                           (ex-message e)))
           ;; a stored notification is one send, so the exception names the notification, not a pulse
           (is (=? {:status-code     502
                    :error-code      :notification/delivery-failed
                    :notification-id (:id notification)}
                   (ex-data e)))
           (is (= #{:channel/email :channel/slack}
                  (set (map :channel_type (:failed-handlers (ex-data e))))))))))))

(deftest send-with-no-self-service-creator-test
  (testing "A dashboard subscription still sends successfully when its creator has no data permissions on the underlying table (#18009)"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Dashboard {dash-id :id} {}
                     :model/Card      {card-id :id} {:dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                                        (lib/aggregate (lib/count)))}
                     :model/DashboardCard {dc-id :id} {:dashboard_id dash-id :card_id card-id}]
        (mt/with-no-data-perms-for-all-users!
          (with-email-notification [notification dash-id [{:card_id card-id :dashboard_card_id dc-id}]]
            (mt/with-fake-inbox
              (let [results (notification.tu/with-captured-channel-send!
                              (mt/with-temporary-setting-values [site-url "https://testmb.com"]
                                (#'notification.task.send/send-notification* (subscription-id notification))))]
                (is (seq (:channel/email results)))))))))))
