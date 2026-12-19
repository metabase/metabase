import { t } from "ttag";

import { skipToken } from "metabase/api";
import * as Urls from "metabase/urls";
import {
  useGetActionTestQuery,
  useListActionTestsQuery,
  useRunActionTestMutation,
} from "metabase-enterprise/api";
import type { ActionTest, WritebackActionId } from "metabase-types/api";

import type { DataTestTypeDefinition, DataTestUrls } from "../../types";
import { useCanRunReadOnly } from "../use-can-run-read-only";

import { ActionLink } from "./ActionLink";
import { ActionTestDefinition } from "./ActionTestDefinition";

function useListActionTestsBySubjectQuery(
  actionId: WritebackActionId | typeof skipToken,
) {
  return useListActionTestsQuery(
    actionId === skipToken
      ? skipToken
      : { "action-id": actionId, "include-archived": true },
  );
}

const ACTION_TEST_URLS: DataTestUrls<ActionTest> = {
  getTestUrl: (test) =>
    Urls.dataStudioActionTest(
      { id: test.action_id, name: test.action?.name },
      test.id,
    ),
  getTestRunsUrl: (test, params) =>
    Urls.dataStudioActionTestRuns(
      { id: test.action_id, name: test.action?.name },
      test.id,
      params,
    ),
};

export const actionTestDefinition: DataTestTypeDefinition<ActionTest> = {
  useGetTestQuery: useGetActionTestQuery,
  useListTestsQuery: useListActionTestsBySubjectQuery,
  useRunTestMutation: useRunActionTestMutation,
  useReadOnly: useCanRunReadOnly,
  getSubjectId: (test) => test.action_id,
  useTestUrls: () => ACTION_TEST_URLS,
  testType: "action",
  getListLabel: () => t`Tests`,
  getRunDescription: () =>
    t`Runs the action on the test data, then checks the test tables. The run is rolled back, but SQL that a rollback can't undo can still change real data.`,
  SubjectLink: ActionLink,
  TestDefinition: ActionTestDefinition,
};
