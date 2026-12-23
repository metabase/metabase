(ns metabase.util.cron
  "Utility functions for converting frontend schedule dictionaries to cron strings and vice versa.
   See http://www.quartz-scheduler.org/documentation/quartz-2.x/tutorials/crontrigger.html#format for details on cron
   format."
  (:require
   [clojure.string :as str]
   [metabase.util.i18n :as i18n]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.recognitum :as u.rec]
   [recognitum.core :as rek])
  (:import
   (java.util Date)
   (org.quartz CronExpression)))

(set! *warn-on-reflection* true)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                SCHEDULE CHECKS                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn fires-at-most-once-a-minute?
  "Whether the valid Quartz cron string `cron` fires at most once a minute."
  [cron]
  ;; every other field has a granularity of a minute or coarser, so one second of the minute bounds the rate
  (boolean (re-matches #"[0-5]?\d" (first (str/split (str/trim cron) #"\s+")))))

(rek/defchecks schedule
  "Checks of cron schedules: each is valid, fires, and fires at most once a minute."
  [crons]
  rek/checks
  (cron-parses []
    "each schedule is a valid Quartz cron string"
    (u.rec/every-or-failing :crons #(and (string? %) (CronExpression/isValidExpression %)) crons))

  (cron-fires [cron-parses]
    "each schedule fires at some time in the future"
    (u.rec/every-or-failing :crons #(some? (.getNextValidTimeAfter (CronExpression. (str %)) (Date.))) crons))

  (cron-at-most-once-a-minute [cron-parses]
    "each schedule fires at most once a minute"
    (u.rec/every-or-failing :crons fires-at-most-once-a-minute? crons)))

(def schedule-messages
  "Translated messages for the checks of [[schedule]], by check id: each a fn of the check's failure data."
  {::cron-parses                (fn [_] (i18n/tru "The schedule is not a valid cron expression."))
   ::cron-fires                 (fn [_] (i18n/tru "The schedule never fires."))
   ::cron-at-most-once-a-minute (fn [_] (i18n/tru "The schedule fires more than once a minute."))})

(defn- names-a-year?
  "Whether the cron string `cron` limits its fire times to some years."
  [cron]
  (let [fields (str/split (str/trim cron) #"\s+")]
    (and (= 7 (count fields))
         (not= "*" (peek fields)))))

(rek/defproven CronSchedule [cron year-allowed?]
  schedule
  (crons [] [cron])

  rek/checks
  (cron [] (string? cron))
  (year-allowed? [] (boolean? year-allowed?))

  (no-year [metabase.util.cron/cron-parses]
    "the schedule names no year, unless the value allows one"
    (or year-allowed? (not (names-a-year? cron)))))

(def ^:private cron-schedule-messages
  (merge schedule-messages
         (u.rec/shape-messages [CronSchedule])
         {::no-year (fn [_] (i18n/tru "The schedule can''t name a year."))}))

(defn check-schedule
  "The [[CronSchedule]] of the cron string `cron`. Throws a 400 when `cron` does not parse, never fires, fires more than
  once a minute, or names a year while `year-allowed?` (default true) is false."
  ([cron]
   (check-schedule cron {}))
  ([cron {:keys [year-allowed?] :or {year-allowed? true}}]
   (u.rec/seal! (assoc (rek/draft CronSchedule) ::cron cron ::year-allowed? year-allowed?)
                cron-schedule-messages)))

(mr/def ::CronScheduleString
  (mu/with-api-error-message
   [:and
    ms/NonBlankString
    [:fn
     {:error/fn (fn [{:keys [value]} _]
                  (if (string? value)
                    (try
                      (CronExpression/validateExpression value)
                      (catch Throwable e
                        (str "Invalid cron schedule string: " (.getMessage e))))
                    "should be a string"))}
     (fn [^String s]
       (try
         (CronExpression/validateExpression s)
         true
         (catch Throwable _
           false)))]]
   (i18n/deferred-tru "value must be a valid Quartz cron schedule string.")))

(def CronScheduleString
  "Malli Schema for a valid cron schedule string."
  [:ref ::CronScheduleString])

(mr/def ::CronHour
  [:int {:min 0, :max 23}])

(mr/def ::CronMinute
  [:int {:min 0, :max 59}])

(mr/def ::ScheduleMap
  (mu/with-api-error-message
   [:map
    {:closed true :error/message "Expanded schedule map"}
    [:schedule_type                    [:enum "hourly" "daily" "weekly" "monthly"]]
    [:schedule_day    {:optional true} [:maybe [:enum "sun" "mon" "tue" "wed" "thu" "fri" "sat"]]]
    [:schedule_frame  {:optional true} [:maybe [:enum "first" "mid" "last"]]]
    [:schedule_hour   {:optional true} [:maybe ::CronHour]]
    [:schedule_minute {:optional true} [:maybe ::CronMinute]]]
   (i18n/deferred-tru "value must be a valid schedule map. See schema in metabase.util.cron for details.")))

(def schedule-keys
  "The keys of a [[ScheduleMap]]."
  [:schedule_type :schedule_day :schedule_frame :schedule_hour :schedule_minute])

(def ScheduleMap
  "Schema for a frontend-parsable schedule map. Used for Pulses and DB scheduling."
  [:ref ::ScheduleMap])

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          SCHEDULE MAP -> CRON STRING                                           |
;;; +----------------------------------------------------------------------------------------------------------------+

(mu/defn- cron-string :- CronScheduleString
  "Build a cron string from key-value pair parts."
  [{:keys [seconds minutes hours day-of-month month day-of-week year]}
   :- [:map {:closed true}
       [:seconds      {:optional true} [:maybe [:or :string :int]]]
       [:minutes      {:optional true} [:maybe [:or :string :int]]]
       [:hours        {:optional true} [:maybe [:or :string :int]]]
       [:day-of-month {:optional true} [:maybe [:or :string :int]]]
       [:month        {:optional true} [:maybe [:or :string :int]]]
       [:day-of-week  {:optional true} [:maybe [:or :string :int]]]
       [:year         {:optional true} [:maybe [:or :string :int]]]]]
  (str/join " " [(or seconds      "0")
                 (or minutes      "0")
                 (or hours        "*")
                 (or day-of-month "*")
                 (or month        "*")
                 (or day-of-week  "?")
                 (or year         "*")]))

(def ^:private day-of-week->cron
  {"sun"  1
   "mon"  2
   "tue"  3
   "wed"  4
   "thu"  5
   "fri"  6
   "sat"  7})

(defn- frame->cron [frame day-of-week]
  ;; the 15th has no weekday: an old row that holds both fires on the 15th
  (if (and day-of-week (not= frame "mid"))
    ;; specific days of week like Mon or Fri
    (assoc {:day-of-month "?"}
           :day-of-week (case frame
                          "first" (str (day-of-week->cron day-of-week) "#1")
                          "last"  (str (day-of-week->cron day-of-week) "L")))
    ;; specific CALENDAR DAYS like 1st or 15th
    (assoc {:day-of-week "?"}
           :day-of-month (case frame
                           "first" "1"
                           "mid"   "15"
                           "last"  "L"))))

(mu/defn schedule-map->cron-string :- CronScheduleString
  "Convert the frontend schedule map into a cron string."
  [{day-of-week :schedule_day, hour :schedule_hour, minute :schedule_minute,
    frame :schedule_frame,  schedule-type :schedule_type} :- ScheduleMap]
  (cron-string (case (keyword schedule-type)
                 :hourly  {:minutes minute}
                 :daily   {:hours (or hour 0)}
                 :weekly  {:hours       hour
                           :day-of-week (day-of-week->cron day-of-week)
                           :day-of-month "?"}
                 :monthly (assoc (frame->cron frame day-of-week)
                                 :hours hour))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          CRON STRING -> SCHEDULE MAP                                           |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- cron->day-of-week [day-of-week]
  (when-let [[_ day-of-week] (re-matches #"(^\d).*$" day-of-week)]
    (case day-of-week
      "1" "sun"
      "2" "mon"
      "3" "tue"
      "4" "wed"
      "5" "thu"
      "6" "fri"
      "7" "sat")))

(defn- cron-day-of-week+day-of-month->frame [day-of-week day-of-month]
  (cond
    (re-matches #"^\d#1$" day-of-week) "first"
    (re-matches #"^\dL$"  day-of-week) "last"
    (= day-of-month "1")               "first"
    (= day-of-month "15")              "mid"
    (= day-of-month "L")               "last"
    :else                              nil))

(defn- cron->digit [digit]
  (when (and digit
             (not= digit "*"))
    (Integer/parseInt digit)))

(defn- cron->schedule-type [hours day-of-month day-of-week]
  (cond
    (and day-of-month
         (not= day-of-month "*")
         (or (= day-of-week "?")
             (re-matches #"^\d#1$" day-of-week)
             (re-matches #"^\dL$"  day-of-week))) "monthly"
    (and day-of-week
         (not= day-of-week "?"))                  "weekly"
    (and hours
         (not= hours "*"))                        "daily"
    :else                                         "hourly"))

(mu/defn cron-string->schedule-map :- ScheduleMap
  "Convert a normal `cron-string` into the expanded ScheduleMap format used by the frontend."
  [cron-string :- CronScheduleString]
  (let [[_ mins hours day-of-month _ day-of-week _] (str/split cron-string #"\s+")]
    {:schedule_minute (cron->digit mins)
     :schedule_day    (cron->day-of-week day-of-week)
     :schedule_frame  (cron-day-of-week+day-of-month->frame day-of-week day-of-month)
     :schedule_hour   (cron->digit hours)
     :schedule_type   (cron->schedule-type hours day-of-month day-of-week)}))
