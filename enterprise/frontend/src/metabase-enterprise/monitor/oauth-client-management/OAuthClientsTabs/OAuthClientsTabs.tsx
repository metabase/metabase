import { t } from "ttag";

import { PillTabNavigation } from "metabase/common/components/PillTabNavigation";
import type { IconName } from "metabase-types/api";

import type { OAuthClientsTab } from "../OAuthClientsPage/types";

type OAuthClientsTabsProps = {
  tab: OAuthClientsTab;
  onChange: (tab: OAuthClientsTab) => void;
};

type TabConfig = {
  value: OAuthClientsTab;
  icon: IconName;
  label: string;
};

export const OAuthClientsTabs = ({ tab, onChange }: OAuthClientsTabsProps) => {
  const tabs: TabConfig[] = [
    { value: "active", icon: "connections", label: t`Active` },
    { value: "revoked", icon: "history", label: t`Revoked` },
  ];

  return (
    // no count on the tabs: no endpoint returns the number of clients per status
    <PillTabNavigation
      data-testid="oauth-clients-tabs"
      tabs={tabs.map((config) => ({
        label: config.label,
        icon: config.icon,
        isSelected: config.value === tab,
        "data-testid": `oauth-clients-tab-${config.value}`,
        onClick: () => onChange(config.value),
      }))}
    />
  );
};
