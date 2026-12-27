import type {
  TransformTableRemapping,
  TransformTableRemappingId,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import { invalidateTags, listTag } from "./tags";

export const transformTableRemappingApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listTransformTableRemappings: builder.query<
      TransformTableRemapping[],
      void
    >({
      query: () => ({
        method: "GET",
        url: "/api/ee/transform-table-remapping",
      }),
      providesTags: () => [listTag("transform-table-remapping")],
    }),
    deleteTransformTableRemapping: builder.mutation<
      void,
      TransformTableRemappingId
    >({
      query: (id) => ({
        method: "DELETE",
        url: `/api/ee/transform-table-remapping/${id}`,
      }),
      invalidatesTags: (_result, error) =>
        invalidateTags(error, [listTag("transform-table-remapping")]),
    }),
  }),
});

export const {
  useListTransformTableRemappingsQuery,
  useDeleteTransformTableRemappingMutation,
} = transformTableRemappingApi;
