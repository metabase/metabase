(ns mage.dev-instance.ports
  "The ports of a dev instance. Each instance has a slot from 0 to 99, and each of its ports is a fixed base
  plus the slot, so instances in different slots do not share a port.

  A component takes its ports in its configure step with [[port]] and records them with [[claim]]. Before `up`
  starts anything, the engine checks that the claimed ports of the components it is about to start are free."
  (:require
   [clojure.string :as str])
  (:import
   (java.net InetSocketAddress ServerSocket)))

(set! *warn-on-reflection* true)

(def port-bases
  "The port of each kind in slot 0. A component that needs a new kind of port adds it here. Two bases must be at
  least 100 apart, or instances in different slots can share a port."
  {:jetty        3000
   :frontend-dev 8080
   :nrepl        50605
   ;; Containers. The app database has a kind of its own, so that an instance can also run the same engine as
   ;; a warehouse.
   :app-db            15432
   :postgres          25432
   :mysql             13306
   :mariadb           14306
   :mongo             37017
   :clickhouse-http   18123
   :clickhouse-native 19000
   :ldap              11389
   :maildev-smtp      11025
   :maildev-ui        11180})

(def slot-count
  "The number of slots. A slot is an integer from 0 up to, and not including, this number."
  100)

(defn slot
  "The slot of the instance with `settings`: the `--slot` option when it is set, or else a number derived from
  the instance identity."
  [settings]
  (or (get-in settings [:options :slot])
      (Math/floorMod (.hashCode ^String (:identity settings)) (int slot-count))))

(defn port
  "The port of `kind`, a key of [[port-bases]], for the instance with `settings`."
  [settings kind]
  (+ (or (get port-bases kind)
         (throw (ex-info (str "Unknown kind of port: " (pr-str kind)) {:kind kind})))
     (slot settings)))

(defn claim
  "Returns `settings` with `ports` recorded as the ports that the component named `component-name` listens on.
  `ports` is a map of a label, such as `:jetty`, to a port number."
  [settings component-name ports]
  (assoc-in settings [:ports component-name] ports))

(defn claimed
  "The ports that the component named `component-name` claimed in `settings`, as a map of label to port number."
  [settings component-name]
  (get-in settings [:ports component-name]))

(defn free?
  "Whether nothing on this machine listens on `port`."
  [port]
  (try
    (with-open [socket (ServerSocket.)]
      (.setReuseAddress socket true)
      (.bind socket (InetSocketAddress. (int port)))
      true)
    (catch java.io.IOException _
      false)))

(defn clash-message
  "One message that names every port of `wanted` that is not free, or nil when all are free. `wanted` is a
  sequence of maps with `:component` (a name), `:label` and `:port`."
  [wanted]
  (when-let [taken (seq (remove (comp free? :port) wanted))]
    (str (if (next taken) "These ports are" "This port is") " already in use: "
         (str/join ", " (for [{:keys [component label port]} taken]
                          (str port " (" component " " (name label) ")")))
         ". Stop the program that listens there, or move the instance to other ports with --slot N, where N is"
         " from 0 to " (dec slot-count) ".")))
