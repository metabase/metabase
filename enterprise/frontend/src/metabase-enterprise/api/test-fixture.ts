import type { TestFixture, TestFixtureId } from "metabase-types/api";

import { EnterpriseApi } from "./api";
import { provideTestFixtureListTags, provideTestFixtureTags } from "./tags";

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
  }),
});

export const { useListTestFixturesQuery, useGetTestFixtureQuery } =
  testFixtureApi;
