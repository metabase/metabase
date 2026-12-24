(ns metabase.mcp.v2.schedule
  "The check of the ScheduleMap that `alert_write` and `subscription_write` take, so an agent that has learned one
   tool's schedule has learned the other's."
  (:require
   [metabase.mcp.v2.common :as common]
   [metabase.mcp.v2.message :as message]))

(set! *warn-on-reflection* true)

(def ^:private fields-used
  "The schedule fields each schedule type reads. The writers drop any other field silently. Only alerts read
  `:schedule_minute`."
  {"hourly"  #{:schedule_minute}
   "daily"   #{:schedule_hour}
   "weekly"  #{:schedule_hour :schedule_day}
   "monthly" #{:schedule_hour :schedule_frame :schedule_day}})

(def ^:private field-advice
  "What to do instead, per field a schedule type doesn't read."
  {:schedule_minute (message/raw "only an hourly schedule sends at a minute past the hour")
   :schedule_hour   (message/raw (str "an hourly schedule sends every hour — use \"daily\", \"weekly\", "
                                      "or \"monthly\" to send at one hour"))
   :schedule_day    (message/raw (str "use \"weekly\", or \"monthly\" with \"schedule_frame\" \"first\" or \"last\", "
                                      "to send on a weekday"))
   :schedule_frame  (message/raw "only a monthly schedule sends on a frame of the month")})

(defn- check-ignored-fields!
  "Reject a schedule field the caller's `schedule_type` doesn't read: the write would report success and send on a
   schedule nobody asked for — `{hourly, schedule_hour 9}` sends 24 times a day, not once at nine. Only a non-nil
   value counts: the strict-client transform lists every property as required and spells \"no value\" as null, so a
   filled-in null is an omission, not a request."
  [{:keys [schedule_type] :as schedule}]
  (let [used    (get fields-used schedule_type #{})
        ignored (->> (keys field-advice)
                     (filter #(some? (get schedule %)))
                     (remove used)
                     sort
                     first)]
    (when ignored
      (common/throw-teaching-error
       (message/msg ["%s %s schedule doesn't use %s, so it would be ignored — %s."]
                    (message/raw (if (= "hourly" schedule_type) "An" "A"))
                    schedule_type (name ignored) (field-advice ignored))))))

(defn check-schedule!
  "Throw a teaching error for a schedule missing a field its type needs, or carrying a field its type doesn't read.
   The writers would otherwise fill or drop such fields silently, or refuse the schedule with a message that names no
   field."
  [{:keys [schedule_type schedule_hour schedule_day schedule_frame] :as schedule}]
  (letfn [(require! [v field explanation]
            (when (nil? v)
              (common/throw-teaching-error
               (message/msg ["A %s schedule needs %s — %s."]
                            schedule_type field explanation))))]
    (case schedule_type
      "hourly"  nil
      "daily"   (require! schedule_hour "schedule_hour" (message/raw "the hour of the day to send, 0-23"))
      "weekly"  (do (require! schedule_hour "schedule_hour" (message/raw "the hour of the day to send, 0-23"))
                    (require! schedule_day "schedule_day" (message/raw "the day of the week, e.g. \"mon\"")))
      "monthly" (do (require! schedule_hour "schedule_hour" (message/raw "the hour of the day to send, 0-23"))
                    (require! schedule_frame "schedule_frame" (message/raw "\"first\", \"mid\", or \"last\""))
                    (when (and (= "mid" schedule_frame) schedule_day)
                      (common/throw-teaching-error
                       (message/msg [(str "A monthly schedule with \"schedule_frame\" \"mid\" sends on the 15th, "
                                          "so it can't also take a \"schedule_day\" — drop \"schedule_day\", "
                                          "or use \"schedule_frame\" \"first\" or \"last\" "
                                          "to send on a particular weekday.")]))))))
  (check-ignored-fields! schedule))
