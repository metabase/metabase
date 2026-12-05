import { t } from "ttag";

import { PillTabNavigation } from "metabase/common/components/PillTabNavigation";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import * as Urls from "metabase/urls";

/** The header of the section's list pages, with a tab for the actions, the secrets and the variables. */
export function HttpActionsSectionHeader() {
  const secretsUrl = Urls.dataStudioHttpActionSecrets();
  const variablesUrl = Urls.dataStudioHttpActionVariables();
  // by prefix, so that a URL with a trailing slash selects its tab too
  const isUnder = (url: string) => (pathname: string) =>
    pathname.startsWith(url);

  return (
    <PaneHeader
      breadcrumbs={
        <DataStudioBreadcrumbs>{t`HTTP actions`}</DataStudioBreadcrumbs>
      }
      tabs={
        <PillTabNavigation
          tabs={[
            {
              label: t`Actions`,
              to: Urls.dataStudioHttpActions(),
              icon: "bolt",
              isSelected: (pathname) =>
                !isUnder(secretsUrl)(pathname) &&
                !isUnder(variablesUrl)(pathname),
            },
            {
              label: t`Secrets`,
              to: secretsUrl,
              icon: "lock",
              isSelected: isUnder(secretsUrl),
            },
            {
              label: t`Variables`,
              to: variablesUrl,
              icon: "variable",
              isSelected: isUnder(variablesUrl),
            },
          ]}
        />
      }
      mb="lg"
    />
  );
}
