import { useActionInfiniteQuery } from "../use-action-infinite-query";

// The data app schema's entries for HTTP actions, as the schema generator writes them.
const LINEAR_PROJECTS = {
  type: "http-action",
  entityId: "linearProjects0000001",
  name: "linearProjects",
  parameters: {
    first: { type: "integer", jsType: "number", required: true },
    after: { type: "string", jsType: "string" },
  },
  result: {
    end_cursor: { type: "string", jsType: "string" },
    has_next_page: { type: "boolean", jsType: "boolean" },
  },
  cache: { ttlSeconds: 300 },
} as const;

const REQUEST_DISCOUNT = {
  type: "http-action",
  entityId: "requestDiscount000001",
  name: "requestDiscount",
  parameters: {
    deal_id: { type: "integer", jsType: "number", required: true },
  },
  result: {},
} as const;

export function useTypedPages() {
  const {
    pages,
    hasNextPage,
    fetchNextPage,
    isLoading,
    isFetching,
    error,
    fetchedAt,
    refetch,
  } = useActionInfiniteQuery(LINEAR_PROJECTS, {
    params: { first: 50 },
    getNextParams: (lastPage, allPages) => {
      const cursor: string | undefined = lastPage.end_cursor;
      const count: number = allPages.length;

      return lastPage.has_next_page === true && count < 10
        ? { first: 50, after: cursor }
        : null;
    },
  });

  const endCursors: (string | undefined)[] = pages.map(
    (page) => page.end_cursor,
  );
  const more: boolean = hasNextPage;
  const loaded: Promise<void> = fetchNextPage();
  const loading: boolean = isLoading || isFetching;
  const errorCode: string | undefined = error?.data.errorCode;
  const retryAfter: number | undefined = error?.retryAfter;
  const asOf: Date | null = fetchedAt;
  const done: Promise<void> = refetch({ fresh: true });

  // @ts-expect-error a `string` field is not a number
  const endCursorAsNumber: number | undefined = pages[0]?.end_cursor;
  // @ts-expect-error a page has only the declared fields
  void pages[0]?.missing;

  return [
    endCursors,
    more,
    loaded,
    loading,
    errorCode,
    retryAfter,
    asOf,
    done,
    endCursorAsNumber,
  ];
}

export function useEndWithUndefined() {
  return useActionInfiniteQuery(LINEAR_PROJECTS, {
    params: { first: 50 },
    getNextParams: (lastPage) =>
      lastPage.has_next_page === true
        ? { first: 50, after: lastPage.end_cursor }
        : undefined,
  });
}

export function useTypedParams() {
  useActionInfiniteQuery(LINEAR_PROJECTS, {
    // @ts-expect-error `first` is required
    params: { after: "c-1" },
    getNextParams: () => null,
  });
  useActionInfiniteQuery(LINEAR_PROJECTS, {
    // @ts-expect-error a key is a parameter's slug
    params: { first: 50, cursor: "c-1" },
    getNextParams: () => null,
  });
  useActionInfiniteQuery(LINEAR_PROJECTS, {
    params: { first: 50 },
    // @ts-expect-error the next page's parameters are the action's, so `first` is still required
    getNextParams: (lastPage) => ({ after: lastPage.end_cursor }),
  });
  useActionInfiniteQuery(LINEAR_PROJECTS, {
    params: { first: 50 },
    // @ts-expect-error an `integer` parameter is a number
    getNextParams: () => ({ first: "50" }),
  });
}

export function useEnabledOption(enabled: boolean) {
  useActionInfiniteQuery(LINEAR_PROJECTS, {
    params: { first: 50 },
    getNextParams: () => null,
    // @ts-expect-error `enabled` is a boolean
    enabled: "yes",
  });

  return useActionInfiniteQuery(LINEAR_PROJECTS, {
    params: { first: 50 },
    getNextParams: () => null,
    enabled,
  });
}

export function useFetchAllPagesOption() {
  useActionInfiniteQuery(LINEAR_PROJECTS, {
    params: { first: 50 },
    getNextParams: () => null,
    fetchAllPages: true,
  });
  useActionInfiniteQuery(LINEAR_PROJECTS, {
    params: { first: 50 },
    getNextParams: () => null,
    fetchAllPages: { pageLimit: 5 },
  });
  useActionInfiniteQuery(LINEAR_PROJECTS, {
    params: { first: 50 },
    getNextParams: () => null,
    // @ts-expect-error `fetchAllPages` is a boolean or `{ pageLimit }`
    fetchAllPages: 3,
  });
  useActionInfiniteQuery(LINEAR_PROJECTS, {
    params: { first: 50 },
    getNextParams: () => null,
    // @ts-expect-error the page limit is `pageLimit`
    fetchAllPages: { maxPages: 5 },
  });
}

export function useUncachedPages() {
  // @ts-expect-error a read takes only a schema entry with a cache; `useAction` runs the others
  return useActionInfiniteQuery(REQUEST_DISCOUNT, {
    params: { deal_id: 1 },
    getNextParams: () => null,
  });
}
