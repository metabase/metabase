import {
  LINEAR_PROJECTS,
  REQUEST_DISCOUNT,
  // eslint-disable-next-line metabase/no-external-references-for-sdk-package-code -- the test fixtures the specs share
} from "embedding-sdk-bundle/test/mocks/http-action";

import { useActionInfiniteQuery } from "../use-action-infinite-query";

export function useTypedPages() {
  const { pages } = useActionInfiniteQuery(LINEAR_PROJECTS, {
    params: { first: 50 },
    getNextParams: (lastPage, allPages) => {
      const cursor: string | undefined = lastPage.end_cursor;
      const count: number = allPages.length;
      // @ts-expect-error a page has only the declared fields
      void lastPage.missing;

      return lastPage.has_next_page === true && count < 10
        ? { first: 50, after: cursor }
        : null;
    },
  });
  // @ts-expect-error a `string` field is not a number
  const endCursor: number | undefined = pages[0]?.end_cursor;
  // @ts-expect-error a page has only the declared fields
  void pages[0]?.missing;

  return endCursor;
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

export function useTypedNextParamsResult() {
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
