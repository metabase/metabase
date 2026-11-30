import type { UserId } from "./user";

export type PermissionPreviewId = number;

export type StartPermissionPreviewRequest = { user_id: UserId };

export type PermissionPreviewSession = {
  id: PermissionPreviewId;
  token: string;
  expires_at: string;
};
