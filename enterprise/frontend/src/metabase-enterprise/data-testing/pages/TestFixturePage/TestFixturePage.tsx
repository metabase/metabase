import { useDisclosure } from "@mantine/hooks";
import { type ReactNode, useMemo, useState } from "react";
import { t } from "ttag";

import { skipToken } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { Link } from "metabase/common/components/Link";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { MoreMenuButton } from "metabase/common/data-studio/components/MoreMenuButton";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeader,
  PaneHeaderActions,
  PaneHeaderInput,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { useToast } from "metabase/common/hooks";
import { useNumberFormatter } from "metabase/common/hooks/use-number-formatter";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { formatRowCount } from "metabase/common/utils/format-row-count";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useSelector } from "metabase/redux";
import { useNavigate, useParams } from "metabase/router";
import type { TreeTableColumnDef } from "metabase/ui";
import {
  Button,
  Card,
  Center,
  Code,
  Group,
  Icon,
  Menu,
  TreeTable,
  useTreeTableInstance,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import {
  useDeleteTestFixtureMutation,
  useGetTestFixtureQuery,
  useUpdateTestFixtureMutation,
} from "metabase-enterprise/api";
import type { DataTestColumn, TestFixture } from "metabase-types/api";

import { DataTestDataCard } from "../../components/DataTestDataCard";
import { DataTestSection } from "../../components/DataTestSection";
import {
  TestFixtureEditor,
  getDraftError,
} from "../../components/TestFixtureEditor";

type TestFixtureRouteParams = {
  fixtureId: string;
};

export function TestFixturePage() {
  const params = useParams<TestFixtureRouteParams>();
  const fixtureId = Urls.extractEntityId(params.fixtureId);
  const {
    data: fixture,
    isLoading,
    error,
  } = useGetTestFixtureQuery(fixtureId ?? skipToken);
  usePageTitle(fixture?.name ?? t`Test fixtures`);

  if (fixture === undefined) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper
          loading={isLoading}
          error={fixtureId === undefined ? t`Not found.` : error}
        />
      </Center>
    );
  }

  return <TestFixtureContent key={fixture.id} fixture={fixture} />;
}

type TestFixtureContentProps = {
  fixture: TestFixture;
};

function TestFixtureContent({ fixture }: TestFixtureContentProps) {
  const isRemoteSyncReadOnly = useSelector(getIsCurrentWorktreeReadOnly);
  const [isEditing, { open: startEditing, close: stopEditing }] =
    useDisclosure(false);

  if (isEditing) {
    return <TestFixtureEditView fixture={fixture} onDone={stopEditing} />;
  }

  return (
    <TestFixtureView
      fixture={fixture}
      actions={
        isRemoteSyncReadOnly ? undefined : (
          <Group gap="sm" wrap="nowrap">
            <Button
              leftSection={<Icon name="pencil" />}
              onClick={startEditing}
            >{t`Edit`}</Button>
            <TestFixtureMenu fixture={fixture} />
          </Group>
        )
      }
    />
  );
}

type TestFixtureBreadcrumbsProps = {
  fixtureName: string;
};

function TestFixtureBreadcrumbs({ fixtureName }: TestFixtureBreadcrumbsProps) {
  return (
    <DataStudioBreadcrumbs>
      <Link to={Urls.dataStudioTestFixtures()}>{t`Test fixtures`}</Link>
      {fixtureName}
    </DataStudioBreadcrumbs>
  );
}

type TestFixtureViewProps = {
  fixture: TestFixture;
  actions: ReactNode;
};

function TestFixtureView({ fixture, actions }: TestFixtureViewProps) {
  const formatNumber = useNumberFormatter();

  return (
    <PageContainer data-testid="test-fixture-page">
      <PaneHeader
        title={<PanelHeaderTitle>{fixture.name}</PanelHeaderTitle>}
        icon="table2"
        breadcrumbs={<TestFixtureBreadcrumbs fixtureName={fixture.name} />}
        actions={actions}
      />
      <TestFixtureGrid columns={columns} rows={rows} />
    </PageContainer>
  );
}

type TestFixtureEditViewProps = {
  fixture: TestFixture;
  onDone: () => void;
};

