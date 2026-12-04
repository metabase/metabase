import { useMemo } from "react";
import _ from "underscore";

import type { HttpActionDefinition } from "metabase-types/api";

import {
  getFirstErrorMessage,
  getHttpActionClientErrors,
  getMissingRequestMessage,
  getMissingRequiredMessage,
  getTestErrorMessage,
  getVisibleServerErrors,
} from "./errors";
import type { HttpActionEditorDraft, HttpActionErrors } from "./types";
import { useEditorDraft } from "./use-editor-draft";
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
  const { draft, savedDraft, saveErrors, ...editorDraft } = useEditorDraft({
    getInitialDraft,
    getVisibleSaveErrors: getVisibleServerErrors,
  });

  const parameterItems = useMemo(
    () => getHttpActionParameterItems(draft),
    [draft],
  );
  const clientErrors = useMemo(() => getHttpActionClientErrors(draft), [draft]);
  const errors = useMemo<HttpActionErrors>(
    () => ({ ...saveErrors, ...clientErrors }),
    [saveErrors, clientErrors],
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
    getMissingRequiredMessage(draft) ?? getFirstErrorMessage(clientErrors);
  const testBlocker =
    getMissingRequestMessage(draft) ?? getTestErrorMessage(clientErrors);

  return {
    draft,
    parameterItems,
    errors,
    saveBlocker,
    testBlocker,
    isDirty,
    ...editorDraft,
  };
}
