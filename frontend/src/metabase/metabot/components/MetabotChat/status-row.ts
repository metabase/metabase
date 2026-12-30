import type { MetabotMessage } from "metabase/metabot/state/types";

/**
 * Whether an agent message renders a status row after its parts. A done or
 * streaming reply has none, and a reply in progress has none once it shows a
 * part. `shownPartCount` is the number of parts the message renders.
 */
export function hasMessageStatusRow(
  status: MetabotMessage["status"],
  shownPartCount: number,
): boolean {
  return (
    status.type !== "done" &&
    status.type !== "streaming" &&
    !(status.type === "in_progress" && shownPartCount > 0)
  );
}
