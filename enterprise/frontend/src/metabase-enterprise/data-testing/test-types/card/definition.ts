import { t } from "ttag";

import { skipToken, useGetCardQuery } from "metabase/api";
import { modelIconMap } from "metabase/common/utils/icon";
import * as Urls from "metabase/urls";
import {
  useGetCardTestQuery,
  useListCardTestsQuery,
  useRunCardTestMutation,
} from "metabase-enterprise/api";
import type { CardId, CardTest } from "metabase-types/api";

import type {
  DataTestQueryResult,
  DataTestTypeDefinition,
  DataTestUrls,
} from "../../types";
import { useCanRunReadOnly } from "../use-can-run-read-only";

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
};

const CARD_TEST_URL_RESULT: DataTestQueryResult<(test: CardTest) => string> = {
  data: CARD_TEST_URLS.getTestUrl,
  isLoading: false,
};

function useListAllCardTestsQuery() {
  return useListCardTestsQuery({ "include-archived": true });
}

function useCardName(test: CardTest) {
  return useGetCardQuery({ id: test.card_id }).data?.name;
}

export const cardTestDefinition: DataTestTypeDefinition<CardTest> = {
  useGetTestQuery: useGetCardTestQuery,
  useListTestsQuery: useListCardTestsBySubjectQuery,
  useRunTestMutation: useRunCardTestMutation,
  useReadOnly: useCanRunReadOnly,
  getSubjectId: (test) => test.card_id,
  useTestUrls: () => CARD_TEST_URLS,
  useListAllTestsQuery: useListAllCardTestsQuery,
  useTestUrlOutsideSubject: () => CARD_TEST_URL_RESULT,
  useSubjectName: useCardName,
  testType: "card",
  icon: modelIconMap.metric,
  getTypeLabel: () => t`Metric test`,
  getListLabel: () => t`Tests`,
  getRunDescription: () =>
    t`Runs the query on the test data and checks the rows it returns. The real tables aren't touched.`,
  SubjectLink: CardLink,
  TestDefinition: CardTestDefinition,
};
