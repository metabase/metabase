import { useDisclosure } from "@mantine/hooks";
import { type ReactNode, useMemo, useState } from "react";
import { t } from "ttag";

import { skipToken } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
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
import { Button, Center, Group, Icon, Menu } from "metabase/ui";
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
import { getFixtureDraft } from "../../test-fixtures";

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

  if (isEditing && !isRemoteSyncReadOnly) {
    return <TestFixtureEditView fixture={fixture} onDone={stopEditing} />;
  }

  return (
    <TestFixtureView
      fixture={fixture}
      actions={
        isRemoteSyncReadOnly ? (
          <TestFixtureExportMenu fixture={fixture} />
        ) : (
          <Group gap="sm" wrap="nowrap">
            <TestFixtureExportMenu fixture={fixture} />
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

type TestFixtureViewProps = {
  fixture: TestFixture;
  actions: ReactNode;
};

function TestFixtureView({ fixture, actions }: TestFixtureViewProps) {
  const { columns, rows } = useMemo(() => getFixtureDraft(fixture), [fixture]);

  return (
    <PageContainer data-testid="test-fixture-page">
      <PaneHeader
        title={<PanelHeaderTitle>{fixture.name}</PanelHeaderTitle>}
        icon="table2"
        breadcrumbs={
          <TestFixtureBreadcrumbs>{fixture.name}</TestFixtureBreadcrumbs>
        }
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
        message={t`You can't delete a test fixture while a test uses it.`}
        confirmButtonText={t`Delete`}
        errorMessage={deleteError}
        onConfirm={handleDelete}
        onClose={handleCloseDeleteModal}
      />
    </>
  );
}
