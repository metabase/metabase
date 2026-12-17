import type { KeyboardEvent, ReactNode } from "react";

import type { IconName } from "metabase-types/api/icon";

import { FixedSizeIcon } from "../../icons/Icon";
import { Group, Stack } from "../../layout";
import { Text, Title } from "../../typography";
import { TestDataCard, type TestDataCardProps } from "../TestDataCard";
import { type TestDestination, getTestLinkProps } from "../test-navigation";

import S from "./TestDetailPage.module.css";

export interface TestDetailPageProps {
  density?: "regular" | "compact";
  children: ReactNode;
}

export function TestDetailPage({
  density = "regular",
  children,
}: TestDetailPageProps) {
  return (
    <div className={S.page} data-density={density}>
      {children}
    </div>
  );
}

export type TestDetailLink = TestDestination & { label: string };

export interface TestDetailHeaderProps {
  title: ReactNode;
  titleAction?: ReactNode;
  icon?: IconName;
  breadcrumbs?: ReactNode;
  actions?: ReactNode;
  "data-testid"?: string;
  navigation?: {
    active: "overview" | "runs";
    overview: TestDetailLink;
    runs: TestDetailLink;
  };
}

function handleTabKey(event: KeyboardEvent<HTMLAnchorElement>) {
  if (event.metaKey || event.ctrlKey || event.altKey || event.shiftKey) {
    return;
  }
  if (event.key === " ") {
    event.preventDefault();
    event.currentTarget.click();
    return;
  }
  const list = event.currentTarget.parentElement;
  if (!list) {
    return;
  }
  const tabs = list.querySelectorAll("a");
  let target: HTMLAnchorElement | undefined;
  switch (event.key) {
    case "ArrowLeft":
    case "ArrowRight":
      target = tabs[0] === event.currentTarget ? tabs[1] : tabs[0];
      break;
    case "Home":
      target = tabs[0];
      break;
    case "End":
      target = tabs[1];
      break;
    default:
      return;
  }
  event.preventDefault();
  target?.focus();
}

export function TestDetailHeader({
  title,
  titleAction,
  icon = "test_tube",
  breadcrumbs,
  actions,
  navigation,
  "data-testid": testId,
}: TestDetailHeaderProps) {
  return (
    <Stack
      gap="var(--test-card-padding, var(--mantine-spacing-lg))"
      data-testid={testId}
    >
      {(breadcrumbs != null || actions != null) && (
        <Group className={S.breadcrumbs} wrap="nowrap" justify="space-between">
          {breadcrumbs}
          {actions}
        </Group>
      )}
      <Group gap="sm" wrap="nowrap">
        <FixedSizeIcon name={icon} c="core-brand" size={20} aria-hidden />
        <Title order={3} className={S.title}>
          {title}
        </Title>
        {titleAction}
      </Group>
      {navigation && (
        <nav>
          <Group role="tablist" gap="xxs">
            {(["overview", "runs"] as const).map((key) => {
              const selected = navigation.active === key;
              const link = navigation[key];
              return (
                <a
                  key={key}
                  className={S.tab}
                  role="tab"
                  tabIndex={selected ? 0 : -1}
                  aria-selected={selected}
                  onKeyDown={handleTabKey}
                  {...getTestLinkProps(link)}
                >
                  {link.label}
                </a>
              );
            })}
          </Group>
        </nav>
      )}
    </Stack>
  );
}

export interface TestDetailSectionProps {
  title: string;
  description?: ReactNode;
  children: ReactNode;
}

export function TestDetailSection({
  title,
  description,
  children,
}: TestDetailSectionProps) {
  return (
    <Stack
      component="section"
      aria-label={title}
      gap="var(--test-card-padding, var(--mantine-spacing-lg))"
    >
      <Stack gap="sm">
        <Title order={4}>{title}</Title>
        {description != null && <Text c="text-secondary">{description}</Text>}
      </Stack>
      <Stack gap="var(--test-cell-padding, var(--mantine-spacing-md))">
        {children}
      </Stack>
    </Stack>
  );
}

export interface TestDataSectionProps extends Omit<
  TestDetailSectionProps,
  "children"
> {
  cards: readonly TestDataCardProps[];
}

export function TestDataSection({ cards, ...section }: TestDataSectionProps) {
  return (
    <TestDetailSection {...section}>
      {cards.map((card) => (
        <TestDataCard key={card.id ?? card.name} {...card} />
      ))}
    </TestDetailSection>
  );
}
