import type {
  PermissionPreviewId,
  PermissionPreviewSession,
  StartPermissionPreviewRequest,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";

const SESSION_URL = "/api/ee/permission_debug/preview/session";

export function getPermissionPreviewSessionUrl(id: PermissionPreviewId) {
  return `${SESSION_URL}/${id}`;
}

export const permissionPreviewApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    startPermissionPreview: builder.mutation<
      PermissionPreviewSession,
      StartPermissionPreviewRequest
    >({
      query: (body) => ({
        method: "POST",
        url: SESSION_URL,
        body,
      }),
    }),
    endPermissionPreview: builder.mutation<void, PermissionPreviewId>({
      query: (id) => ({
        method: "DELETE",
        url: getPermissionPreviewSessionUrl(id),
      }),
    }),
  }),
});

export const {
  useStartPermissionPreviewMutation,
  useEndPermissionPreviewMutation,
} = permissionPreviewApi;
