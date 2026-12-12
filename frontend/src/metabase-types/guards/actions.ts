import type {
  DataActionListItem,
  HttpActionListItem,
  HttpActionType,
} from "metabase-types/api";

export function isHttpActionType(type: string): type is HttpActionType {
  return type === "http_action";
}

export function isHttpAction<A extends DataActionListItem>(
  action: A,
): action is Extract<A, { type: HttpActionListItem["type"] }> {
  return action.type === "http_action";
}
