import { t } from "ttag";

import { skipToken, useGetActionQuery } from "metabase/api";
import {
  hasActionsEnabled,
  hasNativeWritePermissions,
} from "metabase/common/utils/database";
import { modelIconMap } from "metabase/common/utils/icon";
import { useActionDatabase } from "metabase/data-studio/actions/hooks/use-action-database";
import * as Urls from "metabase/urls";
import {
  useGetActionTestQuery,
  useListActionTestsQuery,
  useRunActionTestMutation,
} from "metabase-enterprise/api";
import type { ActionTest, WritebackActionId } from "metabase-types/api";

import type {
  DataTestQueryResult,
  DataTestReadOnlyResult,
  DataTestTypeDefinition,
  DataTestUrls,
} from "../../types";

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

function useActionReadOnly({
  subjectId: actionId,
}: {
  subjectId: WritebackActionId | typeof skipToken;
}): DataTestReadOnlyResult {
  const {
    data: action,
    isLoading: isLoadingAction,
    error: actionError,
  } = useGetActionQuery(actionId === skipToken ? skipToken : { id: actionId });
  const {
    database,
    isLoading: isLoadingDatabases,
    error: databasesError,
  } = useActionDatabase(action);

  return {
    readOnly:
      action?.type !== "query" ||
      action.archived ||
      database === undefined ||
      !hasNativeWritePermissions(database) ||
      !hasActionsEnabled(database),
    isLoading: isLoadingAction || isLoadingDatabases,
    error: actionError ?? databasesError,
  };
}

const ACTION_TEST_URLS: DataTestUrls<ActionTest> = {
  getTestUrl: (test) => Urls.dataStudioActionTest(test.action_id, test.id),
  getTestRunsUrl: (test, params) =>
    Urls.dataStudioActionTestRuns(test.action_id, test.id, params),
};

const ACTION_TEST_URL_RESULT: DataTestQueryResult<
  (test: ActionTest) => string
> = { data: ACTION_TEST_URLS.getTestUrl, isLoading: false };

function useListAllActionTestsQuery() {
  return useListActionTestsQuery({ "include-archived": true });
}

function useActionName(test: ActionTest) {
  return useGetActionQuery({ id: test.action_id }).data?.name;
}

export const actionTestDefinition: DataTestTypeDefinition<ActionTest> = {
  useGetTestQuery: useGetActionTestQuery,
  useListTestsQuery: useListActionTestsBySubjectQuery,
  useRunTestMutation: useRunActionTestMutation,
  useReadOnly: useActionReadOnly,
  getSubjectId: (test) => test.action_id,
  useTestUrls: () => ACTION_TEST_URLS,
  useListAllTestsQuery: useListAllActionTestsQuery,
  useTestUrlOutsideSubject: () => ACTION_TEST_URL_RESULT,
  useSubjectName: useActionName,
  testType: "action",
  icon: modelIconMap.action,
  getTypeLabel: () => t`Action test`,
  getListLabel: () => t`Tests`,
  getRunDescription: () =>
    t`Runs the action on the test data, then checks the test tables. The run is rolled back, but SQL that a rollback can't undo can still change real data.`,
  SubjectLink: ActionLink,
  TestDefinition: ActionTestDefinition,
};
