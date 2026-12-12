import { t } from "ttag";

import { useSelector } from "metabase/redux";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { Alert, Icon } from "metabase/ui";

export function IdentityTrustAlert() {
  const applicationName = useSelector(getApplicationName);

  return (
    <Alert color="warning" icon={<Icon name="warning" />}>
      {t`Any service that holds the JWT SSO secret can create ${applicationName} logins for anyone, admins included. Only send the identity to services that already hold it, such as your own backend that issues login tokens.`}
    </Alert>
  );
}
