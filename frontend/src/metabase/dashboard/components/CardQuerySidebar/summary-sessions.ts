/* oxlint-disable boundaries/element-types, metabase/enforce-module-public-api --
   PROTOTYPE: the summarize wells live inside the query builder for now. To ship this, they'd move
   somewhere both the query builder and the dashboard can import from. */
import type { SummarySession } from "metabase/query_builder/components/view/SummarySidebar/summary-session";
import type { DashCardId } from "metabase-types/api";

// PROTOTYPE: in memory only, like the summarize sidebar's own session. What's in a card's wells is
// gone after a reload; the card keeps the query they built.
const sessions = new Map<DashCardId, SummarySession>();

export function getCardSummarySession(dashcardId: DashCardId) {
  return sessions.get(dashcardId);
}

export function rememberCardSummarySession(
  dashcardId: DashCardId,
  session: SummarySession,
) {
  sessions.set(dashcardId, session);
}
