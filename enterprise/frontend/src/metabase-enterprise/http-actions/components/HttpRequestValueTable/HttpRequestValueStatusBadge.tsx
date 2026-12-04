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
  if (!isSet && defaultLabel !== undefined) {
    return (
      <Badge {...badgeProps} variant="light" color="neutral">
        {defaultLabel}
      </Badge>
    );
  }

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
