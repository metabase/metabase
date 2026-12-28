import { trackSimpleEvent } from "metabase/analytics";
import type { ModelPersistenceAlertTriggeredFrom } from "metabase/plugins";
import type { CardId } from "metabase-types/api";

export function trackModelPersistenceAlertLinkClicked({
  modelId,
  triggeredFrom,
}: {
  modelId: CardId | undefined;
  triggeredFrom: ModelPersistenceAlertTriggeredFrom;
}) {
  trackSimpleEvent({
    event: "model_persistence_alert_link_clicked",
    target_id: modelId ?? null,
    triggered_from: triggeredFrom,
  });
}
