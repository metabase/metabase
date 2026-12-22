(ns metabase.notification.settings
  (:require
   [clojure.string :as str]
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.util.log :as log]))

(defsetting notification-thread-pool-size
  "The size of the thread pool used to send notifications."
  :default    3
  :export?    false
  :type       :integer
  :visibility :internal
  :doc "If Metabase stops sending notifications like alerts, it may be because long-running
  queries are clogging the notification queue. You may be able to unclog the queue by
  increasing the size of the thread pool dedicated to notifications.")

(def ^:private default-shutdown-timeout-seconds 20)

(defsetting notification-shutdown-timeout-seconds
  "How long shutdown waits for queued and running notifications to send before it abandons them."
  :default    default-shutdown-timeout-seconds
  :export?    false
  :type       :integer
  :setter     :none
  :visibility :internal
  ;; read during shutdown, so only from the environment, never the app DB, and a value that does not parse must not
  ;; stop the drain; a day at most, so the deadline in nanoseconds cannot overflow
  :getter     (fn []
                (let [value   (setting/env-var-value :notification-shutdown-timeout-seconds)
                      seconds (some-> value str/trim parse-long)]
                  (when (and value (nil? seconds))
                    (log/warnf "MB_NOTIFICATION_SHUTDOWN_TIMEOUT_SECONDS is not a whole number; waiting %d seconds"
                               default-shutdown-timeout-seconds))
                  (-> (or seconds default-shutdown-timeout-seconds)
                      (max 0)
                      (min 86400))))
  :doc "Metabase stops accepting notifications at shutdown.
  Both dispatchers share this many seconds to finish sending queued notifications.
  When the time runs out, Metabase abandons the rest and logs how many were left.
  Metabase clamps whole numbers to the range 0 to 86400 and uses 20 seconds for other input.
  The default leaves time for other shutdown steps within the default 30-second Kubernetes grace period.
  Raise it to give slow subscriptions more time if your deployment allows a longer shutdown.")

(defsetting notification-system-event-thread-pool-size
  "The size of the thread pool used to send system event notifications."
  :default    5
  :export?    false
  :type       :integer
  :visibility :internal)

(defsetting notification-temp-file-size-max-bytes
  "The maximum file size that will be created when storing notification query results on disk.
  Note this is in BYTES. Default value is 10485760 which is `10 * 1024 * 1024`. To disable this size limit set the
  value to 0."
  :type :integer
  :default (* 10 1024 1024)
  :export? false
  :setter :none
  :visibility :internal
  :can-read-from-env? true
  :doc true)
