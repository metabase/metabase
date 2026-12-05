import { trackSimpleEvent } from "metabase/analytics";

export function trackDataAppGuideOpened() {
  trackSimpleEvent({
    event: "data_app_guide_opened",
    triggered_from: "nav-item",
  });
}
