(ns mage.dev-instance.ports
  "The ports of a dev instance. A component asks for each of its ports by a label, with [[port]]. The answer is
  the port that a component's `:ports` function pins, or else the port saved from an earlier run, or else a port
  on which nothing listens, which is then saved until `down`."
  (:require
   [clojure.string :as str])
  (:import
   (java.net InetSocketAddress ServerSocket)))

(set! *warn-on-reflection* true)

;; Below the range from which Linux takes the port of an outgoing connection.
(def ^:private first-port 10000)
(def ^:private last-port 32767)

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

(defn- random-port []
  (+ first-port (rand-int (inc (- last-port first-port)))))

(defn- fail [message]
  (throw (ex-info message {})))

(defn- choose
  [{:keys [random-start free?]} taken]
  (let [span  (inc (- last-port first-port))
        start (random-start)]
    (or (some #(let [candidate (+ first-port (mod (+ (- start first-port) %) span))]
                 (when (and (not (taken candidate)) (free? candidate))
                   candidate))
              (range span))
        (fail (str "No port from " first-port " to " last-port " is free, so the instance cannot be given one.")))))

(defn- use-text [{:keys [component label]}]
  (str component " " (name label)))

(defn- uses
  [ports]
  (for [[component labels] ports
        [label port]       labels]
    {:component component :label label :port port}))

(defn- pin-map? [value]
  (and (map? value)
       (every? (fn [[component labels]]
                 (and (string? component)
                      (map? labels)
                      (every? (fn [[label port]] (and (keyword? label) (int? port) (< 0 port 65536))) labels)))
               value)))

(defn- pinned-uses
  [pins component-names]
  (doall
   (for [[by pinned] pins
         :let        [_ (when-not (or (nil? pinned) (pin-map? pinned))
                          (fail (str "The :ports of " by " must return a map of component name to a map of label to"
                                     " port, such as {\"backend\" {:jetty 3007}}. It returned: " (pr-str pinned))))]
         pinned-use  (uses pinned)]
     (if (contains? component-names (:component pinned-use))
       (assoc pinned-use :by by)
       (fail (str by " pins a port of " (pr-str (:component pinned-use)) ", which is not a component. The"
                  " components are: " (str/join ", " (sort component-names)) "."))))))

