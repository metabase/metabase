import { trackSimpleEvent } from "metabase/analytics";

export function trackPaletteResultsDisplayed(
  requestId: string,
  count: number,
  duration: number,
) {
  // Join to search_query and search_click without collecting the search text again.
  trackSimpleEvent({
    event: "palette_results_displayed",
    event_detail: requestId,
    result: String(count),
    duration_ms: Math.round(duration),
  });
}
