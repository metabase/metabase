import { t } from "ttag";

import { Badge, type BadgeProps } from "metabase/ui";

type HttpRequestValueStatusBadgeProps = Omit<
  BadgeProps,
  "variant" | "color" | "children"
> & {
  /** Whether this instance has set the secret or variable. */
  isSet: boolean;
};

export function HttpRequestValueStatusBadge({
  isSet,
  ...badgeProps
}: HttpRequestValueStatusBadgeProps) {
  const [color, label] = isSet
    ? (["positive", t`Set`] as const)
    : (["warning", t`Not set`] as const);
  return (
    <Badge {...badgeProps} variant="light" color={color}>
      {label}
    </Badge>
  );
}
