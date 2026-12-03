import { t } from "ttag";

import upsellAiUsageAuditingImage from "assets/img/upsell-ai-usage-auditing.png";
import { DottedBackground } from "metabase/common/components/upsells/components/DottedBackground";
import { LineDecorator } from "metabase/common/components/upsells/components/LineDecorator";
import { UpsellCardContent } from "metabase/common/components/upsells/components/UpsellCardContent";
import { MonitorMain } from "metabase/monitor/components/MonitorLayout";
import { PLUGIN_ADMIN_SETTINGS } from "metabase/plugins";
import { Stack } from "metabase/ui";

export function MetabotAnalyticsUpsellPage() {
  const campaign = "ai-controls-usage-auditing";
  const location = "ai-controls-usage-auditing-page";

  const { onClick: upgradeOnClick, url: upgradeUrl } =
    PLUGIN_ADMIN_SETTINGS.useUpsellFlow({
      campaign,
      location,
      feature: "ai_controls",
    });

  return (
    <MonitorMain p={0}>
      <DottedBackground p="4rem">
        <Stack align="center" p={40}>
          <LineDecorator>
            <UpsellCardContent
              campaign={campaign}
              location={location}
              title={t`See how your team is using AI`}
              // eslint-disable-next-line metabase/no-literal-metabase-strings -- This string only shows for admins.
              description={t`Track trends of token use, conversations, and messages, and understand what your team is doing with AI in Metabase.`}
              upgradeOnClick={upgradeOnClick}
              upgradeUrl={upgradeUrl}
              image={upsellAiUsageAuditingImage}
            />
          </LineDecorator>
        </Stack>
      </DottedBackground>
    </MonitorMain>
  );
}
