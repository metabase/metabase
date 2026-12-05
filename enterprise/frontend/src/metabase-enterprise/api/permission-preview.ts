import { provideUserListTags } from "metabase/api/tags";
import type {
  ListPreviewableUsersRequest,
  ListUsersResponse,
  PermissionDebugAnswer,
  PermissionDebugRequest,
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
    listPreviewableUsers: builder.query<
      ListUsersResponse,
      ListPreviewableUsersRequest
    >({
      query: (params) => ({
        method: "GET",
        url: "/api/ee/permission_debug/preview/users",
        params,
      }),
      providesTags: (response) =>
        response ? provideUserListTags(response.data) : [],
    }),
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
    getPermissionDebug: builder.query<
      PermissionDebugAnswer,
      PermissionDebugRequest
    >({
      query: (params) => ({
        method: "GET",
        url: "/api/ee/permission_debug",
        params,
      }),
      // Permissions change elsewhere, so an explanation is never reused
      keepUnusedDataFor: 0,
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
  useListPreviewableUsersQuery,
  useGetPermissionDebugQuery,
  useStartPermissionPreviewMutation,
  useEndPermissionPreviewMutation,
} = permissionPreviewApi;
