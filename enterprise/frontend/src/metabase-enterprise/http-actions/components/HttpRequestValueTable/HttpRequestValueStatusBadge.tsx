import { t } from "ttag";

import { Badge, type BadgeProps } from "metabase/ui";

type HttpRequestValueStatusBadgeProps = Omit<
  BadgeProps,
  "variant" | "color" | "children"
> & {
  /** Whether this instance has set the secret or variable. */
  isSet: boolean;
  /** What it shows instead of "Not set" when a default applies while it isn't set. */
  defaultLabel?: string;
};

export function HttpRequestValueStatusBadge({
  isSet,
  defaultLabel,
  ...badgeProps
}: HttpRequestValueStatusBadgeProps) {
  const [color, label] = isSet
    ? (["positive", t`Set`] as const)
    : defaultLabel !== undefined
      ? (["neutral", defaultLabel] as const)
      : (["warning", t`Not set`] as const);
  return (
    <Badge {...badgeProps} variant="light" color={color}>
      {label}
    </Badge>
  );
}
