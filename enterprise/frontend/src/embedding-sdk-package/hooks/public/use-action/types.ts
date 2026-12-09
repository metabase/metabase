/**
 * Public types for the `useAction` hook surface.
 *
 * The hook itself is schema-agnostic — the `ActionKind` union and the
 * discriminated `ActionResultForKind` shape it drives describe just the
 * kind / response surface. The `…FromDataAppSchema` helpers below layer on
 * top, deriving the hook's `TParameters` / `TKind` generics from a
 * data app's action definition; the hook never sees the
 * schema directly.
 */

import type { SdkActionId } from "embedding-sdk-bundle/types/action";
import type { HttpActionDefinition as ApiHttpActionDefinition } from "metabase-types/api";

import type {
  RowValue,
  SchemaJavaScriptType,
  TableFieldSchema,
  TableSchema,
} from "../data-schema";

/**
 * Flat public kind union. Maps onto the backend's namespaced `row/*`
 * `implicitKind` and the `query` `type` value, but exposes a simpler
 * four-value surface to callers: `create` / `update` / `delete` always refer
 * to a single row, and `sql` covers custom SQL actions (the backend's
 * `query`-type action).
 *
 * @category useAction
 */
export type ActionKind = "create" | "update" | "delete" | "sql";

/**
 * Response from a single-row create — the inserted row.
 *
 * @category useAction
 */
export type ActionResultForCreate = {
  "created-row": Record<string, RowValue>;
};

/**
 * Response from a single-row update — the number of rows updated.
 *
 * @category useAction
 */
export type ActionResultForUpdate = {
  "rows-updated": number;
};

/**
 * Response from a single-row delete — the number of rows deleted.
 *
 * @category useAction
 */
export type ActionResultForDelete = {
  "rows-deleted": number;
};

/**
 * Response from a custom SQL action — the affected row count.
 *
 * @category useAction
 */
export type ActionResultForSql = {
  "rows-affected": number;
};

/**
 * Union of every possible response body. Used as the `result` default when
 * `TKind` is omitted, so authors who don't know the action's kind upfront
 * still get TS-narrowable shapes (via `"<key>" in result`) instead of a
 * permissive `Record<string, unknown>` that swallows mistyped reads.
 *
 * @category useAction
 */
export type AnyActionResult =
  | ActionResultForCreate
  | ActionResultForUpdate
  | ActionResultForDelete
  | ActionResultForSql;

/**
 * Shape of the thrown error captured into the hook's `error` state on a
 * non-2xx response. The hook types `error` as `ActionExecuteError | null`,
 * so consumers read its fields directly — no cast needed:
 *
 *     const message = error?.data?.message;
 *
 * `error.data.message` is the actionable diagnostic for end users.
 * `error.data.errors` is a per-field map (`{ <slug>: <message> }`) when the
 * backend reports parameter-level validation failures; it is `{}` for
 * a data action's whole-request failures (e.g. a foreign-key constraint:
 * `{ message: "Other rows refer to this row…", errors: {} }`), and absent for
 * an HTTP action's error other than `invalid-parameters`.
 * `status` is absent for transport-layer failures (offline, aborted) where
 * no HTTP response was received.
 * `error.data.errorCode` names the failure when the backend reports one, e.g.
 * an HTTP action's `upstream-rejected` or `upstream-timeout`, and
 * `error.data.upstreamStatus` is the status the action's upstream answered
 * with, when it answered.
 * `retryAfter` is how many seconds to wait before calling again, when the
 * response says, as a `too-many-requests` error does.
 *
 * @category useAction
 */
export type ActionExecuteError = {
  status?: number;
  data: {
    message?: string;
    errors?: Record<string, string>;
    errorCode?: string;
    upstreamStatus?: number;
  };
  isCancelled: boolean;
  retryAfter?: number;
};

/**
 * Maps an `ActionKind` literal to the discriminated `result` shape. Omit
 * `TKind` (`undefined`) to fall back to the `AnyActionResult` union.
 *
 * @category useAction
 */
export type ActionResultForKind<TKind extends ActionKind | undefined> =
  TKind extends "create"
    ? ActionResultForCreate
    : TKind extends "update"
      ? ActionResultForUpdate
      : TKind extends "delete"
        ? ActionResultForDelete
        : TKind extends "sql"
          ? ActionResultForSql
          : AnyActionResult;

// ============================================================================
// Data App schema-derived helpers
// ----------------------------------------------------------------------------
// These read a single action definition of a data app
// and derive the hook's `TParameters` / `TKind`. `useAction` applies them to a
// `defineAction(...)` export, so a Data App writes neither generic.
// ============================================================================

/**
 * The implicit actions a data app defines on a table.
 *
 * @category useAction
 */
export type ImplicitActionKind = "row/create" | "row/update" | "row/delete";

/**
 * A data app action that writes a row of a table from the app's schema: the
 * dev preview runs it without saving it, and a production build runs the
 * action `entityId` names.
 *
 * @category useAction
 */
export type ImplicitActionDefinition = {
  entityId: string;
  kind: ImplicitActionKind;
  table: TableSchema;
};

