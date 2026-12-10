import type { Row } from "@tanstack/react-table";
import { type MouseEvent, useCallback, useMemo, useState } from "react";
import { jt, t } from "ttag";

import { DateTime } from "metabase/common/components/DateTime";
import { ForwardRefLink } from "metabase/common/components/Link";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { MoreMenuButton } from "metabase/common/data-studio/components/MoreMenuButton";
import { useMetadataToasts } from "metabase/common/hooks";
import { useNavigate } from "metabase/router";
import type { TreeTableColumnDef } from "metabase/ui";
import {
  Button,
  Card,
  Code,
  Ellipsified,
  Group,
  Icon,
  Menu,
  Stack,
  TextInput,
  TreeTable,
  useTreeTableInstance,
} from "metabase/ui";
import type { DataTestRun, DataTestType } from "metabase-types/api";

import { trackDataTestTriggerManualRun } from "../../analytics";
import { MB_CLI_NAME } from "../../constants";
import { useCanEditDataTests } from "../../hooks/use-can-edit-data-tests";
import { getDataTestTypeDefinition } from "../../test-types";
import type {
  DataTest,
  DataTestSubjectId,
  DataTestTypeDefinition,
} from "../../types";
import { getRunErrorMessage, isFailedDataTestRunStatus } from "../../utils";
import { DataTestDeleteModal } from "../DataTestDeleteModal";

type DataTestListProps<K extends DataTestType> = {
  testType: K;
  subjectId: DataTestSubjectId;
};

/** The tests of one entity, such as a transform, with search and a menu for each. */
export function DataTestList<K extends DataTestType>({
  testType,
  subjectId,
}: DataTestListProps<K>) {
  const definition = getDataTestTypeDefinition(testType);
  const {
    data: tests,
    isLoading: isLoadingTests,
    error: testsError,
  } = definition.useListTestsQuery(subjectId);
  const { isLoading: isLoadingReadOnly, error: readOnlyError } =
    definition.useReadOnly({ subjectId, tests: tests ?? [] });
  const {
    canEdit,
    isLoading: isLoadingCanEdit,
    error: canEditError,
  } = useCanEditDataTests(testType, subjectId);

  const isLoading = isLoadingTests || isLoadingReadOnly || isLoadingCanEdit;
  const error = testsError ?? readOnlyError ?? canEditError;
  const isReady = tests !== undefined && !isLoading && error == null;

  if (!isReady) {
    return <LoadingAndErrorWrapper loading={isLoading} error={error} />;
  }

  return (
    <DataTestTable
      definition={definition}
      subjectId={subjectId}
      tests={tests}
      canEdit={canEdit}
    />
  );
}

type DataTestTableProps<T extends DataTest> = {
  definition: DataTestTypeDefinition<T>;
  subjectId: DataTestSubjectId;
  tests: T[];
  canEdit: boolean;
};

function DataTestTable<T extends DataTest>({
  definition,
  subjectId,
  tests,
  canEdit,
}: DataTestTableProps<T>) {
  const navigate = useNavigate();
  const { getTestUrl, getNewTestUrl } = definition.useTestUrls();
  const [searchQuery, setSearchQuery] = useState("");
  const [deletingTest, setDeletingTest] = useState<T>();
  const columns = useMemo(
    () => getColumns(definition, canEdit, setDeletingTest),
    [definition, canEdit],
  );

  const handleRowActivate = useCallback(
    (row: Row<T>) => {
      navigate(getTestUrl(row.original));
    },
    [getTestUrl, navigate],
  );

  const treeTableInstance = useTreeTableInstance({
    data: tests,
    columns,
    getNodeId: (test) => String(test.id),
    globalFilter: searchQuery,
    onGlobalFilterChange: setSearchQuery,
    onRowActivate: handleRowActivate,
  });

  return (
    <Stack>
      <Group gap="md" wrap="nowrap">
        <TextInput
          placeholder={t`Search...`}
          leftSection={<Icon name="search" />}
          bdrs="sm"
          flex={1}
          value={searchQuery}
          onChange={(event) => setSearchQuery(event.target.value)}
        />
        {canEdit && (
          <Button
            component={ForwardRefLink}
            to={getNewTestUrl(subjectId)}
            leftSection={<Icon name="add" />}
          >
            {t`New test`}
          </Button>
        )}
      </Group>
      <Card withBorder p={0}>
        <TreeTable
          instance={treeTableInstance}
          emptyState={
            searchQuery ? (
              <ListEmptyState label={t`No tests found`} />
            ) : (
              <ListEmptyState
                label={t`No tests yet`}
                description={
                  canEdit
                    ? jt`Create one here, or with the ${(
                        <Code key="mb">{MB_CLI_NAME}</Code>
                      )} CLI or git integration.`
                    : jt`Create tests with the ${(
                        <Code key="mb">{MB_CLI_NAME}</Code>
                      )} CLI or with git integration.`
                }
              />
            )
          }
          ariaLabel={definition.getListLabel()}
          onRowClick={handleRowActivate}
        />
      </Card>
      {deletingTest !== undefined && (
        <DataTestDeleteModal
          testType={definition.testType}
          test={deletingTest}
          opened
          onClose={() => setDeletingTest(undefined)}
        />
      )}
    </Stack>
  );
}

