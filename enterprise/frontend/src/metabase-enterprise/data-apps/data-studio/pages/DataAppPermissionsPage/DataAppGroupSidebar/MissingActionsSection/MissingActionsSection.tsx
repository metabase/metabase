import cx from "classnames";
import { useState } from "react";
import { t } from "ttag";

import { ForwardRefLink } from "metabase/common/components/Link";
import CS from "metabase/css/core/index.css";
import { CollectionPermissionsModal } from "metabase/permissions";
import {
  Badge,
  Box,
  Card,
  FixedSizeIcon,
  Group,
  Menu,
  Stack,
  Title,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import type { DataAppMissingAction } from "metabase-types/api";

import S from "./MissingActionsSection.module.css";

type MissingActionsSectionProps = {
  actions: DataAppMissingAction[];
  onPermissionsClose: () => void;
};

export function MissingActionsSection({
  actions,
  onPermissionsClose,
}: MissingActionsSectionProps) {
  const [editedAction, setEditedAction] = useState<DataAppMissingAction>();

  const handlePermissionsClose = () => {
    setEditedAction(undefined);
    onPermissionsClose();
  };

  return (
    <Stack role="region" aria-label={t`Missing actions`}>
      <Group gap="sm" wrap="nowrap">
        <Badge color="negative" size="sm">
          {actions.length}
        </Badge>
        <Title order={5}>{t`Missing actions`}</Title>
      </Group>
      <Card p={0} shadow="none" withBorder>
        {actions.map((action) => (
          <MissingActionItem
            key={action.id}
            action={action}
            onChangePermissions={() => setEditedAction(action)}
          />
        ))}
      </Card>
      {editedAction != null && (
        <CollectionPermissionsModal
          params={{ slug: String(editedAction.collection_id ?? "root") }}
          namespace="data-actions"
          onClose={handlePermissionsClose}
        />
      )}
    </Stack>
  );
}

type MissingActionItemProps = {
  action: DataAppMissingAction;
  onChangePermissions: () => void;
};

function MissingActionItem({
  action,
  onChangePermissions,
}: MissingActionItemProps) {
  const [isOpened, setIsOpened] = useState(false);

  return (
    <Menu opened={isOpened} onChange={setIsOpened}>
      <Menu.Target>
        <Stack
          className={cx(S.item, { [S.active]: isOpened })}
          p="lg"
          gap="sm"
          aria-label={action.name}
        >
          <Group gap="sm" wrap="nowrap">
            <FixedSizeIcon name="bolt" />
            <Box className={CS.textWrap} lh="1rem">
              {action.name}
            </Box>
          </Group>
          <Box
            className={CS.textWrap}
            c="text-secondary"
            lh="1rem"
            ml="1rem"
            pl="sm"
          >
            {action.collection_name ?? t`Data actions`}
          </Box>
        </Stack>
      </Menu.Target>
      <Menu.Dropdown>
        <Menu.Item
          leftSection={<FixedSizeIcon name="lock" />}
          onClick={onChangePermissions}
        >
          {t`Change permissions`}
        </Menu.Item>
        <Menu.Item
          component={ForwardRefLink}
          to={Urls.dataStudioAction(action.id)}
          target="_blank"
          leftSection={<FixedSizeIcon name="external" />}
        >
          {t`View action`}
        </Menu.Item>
      </Menu.Dropdown>
    </Menu>
  );
}
