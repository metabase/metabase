import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { useHasTokenFeature } from "metabase/common/hooks";
import { useGetAdminSettingsDetailsQuery } from "metabase/settings";
import { Group, Text } from "metabase/ui";
import * as Urls from "metabase/urls";

/** Why this instance can't send the user's identity, and whether JWT SSO settings can fix it. */
export type IdentitySetup = {
  message: string;
  hasSettingsLink: boolean;
};

/**
 * What stops this instance from sending the user's identity, which the JWT SSO secret signs: JWT SSO missing from the
 * plan, or its secret not set. Undefined when nothing does, and while the settings load.
 */
export function useIdentitySetup(): IdentitySetup | undefined {
  const hasJwtFeature = useHasTokenFeature("sso_jwt");
  const { data: settings, isLoading } = useGetAdminSettingsDetailsQuery(
    undefined,
    { skip: !hasJwtFeature },
  );
  if (!hasJwtFeature) {
    return {
      message: t`Sending the user's identity requires JWT SSO, which isn't available on your plan.`,
      hasSettingsLink: false,
    };
  }
  // /api/setting masks a stored secret and leaves out one that an env var sets
  const sharedSecret = settings?.["jwt-shared-secret"];
  const isSecretSet =
    Boolean(sharedSecret?.value) || (sharedSecret?.is_env_setting ?? false);
  if (isLoading || isSecretSet) {
    return undefined;
  }
  return {
    message: t`Sending the user's identity requires the JWT SSO secret, which isn't set.`,
    hasSettingsLink: true,
  };
}

type IdentitySetupMessageProps = {
  setup: IdentitySetup;
};

export function IdentitySetupMessage({ setup }: IdentitySetupMessageProps) {
  return (
    <Group gap="md">
      <Text>{setup.message}</Text>
      {setup.hasSettingsLink && (
        <Link to={Urls.jwtAuthenticationSettings()} variant="brand">
          {t`JWT SSO settings`}
        </Link>
      )}
    </Group>
  );
}
