import { useDisclosure } from "@mantine/hooks";
import { t } from "ttag";

import { ForwardRefLink } from "metabase/common/components/Link";
import { MoreMenuButton } from "metabase/common/data-studio/components/MoreMenuButton";
import { useNavigate } from "metabase/router";
import { Icon, Menu } from "metabase/ui";
import type { DataTestType } from "metabase-types/api";

import { useCanEditDataTests } from "../../hooks/use-can-edit-data-tests";
import { getDataTestTypeDefinition } from "../../test-types";
import type { DataTestByType } from "../../types";
import { DataTestDeleteModal } from "../DataTestDeleteModal";

type DataTestActionsMenuProps<K extends DataTestType> = {
  testType: K;
  test: DataTestByType[K];
};

export function DataTestActionsMenu<K extends DataTestType>({
  testType,
  test,
}: DataTestActionsMenuProps<K>) {
  const definition = getDataTestTypeDefinition(testType);
  const subjectId = definition.getSubjectId(test);
  const { canEdit } = useCanEditDataTests(testType, subjectId);
  const { getEditTestUrl, getTestListUrl } = definition.useTestUrls();
  const navigate = useNavigate();
  const [isDeleting, { open: openDeleteModal, close: closeDeleteModal }] =
    useDisclosure(false);

  if (!canEdit) {
    return null;
  }

  return (
    <>
      <Menu position="bottom-end">
        <Menu.Target>
          <MoreMenuButton aria-label={t`Test options`} />
        </Menu.Target>
        <Menu.Dropdown>
          <DataTestEditMenuItems
            editTestUrl={getEditTestUrl(test)}
            onDelete={openDeleteModal}
          />
        </Menu.Dropdown>
      </Menu>
      <DataTestDeleteModal
        testType={testType}
        test={test}
        opened={isDeleting}
        onClose={closeDeleteModal}
        onDeleted={() => navigate(getTestListUrl(subjectId))}
      />
    </>
  );
}

type DataTestEditMenuItemsProps = {
  editTestUrl: string;
  onDelete: () => void;
};

export function DataTestEditMenuItems({
  editTestUrl,
  onDelete,
}: DataTestEditMenuItemsProps) {
  return (
    <>
      <Menu.Item
        component={ForwardRefLink}
        to={editTestUrl}
        leftSection={<Icon name="pencil" />}
      >
        {t`Edit test`}
      </Menu.Item>
      <Menu.Item
        c="feedback-negative"
        leftSection={<Icon name="trash" />}
        onClick={onDelete}
      >
        {t`Delete test`}
      </Menu.Item>
    </>
  );
}
