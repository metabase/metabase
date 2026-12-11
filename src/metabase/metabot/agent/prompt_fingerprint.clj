(ns metabase.metabot.agent.prompt-fingerprint
  "The prompt fingerprint of a turn: names and hashes that identify the system prompt template, the admin's custom
  instructions and the tool declarations that the turn sent to the model. The agent computes it once per turn and
  keeps it in memory; the turn's `metabot_message` row and its `agent_turn_finished` event record it.

  The fingerprint holds hashes, never the texts. The custom instructions are an encrypted setting, so their text must
  not reach a plain-text column, a log line or an analytics event."
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.core.hash :as buddy-hash]
   [metabase.metabot.agent.prompts :as prompts]
   [metabase.metabot.self.schema :as self.schema]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

(defn sha256-hex
  "The SHA-256 of string `s` as 64 lower-case hex characters, or nil for nil."
  [s]
  (some-> s buddy-hash/sha256 codecs/bytes->hex))

(def ^:private fixed-metabot-name
  "The Metabot name that the template hash is rendered with, so that a renamed Metabot keeps its template hash."
  "Metabot")

(def ^:private fixed-application-name
  "The application name that the template hash is rendered with, so that a renamed application keeps its template hash."
  "Metabase")

(def custom-instructions-placeholder
  "Stands in for the custom instructions in a rendering of the system prompt. It holds a fixed UUID, so that no
  template, skill or user text holds it by chance."
  "metabot-custom-instructions-91c0b7de-6a0f-4c5e-9d0b-3f1a6f2e8c47")

(defn- canonical
  "`x` with every map sorted by its keys, at every depth, so that its JSON does not depend on key order."
  [x]
  (cond
    (map? x)        (into (sorted-map) (map (fn [[k v]] [(u/qualified-name k) (canonical v)])) x)
    (set? x)        (vec (sort-by json/encode (map canonical x)))
    (sequential? x) (mapv canonical x)
    :else           x))

(defn canonical-tools-json
  "The canonical JSON of the declarations of `tools`, a collection of tool entries: the vector of their
  [[self.schema/tool-function]] results, sorted by name, with the keys of every map sorted. Two sets of tools give
  the same string exactly when they declare the same tools to the model."
  [tools]
  (->> tools
       (map self.schema/tool-function)
       (sort-by :name)
       (mapv canonical)
       json/encode))

(defn- render
  "The system prompt of `inputs` with `f` applied to its variables."
  [inputs f]
  (prompts/render-system-prompt-inputs (update inputs :variables f)))

(defn- render-with-placeholder
  "The system prompt of `inputs` with [[custom-instructions-placeholder]] as the custom instructions."
  [inputs]
  (render inputs #(assoc % (:custom-instructions prompts/instance-variables) custom-instructions-placeholder)))

(defn- occurrences
  "How many times the string `match` occurs in `s`."
  [^String s ^String match]
  (loop [from 0, n 0]
    (let [i (.indexOf s match from)]
      (if (neg? i)
        n
        (recur (+ i (count match)) (inc n))))))

(defn- storable-prompt
  "The system prompt to store for a turn that sent `sent` with the custom instructions `instructions` in it:
  `with-placeholder`, when it holds the placeholder exactly once and gives `sent` back once the instructions
  replace the placeholder. Otherwise nil, and the turn stores no system prompt: a prompt that cannot be rebuilt
  exactly is not stored, and neither is one that could hold the instructions in plain text."
  [^String with-placeholder ^String sent ^String instructions]
  (let [i (.indexOf with-placeholder ^String custom-instructions-placeholder)]
    (when (and (= 1 (occurrences with-placeholder custom-instructions-placeholder))
               (= sent (str (subs with-placeholder 0 i)
                            instructions
                            (subs with-placeholder (+ i (count custom-instructions-placeholder))))))
      with-placeholder)))

(defn fingerprint
  "The prompt fingerprint of a turn, and the texts behind it, as `{:fingerprint ... :snapshots ...}`. `inputs` are
  the inputs of the system prompt (see [[prompts/system-prompt-inputs]]), `sent` is the system prompt the turn
  sends, rendered from them, and `tools` are the tool entries the turn declares.

  `:fingerprint`, which holds no text:

  - `:prompt-template`          the template's name
  - `:prompt-template-hash`     hash of the prompt rendered with a fixed Metabot name and application name and
                                without the custom instructions and the research plan, nil when the template does
                                not exist
  - `:custom-instructions-hash` hash of the custom instructions the prompt holds, nil when it holds none
  - `:tools-hash`               hash of [[canonical-tools-json]]
  - `:system-prompt-hash`       hash of the stored system prompt, nil when the turn stores none
  - `:tool-names`               the sorted names of the declared tools

  `:snapshots`, the texts to store, each as `{:kind ... :hash ... :text ...}`:

  - `\"system_prompt\"`       the stored system prompt: `sent`, with [[custom-instructions-placeholder]] in place of
                              the custom instructions when it holds any. Absent when that prompt would not give
                              `sent` back (see [[storable-prompt]]).
  - `\"tools\"`               [[canonical-tools-json]]
  - `\"custom_instructions\"` the custom instructions, absent when the prompt holds none. Their text must reach
                              only the encrypted column of the snapshot table."
  [{:keys [template-name template variables] :as inputs} sent tools]
  (let [{:keys [metabot-name application-name custom-instructions research-plan]} prompts/instance-variables
        instructions     (get variables custom-instructions)
        ;; Rendered only when the setting holds instructions. Two templates do not put them into the prompt: for
        ;; them this rendering equals `sent`, and the turn sent no instructions, whatever the setting holds.
        with-placeholder (when (and template (string? instructions) (seq instructions))
                           (render-with-placeholder inputs))
        instructions     (when (and with-placeholder (not= with-placeholder sent))
                           instructions)
        stored-prompt    (if instructions
                           (storable-prompt with-placeholder sent instructions)
                           sent)
        tools-json       (canonical-tools-json tools)
        snapshots        (cond-> [{:kind "tools" :hash (sha256-hex tools-json) :text tools-json}]
                           stored-prompt (conj {:kind "system_prompt" :hash (sha256-hex stored-prompt) :text stored-prompt})
                           instructions  (conj {:kind "custom_instructions" :hash (sha256-hex instructions) :text instructions}))
        snapshot-hash    (into {} (map (juxt :kind :hash)) snapshots)]
    (when (and instructions (not stored-prompt))
      (log/warn "The system prompt of a Metabot turn cannot be rebuilt from its custom instructions; it is not stored."))
    {:fingerprint {:prompt-template          template-name
                   :prompt-template-hash     (when template
                                               (sha256-hex (render inputs #(-> %
                                                                               (assoc metabot-name fixed-metabot-name
                                                                                      application-name fixed-application-name)
                                                                               (dissoc custom-instructions research-plan)))))
                   :custom-instructions-hash (get snapshot-hash "custom_instructions")
                   :tools-hash               (get snapshot-hash "tools")
                   :system-prompt-hash       (get snapshot-hash "system_prompt")
                   :tool-names               (vec (sort (map (comp :name self.schema/tool-function) tools)))}
     :snapshots   snapshots}))

(defn turn-fingerprint
  "[[fingerprint]], or nil when it throws: a turn runs the same without its fingerprint. The log line names only the
  class of the exception, because its message could quote a prompt variable."
  [inputs sent tools]
  (try
    (fingerprint inputs sent tools)
    (catch Throwable e
      (log/warnf "Could not compute the prompt fingerprint of a Metabot turn: %s" (.getName (class e)))
      nil)))