function TestFixtureEditView({ fixture, onDone }: TestFixtureEditViewProps) {
  const [sendToast] = useToast();
  const [name, setName] = useState(fixture.name);
  const [draft, setDraft] = useState({
    columns: fixture.columns,
    rows: fixture.rows,
  });
  const [updateTestFixture, { isLoading: isSaving }] =
    useUpdateTestFixtureMutation();

  const nameError =
    name.trim() === "" ? t`Give the test fixture a name.` : undefined;
  const errorMessage = nameError ?? getDraftError(draft);

  const handleSave = async () => {
    const { error } = await updateTestFixture({
      id: fixture.id,
      name: name.trim(),
      ...draft,
    });
    if (error) {
      sendToast({
        message: getErrorMessage(error, t`Failed to update the test fixture`),
        variant: "negative",
      });
    } else {
      sendToast({ message: t`Test fixture updated`, icon: "check" });
      onDone();
    }
  };

  return (
    <PageContainer data-testid="test-fixture-page">
      <PaneHeader
        title={
          <PaneHeaderInput
            initialValue={fixture.name}
            placeholder={t`Name`}
            onContentChange={setName}
          />
        }
        icon="table2"
        breadcrumbs={<TestFixtureBreadcrumbs fixtureName={fixture.name} />}
        actions={
          <PaneHeaderActions
            errorMessage={errorMessage}
            isValid={errorMessage === undefined}
            isDirty
            isSaving={isSaving}
            alwaysVisible
            onSave={handleSave}
            onCancel={onDone}
          />
        }
      />
      <TestFixtureEditor draft={draft} onChange={setDraft} />
    </PageContainer>
  );
}

type TestFixtureMenuProps = {
  fixture: TestFixture;
};

function TestFixtureMenu({ fixture }: TestFixtureMenuProps) {
  const navigate = useNavigate();
  const [sendToast] = useToast();
  const [isDeleting, { open: openDeleteModal, close: closeDeleteModal }] =
    useDisclosure(false);
  const [deleteError, setDeleteError] = useState<string>();
  const [deleteTestFixture] = useDeleteTestFixtureMutation();

  const handleCloseDeleteModal = () => {
    setDeleteError(undefined);
    closeDeleteModal();
  };

  const handleDelete = async () => {
    const { error } = await deleteTestFixture(fixture.id);
    if (error) {
      setDeleteError(
        getErrorMessage(error, t`Failed to delete the test fixture`),
      );
    } else {
      sendToast({ message: t`Test fixture deleted`, icon: "check" });
      navigate(Urls.dataStudioTestFixtures());
    }
  };

  return (
    <>
      <Menu position="bottom-end">
        <Menu.Target>
          <MoreMenuButton aria-label={t`Test fixture options`} />
        </Menu.Target>
        <Menu.Dropdown>
          <Menu.Item
            leftSection={<Icon name="trash" />}
            onClick={openDeleteModal}
          >{t`Delete`}</Menu.Item>
        </Menu.Dropdown>
      </Menu>
      <ConfirmModal
        opened={isDeleting}
        title={t`Delete ${fixture.name}?`}
        message={t`Tests can't use a test fixture after it's deleted. A test fixture that a test uses can't be deleted.`}
        confirmButtonText={t`Delete`}
        errorMessage={deleteError}
        onConfirm={handleDelete}
        onClose={handleCloseDeleteModal}
      />
    </>
  );
}

type TestFixtureColumnsCardProps = {
  columns: DataTestColumn[];
};

type ColumnEntry = DataTestColumn & {
  id: string;
};

function TestFixtureColumnsCard({ columns }: TestFixtureColumnsCardProps) {
  const entries = useMemo(
    () => columns.map((column) => ({ ...column, id: column.name })),
    [columns],
  );
  const tableColumns = useMemo(() => getColumnTableColumns(), []);
  const instance = useTreeTableInstance({
    data: entries,
    columns: tableColumns,
    getNodeId: (entry) => entry.id,
  });

  return (
    <Card withBorder p={0}>
      <TreeTable instance={instance} static ariaLabel={t`Columns`} />
    </Card>
  );
}

function getColumnTableColumns(): TreeTableColumnDef<ColumnEntry>[] {
  return [
    {
      id: "name",
      accessorKey: "name",
      header: t`Name`,
      minWidth: 160,
    },
    {
      id: "cast_type",
      accessorKey: "cast_type",
      header: t`Type`,
      minWidth: 160,
      cell: ({ row }) => <Code>{row.original.cast_type}</Code>,
    },
  ];
}
