import type {
  TestFixture,
  TestFixtureId,
  TestFixtureTests,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import {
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
  }),
});

export const {
  useListTestFixturesQuery,
  useGetTestFixtureQuery,
  useListTestFixtureTestsQuery,
} = testFixtureApi;
