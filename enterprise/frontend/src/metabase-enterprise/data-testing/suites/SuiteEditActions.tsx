import { useDisclosure } from "@mantine/hooks";
import { useState } from "react";
import { t } from "ttag";

import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { ForwardRefLink } from "metabase/common/components/Link";
import { MoreMenuButton } from "metabase/common/data-studio/components/MoreMenuButton";
import { useMetadataToasts } from "metabase/common/hooks";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import { Button, FixedSizeIcon, Icon, Menu } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useDeleteTestSuiteMutation } from "metabase-enterprise/api";
import type { TestSuite } from "metabase-types/api";

import { trackDataTestSuiteDeleted } from "../analytics";

import { getSuiteDeleteErrorMessage } from "./utils";

export function useCanEditSuites() {
  return !useSelector(getIsCurrentWorktreeReadOnly);
}

export function NewSuiteButton() {
  if (!useCanEditSuites()) {
    return null;
  }
  return (
    <Button
      component={ForwardRefLink}
      to={Urls.newDataStudioTestSuite()}
      leftSection={<FixedSizeIcon name="add" />}
    >
      {t`New suite`}
    </Button>
  );
}

export function SuiteMenu({ suite }: { suite: TestSuite }) {
  const canEdit = useCanEditSuites();
  const navigate = useNavigate();
  const [deleteSuite] = useDeleteTestSuiteMutation();
  const [
    isDeleteModalOpened,
    { open: openDeleteModal, close: closeDeleteModal },
  ] = useDisclosure(false);
  const [deleteError, setDeleteError] = useState<string>();
  const { sendSuccessToast } = useMetadataToasts();

  if (!canEdit) {
    return null;
  }

  const handleDelete = async () => {
    const { error } = await deleteSuite(suite.id);
    if (error !== undefined) {
      trackDataTestSuiteDeleted({ suiteId: suite.id, result: "failure" });
      setDeleteError(getSuiteDeleteErrorMessage(error));
      return;
    }
    trackDataTestSuiteDeleted({ suiteId: suite.id, result: "success" });
    closeDeleteModal();
    sendSuccessToast(t`Suite deleted`);
    navigate(Urls.dataStudioTestSuites());
  };

  return (
    <>
      <Menu position="bottom-start">
        <Menu.Target>
          <MoreMenuButton aria-label={t`Suite options`} />
        </Menu.Target>
        <Menu.Dropdown>
          <Menu.Item
            component={ForwardRefLink}
            to={Urls.dataStudioTestSuiteEdit(suite.id)}
            leftSection={<Icon name="pencil" />}
          >
            {t`Edit suite`}
          </Menu.Item>
          <Menu.Item
            leftSection={<Icon name="trash" />}
            onClick={openDeleteModal}
          >
            {t`Delete suite`}
          </Menu.Item>
        </Menu.Dropdown>
      </Menu>
      <ConfirmModal
        opened={isDeleteModalOpened}
        title={t`Delete ${suite.name}?`}
        message={t`The tests in this suite won’t be deleted.`}
        confirmButtonText={t`Delete`}
        onConfirm={handleDelete}
        errorMessage={deleteError}
        onClose={() => {
          setDeleteError(undefined);
          closeDeleteModal();
        }}
      />
    </>
  );
}
