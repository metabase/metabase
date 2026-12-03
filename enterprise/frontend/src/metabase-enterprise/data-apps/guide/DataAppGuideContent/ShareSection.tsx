import { c, jt, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import CS from "metabase/css/core/index.css";
import * as Urls from "metabase/urls";

import { GuideParagraph, GuideSection, GuideStep } from "./GuideText";

export function ShareSection() {
  return (
    <GuideSection title={t`Share the app`}>
      <GuideStep step={7} title={t`Add groups.`}>
        <GuideParagraph>
          {jt`At first, only admins can open the app. To share the app, go to ${(
            <Link
              key="data-apps"
              className={CS.link}
              to={Urls.dataStudioDataApps()}
            >
              {t`Data apps`}
            </Link>
          )}, click your app, and add groups on the ${(
            <strong key="permissions">{t`Permissions`}</strong>
          )} tab. If ${(
            <strong key="data-access">{t`Data access`}</strong>
          )} shows ${(
            <strong key="missing-tables">
              {c("N stands for a number of tables").t`Missing N tables`}
            </strong>
          )}, give the group access to those tables.`}
        </GuideParagraph>
      </GuideStep>
    </GuideSection>
  );
}
