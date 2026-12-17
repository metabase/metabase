import { handleQueryFulfilled } from "metabase/api/utils/lifecycle";
import type {
  CreateTestFixtureRequest,
  TestFixture,
  TestFixtureId,
  TestFixtureTests,
  UpdateTestFixtureRequest,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import {
  idTag,
  invalidateTags,
  listTag,
  provideTestFixtureListTags,
  provideTestFixtureTags,
  provideTestFixtureTestsTags,
} from "./tags";

export const testFixtureApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listTestFixtures: builder.query<TestFixture[], void>({
      query: () => ({
        method: "GET",
        url: "/api/ee/test-fixture",
      }),
      providesTags: (fixtures = []) => provideTestFixtureListTags(fixtures),
    }),
    getTestFixture: builder.query<TestFixture, TestFixtureId>({
      query: (id) => ({
        method: "GET",
        url: `/api/ee/test-fixture/${id}`,
      }),
      providesTags: (fixture) =>
        fixture ? provideTestFixtureTags(fixture) : [],
    }),
    listTestFixtureTests: builder.query<TestFixtureTests, TestFixtureId>({
      query: (id) => ({
        method: "GET",
        url: `/api/ee/test-fixture/${id}/tests`,
      }),
      providesTags: (_tests, _error, id) => provideTestFixtureTestsTags(id),
    }),
    createTestFixture: builder.mutation<TestFixture, CreateTestFixtureRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/test-fixture",
        body,
      }),
      invalidatesTags: (_, error) =>
        invalidateTags(error, [listTag("test-fixture")]),
    }),
    updateTestFixture: builder.mutation<TestFixture, UpdateTestFixtureRequest>({
      query: ({ id, ...body }) => ({
        method: "PUT",
        url: `/api/ee/test-fixture/${id}`,
        body,
      }),
      invalidatesTags: (_, error, { id }) =>
        invalidateTags(error, [
          listTag("test-fixture"),
          idTag("test-fixture", id),
        ]),
      onQueryStarted: (_props, { dispatch, queryFulfilled }) =>
        handleQueryFulfilled(queryFulfilled, (fixture) =>
          dispatch(
            testFixtureApi.util.upsertQueryData(
              "getTestFixture",
              fixture.id,
              fixture,
            ),
          ),
        ),
    }),
    deleteTestFixture: builder.mutation<void, TestFixtureId>({
      query: (id) => ({
        method: "DELETE",
        url: `/api/ee/test-fixture/${id}`,
      }),
      invalidatesTags: (_, error, id) =>
        invalidateTags(error, [
          listTag("test-fixture"),
          idTag("test-fixture", id),
        ]),
    }),
  }),
});

export const {
  useListTestFixturesQuery,
  useGetTestFixtureQuery,
  useListTestFixtureTestsQuery,
  useCreateTestFixtureMutation,
  useUpdateTestFixtureMutation,
  useDeleteTestFixtureMutation,
} = testFixtureApi;
