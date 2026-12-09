import type {
  DataStudioAction,
  HttpAction,
  HttpActionType,
} from "metabase-types/api";

export function isHttpActionType(type: string): type is HttpActionType {
  return type === "http_action";
}

export function isHttpAction(action: DataStudioAction): action is HttpAction {
  return isHttpActionType(action.type);
}
