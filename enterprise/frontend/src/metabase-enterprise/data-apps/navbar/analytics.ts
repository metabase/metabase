import { trackSimpleEvent } from "metabase/analytics";

type DataAppGuideNavLocation = "nav-item" | "nav-heading";

export function trackDataAppGuideOpened(
  triggeredFrom: DataAppGuideNavLocation,
) {
  trackSimpleEvent({
    event: "data_app_guide_opened",
    triggered_from: triggeredFrom,
  });
}
