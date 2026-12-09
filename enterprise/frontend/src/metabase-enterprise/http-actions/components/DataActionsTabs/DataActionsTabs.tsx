import { t } from "ttag";

import { PillTabNavigation } from "metabase/common/components/PillTabNavigation";
import * as Urls from "metabase/urls";

import { HTTP_SERVICE_ICON_NAME } from "../../utils";

/** The Data actions page's tabs: the actions, the services of HTTP actions, and the identity they send. */
export function DataActionsTabs() {
  const servicesUrl = Urls.dataStudioServices();
  const identityUrl = Urls.dataStudioHttpActionIdentity();
  // by prefix, so that a URL with a trailing slash, or a page under the tab's, selects its tab too
  const isUnder = (url: string) => (pathname: string) =>
    pathname.startsWith(url);

  return (
    <PillTabNavigation
      tabs={[
        {
          label: t`Actions`,
          to: Urls.dataStudioActions(),
          icon: "bolt",
          isSelected: (pathname) =>
            !isUnder(servicesUrl)(pathname) && !isUnder(identityUrl)(pathname),
        },
        {
          label: t`Services`,
          to: servicesUrl,
          icon: HTTP_SERVICE_ICON_NAME,
          isSelected: isUnder(servicesUrl),
        },
        {
          label: t`Identity`,
          to: identityUrl,
          icon: "person",
          isSelected: isUnder(identityUrl),
        },
      ]}
    />
  );
}
