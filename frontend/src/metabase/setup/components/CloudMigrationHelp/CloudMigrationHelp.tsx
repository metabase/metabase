import { t } from "ttag";

import { HelpCard } from "metabase/common/components/HelpCard";
import { useDocsUrl } from "metabase/common/hooks";
import { useSetting } from "metabase/settings";

import { useStep } from "../../useStep";
import { SetupCardContainer } from "../SetupCardContainer";

export const CloudMigrationHelp = () => {
  const { isStepActive } = useStep("completed");
  const isHosted = useSetting("is-hosted?");
  const { url: migrationGuideUrl } = useDocsUrl("cloud/migrate/guide", {
    latest: true,
    utm: { utm_campaign: "setup", utm_content: "setup-cloud_migration" },
  });

  const isVisible = isHosted && isStepActive;

  return (
    <SetupCardContainer isVisible={isVisible}>
      <HelpCard
        title={t`Migrating from self-hosted?`}
        helpUrl={migrationGuideUrl}
      >{t`Check out our docs for how to migrate your self-hosted instance to Cloud.`}</HelpCard>
    </SetupCardContainer>
  );
};
