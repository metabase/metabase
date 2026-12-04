import { t } from "ttag";

import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import * as Urls from "metabase/urls";

export function HttpActionsTabs() {
  const secretsUrl = Urls.dataStudioHttpActionSecrets();
  const variablesUrl = Urls.dataStudioHttpActionVariables();
  const tabs: PillTab[] = [
    {
      label: t`Actions`,
      to: Urls.dataStudioHttpActions(),
      icon: "bolt",
      isSelected: (pathname) =>
        !pathname.startsWith(secretsUrl) && !pathname.startsWith(variablesUrl),
    },
    {
      label: t`Secrets`,
      to: secretsUrl,
      icon: "lock",
      isSelected: (pathname) => pathname.startsWith(secretsUrl),
    },
    {
      label: t`Variables`,
      to: variablesUrl,
      icon: "variable",
      isSelected: (pathname) => pathname.startsWith(variablesUrl),
    },
  ];

  return <PillTabNavigation tabs={tabs} />;
}
