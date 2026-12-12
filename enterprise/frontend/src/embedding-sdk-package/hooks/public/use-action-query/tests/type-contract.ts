import {
  LINEAR_PROJECTS,
  REQUEST_DISCOUNT,
  // eslint-disable-next-line metabase/no-external-references-for-sdk-package-code -- the test fixtures the specs share
} from "embedding-sdk-bundle/test/mocks/http-action";

import { useActionQuery } from "../use-action-query";

export function useTypedRead() {
  const { data } = useActionQuery(LINEAR_PROJECTS, { first: 50 });
  // @ts-expect-error a `string` field is not a number
  const endCursor: number | undefined = data?.end_cursor;
  // @ts-expect-error the result has only the declared fields
  void data?.missing;
  // @ts-expect-error the server answers whether the viewer can read it
  void useActionQuery(LINEAR_PROJECTS, { first: 50 }).canExecute;

  return endCursor;
}

// A definition doesn't show its service's cache, so the server refuses a read of an action that keeps no result.
export function useReadOfAnyDefinition() {
  // @ts-expect-error `deal_id` is required
  useActionQuery(REQUEST_DISCOUNT, {});
  // @ts-expect-error a hidden parameter's value is fixed
  useActionQuery(REQUEST_DISCOUNT, { deal_id: 1, source: "app" });

  return useActionQuery(REQUEST_DISCOUNT, { deal_id: 1 });
}
