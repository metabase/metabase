import { useEffect, useRef } from "react";

import type { CustomExpressionEditorProps } from "metabase/querying/filters/components/QueryFilterBar";
import {
  type NotebookEditorTarget,
  useNotebookEditor,
} from "metabase/querying/notebook/components/NotebookEditorProvider";

type ProviderSessionSyncOptions = {
  target: NotebookEditorTarget;
  onClose: CustomExpressionEditorProps["onClose"];
};

/**
 * Closes the Bar's editor when the notebook closes it or opens another editor, and when
 * the user keeps another editor's draft instead of opening this one.
 */
export const useProviderSessionSync = ({
  target,
  onClose,
}: ProviderSessionSyncOptions) => {
  const { activeEditor, isDiscardPending } = useNotebookEditor();
  const isActive = activeEditor?.target === target;
  const wasActiveRef = useRef(false);
  const wasDiscardPendingRef = useRef(false);

  useEffect(() => {
    const wasActive = wasActiveRef.current;
    const isOtherDraftKept =
      !isActive && wasDiscardPendingRef.current && !isDiscardPending;
    wasActiveRef.current = isActive;
    wasDiscardPendingRef.current = isDiscardPending;
    if (wasActive && !isActive) {
      // a user's close returns to the Bar, while another editor keeps the focus
      onClose({ refocus: activeEditor === null });
    } else if (!wasActive && isOtherDraftKept) {
      onClose({ refocus: false });
    }
  }, [isActive, isDiscardPending, activeEditor, onClose]);
};
