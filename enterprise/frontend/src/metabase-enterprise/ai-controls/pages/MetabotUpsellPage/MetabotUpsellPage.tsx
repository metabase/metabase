import { DottedBackground } from "metabase/common/components/upsells/components/DottedBackground";
import { LineDecorator } from "metabase/common/components/upsells/components/LineDecorator";
import { UpsellCardContent } from "metabase/common/components/upsells/components/UpsellCardContent";
import { PLUGIN_ADMIN_SETTINGS } from "metabase/plugins";
import { Stack } from "metabase/ui";

export function MetabotUpsellPage({
  campaign,
  location,
  title,
  description,
  image,
}: {
  campaign: string;
  location: string;
  title: string;
  description: string;
  image: string;
}) {
  const { onClick: upgradeOnClick, url: upgradeUrl } =
    PLUGIN_ADMIN_SETTINGS.useUpsellFlow({
      campaign,
      location,
      feature: "ai_controls",
    });

  return (
    <DottedBackground p="4rem">
      <Stack align="center" p={40}>
        <LineDecorator>
          <UpsellCardContent
            campaign={campaign}
            location={location}
            title={title}
            description={description}
            upgradeOnClick={upgradeOnClick}
            upgradeUrl={upgradeUrl}
            image={image}
          />
        </LineDecorator>
      </Stack>
    </DottedBackground>
  );
}
