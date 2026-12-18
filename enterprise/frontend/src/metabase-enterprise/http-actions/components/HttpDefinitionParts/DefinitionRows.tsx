import type { ReactNode } from "react";
import { t } from "ttag";

import { MetadataRow } from "metabase/common/data-studio/components/AboutSidebar/MetadataRow";
import CS from "metabase/css/core/index.css";
import { Badge, Code, Text } from "metabase/ui";
import type { IconName } from "metabase-types/api";

/** Where a value in effect comes from while the action, or the service, doesn't set it. */
type ValueSource = "service" | "default";

type ValueInEffect<T> = {
  value: T;
  /** None for a value set here. */
  source?: ValueSource;
};

/** The value set here, else the service's, else `fallback`, with where it comes from; undefined without any. */
export function getValueInEffect<T>(
  own: T | undefined,
  service: T | undefined,
  fallback?: T,
): ValueInEffect<T> | undefined {
  if (own !== undefined) {
    return { value: own };
  }
  if (service !== undefined) {
    return { value: service, source: "service" };
  }
  return fallback === undefined
    ? undefined
    : { value: fallback, source: "default" };
}

/** Where a value in effect comes from; nothing for a value set here. */
export function ValueSourceBadge({
  source,
}: {
  source: ValueSource | undefined;
}) {
  if (source === undefined) {
    return null;
  }
  return (
    <Badge variant="light" color="neutral">
      {source === "service" ? t`From the service` : t`Default`}
    </Badge>
  );
}

/** A template, a URL or a path in the response, as written. */
export function TemplateCode({ children }: { children: string }) {
  return <Code className={CS.textBreakAll}>{children}</Code>;
}

/** A row of `description`, muted while there is none. */
export function DescriptionRow({
  description,
}: {
  description: string | null | undefined;
}) {
  const hasDescription =
    description !== null && description !== undefined && description !== "";
  return (
    <MetadataRow icon="document" muted={!hasDescription}>
      {hasDescription ? description : t`No description`}
    </MetadataRow>
  );
}

type NamedValueRowProps = {
  icon: IconName;
  name: string;
  /** A template, shown as written. */
  value: string;
  rightSection?: ReactNode;
};

/** A row of a name and its value: a query parameter, a header or a form field. */
export function NamedValueRow({
  icon,
  name,
  value,
  rightSection,
}: NamedValueRowProps) {
  return (
    <MetadataRow icon={icon} rightSection={rightSection}>
      <Text component="span" fw="bold">
        {name}
      </Text>{" "}
      <TemplateCode>{value}</TemplateCode>
    </MetadataRow>
  );
}
