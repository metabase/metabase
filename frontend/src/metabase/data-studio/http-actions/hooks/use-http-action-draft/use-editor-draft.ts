import { useMemo, useState } from "react";

import type { HttpActionErrors, SubmittedErrors } from "./types";

type UseEditorDraftOpts<Draft> = {
  getInitialDraft: () => Draft;
  /** The errors of a save of `submitted.draft` that are still about `draft`, as when their part is unchanged. */
  getVisibleSaveErrors: (
    submitted: SubmittedErrors<Draft>,
    draft: Draft,
  ) => HttpActionErrors;
};

/**
 * The state an editor of an HTTP action keeps: the draft, starting from the one `getInitialDraft` returns, the saved
 * draft it's compared with, and `saveErrors`, those of the last refused save that are still about the draft.
 */
export function useEditorDraft<Draft>({
  getInitialDraft,
  getVisibleSaveErrors,
}: UseEditorDraftOpts<Draft>) {
  const [savedDraft, setSavedDraft] = useState<Draft>(getInitialDraft);
  const [draft, setDraft] = useState<Draft>(savedDraft);
  const [submittedErrors, setSubmittedErrors] =
    useState<SubmittedErrors<Draft>>();
  const saveErrors = useMemo(
    () =>
      submittedErrors !== undefined
        ? getVisibleSaveErrors(submittedErrors, draft)
        : {},
    [submittedErrors, draft, getVisibleSaveErrors],
  );

  return {
    draft,
    savedDraft,
    saveErrors,
    setDraft,
    /** Shows the `errors` a save of `submittedDraft` was refused with. */
    setSaveErrors: (submittedDraft: Draft, errors: HttpActionErrors) =>
      setSubmittedErrors({ draft: submittedDraft, errors }),
    /** Marks `submittedDraft` as the saved state that the draft is compared with. */
    setSaved: (submittedDraft: Draft) => {
      setSavedDraft(submittedDraft);
      setSubmittedErrors(undefined);
    },
    discardChanges: () => {
      setDraft(savedDraft);
      setSubmittedErrors(undefined);
    },
  };
}
