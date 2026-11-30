import type { GroupId } from "./group";
import type { UserId } from "./user";

export type PermissionPreviewId = number;

export type StartPermissionPreviewRequest =
  | { user_id: UserId }
  | { group_id: GroupId; attributes?: Record<string, string> };

export type PermissionPreviewSession = {
  id: PermissionPreviewId;
  token: string;
  expires_at: string;
};
