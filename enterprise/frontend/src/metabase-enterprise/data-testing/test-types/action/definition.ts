import { t } from "ttag";

import { skipToken, useGetActionQuery } from "metabase/api";
import {
  hasActionsEnabled,
  hasNativeWritePermissions,
} from "metabase/common/utils/database";
import { useActionDatabase } from "metabase/data-studio/actions/hooks/use-action-database";
import * as Urls from "metabase/urls";
import {
  useCreateActionTestMutation,
  useDeleteActionTestMutation,
  useGetActionTestQuery,
  useListActionTestsQuery,
  useRunActionTestMutation,
  useUpdateActionTestMutation,
} from "metabase-enterprise/api";
import type { ActionTest, WritebackActionId } from "metabase-types/api";

import type {
  DataTestCanEditResult,
  DataTestReadOnlyResult,
  DataTestTypeDefinition,
  DataTestUrls,
} from "../../types";
import { getDataTestMutationHooks, getDataTestRequest } from "../mutations";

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
  getTestListUrl: (actionId) => Urls.dataStudioActionTestList(actionId),
  getNewTestUrl: (actionId) =>
    Urls.newDataTest(Urls.dataStudioActionTestList(actionId)),
  getEditTestUrl: (test) =>
    Urls.dataTestEdit(Urls.dataStudioActionTest(test.action_id, test.id)),
};

const actionTestMutations = getDataTestMutationHooks({
  useCreateMutation: useCreateActionTestMutation,
  useUpdateMutation: useUpdateActionTestMutation,
  useDeleteMutation: useDeleteActionTestMutation,
  getCreateRequest: (subjectId, values) => ({
    action_id: subjectId,
    ...getDataTestRequest(values),
    parameters: values.parameters ?? null,
  }),
  getUpdateRequest: (id, values) => ({
    id,
    ...getDataTestRequest(values),
    parameters: values.parameters ?? null,
  }),
});

function useActionCanEditTests(
  actionId: WritebackActionId | typeof skipToken,
): DataTestCanEditResult {
  const { data: action } = useGetActionQuery(
    actionId === skipToken ? skipToken : { id: actionId },
  );
  const { readOnly, isLoading, error } = useActionReadOnly({
    subjectId: actionId,
  });
  return { canEdit: !readOnly && action?.can_write === true, isLoading, error };
}

export const actionTestDefinition: DataTestTypeDefinition<ActionTest> = {
  useGetTestQuery: useGetActionTestQuery,
  useListTestsQuery: useListActionTestsBySubjectQuery,
  useRunTestMutation: useRunActionTestMutation,
  useReadOnly: useActionReadOnly,
  useCanEditTests: useActionCanEditTests,
  getSubjectId: (test) => test.action_id,
  useTestUrls: () => ACTION_TEST_URLS,
  testType: "action",
  getListLabel: () => t`Tests`,
  getRunDescription: () =>
    t`Runs the action on the test data, then checks the test tables. The run is rolled back, but SQL that a rollback can't undo can still change real data.`,
  SubjectLink: ActionLink,
  TestDefinition: ActionTestDefinition,
  ...actionTestMutations,
  editor: {
    getNowDescription: null,
    hasParameters: true,
    checkKinds: ["empty"],
    getInputsDescription: () =>
      t`The action's SQL reads and writes this test data in place of the tables it names.`,
    getChecksLabel: () => t`Checks`,
    getChecksDescription: () =>
      t`Queries on the tables after the action runs. Each must return no rows. Name the tables as the action's SQL names them.`,
    getDefaultCheckColumns: () => [],
    getCheckSqlPlaceholder: () => "SELECT * FROM orders WHERE status IS NULL",
  },
};
