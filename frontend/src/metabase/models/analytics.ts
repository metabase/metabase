import { trackSimpleEvent } from "metabase/analytics";

export type ModelActionsMigrationLinkTriggeredFrom = "model_actions_alert";

export function trackModelActionsMigrationLinkClicked({
  triggeredFrom,
}: {
  triggeredFrom: ModelActionsMigrationLinkTriggeredFrom;
}) {
  trackSimpleEvent({
    event: "model_actions_migration_link_clicked",
    triggered_from: triggeredFrom,
  });
}
