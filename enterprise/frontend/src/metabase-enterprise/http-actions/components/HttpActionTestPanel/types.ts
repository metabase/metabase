import type {
  ActionTestResult,
  HttpActionDraft,
  HttpActionFailureCondition,
  HttpActionListItems,
  HttpActionParameter,
  HttpActionProviderParameter,
  HttpActionScalarParameter,
  HttpParameterListValue,
  WritebackActionId,
} from "metabase-types/api";

/** A typed parameter as the test form reads it, which a template action may have narrowed. */
export type HttpActionTestParameter = Pick<HttpActionParameter, "slug"> &
  Omit<HttpActionProviderParameter, "default" | "items"> & {
    default?: HttpActionTestValue;
  } & (
    | { type: HttpActionScalarParameter["type"] }
    | { type: "list"; items: HttpActionListItems }
  );

export type HttpActionTestValue =
  | string
  | number
  | boolean
  | HttpParameterListValue;

/**
 * The values the admin has set, by slug. A slug that isn't a key has its default; one whose value is undefined has been
 * cleared.
 */
export type HttpActionTestValues = Partial<Record<string, HttpActionTestValue>>;

/** A saved action, a draft, or a draft of a saved action, which runs as that action. */
export type HttpActionTestTarget =
  | { action_id: WritebackActionId }
  | { action: HttpActionDraft; action_id?: WritebackActionId };

export type HttpActionTestRunOutcome = {
  type: "run";
  /** What was sent, to tell whether the action has changed since. */
  target: HttpActionTestTarget;
  run: ActionTestResult;
  /** The action's `failure_when` conditions, defaults included, when it was sent, which the run's error indexes. */
  failureWhen: readonly HttpActionFailureCondition[];
};

export type HttpActionTestOutcome =
  | HttpActionTestRunOutcome
  /** The endpoint answered with an error status, as for parameters its checks refuse, and no run to show. */
  | { type: "refused"; target: HttpActionTestTarget; error: unknown };

/** The test form's values and the outcome of its last send, which the page keeps across its tabs. */
export type HttpActionTestState = {
  values: HttpActionTestValues;
  outcome?: HttpActionTestOutcome;
  /** The last test that ran, which a refused one after it doesn't replace, so that its response can still be picked from. */
  lastRun?: HttpActionTestRunOutcome;
};
