import { match } from "ts-pattern";
import { t } from "ttag";

import { Badge } from "metabase/ui";

type HttpRequestValueStatusBadgeProps = {
  /** Whether this instance has set the secret or variable. */
  isSet: boolean;
  /** Whether its service lists a default for the variable, which applies while it isn't set. */
  hasDefault?: boolean;
};

export function HttpRequestValueStatusBadge({
  isSet,
  hasDefault = false,
}: HttpRequestValueStatusBadgeProps) {
  const [color, label] = match({ isSet, hasDefault })
    .with({ isSet: true }, () => ["positive", t`Set`] as const)
    .with({ hasDefault: true }, () => ["neutral", t`Default in use`] as const)
    .otherwise(() => ["warning", t`Not set`] as const);

  return (
    <Badge variant="light" color={color}>
      {label}
    </Badge>
  );
}
