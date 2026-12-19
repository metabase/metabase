import { jt, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { canAccessModelActionsMigration } from "metabase/common/data-studio/selectors";
import { trackModelActionsMigrationLinkClicked } from "metabase/models/analytics";
import { useSelector } from "metabase/redux";
import { Alert, Icon, Stack, Text } from "metabase/ui";
import * as Urls from "metabase/urls";

export function ModelActionsAlert() {
  const hasMigrateLink = useSelector(canAccessModelActionsMigration);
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
