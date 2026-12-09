import type { RefetchActionQueryOptions } from "../use-action-query/types";
import type {
  ActionExecuteError,
  HttpActionDefinition,
  HttpActionParameters,
  HttpActionResult,
} from "../use-action/types";

/**
 * @category useActionInfiniteQuery
 */
export type UseActionInfiniteQueryOptions<
  TDefinition extends HttpActionDefinition,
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
};

/**
 * @interface
 * @expand
 * @category useActionInfiniteQuery
 */
export type UseActionInfiniteQueryResult<
  TDefinition extends HttpActionDefinition,
> = {
  /** Each page's result, in order. */
  pages: HttpActionResult<TDefinition>[];
  /** `true` when `getNextParams` gives parameters for a page after `pages`. */
  hasNextPage: boolean;
  /**
   * Reads the next page. While it loads, another call joins it, and after it
   * failed, a call reads it again. It does nothing without a next page, or
   * while `refetch` reads the pages again.
   */
  fetchNextPage: () => Promise<void>;
  /** `true` while the viewer can run the action, and neither the first page nor an error has arrived. */
  isLoading: boolean;
  /** `true` while the list reads a page, or while `refetch` runs. */
  isFetching: boolean;
  /**
   * The error of the list's last read, or `null` once a read succeeds.
   * `pages` keeps what it held before that read.
   */
  error: ActionExecuteError | null;
  /**
   * When the upstream answered with the oldest of `pages`. The server reuses
   * results, so a later page can be older than one read before it, and an
   * item that moved between pages can show twice, or not at all, until the
   * TTL ends.
   */
  fetchedAt: Date | null;
  /**
   * Reads every page again, in order and without the results kept in this
   * app session, each with the parameters `getNextParams` gives for the page
   * read before it, until a page has no next page. When a page fails, the list
   * keeps the pages it had before, with the error. The server may still answer
   * with the results it stored, unless `fresh` is set.
   */
  refetch: (options?: RefetchActionQueryOptions) => Promise<void>;
};

/**
 * A data app's `useActionInfiniteQuery`: an HTTP action's definition, the
 * first page's parameters, and how to get the next page's. The server refuses
 * to read an action whose result it keeps no cache of.
 */
export type UseActionInfiniteQuery = <TDefinition extends HttpActionDefinition>(
  action: TDefinition,
  options: UseActionInfiniteQueryOptions<TDefinition>,
) => UseActionInfiniteQueryResult<TDefinition>;
