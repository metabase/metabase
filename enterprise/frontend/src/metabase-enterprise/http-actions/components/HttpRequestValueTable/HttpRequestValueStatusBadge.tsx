import { t } from "ttag";

import { Badge } from "metabase/ui";

type HttpRequestValueStatusBadgeProps = {
  /** Whether this instance has set the secret or variable. */
  isSet: boolean;
  /** What it shows instead of "Not set" when a default applies while it isn't set. */
  defaultLabel?: string;
};

export function HttpRequestValueStatusBadge({
  isSet,
  defaultLabel,
}: HttpRequestValueStatusBadgeProps) {
  const [color, state] = isSet
    ? (["positive", t`Set`] as const)
    : defaultLabel !== undefined
      ? (["neutral", defaultLabel] as const)
      : (["warning", t`Not set`] as const);
  return (
    <Badge variant="light" color={color}>
      {state}
    </Badge>
  );
}
