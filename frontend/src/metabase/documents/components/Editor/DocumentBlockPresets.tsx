import type { Editor } from "@tiptap/core";
import { useMemo } from "react";

import { useUserMetabotPermissions } from "metabase/metabot/hooks";
import { BlockPresets } from "metabase/rich_text_editing/tiptap/components/BlockPresets/BlockPresets";
import { useSetting } from "metabase/settings";

import { NEW_QUESTION_MODALS } from "./new-question-modals";
import { useNewQuestionOptions } from "./use-new-question-options";

export const DocumentBlockPresets = ({ editor }: { editor: Editor }) => {
  const { canUseMetabot } = useUserMetabotPermissions();
  const metabotName = useSetting("metabot-name");
  const metabotCommand = useMemo(
    () => (canUseMetabot ? { name: metabotName } : null),
    [canUseMetabot, metabotName],
  );

  const newQuestionOptions = useNewQuestionOptions();

  return (
    <BlockPresets
      editor={editor}
      newQuestionOptions={newQuestionOptions}
      newQuestionModals={NEW_QUESTION_MODALS}
      metabotCommand={metabotCommand}
    />
  );
};
