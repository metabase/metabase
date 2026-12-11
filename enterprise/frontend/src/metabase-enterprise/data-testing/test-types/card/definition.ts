import { t } from "ttag";

import { skipToken, useGetCardQuery } from "metabase/api";
import * as Urls from "metabase/urls";
import {
  useCreateCardTestMutation,
  useDeleteCardTestMutation,
  useGetCardTestQuery,
  useListCardTestsQuery,
  useRunCardTestMutation,
  useUpdateCardTestMutation,
} from "metabase-enterprise/api";
import type { CardId, CardTest } from "metabase-types/api";

import type {
  DataTestCanEditResult,
  DataTestTypeDefinition,
  DataTestUrls,
} from "../../types";
import {
  getDataTestMutationHooks,
  getDataTestRequestWithNow,
} from "../mutations";
import { useCanRunReadOnly } from "../use-can-run-read-only";
import { useDatabaseCanEditTests } from "../use-database-can-edit-tests";

import { CardLink } from "./CardLink";
import { CardTestDefinition } from "./CardTestDefinition";

function useListCardTestsBySubjectQuery(cardId: CardId | typeof skipToken) {
  return useListCardTestsQuery(
    cardId === skipToken
      ? skipToken
      : { "card-id": cardId, "include-archived": true },
  );
}

const CARD_TEST_URLS: DataTestUrls<CardTest> = {
  getTestUrl: (test) => Urls.dataStudioMetricTest(test.card_id, test.id),
  getTestRunsUrl: (test, params) =>
    Urls.dataStudioMetricTestRuns(test.card_id, test.id, params),
  getTestListUrl: (cardId) => Urls.dataStudioMetricTestList(cardId),
  getNewTestUrl: (cardId) =>
    Urls.newDataTest(Urls.dataStudioMetricTestList(cardId)),
  getEditTestUrl: (test) =>
    Urls.dataTestEdit(Urls.dataStudioMetricTest(test.card_id, test.id)),
};

const cardTestMutations = getDataTestMutationHooks({
  useCreateMutation: useCreateCardTestMutation,
  useUpdateMutation: useUpdateCardTestMutation,
  useDeleteMutation: useDeleteCardTestMutation,
  getCreateRequest: (subjectId, values) => ({
    card_id: subjectId,
    ...getDataTestRequestWithNow(values),
  }),
  getUpdateRequest: (id, values) => ({
    id,
    ...getDataTestRequestWithNow(values),
  }),
});

function useCardCanEditTests(
  cardId: CardId | typeof skipToken,
): DataTestCanEditResult {
  const {
    data: card,
    isLoading,
    error,
  } = useGetCardQuery(cardId === skipToken ? skipToken : { id: cardId });
  return useDatabaseCanEditTests({
    databaseId: card?.database_id,
    canWriteSubject: card !== undefined && !card.archived && card.can_write,
    isLoading,
    error,
  });
}

export const cardTestDefinition: DataTestTypeDefinition<CardTest> = {
  useGetTestQuery: useGetCardTestQuery,
  useListTestsQuery: useListCardTestsBySubjectQuery,
  useRunTestMutation: useRunCardTestMutation,
  useReadOnly: useCanRunReadOnly,
  useCanEditTests: useCardCanEditTests,
  getSubjectId: (test) => test.card_id,
  useTestUrls: () => CARD_TEST_URLS,
  testType: "card",
  getListLabel: () => t`Tests`,
  getRunDescription: () =>
    t`Runs the query on the test data and checks the rows it returns. The real tables aren't touched.`,
  SubjectLink: CardLink,
  TestDefinition: CardTestDefinition,
  ...cardTestMutations,
  editor: {
    getNowDescription: () =>
      t`The query reads this as the current time, so relative dates, such as "last 30 days", count from it. Queries written in SQL, or built on a SQL question, can't use it. SQL in this test's inputs and checks reads the real current time.`,
    hasParameters: false,
    checkKinds: ["rows", "sql", "empty"],
    getInputsDescription: () =>
      t`The query reads this test data instead of the real tables.`,
    getChecksLabel: () => t`Output`,
    getChecksDescription: () =>
      t`Checks on the rows the query returns. In SQL, write {{output}} for those rows.`,
    getDefaultCheckColumns: () => [{ name: "id", cast_type: "integer" }],
    getCheckSqlPlaceholder: () => "SELECT * FROM {{output}} WHERE id IS NULL",
  },
};
