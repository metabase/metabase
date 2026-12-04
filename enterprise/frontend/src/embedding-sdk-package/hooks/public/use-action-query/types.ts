import type {
  ActionExecuteError,
  HttpActionDefinition,
  HttpActionParameters,
  HttpActionResult,
} from "../use-action/types";

/**
 * An HTTP action from a data app's schema that declares a cache, so its result
 * may be reused.
 *
 * @category useActionQuery
 */
export type CachedHttpActionDefinition = HttpActionDefinition & {
  cache: { ttlSeconds: number };
};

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
export type UseActionQueryResult<
  TDefinition extends CachedHttpActionDefinition,
> = {
  /**
   * The last result for the current parameters, which every reader of the
   * same action and parameters shows, or `null` before one arrives. It stays
   * while a read replaces it, and after that read fails.
   */
  data: HttpActionResult<TDefinition["result"]> | null;
  /** The error of the last read for the current parameters, or `null` after a success and while a read runs. */
  error: ActionExecuteError | null;
  /** `true` while enabled and neither a result nor an error has arrived for the current parameters. */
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
};

/**
 * A data app's `useActionQuery`: an HTTP action from the app's schema that
 * declares a cache, and its parameters.
 */
export type UseActionQuery = <TDefinition extends CachedHttpActionDefinition>(
  action: TDefinition,
  parameters: HttpActionParameters<TDefinition["parameters"]>,
  options?: UseActionQueryOptions,
) => UseActionQueryResult<TDefinition>;
