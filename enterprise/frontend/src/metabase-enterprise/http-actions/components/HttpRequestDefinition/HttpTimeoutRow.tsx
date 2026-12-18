import { MetadataRow } from "metabase/common/data-studio/components/AboutSidebar/MetadataRow";
import { formatDuration } from "metabase/utils/formatting";

import { DEFAULT_TIMEOUT_MS } from "../../utils";
import { ValueSourceBadge, getValueInEffect } from "../HttpDefinitionParts";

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
  const { value, source } = getValueInEffect(timeoutMs, serviceTimeoutMs) ?? {
    value: DEFAULT_TIMEOUT_MS,
    source: "default" as const,
  };
  return (
    <MetadataRow
      icon="hourglass"
      rightSection={<ValueSourceBadge source={source} />}
    >
      {formatDuration(value, {
        duration_unit: "millisecond",
        duration_style: "narrow",
        duration_precision: "millisecond",
      })}
    </MetadataRow>
  );
}
