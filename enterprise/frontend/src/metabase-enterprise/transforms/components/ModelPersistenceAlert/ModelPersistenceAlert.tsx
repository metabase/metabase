import { match } from "ts-pattern";
import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import type { ModelPersistenceAlertProps } from "metabase/plugins";
import { PLUGIN_REPLACEMENT } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { Alert, Box, Icon, Stack } from "metabase/ui";
import * as Urls from "metabase/urls";
import { isWithinIframe } from "metabase/utils/iframe";
import { trackModelPersistenceAlertLinkClicked } from "metabase-enterprise/transforms/analytics";

export function ModelPersistenceAlert({
  modelId,
  triggeredFrom,
}: ModelPersistenceAlertProps) {
  const canReplaceSources = useSelector(PLUGIN_REPLACEMENT.canReplaceSources);
  const migrateModelsMessage =
    modelId != null
      ? t`An admin can convert this model to a transform in Data Studio.`
      : t`An admin can convert your models to transforms in Data Studio.`;
  const migrateModelsSentence = match({
    isReplacementEnabled: PLUGIN_REPLACEMENT.isEnabled,
    hasMigrateModelsLink: canReplaceSources && !isWithinIframe(),
  })
    .with({ isReplacementEnabled: false }, () => null)
    .with({ isReplacementEnabled: true, hasMigrateModelsLink: false }, () => (
      <Box>{migrateModelsMessage}</Box>
    ))
    .with({ isReplacementEnabled: true, hasMigrateModelsLink: true }, () => (
      <Link
        to={Urls.transformMigrateModels({ modelId })}
        variant="brand"
        onClick={() =>
          trackModelPersistenceAlertLinkClicked({ modelId, triggeredFrom })
        }
      >
        {migrateModelsMessage}
      </Link>
    ))
    .exhaustive();

  return (
    <Alert
      size="compact"
      variant="light"
      icon={<Icon name="info" />}
      data-testid="model-persistence-alert"
    >
      <Stack gap="md" align="flex-start">
        {t`Model persistence will stop working in a future release. Use transforms instead: a transform saves a query's results as a table in your database and refreshes it on a schedule.`}
        {migrateModelsSentence}
      </Stack>
    </Alert>
  );
}
