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

  return endCursor;
}

export function useUncachedRead() {
  // @ts-expect-error a read takes only a schema entry with a cache; `useAction` runs the others
  return useActionQuery(REQUEST_DISCOUNT, { deal_id: 1 });
}

const TAG_ISSUES = {
  type: "http-action",
  entityId: "tagIssues000000000001",
  name: "tagIssues",
  parameters: {
    ids: {
      type: "list",
      items: { type: "integer", jsType: "number" },
      required: true,
    },
    kinds: {
      type: "list",
      items: { type: "enum", jsType: "string", values: ["bug", "task"] },
    },
  },
  result: {},
  cache: { ttlSeconds: 60 },
} as const;

export function useTypedListParameters() {
  const kinds = ["bug"] as const;

  useActionQuery(TAG_ISSUES, { ids: [1, 2], kinds: ["bug"] });
  useActionQuery(TAG_ISSUES, { ids: [], kinds });
  // @ts-expect-error a list of integers holds numbers
  useActionQuery(TAG_ISSUES, { ids: [1, "x"] });
  // @ts-expect-error a list parameter is a list, not a single value
  useActionQuery(TAG_ISSUES, { ids: 1 });
  // @ts-expect-error a list of enum values holds only those values
  useActionQuery(TAG_ISSUES, { ids: [1], kinds: ["story"] });
  // @ts-expect-error `ids` is required
  useActionQuery(TAG_ISSUES, { kinds: ["bug"] });
}
