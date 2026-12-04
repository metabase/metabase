import { useCallback } from "react";
import { t } from "ttag";

import { useToast } from "metabase/common/hooks";
import type Question from "metabase-lib/v1/Question";

/**
 * Wraps a question save for callers that don't await it, such as inline edits
 * of the title or the description. A failed save shows an error toast instead
 * of rejecting, so the user learns that the change was not saved.
 */
export function useSaveQuestionWithErrorToast(
  onSave: (question: Question) => unknown,
): (question: Question) => Promise<void> {
  const [sendToast] = useToast();

  return useCallback(
    async (question: Question) => {
      try {
        await onSave(question);
      } catch {
        sendToast({
          icon: "warning",
          toastColor: "feedback-negative",
          message: t`Couldn't save your changes`,
        });
      }
    },
    [onSave, sendToast],
  );
}
