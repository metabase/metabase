import type {
  ListMeasureTestsRequest,
  MeasureTest,
  MeasureTestId,
  RunMeasureTestResponse,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import {
  idTag,
  listTag,
  provideMeasureTestListTags,
  provideMeasureTestTags,
} from "./tags";

export const measureTestApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listMeasureTests: builder.query<MeasureTest[], ListMeasureTestsRequest>({
      query: (params) => ({
        method: "GET",
        url: "/api/ee/measure-test",
        params,
      }),
      providesTags: (tests = []) => provideMeasureTestListTags(tests),
    }),
    getMeasureTest: builder.query<MeasureTest, MeasureTestId>({
      query: (id) => ({
        method: "GET",
        url: `/api/ee/measure-test/${id}`,
      }),
      providesTags: (test) => (test ? provideMeasureTestTags(test) : []),
    }),
    runMeasureTest: builder.mutation<RunMeasureTestResponse, MeasureTestId>({
      query: (id) => ({
        method: "POST",
        url: `/api/ee/measure-test/${id}/run`,
      }),
      invalidatesTags: (_, _error, id) => [
        listTag("measure-test"),
        idTag("measure-test", id),
        listTag("data-test-run"),
      ],
    }),
  }),
});

export const {
  useListMeasureTestsQuery,
  useGetMeasureTestQuery,
  useRunMeasureTestMutation,
} = measureTestApi;
