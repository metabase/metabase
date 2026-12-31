(ns metabase.metabot.models.metabot-prompt-snapshot
  "One row per distinct text that a Metabot turn sent to the model outside its messages: a system prompt, a set of
  tool declarations, or the admin's custom instructions. A MetabotMessage names its rows by their hash.
  [[metabase.metabot.prompt-snapshots]] is the writer and the reader.

  Only the custom instructions are encrypted, as their settings are. Their text is in `encrypted_content`, and the
  other kinds have theirs in `content`, in plain text."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.schema :as metabot.schema]
   [metabase.models.interface :as mi]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/MetabotPromptSnapshot [_model] :metabot_prompt_snapshot)

(doto :model/MetabotPromptSnapshot
  (derive :metabase/model))

(t2/deftransforms :model/MetabotPromptSnapshot
  {:encrypted_content (mi/transform-encrypted-text "metabot_prompt_snapshot.encrypted_content")})

;;; ----------------------------------------------------- Hooks ------------------------------------------------------

(defn- check-content-column
  "Throw unless `snapshot` holds its text in the one column of its kind. The custom instructions must never be in
  the plain-text column."
  [{:keys [kind content encrypted_content] :as snapshot}]
  (when-not (if (= "custom_instructions" kind)
              (and (nil? content) (some? encrypted_content))
              (and (some? content) (nil? encrypted_content)))
    ;; no text in the error: it could be the custom instructions
    (throw (ex-info "A metabot_prompt_snapshot row holds its text in exactly one column: encrypted_content for custom_instructions, content for the other kinds."
                    {:kind kind})))
  snapshot)

(t2/define-before-insert :model/MetabotPromptSnapshot
  [snapshot]
  (check-content-column snapshot))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn create-metabot-prompt-snapshots! :- [:sequential ::metabot.schema/metabot-prompt-snapshot]
  "Store the MetabotPromptSnapshot `rows` in one transaction, and return the inserted rows."
  [rows :- [:sequential ::metabot.schema/metabot-prompt-snapshot.create]]
  (mdb/create-batched! :model/MetabotPromptSnapshot rows {}))

(mu/defn delete-unreferenced-metabot-prompt-snapshots! :- :int
  "Delete the MetabotPromptSnapshots created before `cutoff` that no MetabotMessage names. Returns the number of
  rows deleted."
  ;; Not `mdb/delete-batched!`: the rows are selected by what names them, in the statement that deletes them, so a
  ;; message stored between a read and the delete keeps its snapshot.
  [cutoff :- ms/TemporalInstant]
  (metabot.db/delete-unreferenced-prompt-snapshots! cutoff))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/MetabotPromptSnapshot [_model]
  {:skip? false})

(defmethod serialization.spec/spec :model/MetabotPromptSnapshot [_model]
  nil)
