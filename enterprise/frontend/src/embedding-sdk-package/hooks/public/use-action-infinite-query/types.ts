import type { RefetchActionQueryOptions } from "../use-action-query/types";
import type {
  ActionExecuteError,
  DefinedHttpAction,
  HttpActionParameters,
  HttpActionResult,
} from "../use-action/types";

/**
 * @category useActionInfiniteQuery
 */
export type UseActionInfiniteQueryOptions<
  TDefinition extends DefinedHttpAction,
> = {
  /** The first page's parameters. */
  params: HttpActionParameters<TDefinition>;
  /**
   * The next page's parameters, from the last page and every page so far,
   * or `null` (or `undefined`) when there is no next page.
   */
  getNextParams: (
    lastPage: HttpActionResult<TDefinition>,
    pages: HttpActionResult<TDefinition>[],
  ) => HttpActionParameters<TDefinition> | null | undefined;
  /**
   * `false` holds every read back, e.g. until the app knows the first page's
   * parameters from another read. Defaults to `true`.
   */
  enabled?: boolean;
  /**
   * The most pages the hook fetches by itself, for a list the app shows whole.
   *
   * - Without it, the hook fetches the first page, and each next page only
   *   when the app calls `fetchNextPage`.
   * - With it, the hook fetches the first page, then the next one as soon as
   *   the one before it has arrived, and so on, until there is no next page or
   *   `pages` holds `maxPages` pages.
   * - A page that fails stops the fetching, and isn't fetched again by itself:
   *   `fetchNextPage` fetches it again, and the fetching goes on once it
   *   arrives.
   * - Past `maxPages`, `fetchNextPage` fetches one page per call.
   * - `refetch` fetches the pages the hook holds again, then the fetching goes
   *   on past them; when `params` change, it starts again from the first page.
   *
   * Each page that isn't in memory is one call of the action. Metabase lets a
   * viewer make at most 120 calls of HTTP actions a minute, results the
   * server reuses included, and 60 that reach the services the actions call,
   * across every action: pick `maxPages` so that a whole list, and every
   * other list the page reads, stays within that. It must be a whole number
   * of at least 1.
   */
  maxPages?: number;
};

/**
 * @interface
 * @expand
 * @category useActionInfiniteQuery
 */
export type UseActionInfiniteQueryResult<
  TDefinition extends DefinedHttpAction,
> = {
  /** Each page's result, in order. */
  pages: HttpActionResult<TDefinition>[];
  /**
   * `true` when `fetchNextPage` has a page to read: the page after `pages`,
   * for which `getNextParams` gives parameters other than those of a page in
   * `pages`, or a page that failed after the first page arrived. The same
   * parameters give the same page, so a list ends at a page that repeats.
   */
  hasNextPage: boolean;
  /**
   * Reads the next page, or reads a page that failed again: after a failed
   * `refetch`, it reads the list again, with each page that hasn't expired
   * from memory. While a page loads, another call joins it. It does nothing
   * without a next page, or while `refetch` reads the pages again.
   */
  fetchNextPage: () => Promise<void>;
  /**
   * `true` while enabled, the viewer can run the action, and neither the
   * first page nor an error has arrived.
   */
  isLoading: boolean;
  /** `true` while the list reads a page, or while `refetch` runs. */
  isFetching: boolean;
  /**
   * The error of the list's last read, or `null` after a success and while a
   * read runs. `pages` keeps what it held before a read that fails.
   */
  error: ActionExecuteError | null;
  /**
   * When the request that got the oldest of `pages` was sent to the
   * upstream. The server reuses results, so a later page can be older than
   * one read before it, and an item that moved between pages can show twice,
   * or not at all, until the TTL ends.
   */
  fetchedAt: Date | null;
  /**
   * Reads every page again, in order and without the results kept in this
   * app session, each with the parameters `getNextParams` gives for the page
   * read before it, until a page has no next page or its next page repeats one
   * it read. When a page fails, the list keeps the pages it had before, with
   * the error. The server may still answer with the results it stored, unless
   * `fresh` is set.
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
 * A data app's `useActionInfiniteQuery`: an HTTP action's definition, the
 * first page's parameters, and how to get the next page's. The server refuses
 * to read an action whose result it keeps no cache of.
 */
export type UseActionInfiniteQuery = <TDefinition extends DefinedHttpAction>(
  action: TDefinition,
  options: UseActionInfiniteQueryOptions<TDefinition>,
) => UseActionInfiniteQueryResult<TDefinition>;