/**
 * What `defineAction` wraps. Its table's fields drive
 * `ActionParametersFromDefinition`, and its `kind` drives
 * `ActionKindFromDefinition`.
 *
 * @category useAction
 */
export type ActionDefinition = ImplicitActionDefinition;

/** TS value type for a single action parameter, derived from its `jsType`. */
type ActionParamValue<TParam extends { jsType?: SchemaJavaScriptType }> =
  TParam["jsType"] extends "string"
    ? string | null
    : TParam["jsType"] extends "number"
      ? number | null
      : TParam["jsType"] extends "boolean"
        ? boolean | null
        : TParam["jsType"] extends "Date"
          ? string | Date | null
          : RowValue | null;

/**
 * An implicit action's parameters: its table's columns, by their `slug`, each
 * typed by its `jsType` and optional, since the database decides what a row
 * needs.
 *
 * @category useAction
 * @notExported ActionParamValue
 */
export type TableActionParameters<TTable> = TTable extends {
  fields: infer TFields extends Record<string, TableFieldSchema>;
}
  ? {
      [TKey in keyof TFields as TFields[TKey]["slug"]]?: ActionParamValue<
        TFields[TKey]
      >;
    }
  : Record<string, unknown>;

/**
 * The parameters of an action definition, which type the hook's `execute`.
 * Falls back to `Record<string, unknown>` if `TDefinition` is not a
 * definition (e.g. a bare numeric id).
 *
 * @category useAction
 */
export type ActionParametersFromDefinition<TDefinition> = TDefinition extends {
  table: infer TTable;
}
  ? TableActionParameters<TTable>
  : Record<string, unknown>;

/**
 * Maps an action definition to the flat `ActionKind` union: `row/create`
 * gives `"create"`, and so on. Feeds the hook's
 * `TKind` generic so `result` is typed via `ActionResultForKind<TKind>`.
 *
 * @category useAction
 */
export type ActionKindFromDefinition<TDefinition> = TDefinition extends {
  kind: `row/${infer TKind extends "create" | "update" | "delete"}`;
}
  ? TKind
  : ActionKind;

/**
 * @interface
 * @expand
 * @category useAction
 */
export type UseActionResult<
  TParameters extends Record<string, unknown> = Record<string, unknown>,
  TKind extends ActionKind | undefined = undefined,
> = {
  /**
   * Trigger the action with the given parameters. Returns the response body
   * on success AND throws on failure — the same error is stored in `error`
   * for render-time consumers. Resolves to the discriminated `result` shape
   * (see `ActionResultForKind<TKind>`); when `TKind` is omitted it resolves
   * to `AnyActionResult`, narrowable via `"<key>" in r`.
   *
   * Resolves to `null` (without making a request) when `actionId` is `null`
   * or the SDK is not yet initialized — guard the host-side caller with
   * `if (!actionId) return;` if these cases are reachable.
   */
  execute: (
    parameters: TParameters,
  ) => Promise<ActionResultForKind<TKind> | null>;
  isExecuting: boolean;
  /** Last response, or `null` before first call and after `reset()`. */
  result: ActionResultForKind<TKind> | null;
  /** Last thrown error, normalized to the public `ActionExecuteError` shape, or `null`. */
  error: ActionExecuteError | null;
  /** Clear `result` and `error`. */
  reset: () => void;
};

// ============================================================================
// HTTP actions
// ----------------------------------------------------------------------------
// An HTTP action's definition holds the keys of its YAML file. The hooks type
// their parameters and result from it, and run it by its `entity_id`.
// ============================================================================

/** `T` with each of its arrays readonly, so that an `as const` object is one. */
type WithReadonlyArrays<T> = T extends readonly (infer TItem)[]
  ? readonly WithReadonlyArrays<TItem>[]
  : T extends object
    ? { [TKey in keyof T]: WithReadonlyArrays<T[TKey]> }
    : T;

/**
 * An HTTP action's definition: the keys of its YAML file but `collection_id`,
 * which the folder of the definition's file decides, with its templates as
 * written. `http_action.service` is its service's entity id.
 *
 * @category useAction
 */
export type HttpActionDefinition = {
  entity_id: string;
  name: string;
  description?: string | null;
  type: "http_action";
  http_action: WithReadonlyArrays<Omit<ApiHttpActionDefinition, "service">> & {
    service: string;
  };
};

type HttpActionValueTypes = {
  string: string;
  date: string;
  datetime: string;
  integer: number;
  number: number;
  boolean: boolean;
  json: unknown;
};

/**
 * A list's readonly array of its items' values, an `enum`'s values, or the
 * TypeScript type of the value's `type`, which a result field may be alone.
 */
type HttpActionValue<TSchema> = TSchema extends keyof HttpActionValueTypes
  ? HttpActionValueTypes[TSchema]
  : TSchema extends { type: "list"; items: infer TItems }
    ? readonly HttpActionValue<TItems>[]
    : TSchema extends { values: readonly (infer TValue)[] }
      ? TValue
      : TSchema extends { type: infer TType extends keyof HttpActionValueTypes }
        ? HttpActionValueTypes[TType]
        : never;

