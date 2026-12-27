import { t } from "ttag";

import { MoreMenuButton } from "metabase/common/data-studio/components/MoreMenuButton";
import { FixedSizeIcon, Menu } from "metabase/ui";

type TableRemappingRowMenuProps = {
  onDelete: () => void;
};

export function TableRemappingRowMenu({
  onDelete,
}: TableRemappingRowMenuProps) {
  return (
    <Menu position="bottom-end">
      <Menu.Target>
        <MoreMenuButton aria-label={t`Table remapping options`} />
      </Menu.Target>
      <Menu.Dropdown>
        <Menu.Item
          leftSection={<FixedSizeIcon name="trash" />}
          c="feedback-negative"
          onClick={onDelete}
        >
          {t`Delete`}
        </Menu.Item>
      </Menu.Dropdown>
    </Menu>
  );
}
