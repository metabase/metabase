import {
  LINEAR_PROJECTS,
  REQUEST_DISCOUNT,
} from "../../use-action/tests/fixtures";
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
