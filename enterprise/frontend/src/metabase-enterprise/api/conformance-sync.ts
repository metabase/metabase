import type {
  ConformanceDeclaration,
  ConformanceDeclarationId,
  ConformanceDeclarationPreview,
  ConformanceGroup,
  ConformanceGroupDetails,
  ConformanceGroupId,
  CreateConformanceDeclarationRequest,
  DatabaseId,
  ListDatabaseConformanceGroupsResponse,
  PreviewConformanceDeclarationRequest,
  UpdateConformanceCloseRuleRequest,
  UpdateConformanceDeclarationRequest,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import { idTag, invalidateTags, listTag, tag } from "./tags";

/**
 * A change of a declaration makes sync group the tables of the database again at once, so the groups, the tables
 * (their group) and the declarations all change.
 */
const getDeclarationChangeTags = (id?: ConformanceDeclarationId) => [
  listTag("conformance-declaration"),
  ...(id != null ? [idTag("conformance-declaration", id)] : []),
  tag("conformance-group"),
  tag("table"),
];

export const conformanceSyncApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listDatabaseConformanceGroups: builder.query<
      ListDatabaseConformanceGroupsResponse,
      DatabaseId
    >({
      query: (databaseId) => ({
        method: "GET",
        url: `/api/ee/conformance-sync/database/${databaseId}/groups`,
      }),
      providesTags: (_response, _error, databaseId) => [
        idTag("database", databaseId),
        listTag("conformance-group"),
      ],
    }),
    getConformanceGroup: builder.query<
      ConformanceGroupDetails,
      ConformanceGroupId
    >({
      query: (groupId) => ({
        method: "GET",
        url: `/api/ee/conformance-sync/group/${groupId}`,
      }),
      providesTags: (response, _error, groupId) => [
        idTag("conformance-group", groupId),
        listTag("table"),
        ...(response?.tables ?? []).map((table) => idTag("table", table.id)),
      ],
    }),
    updateConformanceCloseRule: builder.mutation<
      ConformanceGroup,
      UpdateConformanceCloseRuleRequest
    >({
      query: ({ groupId, ...body }) => ({
        method: "PUT",
        url: `/api/ee/conformance-sync/group/${groupId}/close-rule`,
        body,
      }),
      invalidatesTags: (_response, error, { groupId }) =>
        invalidateTags(error, [
          idTag("conformance-group", groupId),
          listTag("conformance-group"),
        ]),
    }),
    listConformanceDeclarations: builder.query<
      ConformanceDeclaration[],
      DatabaseId
    >({
      query: (databaseId) => ({
        method: "GET",
        url: "/api/ee/conformance-sync/declaration",
        params: { "db-id": databaseId },
      }),
      providesTags: (response = []) => [
        listTag("conformance-declaration"),
        ...response.map((declaration) =>
          idTag("conformance-declaration", declaration.id),
        ),
      ],
    }),
    getConformanceDeclaration: builder.query<
      ConformanceDeclaration,
      ConformanceDeclarationId
    >({
      query: (id) => ({
        method: "GET",
        url: `/api/ee/conformance-sync/declaration/${id}`,
      }),
      providesTags: (_response, _error, id) => [
        idTag("conformance-declaration", id),
      ],
    }),
    /** A POST that writes nothing, so a query: the form keeps the answer for each set of members and pattern. */
    previewConformanceDeclaration: builder.query<
      ConformanceDeclarationPreview,
      PreviewConformanceDeclarationRequest
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/conformance-sync/declaration/preview",
        body,
      }),
      providesTags: () => [listTag("conformance-declaration")],
    }),
    createConformanceDeclaration: builder.mutation<
      ConformanceDeclaration,
      CreateConformanceDeclarationRequest
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/conformance-sync/declaration",
        body,
      }),
      invalidatesTags: (_response, error) =>
        invalidateTags(error, getDeclarationChangeTags()),
    }),
    updateConformanceDeclaration: builder.mutation<
      ConformanceDeclaration,
      UpdateConformanceDeclarationRequest
    >({
      query: ({ id, ...body }) => ({
        method: "PUT",
        url: `/api/ee/conformance-sync/declaration/${id}`,
        body,
      }),
      invalidatesTags: (_response, error, { id }) =>
        invalidateTags(error, getDeclarationChangeTags(id)),
    }),
    deleteConformanceDeclaration: builder.mutation<
      void,
      ConformanceDeclarationId
    >({
      query: (id) => ({
        method: "DELETE",
        url: `/api/ee/conformance-sync/declaration/${id}`,
      }),
      invalidatesTags: (_response, error, id) =>
        invalidateTags(error, getDeclarationChangeTags(id)),
    }),
  }),
});

export const {
  useListDatabaseConformanceGroupsQuery,
  useGetConformanceGroupQuery,
  useLazyGetConformanceGroupQuery,
  useUpdateConformanceCloseRuleMutation,
  useListConformanceDeclarationsQuery,
  useGetConformanceDeclarationQuery,
  usePreviewConformanceDeclarationQuery,
  useCreateConformanceDeclarationMutation,
  useUpdateConformanceDeclarationMutation,
  useDeleteConformanceDeclarationMutation,
} = conformanceSyncApi;