/** The parameters of `TDefinition` a caller sets: those that aren't hidden. */
type HttpActionCallerParameter<TDefinition extends HttpActionDefinition> =
  Exclude<
    NonNullable<TDefinition["http_action"]["parameters"]>[number],
    { hidden: true }
  >;

type HttpActionResultFields<TDefinition extends HttpActionDefinition> =
  NonNullable<NonNullable<TDefinition["http_action"]["response"]>["result"]>;

/** One object type in place of an intersection, as editors show it. */
type Flatten<T> = { [TKey in keyof T]: T[TKey] };

/**
 * An HTTP action's parameters by slug, but its hidden ones, whose values are
 * fixed: a required parameter is a required key, and any other is optional.
 *
 * @category useAction
 * @notExported HttpActionValue
 */
export type HttpActionParameters<TDefinition extends HttpActionDefinition> =
  Flatten<
    {
      [TParameter in HttpActionCallerParameter<TDefinition> as TParameter extends {
        required: true;
      }
        ? TParameter["slug"]
        : never]: HttpActionValue<TParameter>;
    } & {
      [TParameter in HttpActionCallerParameter<TDefinition> as TParameter extends {
        required: true;
      }
        ? never
        : TParameter["slug"]]?: HttpActionValue<TParameter>;
    }
  >;

/**
 * An HTTP action's result by field name, from its `response.result`. A field
 * the upstream's response doesn't have is left out.
 *
 * @category useAction
 * @notExported HttpActionValue
 */
export type HttpActionResult<TDefinition extends HttpActionDefinition> = {
  -readonly [TName in keyof HttpActionResultFields<TDefinition>]?: HttpActionValue<
    HttpActionResultFields<TDefinition>[TName]
  >;
};

/**
 * @category useAction
 */
export type ExecuteHttpActionOptions = {
  /**
   * The request id to send in place of the one the hook keeps, e.g. one the
   * app stored to resubmit after a reload. It must be a UUID, such as one from
   * `crypto.randomUUID()`: the server ignores any other value and makes a new
   * id for the call.
   */
  requestId?: string;
};

/**
 * @interface
 * @expand
 * @category useAction
 */
export type UseHttpActionResult<TDefinition extends HttpActionDefinition> = {
  /**
   * Run the action with the given parameters. Resolves to its result and
   * throws on failure, like `UseActionResult`'s `execute`.
   *
   * Each call sends a request id, which the action's upstream can use to
   * tell a resubmission from a new submission. A call reuses the id of the
   * previous call while that call runs, or after it failed, as long as the
   * parameters are equal: a double click or a retry is the same submission.
   * A success, other parameters or `reset()` start a new one. In the dev
   * preview every call gets a new id.
   */
  execute: (
    parameters: HttpActionParameters<TDefinition>,
    options?: ExecuteHttpActionOptions,
  ) => Promise<HttpActionResult<TDefinition> | null>;
  isExecuting: boolean;
  /** Last result, or `null` before the first call and after `reset()`. */
  result: HttpActionResult<TDefinition> | null;
  /** Last thrown error, normalized to the public `ActionExecuteError` shape, or `null`. */
  error: ActionExecuteError | null;
  /** Clear `result` and `error`, and start a new submission. */
  reset: () => void;
};

/**
 * Marks an action as declared through `defineAction`. A data app's `useAction`
 * accepts only marked definitions, so an inline definition object is a
 * compile-time error.
 *
 * @category useAction
 */
export declare class DefinedAction {
  private readonly definedWithDefineAction: true;
}

/** The SDK's `useAction`: a definition object, or an id. */
export interface UseAction {
  /** A definition, which types `execute` and `result` itself. */
  <TDefinition extends ActionDefinition>(
    action: TDefinition | null,
  ): UseActionResult<
    ActionParametersFromDefinition<TDefinition>,
    ActionKindFromDefinition<TDefinition>
  >;

  /** An id, which describes nothing: `useAction<Parameters, "create">(42)`. */
  <
    TParameters extends Record<string, unknown> = Record<string, unknown>,
    TKind extends ActionKind | undefined = undefined,
  >(
    actionId: SdkActionId | null,
  ): UseActionResult<TParameters, TKind>;
}

/**
 * A data app's `useAction`: a `defineAction(...)` definition, or an HTTP
 * action's definition.
 */
export interface UseDataAppAction {
  <TDefinition extends HttpActionDefinition>(
    action: TDefinition | null,
  ): UseHttpActionResult<TDefinition>;

  // Last, because TypeScript reports the last overload's error for an argument
  // that matches none: an inline definition object is then refused, at the
  // argument, for lacking the `defineAction` mark, not at a key that an HTTP
  // action doesn't have.
  <TDefinition extends DefinedAction & ActionDefinition>(
    action: TDefinition | null,
  ): UseActionResult<
    ActionParametersFromDefinition<TDefinition>,
    ActionKindFromDefinition<TDefinition>
  >;
}
