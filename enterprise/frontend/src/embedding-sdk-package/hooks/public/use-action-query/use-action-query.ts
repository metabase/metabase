import { useHttpActionPages } from "../use-action-infinite-query/use-action-infinite-query";
import type { HttpActionParameters } from "../use-action/types";

import type {
  CachedHttpActionDefinition,
  UseActionQuery,
  UseActionQueryOptions,
  UseActionQueryResult,
} from "./types";

const NO_NEXT_PAGE = () => null;

/**
 * Reads an HTTP action that caches, on mount and whenever its parameters
 * change. Every reader of the same action and parameters in this app session
 * shows one result, which is served again while it is fresh, and equal reads
 * join the one in flight.
 *
 * @function
 * @category useActionQuery
 */
const useActionQueryImpl = <TDefinition extends CachedHttpActionDefinition>(
  definition: TDefinition,
  parameters: HttpActionParameters<TDefinition["parameters"]>,
  { enabled = true }: UseActionQueryOptions = {},
): UseActionQueryResult<TDefinition> => {
  const { pages, error, isLoading, isFetching, fetchedAt, refetch } =
    useHttpActionPages(definition, {
      params: parameters,
      getNextParams: NO_NEXT_PAGE,
      enabled,
      hookName: "useActionQuery",
    });

  return {
    data: pages[0] ?? null,
    error,
    isLoading,
    isFetching,
    fetchedAt,
    refetch,
  };
};

/** @notExported UseActionQuery */
export const useActionQuery: UseActionQuery = useActionQueryImpl;
