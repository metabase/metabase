import type { ExecuteActionResult } from "embedding-sdk-bundle/lib/execute-action";
import type {
  ActionDefinition,
  ActionExecuteError,
  ActionKindFromDefinition,
  ActionParametersFromDefinition,
  ActionResultForKind,
  DefinedHttpAction,
  HttpActionParameters,
  HttpActionResult,
} from "embedding-sdk-package/hooks/public/use-action/types";
import {
  type MetabaseActionMock,
  getActionLabel,
} from "embedding-sdk-package/testing/lib/private/actions";
import {
  type MockCalls,
  createMockCalls,
} from "embedding-sdk-package/testing/lib/private/mock-calls";

import {
  type MockedActionDefinition,
  type MockedActionParameters,
  getActionParametersError,
  isActionParameters,
} from "../../../testing/lib/private/action-parameters";

import type { DataAppMockError } from "./data-app-queries";

export type DataAppActionMockCall<TParameters> = {
  parameters: TParameters;
};

export type DataAppActionMock<TParameters> = MetabaseActionMock &
  MockCalls<DataAppActionMockCall<TParameters>>;

export type DataAppActionMockError<TAction extends ActionDefinition> =
  DataAppMockError & {
    errors?: Partial<
      Record<keyof ActionParametersFromDefinition<TAction>, string>
    >;
  };

/**
 * The error an HTTP action's mock rejects with: the `ActionExecuteError`
 * fields the server sets for a failed call.
 */
export type DataAppHttpActionMockError = DataAppMockError &
  Pick<ActionExecuteError["data"], "errorCode" | "upstreamStatus"> &
  Pick<ActionExecuteError, "retryAfter"> & {
    /** The message of each wrong parameter, which the server sends only for `invalid-parameters`. */
    errors?: Partial<Record<string, string>>;
  };

function createActionMock<TAction extends MockedActionDefinition>(
  definition: TAction,
  respond: (
    parameters: MockedActionParameters<TAction>,
  ) => Promise<ExecuteActionResult>,
  canExecute = true,
): DataAppActionMock<MockedActionParameters<TAction>> {
  const calls =
    createMockCalls<DataAppActionMockCall<MockedActionParameters<TAction>>>();

  return {
    definition,
    canExecute,
    respond: (parameters) => {
      if (!isActionParameters(definition, parameters)) {
        return Promise.reject(
          new Error(
            `Invalid parameters for action "${getActionLabel(definition)}": ${getActionParametersError(definition, parameters)}.`,
          ),
        );
      }

      calls.record({ parameters });

      return respond(parameters);
    },
    calls: calls.calls,
    lastCall: calls.lastCall,
  };
}

/**
 * An HTTP action's mock answers every call with `result`, or with what
 * `result` returns for the call's parameters, e.g. one page per cursor. Reads
 * of the action share its results and serve them from memory, as an app does
 * while a result is fresh, so `calls()` lists the requests the app sends.
 */
export function mockDataAppAction<TAction extends DefinedHttpAction>(
  action: TAction,
  result:
    | HttpActionResult<TAction>
    | ((
        parameters: HttpActionParameters<TAction>,
      ) => HttpActionResult<TAction>),
): DataAppActionMock<HttpActionParameters<TAction>>;
export function mockDataAppAction<TAction extends ActionDefinition>(
  action: TAction,
  result: ActionResultForKind<ActionKindFromDefinition<TAction>>,
): DataAppActionMock<ActionParametersFromDefinition<TAction>>;
export function mockDataAppAction<TAction extends MockedActionDefinition>(
  action: TAction,
  result:
    | ExecuteActionResult
    | ((parameters: MockedActionParameters<TAction>) => ExecuteActionResult),
): DataAppActionMock<MockedActionParameters<TAction>> {
  return createActionMock(action, async (parameters) =>
    typeof result === "function" ? result(parameters) : result,
  );
}

/**
 * An HTTP action that the viewer can't run in the app, as when none of their
 * groups can read its collection: its hooks' `canExecute` is `false`, and a
 * call rejects as the server answers one, with status 403 and `errorCode`
 * `"no-access"`.
 */
export function mockDataAppActionNoAccess<TAction extends DefinedHttpAction>(
  action: TAction,
): DataAppActionMock<HttpActionParameters<TAction>>;
export function mockDataAppActionNoAccess<
  TAction extends MockedActionDefinition,
>(action: TAction): DataAppActionMock<MockedActionParameters<TAction>> {
  return createActionMock(
    action,
    () =>
      Promise.reject({
        status: 403,
        data: {
          message: "You don't have access to this action.",
          "error-code": "no-access",
        },
      }),
    false,
  );
}

export function mockDataAppActionError<TAction extends DefinedHttpAction>(
  action: TAction,
  error?: DataAppHttpActionMockError,
): DataAppActionMock<HttpActionParameters<TAction>>;
export function mockDataAppActionError<TAction extends ActionDefinition>(
  action: TAction,
  error?: DataAppActionMockError<TAction>,
): DataAppActionMock<ActionParametersFromDefinition<TAction>>;
export function mockDataAppActionError<TAction extends MockedActionDefinition>(
  action: TAction,
  error: DataAppHttpActionMockError = {},
): DataAppActionMock<MockedActionParameters<TAction>> {
  // The shape the API client rejects with, which `ActionExecuteError` reads.
  return createActionMock(action, () =>
    Promise.reject({
      status: error.status ?? 500,
      data: {
        message: error.message,
        // A data action's whole-request failure carries an empty map, and an HTTP action's has none.
        errors: error.errors ?? ("type" in action ? undefined : {}),
        "error-code": error.errorCode,
        "upstream-status": error.upstreamStatus,
        "retry-after": error.retryAfter,
      },
    }),
  );
}
