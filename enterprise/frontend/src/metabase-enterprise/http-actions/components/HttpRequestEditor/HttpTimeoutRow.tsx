import { MetadataRow } from "metabase/common/data-studio/components/AboutSidebar/MetadataRow";
import { formatDuration } from "metabase/utils/formatting";

import { DEFAULT_TIMEOUT_MS } from "../../utils";
import { type ValueSource, ValueSourceBadge } from "../HttpActionForm";

type HttpTimeoutRowProps = {
  /** The timeout the action, or the service, sets itself. */
  timeoutMs: number | undefined;
  /** For an action, its service's timeout, which applies while the action sets none. */
  serviceTimeoutMs?: number;
};

/** The timeout in effect, and where it comes from when it isn't set here. */
export function HttpTimeoutRow({
  timeoutMs,
  serviceTimeoutMs,
}: HttpTimeoutRowProps) {
  const { effectiveMs, source } = getEffectiveTimeout(
    timeoutMs,
    serviceTimeoutMs,
  );
  return (
    <MetadataRow
      icon="hourglass"
      rightSection={
        source !== undefined && <ValueSourceBadge source={source} />
      }
    >
      {formatDuration(effectiveMs, {
        duration_unit: "millisecond",
        duration_style: "narrow",
        duration_precision: "millisecond",
      })}
    </MetadataRow>
  );
}

function getEffectiveTimeout(
  timeoutMs: number | undefined,
  serviceTimeoutMs: number | undefined,
): { effectiveMs: number; source?: ValueSource } {
  if (timeoutMs !== undefined) {
    return { effectiveMs: timeoutMs };
  }
  if (serviceTimeoutMs !== undefined) {
    return { effectiveMs: serviceTimeoutMs, source: "service" };
  }
  return { effectiveMs: DEFAULT_TIMEOUT_MS, source: "default" };
}
