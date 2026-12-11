(ns metabase.metabot.prompt-snapshots
  "The texts a Metabot turn sent to the model outside its messages, in `metabot_prompt_snapshot`: the system
  prompt, the tool declarations and the admin's custom instructions. With them and a turn's stored messages, the
  app database alone tells what the model received.

  A turn stores each text once, under the hash that its `metabot_message` row holds (EE only). The stored system
  prompt holds a placeholder where the custom instructions were, so it is plain text and does not change when an
  admin edits the instructions; [[turn-prompt]] puts them back."
  (:require
   [clojure.string :as str]
   [metabase.metabot.agent.prompt-fingerprint :as prompt-fingerprint]
   [metabase.metabot.db :as metabot.db]
   [metabase.premium-features.core :refer [defenterprise]]))

(set! *warn-on-reflection* true)

(defenterprise store-prompt-snapshots!
  "Store each of `snapshots` that `metabot_prompt_snapshot` does not hold yet. A snapshot is `{:kind ... :hash ...
  :text ...}` (see [[metabase.metabot.agent.prompt-fingerprint/fingerprint]]).

  Never throws: a snapshot that fails to store is logged, without its text, and the turn goes on.

  In OSS, this is a no-op."
  metabase-enterprise.metabot.prompt-snapshots
  [_snapshots]
  nil)

(defn- replace-first-literal
  "`s` with the first occurrence of the string `match` replaced by the string `replacement`, both taken literally."
  [^String s ^String match ^String replacement]
  (let [i (.indexOf s match)]
    (if (neg? i)
      s
      (str (subs s 0 i) replacement (subs s (+ i (count match)))))))

(defn sent-system-prompt
  "The system prompt a turn sent, from its `stored-prompt` and its `custom-instructions`, which is nil for a turn
  that sent none."
  [stored-prompt custom-instructions]
  (if custom-instructions
    (replace-first-literal stored-prompt prompt-fingerprint/custom-instructions-placeholder custom-instructions)
    stored-prompt))

(defn turn-prompt
  "What the turn of the assistant MetabotMessage `message` sent to the model outside its messages:

  - `:system-prompt`       the system prompt, as sent
  - `:tools`               the tool declarations, as canonical JSON (see
                           [[metabase.metabot.agent.prompt-fingerprint/canonical-tools-json]])
  - `:custom-instructions` the admin's custom instructions the prompt held, nil when it held none

  A part is nil when the message has no hash for it, or when its snapshot is not stored: in OSS, for a turn from
  before the snapshots, or after the trimmer removed it. The system prompt is also nil when the turn sent custom
  instructions and their snapshot is missing."
  [{:keys [system_prompt_hash tools_hash custom_instructions_hash]}]
  (let [text (into {}
                   (map (fn [{:keys [kind content encrypted_content]}]
                          [kind (or content encrypted_content)]))
                   (metabot.db/prompt-snapshots (for [[kind hash] [["system_prompt" system_prompt_hash]
                                                                   ["tools" tools_hash]
                                                                   ["custom_instructions" custom_instructions_hash]]
                                                      :when (not (str/blank? hash))]
                                                  [kind hash])))
        stored-prompt       (get text "system_prompt")
        custom-instructions (get text "custom_instructions")]
    {:system-prompt       (when (and stored-prompt
                                     (or (nil? custom_instructions_hash) custom-instructions))
                            (sent-system-prompt stored-prompt custom-instructions))
     :tools               (get text "tools")
     :custom-instructions custom-instructions}))
