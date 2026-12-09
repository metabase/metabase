import { useCallback, useRef, useState } from "react";
import _ from "underscore";

import type { ExecuteActionResult } from "embedding-sdk-bundle/lib/execute-action";
import type { SdkActionInput } from "embedding-sdk-bundle/types/action";
import { useMetabaseProviderPropsStore } from "embedding-sdk-package/lib/provider-props-store";
import { getWindow } from "embedding-sdk-shared/lib/get-window";
// eslint-disable-next-line metabase/no-external-references-for-sdk-package-code -- the shared helper falls back where `crypto.randomUUID` is missing (an instance served over plain HTTP)
import { uuid } from "metabase/utils/uuid";

import { stableStringifyQuery } from "../use-metabase-query/stable-query-key";

import { toActionExecuteError } from "./lib/to-action-execute-error";
import type {
  ActionExecuteError,
  ExecuteHttpActionOptions,
  UseAction,
  UseDataAppAction,
} from "./types";

type UseActionImplResult<TParameters, TResult> = {
  execute: (
    parameters: TParameters,
    options?: ExecuteHttpActionOptions,
  ) => Promise<TResult | null>;
  isExecuting: boolean;
  result: TResult | null;
  error: ActionExecuteError | null;
  reset: () => void;
};

type Submission = {
  actionId: SdkActionInput;
  // a copy, so that app code that changes its parameters object in place
  // after a call makes a new submission
  parametersKey: string;
  requestId: string;
};

/**
 * The submission a call of `actionId` with `parameters` belongs to: one with
 * the caller's `requestId` when there is one, else `last` when it has the same
 * action and parameters, else a new one.
 */
function getSubmission(
  last: Submission | null,
  actionId: SdkActionInput,
  parameters: Record<string, unknown>,
  requestId: string | undefined,
): Submission {
  const parametersKey = stableStringifyQuery(parameters);

  if (requestId !== undefined) {
    return { actionId, parametersKey, requestId };
  }

  const isResubmission =
    last !== null &&
    _.isEqual(last.actionId, actionId) &&
    last.parametersKey === parametersKey;

  return isResubmission ? last : { actionId, parametersKey, requestId: uuid() };
}

/**
 * Triggers a pre-existing Metabase action.
 *
 * Unlike the query hooks, this does NOT run on mount — the caller invokes
 * `execute` explicitly from an event handler. To gate execution
 * conditionally, branch in the event handler (e.g.
 * `if (!user.canEdit) return;`) before calling `execute`.
 *
 * @function
 * @category useAction
 */
const useActionImpl = <
  TParameters extends Record<string, unknown> = Record<string, unknown>,
  TResult = ExecuteActionResult,
>(
  actionId: SdkActionInput | null,
): UseActionImplResult<TParameters, TResult> => {
  const {
    state: {
      internalProps: { reduxStore },
    },
  } = useMetabaseProviderPropsStore();

  const executeAction =
    getWindow()?.METABASE_EMBEDDING_SDK_BUNDLE?.executeAction;

  const [result, setResult] = useState<TResult | null>(null);
  const [isExecuting, setIsExecuting] = useState(false);
  const [error, setError] = useState<ActionExecuteError | null>(null);
  // Kept until a call of it succeeds, so that a double click or a retry sends
  // the same request id.
  const lastSubmissionRef = useRef<Submission | null>(null);

  const reset = useCallback(() => {
    lastSubmissionRef.current = null;
    setResult(null);
    setError(null);
  }, []);

  const execute = useCallback(
    async (
      parameters: TParameters,
      options: ExecuteHttpActionOptions = {},
    ): Promise<TResult | null> => {
      if (actionId == null || !reduxStore || !executeAction) {
        return null;
      }

      const submission = getSubmission(
        lastSubmissionRef.current,
        actionId,
        parameters,
        options.requestId,
      );
      lastSubmissionRef.current = submission;

      setIsExecuting(true);
      setError(null);

      try {
        const raw: ExecuteActionResult = await executeAction(reduxStore)({
          actionId,
          parameters,
          requestId: submission.requestId,
        });
        if (lastSubmissionRef.current === submission) {
          lastSubmissionRef.current = null;
        }
        // The body is the action's result, which the definition or the
        // generics the caller passed describe; the server checks the action.
        const next = raw as TResult;
        setResult(next);
        return next;
      } catch (err) {
        const adapted = toActionExecuteError(err);
        setError(adapted);
        setResult(null);
        throw adapted;
      } finally {
        setIsExecuting(false);
      }
    },
    [actionId, executeAction, reduxStore],
  );

  return {
    execute,
    isExecuting,
    result,
    error,
    reset,
  };
};

/** @notExported UseAction */
export const useAction: UseAction = useActionImpl;

/** @notExported UseDataAppAction */
export const useDataAppAction: UseDataAppAction = useActionImpl;
