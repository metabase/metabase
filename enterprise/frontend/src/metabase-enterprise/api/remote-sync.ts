import { provideRemoteSyncContentTags } from "metabase/api/tags";
import type {
  CheckoutWorktreeRequest,
  CreateBranchRequest,
  CreateBranchResponse,
  CreateWorktreeRequest,
  ExportChangesRequest,
  ExportChangesResponse,
  ExportPreflightResponse,
  GetBranchesResponse,
  GetRemoteSyncChangeDiffRequest,
  HasRemoteChangesResponse,
  ImportChangesRequest,
  ImportChangesResponse,
  RemoteSyncChangeDiff,
  RemoteSyncChangesResponse,
  RemoteSyncHasSyncedContentResponse,
  RemoteSyncIsDirtyResponse,
  RemoteSyncTask,
  RemoteSyncWorktree,
  RemoteSyncWorktreeId,
  RevertRemoteSyncChangeRequest,
  RevertRemoteSyncChangeResponse,
  StashChangesRequest,
  StashChangesResponse,
  TestRemoteSyncConnectionRequest,
  TestRemoteSyncConnectionResponse,
  UpdateRemoteSyncSettingsRequest,
  UpdateRemoteSyncSettingsResponse,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import {
  invalidateEnterpriseRemoteSyncContentTags,
  invalidateTags,
  listTag,
  tag,
} from "./tags";

export const remoteSyncApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    getRemoteSyncChanges: builder.query<RemoteSyncChangesResponse, void>({
      query: () => ({
        method: "GET",
        url: "/api/ee/remote-sync/dirty",
      }),
      providesTags: () => [
        tag("remote-sync-changes"),
        ...provideRemoteSyncContentTags(),
      ],
    }),
    getRemoteSyncChangeDiff: builder.query<
      RemoteSyncChangeDiff,
      GetRemoteSyncChangeDiffRequest
    >({
      query: (params) => ({
        method: "GET",
        url: "/api/ee/remote-sync/dirty/diff",
        params,
      }),
      providesTags: () => [
        tag("remote-sync-changes"),
        ...provideRemoteSyncContentTags(),
      ],
    }),
    revertRemoteSyncChange: builder.mutation<
      RevertRemoteSyncChangeResponse,
      RevertRemoteSyncChangeRequest
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/remote-sync/dirty/revert",
        body,
      }),
      invalidatesTags: (_, error) =>
        invalidateTags(error, [
          tag("remote-sync-changes"),
          ...invalidateEnterpriseRemoteSyncContentTags(),
        ]),
    }),
    getRemoteSyncHasSyncedContent: builder.query<
      RemoteSyncHasSyncedContentResponse,
      void
    >({
      query: () => ({
        method: "GET",
        url: "/api/ee/remote-sync/has-synced-content",
      }),
      providesTags: () => [
        tag("remote-sync-changes"),
        ...provideRemoteSyncContentTags(),
      ],
    }),
    getRemoteSyncIsDirty: builder.query<RemoteSyncIsDirtyResponse, void>({
      query: () => ({
        method: "GET",
        url: "/api/ee/remote-sync/is-dirty",
      }),
      providesTags: () => [
        tag("remote-sync-changes"),
        ...provideRemoteSyncContentTags(),
      ],
    }),
    getHasRemoteChanges: builder.query<HasRemoteChangesResponse, void>({
      query: () => ({
        method: "GET",
        url: "/api/ee/remote-sync/has-remote-changes",
      }),
      providesTags: () => [tag("remote-sync-remote-changes")],
    }),
    getExportPreflight: builder.query<ExportPreflightResponse, void>({
      query: () => ({
        method: "GET",
        url: "/api/ee/remote-sync/export-preflight",
      }),
      providesTags: () => [
        tag("remote-sync-remote-changes"),
        tag("remote-sync-changes"),
        ...provideRemoteSyncContentTags(),
      ],
    }),
    getRemoteSyncCurrentTask: builder.query<RemoteSyncTask | null, void>({
      query: () => ({
        method: "GET",
        url: "/api/ee/remote-sync/current-task",
      }),
      providesTags: () => [tag("remote-sync-current-task")],
    }),
    getRemoteSyncBranches: builder.query<GetBranchesResponse, void>({
      query: () => ({
        method: "GET",
        url: "/api/ee/remote-sync/branches",
      }),
      providesTags: () => [tag("remote-sync-branches")],
    }),
    exportChanges: builder.mutation<
      ExportChangesResponse,
      ExportChangesRequest
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/remote-sync/export",
        body,
      }),
      invalidatesTags: (_, error) =>
        invalidateTags(error, [tag("remote-sync-current-task")]),
    }),
    importChanges: builder.mutation<
      ImportChangesResponse,
      ImportChangesRequest
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/remote-sync/import",
        body,
      }),
      invalidatesTags: (_, error) =>
        invalidateTags(error, [tag("remote-sync-current-task")]),
    }),
    stashChanges: builder.mutation<StashChangesResponse, StashChangesRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/remote-sync/stash",
        body,
      }),
      invalidatesTags: (_, error) =>
        invalidateTags(error, [
          tag("remote-sync-current-task"),
          tag("remote-sync-branches"),
        ]),
    }),
    updateRemoteSyncSettings: builder.mutation<
      UpdateRemoteSyncSettingsResponse,
      UpdateRemoteSyncSettingsRequest
    >({
      query: (body) => ({
        method: "PUT",
        url: "/api/ee/remote-sync/settings",
        body,
      }),
      invalidatesTags: (_, error) =>
        invalidateTags(error, [
          tag("session-properties"),
          tag("current-user"),
          listTag("remote-sync-worktree"),
          tag("remote-sync-branches"),
          tag("remote-sync-changes"),
          tag("remote-sync-current-task"),
          tag("remote-sync-remote-changes"),
          ...invalidateEnterpriseRemoteSyncContentTags(),
        ]),
    }),
    cancelRemoteSyncCurrentTask: builder.mutation<RemoteSyncTask, void>({
      query: () => ({
        method: "POST",
        url: "/api/ee/remote-sync/current-task/cancel",
      }),
      invalidatesTags: (_, error) =>
        invalidateTags(error, [tag("remote-sync-current-task")]),
    }),
    listWorktrees: builder.query<RemoteSyncWorktree[], void>({
      query: () => ({
        method: "GET",
        url: "/api/ee/remote-sync/worktree",
      }),
      providesTags: () => [listTag("remote-sync-worktree")],
    }),
    createWorktree: builder.mutation<RemoteSyncWorktree, CreateWorktreeRequest>(
      {
        query: (body) => ({
          method: "POST",
          url: "/api/ee/remote-sync/worktree",
          body,
        }),
        invalidatesTags: (_worktree, error) =>
          invalidateTags(error, [listTag("remote-sync-worktree")]),
      },
    ),
    deleteWorktree: builder.mutation<void, RemoteSyncWorktreeId>({
      query: (id) => ({
        method: "DELETE",
        url: `/api/ee/remote-sync/worktree/${id}`,
      }),
      invalidatesTags: (_result, error) =>
        invalidateTags(error, [
          listTag("remote-sync-worktree"),
          tag("current-user"),
          tag("session-properties"),
          ...invalidateEnterpriseRemoteSyncContentTags(),
        ]),
    }),
    checkoutWorktree: builder.mutation<void, CheckoutWorktreeRequest>({
      query: (body) => ({
        method: "PUT",
        url: "/api/ee/remote-sync/checkout",
        body,
      }),
      invalidatesTags: (_result, error) =>
        invalidateTags(error, [
          tag("current-user"),
          tag("session-properties"),
          tag("remote-sync-changes"),
          tag("remote-sync-current-task"),
          tag("remote-sync-remote-changes"),
          listTag("remote-sync-worktree"),
          ...invalidateEnterpriseRemoteSyncContentTags(),
        ]),
    }),
    createBranch: builder.mutation<CreateBranchResponse, CreateBranchRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/remote-sync/create-branch",
        body,
      }),
      invalidatesTags: (_response, error) =>
        invalidateTags(error, [tag("remote-sync-branches")]),
    }),
    testRemoteSyncConnection: builder.mutation<
      TestRemoteSyncConnectionResponse,
      TestRemoteSyncConnectionRequest
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/remote-sync/test-connection",
        body,
      }),
    }),
  }),
});

export const {
  useGetRemoteSyncChangesQuery,
  useGetRemoteSyncChangeDiffQuery,
  useRevertRemoteSyncChangeMutation,
  useGetRemoteSyncHasSyncedContentQuery,
  useGetRemoteSyncIsDirtyQuery,
  useLazyGetRemoteSyncIsDirtyQuery,
  useGetHasRemoteChangesQuery,
  useGetExportPreflightQuery,
  useGetRemoteSyncCurrentTaskQuery,
  useGetRemoteSyncBranchesQuery,
  useExportChangesMutation,
  useImportChangesMutation,
  useStashChangesMutation,
  useUpdateRemoteSyncSettingsMutation,
  useCancelRemoteSyncCurrentTaskMutation,
  useTestRemoteSyncConnectionMutation,
  useListWorktreesQuery,
  useCreateWorktreeMutation,
  useDeleteWorktreeMutation,
  useCheckoutWorktreeMutation,
  useCreateBranchMutation,
} = remoteSyncApi;
