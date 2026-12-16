import { useDisclosure } from "@mantine/hooks";
import { type ReactNode, useMemo, useState } from "react";
import { t } from "ttag";

import { skipToken } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { EntityIdCopyButton } from "metabase/common/components/EntityIdFooter";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { MoreMenuButton } from "metabase/common/data-studio/components/MoreMenuButton";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeader,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { useMetadataToasts } from "metabase/common/hooks";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useSelector } from "metabase/redux";
import { useNavigate, useParams } from "metabase/router";
import { Button, Center, Group, Icon, Menu, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import {
  useDeleteTestFixtureMutation,
  useGetTestFixtureQuery,
  useUpdateTestFixtureMutation,
} from "metabase-enterprise/api";
import type { CreateTestFixtureRequest, TestFixture } from "metabase-types/api";

import {
  trackTestFixtureDeleted,
  trackTestFixtureUpdated,
} from "../../analytics";
import { TestFixtureBreadcrumbs } from "../../components/TestFixtureBreadcrumbs";
import { TestFixtureExportMenu } from "../../components/TestFixtureExportMenu";
import { TestFixtureForm } from "../../components/TestFixtureForm";
import { TestFixtureGrid } from "../../components/TestFixtureGrid";
import { TestFixtureTabs } from "../../components/TestFixtureTabs";
import { TestFixtureTestList } from "../../components/TestFixtureTestList";
import { getFixtureDraft } from "../../test-fixtures";

type TestFixtureRouteParams = {
  fixtureId: string;
};

type TestFixtureTab = "rows" | "tests";

export function TestFixturePage() {
  return <TestFixtureRoutePage tab="rows" />;
}

export function TestFixtureTestsPage() {
  return <TestFixtureRoutePage tab="tests" />;
}

type TestFixtureRoutePageProps = {
  tab: TestFixtureTab;
};

function TestFixtureRoutePage({ tab }: TestFixtureRoutePageProps) {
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

  return <TestFixtureContent key={fixture.id} fixture={fixture} tab={tab} />;
}

type TestFixtureContentProps = {
  fixture: TestFixture;
  tab: TestFixtureTab;
};

function TestFixtureContent({ fixture, tab }: TestFixtureContentProps) {
  const isRemoteSyncReadOnly = useSelector(getIsCurrentWorktreeReadOnly);
  const [isEditing, { open: startEditing, close: stopEditing }] =
    useDisclosure(false);

  if (isEditing && !isRemoteSyncReadOnly) {
    return <TestFixtureEditView fixture={fixture} onDone={stopEditing} />;
  }

  return (
    <TestFixtureView
      fixture={fixture}
      tab={tab}
      actions={
        !isRemoteSyncReadOnly && (
          <>
            <Button
              leftSection={<Icon name="pencil" />}
              onClick={startEditing}
            >{t`Edit`}</Button>
            <TestFixtureMenu fixture={fixture} />
          </>
        )
      }
    />
  );
}

type TestFixtureViewProps = {
  fixture: TestFixture;
  tab: TestFixtureTab;
  actions?: ReactNode;
};

function TestFixtureView({ fixture, tab, actions }: TestFixtureViewProps) {
  return (
    <PageContainer data-testid="test-fixture-page">
      <PaneHeader
        title={<PanelHeaderTitle>{fixture.name}</PanelHeaderTitle>}
        icon="table2"
        breadcrumbs={
          <TestFixtureBreadcrumbs>{fixture.name}</TestFixtureBreadcrumbs>
        }
        actions={
          <Group
            h="var(--mantine-h3-line-height)"
            gap="lg"
            align="center"
            wrap="nowrap"
          >
            <TestFixtureEntityId entityId={fixture.entity_id} />
            <Group gap="sm" wrap="nowrap">
              {tab === "rows" && <TestFixtureExportMenu fixture={fixture} />}
              {actions}
            </Group>
          </Group>
        }
        tabs={<TestFixtureTabs fixtureId={fixture.id} />}
      />
      {tab === "rows" ? (
        <TestFixtureRows fixture={fixture} />
      ) : (
        <TestFixtureTestList fixtureId={fixture.id} />
      )}
    </PageContainer>
  );
}

type TestFixtureEntityIdProps = {
  entityId: TestFixture["entity_id"];
};

function TestFixtureEntityId({ entityId }: TestFixtureEntityIdProps) {
  return (
    <Group gap="sm" align="center" wrap="nowrap">
      <Text size="sm" lh="1rem" c="text-secondary">{t`Entity ID`}</Text>
      <EntityIdCopyButton entityId={entityId} />
    </Group>
  );
}

type TestFixtureRowsProps = {
  fixture: TestFixture;
};

function TestFixtureRows({ fixture }: TestFixtureRowsProps) {
  const { columns, rows } = useMemo(() => getFixtureDraft(fixture), [fixture]);
  return <TestFixtureGrid columns={columns} rows={rows} />;
}

type TestFixtureEditViewProps = {
  fixture: TestFixture;
  onDone: () => void;
};

function TestFixtureEditView({ fixture, onDone }: TestFixtureEditViewProps) {
  const { sendErrorToast, sendSuccessToast } = useMetadataToasts();
  const [updateTestFixture, { isLoading: isSaving }] =
    useUpdateTestFixtureMutation();

  const handleSave = async (request: CreateTestFixtureRequest) => {
    const { error } = await updateTestFixture({ id: fixture.id, ...request });
    trackTestFixtureUpdated({
      fixtureId: fixture.id,
      result: error ? "failure" : "success",
    });
    if (error) {
      sendErrorToast(
        getErrorMessage(error, t`Failed to update the test fixture`),
      );
    } else {
      sendSuccessToast(t`Test fixture updated`);
      onDone();
    }
  };

  return (
    <PageContainer data-testid="test-fixture-page">
      <TestFixtureForm
        initialName={fixture.name}
        initialValues={fixture}
        namePlaceholder={t`Name`}
        breadcrumbs={
          <TestFixtureBreadcrumbs>{fixture.name}</TestFixtureBreadcrumbs>
        }
        isSaving={isSaving}
        onSave={handleSave}
        onCancel={onDone}
      />
    </PageContainer>
  );
}

type TestFixtureMenuProps = {
  fixture: TestFixture;
};

function TestFixtureMenu({ fixture }: TestFixtureMenuProps) {
  const navigate = useNavigate();
  const { sendSuccessToast } = useMetadataToasts();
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
    trackTestFixtureDeleted({
      fixtureId: fixture.id,
      result: error ? "failure" : "success",
    });
    if (error) {
      setDeleteError(
        getErrorMessage(error, t`Failed to delete the test fixture`),
      );
    } else {
      sendSuccessToast(t`Test fixture deleted`);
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
            c="feedback-negative"
            leftSection={<Icon name="trash" />}
            onClick={openDeleteModal}
          >{t`Delete`}</Menu.Item>
        </Menu.Dropdown>
      </Menu>
      <ConfirmModal
        opened={isDeleting}
        title={t`Delete ${fixture.name}?`}
        message={
          deleteError === undefined ? (
            t`This will permanently delete the fixture and its rows.`
          ) : (
            <Text role="alert" c="feedback-negative">
              {deleteError}
            </Text>
          )
        }
        confirmButtonText={t`Delete`}
        onConfirm={handleDelete}
        onClose={handleCloseDeleteModal}
      />
    </>
  );
}
