import { forwardRef, useMemo } from "react";

import { useUserMetabotPermissions } from "metabase/metabot/hooks";
import {
  CommandSuggestion,
  type CommandSuggestionProps,
  type CommandSuggestionRef,
} from "metabase/rich_text_editing/tiptap/extensions/Command/CommandSuggestion";
import { useSetting } from "metabase/settings";

import { NEW_QUESTION_MODALS } from "./new-question-modals";
import { useNewQuestionOptions } from "./use-new-question-options";

type DocumentCommandSuggestionProps = Omit<
  CommandSuggestionProps,
  "metabotCommand" | "newQuestionOptions" | "newQuestionModals"
>;

export const DocumentCommandSuggestion = forwardRef<
  CommandSuggestionRef,
  DocumentCommandSuggestionProps
>(function DocumentCommandSuggestion(props, ref) {
  const { canUseMetabot } = useUserMetabotPermissions();
  const metabotName = useSetting("metabot-name");
  const newQuestionOptions = useNewQuestionOptions();

  const metabotCommand = useMemo(
    () => (canUseMetabot ? { name: metabotName } : null),
    [canUseMetabot, metabotName],
  );

  return (
    <CommandSuggestion
      {...props}
      ref={ref}
      metabotCommand={metabotCommand}
      newQuestionOptions={newQuestionOptions}
      newQuestionModals={NEW_QUESTION_MODALS}
    />
  );
});
