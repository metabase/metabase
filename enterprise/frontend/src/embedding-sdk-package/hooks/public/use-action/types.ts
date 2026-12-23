/**
 * Public types of `useAction`: the kinds, results and errors of an action, and
 * the parameter and kind types derived from a `defineAction` definition.
 */

import type { SdkActionId } from "embedding-sdk-bundle/types/action";
import type {
  HttpActionListItemType,
  HttpActionParameter,
  HttpActionResultFieldType,
} from "metabase-types/api";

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
 * `error.data.errors` is a per-parameter map (`{ <name>: <message> }`) when the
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
// Types derived from an action definition: `useAction` applies them to a
// `defineAction(...)` export, so a data app writes neither generic.
// ============================================================================

/**
 * The implicit actions a data app defines on a table.
 *
 * @category useAction
 */
export type ImplicitActionKind = "row/create" | "row/update" | "row/delete";

/**
 * A parameter of a data app action: the type of its value, and whether
 * `execute` needs it.
 *
 * @category useAction
 */
export type ActionParameterDefinition = {
  jsType?: SchemaJavaScriptType;
  required?: boolean;
};

/**
 * An implicit action of a data app: its `kind`, and its `parameters` by name.
 *
 * @category useAction
 */
export type ImplicitActionDefinition = {
  entityId: string;
  kind: ImplicitActionKind;
  parameters: Record<string, ActionParameterDefinition>;
};

/**
 * An implicit action of an app built for Metabase 65 or 66, on a table of its
 * `metabase.schema.ts`. Its parameters are the table's fields, by `slug`.
 *
 * @deprecated Use an `ImplicitActionDefinition`, which lists the action's
 * `parameters`. `mb data-app generate-actions` generates these definitions from
 * the app's action files.
 * @category useAction
 */
export type TableActionDefinition = {
  entityId: string;
  kind: ImplicitActionKind;
  table: TableSchema;
};

/**
 * What `defineAction` wraps. Its `parameters` drive
 * `ActionParametersFromDefinition`, and its `kind` drives
 * `ActionKindFromDefinition`.
 *
 * @category useAction
 */
export type ActionDefinition = ImplicitActionDefinition | TableActionDefinition;

/** TS value type for a single action parameter, derived from its `jsType`. */
type ActionParamValue<TParam extends ActionParameterDefinition> =
  TParam["jsType"] extends "string"
    ? string
    : TParam["jsType"] extends "number"
      ? number
      : TParam["jsType"] extends "boolean"
        ? boolean
        : TParam["jsType"] extends "Date"
          ? string | Date
          : Exclude<RowValue, null>;

type RequiredParameterNames<TParameters> = {
  [TName in keyof TParameters]: TParameters[TName] extends { required: true }
    ? TName
    : never;
}[keyof TParameters];

/**
 * The parameters of an action definition, which type the hook's `execute`:
 * each typed by its `jsType`, optional unless it is `required`, and never
 * `null`. The server ignores a `null`, so an action can't clear a column. A
 * parameter left out takes the default its form settings give, if any: on a
 * create, that default is written; on an update, a parameter with a default is
 * required, and one without keeps its column as it is when left out. The
 * action of an app built for Metabase 65 or 66 takes its table's fields, by
 * `slug`, each optional, since the database decides what a row needs.
 *
 * @category useAction
 * @notExported ActionParamValue
 */
export type ActionParametersFromDefinition<TDefinition> = TDefinition extends {
  parameters: infer TParameters extends Record<
    string,
    ActionParameterDefinition
  >;
}
  ? {
      [TName in RequiredParameterNames<TParameters>]: ActionParamValue<
        TParameters[TName]
      >;
    } & {
      [TName in Exclude<
        keyof TParameters,
        RequiredParameterNames<TParameters>
      >]?: ActionParamValue<TParameters[TName]>;
    }
  : TDefinition extends {
        table: {
          fields: infer TFields extends Record<string, TableFieldSchema>;
        };
      }
    ? {
        [TKey in keyof TFields as TFields[TKey]["slug"]]?: ActionParamValue<
          TFields[TKey]
        > | null;
      }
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
  /** Always `true`: the server checks a query or implicit action when it runs. */
  canExecute: boolean;
};

// ============================================================================
// HTTP actions
// ----------------------------------------------------------------------------
// A data app declares an HTTP action by its entity id and the types of its
// parameters and result, which `mb data-app generate-actions` generates from
// the action's YAML file. The hooks type the action's calls from them.
// ============================================================================

