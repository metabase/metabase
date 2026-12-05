import { useMemo } from "react";
import _ from "underscore";

import type { HttpActionDefinition, HttpActionDraft } from "metabase-types/api";

import {
  getFirstErrorMessage,
  getHttpActionClientErrors,
  getMissingRequestMessage,
  getMissingRequiredMessage,
  getTestErrorMessage,
  getVisibleServerErrors,
} from "./errors";
import type { HttpActionEditorDraft, HttpActionErrors } from "./types";
import { useDraftResolution } from "./use-draft-resolution";
import { useEditorDraft } from "./use-editor-draft";
import { getHttpActionDefinition, getHttpActionParameterItems } from "./utils";

type UseHttpActionDraftOpts = {
  getInitialDraft: () => HttpActionEditorDraft;
  /** The action's stored `http_action`, undefined for a new action. */
  stored: HttpActionDefinition | undefined;
};

/**
 * The editor state of an `http_action`, starting from the draft `getInitialDraft` returns: the draft, the definition a
 * save sends, undefined while the draft can't be one, its parameters with those its placeholders add, and its errors:
 * those the editor finds, those the server finds in a changed definition once edits pause, and those of the last save
 * it is still the same for. `saveBlocker` is the first reason it can't be saved yet, undefined when it can, and
 * `testBlocker` the first reason it can't be tested, which a missing or invalid name isn't. `isDirty` says whether a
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
  const definition = useMemo(
    () => getHttpActionDefinition(draft, stored),
    [draft, stored],
  );
  const savedDefinition = useMemo(
    () => getHttpActionDefinition(savedDraft, stored),
    [savedDraft, stored],
  );
  const isDefinitionChanged = useMemo(
    () => !_.isEqual(definition, savedDefinition),
    [definition, savedDefinition],
  );
  const clientErrors = useMemo(() => getHttpActionClientErrors(draft), [draft]);
  const isDirty =
    draft.name !== savedDraft.name ||
    // what a save would lose, such as a row without a name, is a change too
    Object.keys(clientErrors).length > 0 ||
    isDefinitionChanged;
  const saveBlocker =
    getMissingRequiredMessage(draft) ?? getFirstErrorMessage(clientErrors);
  const testBlocker =
    getMissingRequestMessage(draft) ?? getTestErrorMessage(clientErrors);

  // the server checked the saved definition when it was saved, and it doesn't check a draft's name
  const resolvedAction = useMemo<HttpActionDraft | undefined>(
    () =>
      isDefinitionChanged &&
      definition !== undefined &&
      testBlocker === undefined
        ? { type: "http_action", http_action: definition }
        : undefined,
    [isDefinitionChanged, definition, testBlocker],
  );
  const { errors: resolveErrors } = useDraftResolution(resolvedAction);
  const errors = useMemo<HttpActionErrors>(
    () => ({ ...saveErrors, ...resolveErrors, ...clientErrors }),
    [saveErrors, resolveErrors, clientErrors],
  );

  return {
    draft,
    definition,
    parameterItems,
    errors,
    saveBlocker,
    testBlocker,
    isDirty,
    ...editorDraft,
  };
}
