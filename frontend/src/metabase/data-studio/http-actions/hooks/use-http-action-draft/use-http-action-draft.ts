import { useMemo, useState } from "react";
import _ from "underscore";

import type { HttpActionDefinition } from "metabase-types/api";

import {
  type SubmittedHttpActionErrors,
  getHttpActionClientErrors,
  getMissingRequiredMessage,
  getMissingUrlMessage,
  getVisibleServerErrors,
  isErrorKeyIn,
} from "./errors";
import type { HttpActionEditorDraft, HttpActionErrors } from "./types";
import { getHttpActionDefinition, getHttpActionParameterItems } from "./utils";

type UseHttpActionDraftOpts = {
  getInitialDraft: () => HttpActionEditorDraft;
  /** The action's stored `http_action`, undefined for a new action. */
  stored: HttpActionDefinition | undefined;
};

/**
 * The editor state of an `http_action`, starting from the draft `getInitialDraft` returns: the draft, its parameters
 * with those its placeholders add, and its errors, those the editor finds and those of the last save it is still the
 * same for. `saveBlocker` is the first reason it can't be saved yet, undefined when it can, and `testBlocker` the first
 * reason it can't be tested, which a missing or invalid name isn't. `isDirty` says whether a
 * save would change what the action means, or the draft can't be saved, so a change that is undone doesn't count.
 */
export function useHttpActionDraft({
  getInitialDraft,
  stored,
}: UseHttpActionDraftOpts) {
  const [savedDraft, setSavedDraft] = useState(getInitialDraft);
  const [draft, setDraft] = useState(savedDraft);
  const [submittedErrors, setSubmittedErrors] =
    useState<SubmittedHttpActionErrors>();

  const parameterItems = useMemo(
    () => getHttpActionParameterItems(draft),
    [draft],
  );
  const clientErrors = useMemo(() => getHttpActionClientErrors(draft), [draft]);
  const errors = useMemo<HttpActionErrors>(
    () => ({
      ...(submittedErrors !== undefined
        ? getVisibleServerErrors(submittedErrors, draft)
        : {}),
      ...clientErrors,
    }),
    [submittedErrors, draft, clientErrors],
  );
  const isDirty = useMemo(
    () =>
      draft.name !== savedDraft.name ||
      // what a save would lose, such as a row without a name, is a change too
      Object.keys(clientErrors).length > 0 ||
      !_.isEqual(
        getHttpActionDefinition(draft, stored),
        getHttpActionDefinition(savedDraft, stored),
      ),
    [draft, savedDraft, stored, clientErrors],
  );
  const saveBlocker =
    getMissingRequiredMessage(draft) ??
    Object.values(clientErrors).find((message) => message !== undefined);
  const testBlocker =
    getMissingUrlMessage(draft) ??
    Object.entries(clientErrors).find(
      ([key, message]) => message !== undefined && !isErrorKeyIn(key, "name"),
    )?.[1];

  return {
    draft,
    parameterItems,
    errors,
    saveBlocker,
    testBlocker,
    isDirty,
    setDraft,
    /** Shows the `errors` a save of `submittedDraft` was refused with. */
    setSaveErrors: (
      submittedDraft: HttpActionEditorDraft,
      errors: HttpActionErrors,
    ) => setSubmittedErrors({ draft: submittedDraft, errors }),
    /** Marks `submittedDraft` as the saved state that the draft is compared with. */
    setSaved: (submittedDraft: HttpActionEditorDraft) => {
      setSavedDraft(submittedDraft);
      setSubmittedErrors(undefined);
    },
    discardChanges: () => {
      setDraft(savedDraft);
      setSubmittedErrors(undefined);
    },
  };
}