/**
 * The type of an HTTP action's parameter that isn't a `list`.
 *
 * @category useAction
 */
export type HttpParameterType = Exclude<HttpActionParameter["type"], "list">;

/** A parameter's or a list item's type, with an enum's values. */
type HttpParameterValueType<TType extends HttpParameterType> = {
  type: TType;
  values?: readonly string[];
};

/**
 * The type of a field of an HTTP action's result.
 *
 * @category useAction
 */
export type HttpResultType = HttpActionResultFieldType;

/**
 * An HTTP action as a data app declares it: the entity id of the saved action,
 * each parameter a caller sets, by slug, with its type, whether a call needs
 * it, an enum's values and a list's items, and each field of its result, by
 * name, with its type or an enum's values.
 *
 * @category useAction
 */
export type HttpActionTypes = {
  entityId: string;
  parameters: Record<
    string,
    (
      | HttpParameterValueType<HttpParameterType>
      | { type: "list"; items: HttpParameterValueType<HttpActionListItemType> }
    ) & { required?: boolean }
  >;
  result?: Record<
    string,
    HttpResultType | { type: "enum"; values: readonly string[] }
  >;
};

/**
 * An HTTP action that `defineHttpAction` declared, which a data app's
 * `useAction` takes.
 *
 * @category useAction
 */
export type DefinedHttpAction = HttpActionTypes & {
  readonly type: "http_action";
};

type HttpValueTypes = {
  string: string;
  date: string;
  datetime: string;
  integer: number;
  number: number;
  boolean: boolean;
  json: unknown;
};

/**
 * A list's readonly array of its items' values, an enum's values, or the
 * TypeScript type of a parameter's or field's type.
 */
type HttpValue<TType> = TType extends keyof HttpValueTypes
  ? HttpValueTypes[TType]
  : TType extends { type: "list"; items: infer TItems }
    ? readonly HttpValue<TItems>[]
    : TType extends { values: readonly (infer TValue)[] }
      ? TValue
      : TType extends { type: infer TName extends keyof HttpValueTypes }
        ? HttpValueTypes[TName]
        : never;

type HttpParameterTypes<TDefinition extends HttpActionTypes> =
  TDefinition["parameters"];

/** One object type in place of an intersection, as editors show it. */
type Flatten<T> = { [TKey in keyof T]: T[TKey] };

/**
 * An HTTP action's parameters by slug: a required parameter is a required
 * key, and any other is optional.
 *
 * @category useAction
 * @notExported HttpValue
 */
export type HttpActionParameters<TDefinition extends HttpActionTypes> = Flatten<
  {
    -readonly [TSlug in keyof HttpParameterTypes<TDefinition> as HttpParameterTypes<TDefinition>[TSlug] extends {
      required: true;
    }
      ? TSlug
      : never]: HttpValue<HttpParameterTypes<TDefinition>[TSlug]>;
  } & {
    -readonly [TSlug in keyof HttpParameterTypes<TDefinition> as HttpParameterTypes<TDefinition>[TSlug] extends {
      required: true;
    }
      ? never
      : TSlug]?: HttpValue<HttpParameterTypes<TDefinition>[TSlug]>;
  }
>;

type HttpResultTypes<TDefinition extends HttpActionTypes> = NonNullable<
  TDefinition["result"]
>;

/**
 * An HTTP action's result by field name. A field the upstream's response
 * doesn't have is left out.
 *
 * @category useAction
 * @notExported HttpValue
 */
export type HttpActionResult<TDefinition extends HttpActionTypes> = {
  -readonly [TName in keyof HttpResultTypes<TDefinition>]?: HttpValue<
    HttpResultTypes<TDefinition>[TName]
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
export type UseHttpActionResult<TDefinition extends HttpActionTypes> = {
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
  /**
   * Whether the viewer can run the action in this app: the app lists it, and
   * one of the viewer's groups can read its collection. `false` outside a data
   * app. It turns `false` for every hook of the action when a call or a read
   * fails with `errorCode` `"no-access"`.
   */
  canExecute: boolean;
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
 * A data app's `useAction`: a `defineAction(...)` or `defineHttpAction(...)`
 * declaration.
 */
export interface UseDataAppAction {
  <TDefinition extends DefinedHttpAction>(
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
