import { match } from "ts-pattern";
import { t } from "ttag";

import { Badge } from "metabase/ui";

type HttpRequestValueStatusBadgeProps = {
  /** Whether this instance has set the secret or variable. */
  isSet: boolean;
};

export function HttpRequestValueStatusBadge({
  isSet,
}: HttpRequestValueStatusBadgeProps) {
  const [color, label] = match({ isSet })
    .with({ isSet: true }, () => ["positive", t`Set`] as const)
    .otherwise(() => ["warning", t`Not set`] as const);

  return (
    <Badge variant="light" color={color}>
      {label}
    </Badge>
  );
}
