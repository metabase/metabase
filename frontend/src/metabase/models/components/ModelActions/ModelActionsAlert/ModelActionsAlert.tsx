import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { Alert, Icon, Stack, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import { isWithinIframe } from "metabase/utils/iframe";

export function ModelActionsAlert() {
  const isAdmin = useSelector(getUserIsAdmin);
  const hasMigrationHint = !isWithinIframe();
  const hasMigrateLink = hasMigrationHint && isAdmin;
  const hasAdminMessage = hasMigrationHint && !isAdmin;

  return (
    <Alert
      size="compact"
      variant="light"
      icon={<Icon name="info" />}
      data-testid="model-actions-alert"
    >
      <Stack gap="md" align="flex-start">
        {t`Model actions won't be supported in a future release. Use data actions instead: a data action writes to your database without a model, and lives in a folder of its own.`}
        {hasMigrateLink && (
          <Link to={Urls.dataStudioMigrateModelActions()} variant="brand">
            {t`Move your model actions to data actions`}
          </Link>
        )}
        {hasAdminMessage && (
          <Text size="sm" c="text-secondary">
            {t`An admin can move your model actions to data actions in Data Studio.`}
          </Text>
        )}
      </Stack>
    </Alert>
  );
}
