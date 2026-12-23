import type {
  ActionExecuteError,
  DefinedHttpAction,
  HttpActionParameters,
  HttpActionResult,
} from "../use-action/types";

/**
 * @category useActionQuery
 */
export type UseActionQueryOptions = {
  /**
   * `false` holds the read back, e.g. until the app knows its parameters.
   * Defaults to `true`.
   */
  enabled?: boolean;
};

/**
 * @category useActionQuery
 */
export type RefetchActionQueryOptions = {
  /**
   * Asks the server for a new result instead of the one it stored, which it
   * honors only for a superuser.
   */
  fresh?: boolean;
};

/**
 * @interface
 * @expand
 * @category useActionQuery
 */
export type UseActionQueryResult<TDefinition extends DefinedHttpAction> = {
  /**
   * The last result for the current parameters, which every reader of the
   * same action and parameters shows, or `null` before one arrives. It stays
   * while a read replaces it, and after that read fails.
   */
  data: HttpActionResult<TDefinition> | null;
  /** The error of the last read for the current parameters, or `null` after a success and while a read runs. */
  error: ActionExecuteError | null;
  /**
   * `true` while enabled, the viewer can run the action, and neither a result
   * nor an error has arrived for the current parameters.
   */
  isLoading: boolean;
  /**
   * `true` while a read of the current parameters runs: the first one, a
   * `refetch`, or a read that replaces an expired result, whichever reader
   * started it. `data` shows the last result meanwhile.
   */
  isFetching: boolean;
  /**
   * When the request that got `data` was sent to the action's upstream, which
   * can be before this read, since the server reuses a result too.
   */
  fetchedAt: Date | null;
  /**
   * Reads again without the result kept in this app session. The server may
   * still answer with the result it stored, unless `fresh` is set.
   */
  refetch: (options?: RefetchActionQueryOptions) => Promise<void>;
  /**
   * Whether the viewer can run the action in this app: the app lists it, and
   * one of the viewer's groups can read its collection. `false` outside a data
   * app. While it is `false` the hook reads nothing. It turns `false` for every
   * hook of the action when a read or a call fails with `errorCode`
   * `"no-access"`.
   */
  canExecute: boolean;
};

/**
 * A data app's `useActionQuery`: an HTTP action's definition, and its
 * parameters. The server refuses to read an action whose result it keeps no
 * cache of.
 */
export type UseActionQuery = <TDefinition extends DefinedHttpAction>(
  action: TDefinition,
  parameters: HttpActionParameters<TDefinition>,
  options?: UseActionQueryOptions,
) => UseActionQueryResult<TDefinition>;
