import type { ReactNode } from "react";

import { Icon } from "../../icons/Icon";
import { Flex, Group, Stack } from "../../layout";
import { Anchor, Text, Title } from "../../typography";
import { Box } from "../../utils/Box";
import { Divider } from "../../utils/Divider";
import { Badge } from "../Badge";
import { Card } from "../Card";
import { getTestLinkProps } from "../test-navigation";

export interface TestRunFinding {
  name: string;
  status: string;
  failed?: boolean;
  href?: string;
  onNavigate?: () => void;
  description?: string;
  body?: ReactNode;
  notes?: readonly string[];
}

export interface TestRunDetailProps {
  title: string;
  infoTitle: string;
  info: readonly { label: string; value: ReactNode }[];
  subject?: ReactNode;
  actions?: ReactNode;
  message?: ReactNode;
  findings?: readonly TestRunFinding[];
}

const PADDING = "var(--test-card-padding, var(--mantine-spacing-lg))";

export function TestRunDetail({
  title,
  infoTitle,
  info,
  subject,
  actions,
  message,
  findings,
}: TestRunDetailProps) {
  return (
    <Flex
      align="start"
      wrap="wrap"
      gap="var(--test-run-padding, var(--mantine-spacing-xl))"
      data-testid="data-test-run"
    >
      <Stack
        component="section"
        aria-label={title}
        flex="1 1 30rem"
        miw={0}
        gap={PADDING}
      >
        <Title order={4}>{title}</Title>
        {message != null && <Box c="text-secondary">{message}</Box>}
        {findings?.map((finding) => (
          <Finding key={finding.name} {...finding} />
        ))}
      </Stack>
      <Stack flex="0 1 20rem" miw={0} gap={PADDING}>
        {subject}
        <Card
          p={0}
          shadow="none"
          withBorder
          role="region"
          aria-label={infoTitle}
        >
          {info.map(({ label, value }, index) => (
            <Box key={label}>
              {index > 0 && <Divider />}
              <Stack role="group" aria-label={label} gap="xxs" p={PADDING}>
                <Box c="text-secondary" fz="sm" lh="h5">
                  {label}
                </Box>
                <Box lh="h4">{value}</Box>
              </Stack>
            </Box>
          ))}
        </Card>
        {actions != null && (
          <Group gap="lg" justify="end">
            {actions}
          </Group>
        )}
      </Stack>
    </Flex>
  );
}

function Finding({
  name,
  status,
  failed,
  href,
  onNavigate,
  description,
  body,
  notes,
}: TestRunFinding) {
  return (
    <Card withBorder p={0} role="group" aria-label={name}>
      <Group
        gap="sm"
        px={PADDING}
        py="var(--test-cell-padding, var(--mantine-spacing-md))"
      >
        <Icon name="list" c="core-brand" aria-hidden />
        {href ? (
          <Anchor {...getTestLinkProps({ href, onNavigate })} fw="bold">
            {name}
          </Anchor>
        ) : (
          <Text fw="bold">{name}</Text>
        )}
        <Group gap="md" ms="auto">
          {description && <Text c="text-secondary">{description}</Text>}
          <Badge
            variant="light"
            color={failed ? "negative" : "positive"}
            size="sm"
          >
            {status}
          </Badge>
        </Group>
      </Group>
      {body}
      {notes?.map((note) => (
        <Box key={note}>
          <Divider />
          <Text c="text-secondary" px={PADDING} py="md">
            {note}
          </Text>
        </Box>
      ))}
    </Card>
  );
}
