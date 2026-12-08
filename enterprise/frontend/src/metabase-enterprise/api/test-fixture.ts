import type { TestFixture } from "metabase-types/api";

import { EnterpriseApi } from "./api";
import { provideTestFixtureListTags } from "./tags";

export const testFixtureApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listTestFixtures: builder.query<TestFixture[], void>({
      query: () => ({
        method: "GET",
        url: "/api/ee/test-fixture",
      }),
      providesTags: (fixtures = []) => provideTestFixtureListTags(fixtures),
    }),
  }),
});

export const { useListTestFixturesQuery } = testFixtureApi;
