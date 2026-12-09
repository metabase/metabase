import type { ReactNode } from "react";
import { t } from "ttag";

import { MetadataCard } from "metabase/common/data-studio/components/AboutSidebar/MetadataCard";
import { MetadataRow } from "metabase/common/data-studio/components/AboutSidebar/MetadataRow";
import CS from "metabase/css/core/index.css";
import { Badge, Code, Group, Stack, Text } from "metabase/ui";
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
  // a fallback that may be undefined, such as `isGraphql ? X : undefined`, takes the overload that may give none
  fallback: NonNullable<T>,
): ValueInEffect<T>;
export function getValueInEffect<T>(
  own: T | undefined,
  service: T | undefined,
  fallback?: T,
): ValueInEffect<T> | undefined;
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
  /** A template or a path, shown as written. */
  value?: string;
  /** What follows the value in secondary text, such as a result field's type. */
  note?: string;
  rightSection?: ReactNode;
};

/** A row of a name and its value: a query parameter, a header, a form field, or a result field and its path. */
export function NamedValueRow({
  icon,
  name,
  value,
  note,
  rightSection,
}: NamedValueRowProps) {
  return (
    <MetadataRow icon={icon} rightSection={rightSection}>
      <Text component="span" fw="bold">
        {name}
      </Text>
      {value !== undefined && (
        <>
          {" "}
          <TemplateCode>{value}</TemplateCode>
        </>
      )}
      {note !== undefined && (
        <>
          {" "}
          <Text component="span" c="text-secondary">
            {note}
          </Text>
        </>
      )}
    </MetadataRow>
  );
}

type DefinitionItemProps = {
  label: string;
  /** What follows the label, such as the placeholder that uses it, its type and its status. */
  details?: ReactNode;
  children: ReactNode;
};

/** An item of a list in a definition, a region named by its label: its label line, then a card of its rows. */
export function DefinitionItem({
  label,
  details,
  children,
}: DefinitionItemProps) {
  return (
    <Stack component="section" aria-label={label} gap="sm">
      <Group gap="sm">
        <Text fw="bold">{label}</Text>
        {details}
      </Group>
      <MetadataCard withConnector={false}>{children}</MetadataCard>
    </Stack>
  );
}
