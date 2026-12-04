(ns metabase.metabot.agent.prompt-fingerprint
  "The prompt fingerprint of a turn: names and hashes that identify the system prompt template, the admin's custom
  instructions and the tool declarations that the turn sent to the model. The agent computes it once per turn and
  keeps it in memory; the turn's `metabot_message` row and its `agent_turn_finished` event record it.

  The fingerprint holds hashes, never the texts. The custom instructions are an encrypted setting, so their text must
  not reach a plain-text column, a log line or an analytics event."
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.core.hash :as buddy-hash]
   [clojure.string :as str]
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

(defn renders-custom-instructions?
  "Whether the template of `inputs` puts the custom instructions into the prompt. Two templates do not, and a turn
  on them sent none, whatever the setting holds."
  [inputs]
  (let [variable (:custom-instructions prompts/instance-variables)]
    (str/includes? (render inputs #(assoc % variable custom-instructions-placeholder))
                   custom-instructions-placeholder)))

(defn fingerprint
  "The prompt fingerprint for `inputs` (see [[prompts/system-prompt-inputs]]) and `tools`, the tool entries the turn
  declares:

  - `:prompt-template`          the template's name
  - `:prompt-template-hash`     hash of the prompt rendered with a fixed Metabot name and without the custom
                                instructions and the research plan, nil when the template does not exist
  - `:custom-instructions-hash` hash of the custom instructions the prompt holds, nil when it holds none
  - `:tools-hash`               hash of [[canonical-tools-json]]
  - `:tool-names`               the sorted names of the declared tools"
  [{:keys [template-name template variables] :as inputs} tools]
  (let [{:keys [metabot-name custom-instructions research-plan]} prompts/instance-variables
        instructions (get variables custom-instructions)]
    {:prompt-template          template-name
     :prompt-template-hash     (when template
                                 (sha256-hex (render inputs #(-> %
                                                                 (assoc metabot-name fixed-metabot-name)
                                                                 (dissoc custom-instructions research-plan)))))
     :custom-instructions-hash (when (and template
                                          (string? instructions)
                                          (seq instructions)
                                          (renders-custom-instructions? inputs))
                                 (sha256-hex instructions))
     :tools-hash               (sha256-hex (canonical-tools-json tools))
     :tool-names               (vec (sort (map (comp :name self.schema/tool-function) tools)))}))

(defn turn-fingerprint
  "[[fingerprint]], or nil when it throws: a turn runs the same without its fingerprint. The log line names only the
  class of the exception, because its message could quote a prompt variable."
  [inputs tools]
  (try
    (fingerprint inputs tools)
    (catch Throwable e
      (log/warnf "Could not compute the prompt fingerprint of a Metabot turn: %s" (.getName (class e)))
      nil)))
