import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { Button, Icon, Menu, Tooltip } from "metabase/ui";
import * as Urls from "metabase/urls";

export function TransformToolsMenu() {
  const isAdmin = useSelector(getUserIsAdmin);
  const isRemoteSyncReadOnly = useSelector(getIsCurrentWorktreeReadOnly);

  if (!isAdmin) {
    return null;
  }

  return (
    <Menu>
      <Menu.Target>
        <Button leftSection={<Icon name="gear" />}>{t`Tools`}</Button>
      </Menu.Target>
      <Menu.Dropdown>
        <Tooltip
          label={t`Transform tools can't be used while synced content is read-only`}
          disabled={!isRemoteSyncReadOnly}
        >
          <Menu.Item
            component={Link}
            to={Urls.transformMigrateModels()}
            leftSection={<Icon name="model" />}
            disabled={isRemoteSyncReadOnly}
          >
            {t`Migrate models`}
          </Menu.Item>
        </Tooltip>
      </Menu.Dropdown>
    </Menu>
  );
}