(defn- check-pins
  [pinned]
  (let [by-text #(str (use-text %) " (by " (:by %) ")")]
    (doseq [[port same-port] (sort-by key (group-by :port pinned))
            :let             [[one other] (vals (group-by (juxt :component :label) same-port))]
            :when            other]
      (fail (str "The port " port " is pinned for two uses: " (by-text (first one)) " and " (by-text (first other))
                 ". Each use needs a port of its own.")))
    (doseq [[_ same-use] (group-by (juxt :component :label) pinned)
            :let         [[one other] (vals (group-by :port same-use))]
            :when        other]
      (fail (str (use-text (first one)) " is pinned to two ports: " (:port (first one)) " (by " (:by (first one))
                 ") and " (:port (first other)) " (by " (:by (first other)) ").")))))

(defn open
  "Returns `settings` in which the configure steps can ask for ports with [[port]]. [[close]] ends that.

  `pins` is a sequence of pairs of a component's name and what its `:ports` function returned, which is nil
  when it pins nothing, `saved` the ports
  saved from an earlier run, as [[saved]] returns them, and `component-names` the names of all components.
  `random-start` returns the port at which the search for a free port starts, and `free?` replaces [[free?]];
  tests pass these. Throws when a pin names a component that does not exist, or when two pins disagree."
  [settings {:keys [pins saved component-names] :as opts}]
  (let [pinned (pinned-uses pins (set component-names))]
    (check-pins pinned)
    (assoc settings ::book {:random-start (:random-start opts random-port)
                            :free?        (:free? opts free?)
                            :state        (atom {:pins   (reduce (fn [pins {:keys [component label] :as pin}]
                                                                   (assoc-in pins [component label] pin))
                                                                 {}
                                                                 pinned)
                                                 :saved  (or saved {})
                                                 :asked  {}
                                                 :unused {}
                                                 :others #{}})})))

(defn asking
  "Returns `settings` in which the component named `component-name` is the one that asks for ports."
  [settings component-name]
  (assoc settings ::asker component-name))

(defn saved
  "Every port that the instance with `settings` has been given since its last `down`, as a map of component name
  to a map of label to port."
  [settings]
  ;; Settings saved before ports were assigned have only :ports.
  (or (:saved-ports settings) (:ports settings)))

(defn- handed-out [{:keys [pins saved]}]
  (into (set (map :port (uses saved)))
        (map :port)
        (mapcat vals (vals pins))))

(defn port
  "The port that the component named `component-name` uses for `label`, a keyword such as `:jetty`.

  In a configure step, the answer is the port that a `:ports` function pins, or else the saved port, or else a
  port on which nothing listens, which is saved until `down`. Any component can ask for the port of any other,
  in any order, and gets the same answer. Elsewhere, the answer is the saved port, and nil when there is none."
  [settings component-name label]
  (if-let [{:keys [state] :as book} (::book settings)]
    (let [own? (= component-name (::asker settings))]
      (-> (swap! state
                 (fn [{:keys [pins saved] :as current}]
                   (let [given (or (get-in pins [component-name label :port])
                                   (get-in saved [component-name label])
                                   (choose book (handed-out current)))]
                     (cond-> (assoc-in current [:saved component-name label] given)
                       own?       (assoc-in [:asked component-name label] given)
                       (not own?) (update :others conj {:asker     (::asker settings)
                                                        :component component-name
                                                        :label     label})))))
          (get-in [:saved component-name label])))
    (get-in (saved settings) [component-name label])))

(defn unused
  "Tells the lookup, in a configure step, that the component named `component-name` has a port with `label` and
  does not use it in this run. A pin of that port is then not an error, and `up` does not check that the port is
  free. Returns nil."
  [settings component-name label]
  (when-let [{:keys [state]} (::book settings)]
    (swap! state update-in [:unused component-name] (fnil conj #{}) label)
    nil))

(defn in-use
  "The ports that the component named `component-name` asked for in the run that made `settings`, as a map of
  label to port. Nil for a component that was off, or that has no ports."
  [settings component-name]
  (if-let [{:keys [state]} (::book settings)]
    (get-in @state [:asked component-name])
    (get-in settings [:ports component-name])))

(defn- check-labels
  [{:keys [pins asked unused others]} on?]
  (let [labels      (fn [component]
                      (into (set (keys (asked component))) (unused component)))
        labels-text (fn [component]
                      (if-let [labels (seq (sort (labels component)))]
                        (str " Its labels are: " (str/join ", " (map name labels)) ".")
                        (str " " component " asks for no port.")))
        missing     (fn [who {:keys [component label]}]
                      (when (and (on? component) (not (contains? (labels component) label)))
                        (str who " the port " (pr-str label) " of " component ", and " component
                             " has no port with that label." (labels-text component))))]
    (some-> (or (some #(missing (str (:by %) " pins") %) (sort-by use-text (mapcat vals (vals pins))))
                (some #(missing (str (:asker %) " asks for") %) (sort-by use-text others)))
            fail)))

(defn- check-shared
  [asked]
  (doseq [[shared [one other]] (sort-by key (group-by :port (uses asked)))
          :when                other]
    (fail (str (use-text one) " and " (use-text other) " have the same port, " shared ". A pin cannot take a port"
               " that the instance already uses for something else. Pin another port, or run down, which frees"
               " the instance's ports and removes its containers and data."))))

(defn close
  "Returns `settings` as they are after the last configure step: without what [[open]] added, with the ports
  asked for under `:ports`, every port of the instance under `:saved-ports`, and the name of the component that
  pinned a port under `:pinned-ports`. `on-names` are the names of the components that are on.

  Throws when a pin, or a component that asked for another's port, names a label that its component, which is
  on, neither asked for nor called [[unused]], and when two of the ports asked for are the same port."
  [settings on-names]
  (let [{:keys [pins asked saved] :as state} @(:state (::book settings))
        pinned                               (into {}
                                                   (keep (fn [[component labels]]
                                                           (some->> (for [label (keys labels)
                                                                          :let  [by (get-in pins [component label :by])]
                                                                          :when by]
                                                                      [label by])
                                                                    seq
                                                                    (into {})
                                                                    (vector component))))
                                                   asked)]
    (check-labels state (set on-names))
    (check-shared asked)
    (cond-> (dissoc settings ::book ::asker)
      (seq asked)  (assoc :ports asked)
      (seq saved)  (assoc :saved-ports saved)
      (seq pinned) (assoc :pinned-ports pinned))))

(defn sources
  "Each port that the last `up` gave a component that was on, as a map with `:component`, `:label`, `:port` and
  `:source`: `:assigned` for a port that the tool chose, or `:pinned`, and then `:pinned-by` is the name of the
  component that pinned it."
  [settings]
  (for [{:keys [component label] :as port-use} (sort-by (juxt :component :label) (uses (:ports settings)))
        :let                                   [by (get-in settings [:pinned-ports component label])]]
    (if by
      (assoc port-use :source :pinned :pinned-by by)
      (assoc port-use :source :assigned))))

(defn clash-message
  "One message that names every port of `wanted` that is not free, or nil when all are free. `wanted` is a
  sequence of maps with `:component` (a name), `:label` and `:port`. `port-free?` replaces [[free?]]."
  ([wanted] (clash-message wanted free?))
  ([wanted port-free?]
   (when-let [taken (seq (remove (comp port-free? :port) wanted))]
     (str (if (next taken) "These ports are" "This port is") " already in use: "
          (str/join ", " (for [{:keys [port] :as port-use} taken]
                           (str port " (" (use-text port-use) ")")))
          ". Stop the program that listens there. The instance keeps its ports until down, which also removes its"
          " containers and data. A pinned port changes in the component that pins it."))))