function getColumns<T extends DataTest>(
  definition: DataTestTypeDefinition<T>,
  canEdit: boolean,
  onDelete: (test: T) => void,
): TreeTableColumnDef<T>[] {
  return [
    {
      id: "name",
      accessorKey: "name",
      header: t`Name`,
      minWidth: 120,
      cell: ({ row }) => <Ellipsified>{row.original.name}</Ellipsified>,
    },
    {
      id: "checks",
      accessorFn: (test) => test.expectations.length,
      header: t`Checks`,
      width: 120,
      cell: ({ row }) => row.original.expectations.length,
    },
    {
      id: "last_run",
      accessorFn: (test) => test.last_run?.start_time,
      header: t`Last Run`,
      minWidth: 120,
      cell: ({ row }) =>
        row.original.last_run ? (
          <LastRunCell run={row.original.last_run} />
        ) : null,
    },
    {
      id: "actions",
      header: "",
      width: 48,
      cell: ({ row }) => (
        <DataTestMenu
          definition={definition}
          test={row.original}
          canEdit={canEdit}
          onDelete={onDelete}
        />
      ),
    },
  ];
}

function LastRunCell({ run }: { run: DataTestRun }) {
  return (
    <Ellipsified>
      {isFailedDataTestRunStatus(run.status) ? t`Failed` : t`Last run`}{" "}
      <DateTime value={run.start_time} />
    </Ellipsified>
  );
}

type DataTestMenuProps<T extends DataTest> = {
  definition: DataTestTypeDefinition<T>;
  test: T;
  canEdit: boolean;
  onDelete: (test: T) => void;
};

function DataTestMenu<T extends DataTest>({
  definition,
  test,
  canEdit,
  onDelete,
}: DataTestMenuProps<T>) {
  const { readOnly } = definition.useReadOnly({
    subjectId: definition.getSubjectId(test),
    tests: [test],
  });
  const [runTest] = definition.useRunTestMutation();
  const { getTestRunsUrl, getEditTestUrl } = definition.useTestUrls();
  const { sendErrorToast, sendSuccessToast } = useMetadataToasts();

  const handleRun = async () => {
    trackDataTestTriggerManualRun({
      testType: definition.testType,
      testId: test.id,
      triggeredFrom: "test_list",
    });
    const { data, error } = await runTest(test.id);
    if (error || data == null) {
      sendErrorToast(getRunErrorMessage(error));
    } else if (data.status === "passed") {
      sendSuccessToast(t`Test passed`);
    } else {
      sendErrorToast(t`Test failed`);
    }
  };

  const stopPropagation = (event: MouseEvent) => {
    event.stopPropagation();
  };

  return (
    <Menu>
      <Menu.Target>
        <MoreMenuButton
          aria-label={t`Test options`}
          onClick={stopPropagation}
        />
      </Menu.Target>
      <Menu.Dropdown onClick={stopPropagation}>
        {!readOnly && (
          <Menu.Item leftSection={<Icon name="play" />} onClick={handleRun}>
            {t`Run test`}
          </Menu.Item>
        )}
        <Menu.Item
          component={ForwardRefLink}
          to={getTestRunsUrl(test)}
          leftSection={<Icon name="clock" />}
        >
          {t`View runs`}
        </Menu.Item>
        {canEdit && (
          <>
            <Menu.Item
              component={ForwardRefLink}
              to={getEditTestUrl(test)}
              leftSection={<Icon name="pencil" />}
            >
              {t`Edit test`}
            </Menu.Item>
            <Menu.Item
              c="feedback-negative"
              leftSection={<Icon name="trash" />}
              onClick={() => onDelete(test)}
            >
              {t`Delete test`}
            </Menu.Item>
          </>
        )}
      </Menu.Dropdown>
    </Menu>
  );
}
