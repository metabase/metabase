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
  return (
    <Badge
      {...badgeProps}
      variant="light"
      color={isSet ? "positive" : "warning"}
    >
      {isSet ? t`Set` : t`Not set`}
    </Badge>
  );
}
