import { jt, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { useAdminSetting } from "metabase/settings";
import { isSettingSetFromEnvVar } from "metabase/settings-components";
import { Alert, Icon } from "metabase/ui";
import * as Urls from "metabase/urls";

export const MissingEmbeddingSecretAlert = () => {
  const { settingDetails } = useAdminSetting("embedding-secret-key");

  if (
    !settingDetails ||
    settingDetails.value ||
    isSettingSetFromEnvVar(settingDetails)
  ) {
    return null;
  }

  const securityLink = (
    <Link
      key="security-settings"
      to={Urls.embeddingHubSecurity()}
      target="_blank"
      variant="brand"
    >
      {t`Embedding security settings`}
    </Link>
  );

  return (
    <Alert
      size="compact"
      icon={<Icon name="warning_triangle_filled" />}
      color="warning"
      data-testid="missing-embedding-secret-alert"
    >
      {jt`There is no embedding secret key yet. Create one in ${securityLink} to sign tokens with this code.`}
    </Alert>
  );
};
