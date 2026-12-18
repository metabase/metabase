import { P, match } from "ts-pattern";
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
  const [color, label] = match({ isSet, defaultLabel })
    .with({ isSet: true }, () => ["positive", t`Set`] as const)
    .with(
      { defaultLabel: P.string },
      ({ defaultLabel }) => ["neutral", defaultLabel] as const,
    )
    .otherwise(() => ["warning", t`Not set`] as const);

  return (
    <Badge variant="light" color={color}>
      {label}
    </Badge>
  );
}
