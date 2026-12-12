import type {
  DataActionListItem,
  HttpActionListItem,
} from "metabase-types/api";

export function isHttpAction<A extends DataActionListItem>(
  action: A,
): action is Extract<A, { type: HttpActionListItem["type"] }> {
  return action.type === "http_action";
}
