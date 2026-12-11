(ns metabase-enterprise.metabot.prompt-snapshots
  "Enterprise implementation of [[metabase.metabot.prompt-snapshots]]: writes `metabot_prompt_snapshot`."
  (:require
   [java-time.api :as t]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.models.metabot-prompt-snapshot :as metabot-prompt-snapshot]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

(defn- store-snapshot!
  "Store the snapshot unless a row with its kind and hash exists. Two turns that finish at the same time can both
  find no row; the unique constraint then refuses the second insert, and the row the first one stored is the same
  text."
  [{:keys [kind hash text]}]
  (when-not (metabot.db/prompt-snapshot-exists? kind hash)
    (try
      (metabot-prompt-snapshot/create-metabot-prompt-snapshots!
       [(-> {:kind kind :hash hash :created_at (t/offset-date-time)}
            (assoc (if (= "custom_instructions" kind) :encrypted_content :content) text))])
      (catch Throwable e
        (when-not (metabot.db/prompt-snapshot-exists? kind hash)
          (throw e))))))

(defenterprise store-prompt-snapshots!
  "Store each of `snapshots` that `metabot_prompt_snapshot` does not hold yet. Never throws."
  :feature :none
  [snapshots]
  (doseq [{:keys [kind hash] :as snapshot} snapshots]
    (try
      (store-snapshot! snapshot)
      (catch Throwable e
        ;; Only the class: the message of a failed insert can quote the row, and the row can be the custom
        ;; instructions.
        (log/warnf "Failed to store the %s snapshot %s of a Metabot turn: %s" kind hash (.getName (class e))))))
  nil)
