import { useMemo } from "react";
import _ from "underscore";

import { skipToken } from "metabase/api";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import { useResolveHttpActionQuery } from "metabase-enterprise/api";
import type {
  ActionProviderTemplate,
  HttpActionProviderDefinition,
  ResolveHttpActionRequest,
} from "metabase-types/api";

import {
  type HttpActionErrors,
  type SubmittedErrors,
  getFirstErrorMessage,
  getHttpActionSaveErrors,
  getMissingNameMessage,
  getTestErrorMessage,
  isErrorKeyIn,
  useEditorDraft,
} from "../use-http-action-draft";

import { getHttpProviderActionClientErrors } from "./errors";
import type {
  HttpProviderActionEditorDraft,
  HttpProviderActionResolution,
} from "./types";
import {
  getHttpProviderActionDefinition,
  getMissingConfigMessage,
  isSameProviderDefinition,
} from "./utils";

const RESOLVE_DELAY_MS = 300;

type UseHttpProviderActionDraftOpts = {
  getInitialDraft: () => HttpProviderActionEditorDraft;
  /** The action's stored `http_action_provider`, undefined for a new action. */
  stored: HttpActionProviderDefinition | undefined;
  /** The action's template; undefined while the templates load, and for one this instance doesn't have. */
  template: ActionProviderTemplate | undefined;
};

/**
 * The editor state of an `http_action_provider`, starting from the draft `getInitialDraft` returns, and the request it
 * resolves to, which is resolved again once edits pause.
 *
 * - `definition` is the map a save sends.
 * - `errors` are those the editor finds, those of the last resolve, and those of the last save that the draft is still
 *   the same for, keyed as the server keys them.
 * - `saveBlocker` is the first reason the draft can't be saved yet, and `testBlocker` the first reason it can't be
 *   tested or resolved, which a missing or invalid name isn't; each is undefined when there is none.
 * - `isDirty` says whether a save would change what the action means, so a change that is undone doesn't count.
 * - `resolution` is what the draft resolves to.
 */
export function useHttpProviderActionDraft({
  getInitialDraft,
  stored,
  template,
}: UseHttpProviderActionDraftOpts) {
  const { draft, savedDraft, saveErrors, ...editorDraft } = useEditorDraft({
    getInitialDraft,
    getVisibleSaveErrors,
  });

  const definition = useMemo(
    () => getHttpProviderActionDefinition(draft, stored),
    [draft, stored],
  );
  const clientErrors = useMemo(
    () => getHttpProviderActionClientErrors(draft),
    [draft],
  );
  const testBlocker =
    (template !== undefined
      ? getMissingConfigMessage(draft.definition, template)
      : undefined) ?? getTestErrorMessage(clientErrors);
  const saveBlocker =
    getMissingNameMessage(draft.name) ??
    testBlocker ??
    getFirstErrorMessage(clientErrors);
  const canResolve = template !== undefined && testBlocker === undefined;

  const resolveRequest = useMemo<ResolveHttpActionRequest | undefined>(
    () =>
      canResolve
        ? {
            action: {
              type: "http_action_provider",
              http_action_provider: definition,
            },
          }
        : undefined,
    [canResolve, definition],
  );
  const debouncedResolveRequest = useDebouncedValue(
    resolveRequest,
    RESOLVE_DELAY_MS,
  );
  // RTK keeps `data` as the last success through a refused resolve and while the next draft resolves
  const {
    data: lastResolved,
    currentData: currentResolved,
    error: resolveError,
    isFetching: isResolving,
  } = useResolveHttpActionQuery(debouncedResolveRequest ?? skipToken);
  const isResolveRequestCurrent =
    resolveRequest !== undefined &&
    !isResolving &&
    _.isEqual(debouncedResolveRequest, resolveRequest);

  const errors = useMemo<HttpActionErrors>(
    () => ({
      ...saveErrors,
      ...(debouncedResolveRequest !== undefined
        ? getHttpActionSaveErrors(resolveError)
        : {}),
      ...clientErrors,
    }),
    [saveErrors, debouncedResolveRequest, resolveError, clientErrors],
  );
  const resolution: HttpProviderActionResolution = {
    resolved: lastResolved,
    isCurrent: isResolveRequestCurrent && currentResolved !== undefined,
    error: isResolveRequestCurrent ? resolveError : undefined,
  };
  const isDirty =
    draft.name !== savedDraft.name ||
    !isSameProviderDefinition(draft.definition, savedDraft.definition);

  return {
    draft,
    definition,
    errors,
    saveBlocker,
    testBlocker,
    isDirty,
    resolution,
    ...editorDraft,
  };
}

/** The errors a save gave for `submitted` whose part, the name or the definition, `draft` still has as submitted. */
function getVisibleSaveErrors(
  {
    draft: submittedDraft,
    errors,
  }: SubmittedErrors<HttpProviderActionEditorDraft>,
  draft: HttpProviderActionEditorDraft,
): HttpActionErrors {
  return Object.fromEntries(
    Object.entries(errors).filter(([key]) =>
      isErrorKeyIn(key, "name")
        ? submittedDraft.name === draft.name
        : isSameProviderDefinition(submittedDraft.definition, draft.definition),
    ),
  );
}
