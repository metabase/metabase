import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import type { ModelPersistenceAlertProps } from "metabase/plugins";
import { PLUGIN_REPLACEMENT } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { Alert, Icon, Stack, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import { isWithinIframe } from "metabase/utils/iframe";

export function ModelPersistenceAlert({ modelId }: ModelPersistenceAlertProps) {
  const canReplaceSources = useSelector(PLUGIN_REPLACEMENT.canReplaceSources);
  const hasReplacementHint = PLUGIN_REPLACEMENT.isEnabled && !isWithinIframe();
  const hasMigrateModelsLink = hasReplacementHint && canReplaceSources;
  const hasAdminMessage = hasReplacementHint && !canReplaceSources;

  return (
    <Alert
      size="compact"
      variant="light"
      icon={<Icon name="info" />}
      data-testid="model-persistence-alert"
    >
      <Stack gap="md" align="flex-start">
        {t`Model persistence is being replaced by transforms. A transform saves the results of a query as a table in your database and refreshes it on a schedule.`}
        {hasMigrateModelsLink && (
          <Link to={Urls.transformMigrateModels({ modelId })} variant="brand">
            {modelId != null
              ? t`Convert this model to a transform`
              : t`Convert models to transforms`}
          </Link>
        )}
        {hasAdminMessage && (
          <Text size="sm" c="text-secondary">
            {modelId != null
              ? t`An admin can replace this model with a transform in the Data Studio dependency graph.`
              : t`An admin can replace models with transforms in the Data Studio dependency graph.`}
          </Text>
        )}
      </Stack>
    </Alert>
  );
}
