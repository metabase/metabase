import type { TableRemapping, TableRemappingId } from "metabase-types/api";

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

export const { useListTableRemappingsQuery, useDeleteTableRemappingMutation } =
  tableRemappingApi;
