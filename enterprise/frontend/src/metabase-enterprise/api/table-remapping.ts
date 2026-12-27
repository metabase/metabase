import type {
  CreateTableRemappingRequest,
  TableRemapping,
  TableRemappingId,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import { invalidateTags, listTag } from "./tags";

export const tableRemappingApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listTableRemappings: builder.query<TableRemapping[], void>({
      query: () => ({
        method: "GET",
        url: "/api/ee/table-remapping",
      }),
      providesTags: () => [listTag("table-remapping")],
    }),
    createTableRemapping: builder.mutation<
      TableRemapping,
      CreateTableRemappingRequest
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/table-remapping",
        body,
      }),
      invalidatesTags: (_remapping, error) =>
        invalidateTags(error, [listTag("table-remapping")]),
    }),
    deleteTableRemapping: builder.mutation<void, TableRemappingId>({
      query: (id) => ({
        method: "DELETE",
        url: `/api/ee/table-remapping/${id}`,
      }),
      invalidatesTags: (_result, error) =>
        invalidateTags(error, [listTag("table-remapping")]),
    }),
  }),
});

export const {
  useListTableRemappingsQuery,
  useCreateTableRemappingMutation,
  useDeleteTableRemappingMutation,
} = tableRemappingApi;
