import { t } from "ttag";

import { PLUGIN_UPSELLS } from "metabase/common/components/upsells";
import { UpsellCard } from "metabase/common/components/upsells/UpsellCard";
import { useSelector } from "metabase/redux";
import { getSetting, hasAnySsoFeature } from "metabase/settings";
import { Box, List } from "metabase/ui";

export const UpsellSSO = ({ location }: { location: string }) => {
  const campaign = "sso";
  const tokenFeatures = useSelector((state) =>
    getSetting(state, "token-features"),
  );
  const upsellAction = PLUGIN_UPSELLS.useUpsellFlow({
    campaign,
    location,
  });

  const hasSso = hasAnySsoFeature(tokenFeatures);
  const hasScim = tokenFeatures["scim"];

  if (hasSso || hasScim) {
    return null;
  }

  return (
    <UpsellCard
      upsellAction={upsellAction}
      campaign={campaign}
      location={location}
      title={t`Tired of manually managing people and groups?`}
      buttonText={t`Try Metabase Pro`}
      style={{ maxWidth: 242 }}
    >
      <Box px=".5rem">
        {t`Metabase Pro and Enterprise plans include:`}
        <List size="sm">
          <List.Item>{t`SSO with SAML and JWT`}</List.Item>
          <List.Item>{t`Metabase group sync with SAML and JWT`}</List.Item>
          <List.Item>{t`Metabase user attribute sync with LDAP`}</List.Item>
          <List.Item>{t`User provisioning with SCIM`}</List.Item>
        </List>
      </Box>
    </UpsellCard>
  );
};
