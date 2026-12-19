import { jt, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { getUserIsAdmin } from "metabase/current-user";
import { trackModelActionsMigrationLinkClicked } from "metabase/models/analytics";
import { useSelector } from "metabase/redux";
import { Alert, Icon, Stack, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import { isWithinIframe } from "metabase/utils/iframe";

export function ModelActionsAlert() {
  const isAdmin = useSelector(getUserIsAdmin);
  const hasMigrateLink = isAdmin && !isWithinIframe();
  const dataStudio = hasMigrateLink ? (
    <Link
      key="data-studio"
      to={Urls.dataStudioMigrateModelActions()}
      variant="brand"
      onClick={() =>
        trackModelActionsMigrationLinkClicked({
          triggeredFrom: "model_actions_alert",
        })
      }
    >
      {t`Data Studio`}
    </Link>
  ) : (
    t`Data Studio`
  );

  return (
    <Alert
      size="compact"
      variant="light"
      icon={<Icon name="info" />}
      data-testid="model-actions-alert"
    >
      <Stack gap="md" align="flex-start">
        {t`Model actions won't be supported in a future release. Use data actions instead: a data action writes to your database without a model, and lives in a folder of its own.`}
        <Text size="sm" c="text-secondary">
          {jt`An admin can convert your model actions to data actions in ${dataStudio}.`}
        </Text>
      </Stack>
    </Alert>
  );
}
