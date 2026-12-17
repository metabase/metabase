import type { ReactNode } from "react";
import { t } from "ttag";

import { Alert } from "../../feedback/Alert";
import { Icon } from "../../icons/Icon";
import { Group, Stack } from "../../layout";
import { Anchor } from "../../typography/Anchor";
import { Text } from "../../typography/Text";
import { Box } from "../../utils/Box";
import { Card } from "../Card";
import { type TestDestination, getTestLinkProps } from "../test-navigation";

import { TestDetailSection } from "./TestDetailPage";
import { type TestRunAction, TestRunButton } from "./TestRunButton";

export type { TestRunAction } from "./TestRunButton";

export interface TestOverviewRunState {
  status:
    | "loading"
    | "unavailable"
    | "started"
    | "passed"
    | "failed"
    | "error"
    | "timeout"
    | "missing"
    | "refused"
    | "forbidden";
  scope?: "latest" | "selected";
  relativeTime?: string;
  runLink?: TestDestination;
  message?: string;
}

export interface TestOverviewRunProps {
  title?: string;
  description: string;
  neverRunMessage?: string;
  lastRun?: TestOverviewRunState | null;
  warning?: ReactNode;
  runAction: TestRunAction;
}

const STATUS_ICONS = {
  running: { name: "sync", c: "text-primary" },
  passed: { name: "check_filled", c: "feedback-positive" },
  failed: { name: "warning", c: "feedback-negative" },
  idle: { name: "calendar", c: "text-secondary" },
} as const;

export function TestOverviewRun({
  title = t`Run this test`,
  description,
  neverRunMessage = t`This test hasn't been run before.`,
  lastRun,
  warning,
  runAction,
}: TestOverviewRunProps) {
  const { status, message } = getRunSummary(lastRun, neverRunMessage);
  const hasResult = status === "passed" || status === "failed";
  return (
    <TestDetailSection title={title} description={description}>
      <Card
        p="var(--test-run-padding, var(--mantine-spacing-xl))"
        shadow="none"
        withBorder
      >
        <Stack gap="var(--test-run-padding, var(--mantine-spacing-xl))">
          {warning != null && (
            <Alert color="warning" icon={<Icon name="warning" aria-hidden />}>
              {warning}
            </Alert>
          )}
          <Group gap="xl" justify="space-between">
            <Group
              gap="sm"
              miw={0}
              data-testid={status === "idle" ? undefined : "run-status"}
            >
              <Icon {...STATUS_ICONS[status]} aria-hidden />
              <Box role="status">{message}</Box>
              {hasResult && lastRun?.runLink && (
                <Anchor {...getTestLinkProps(lastRun.runLink)} lh="inherit">
                  {t`View run`}
                </Anchor>
              )}
            </Group>
            <Box ms="auto">
              <TestRunButton action={runAction} />
            </Box>
          </Group>
          {hasResult && lastRun?.message && (
            <Text c="text-secondary" lineClamp={2}>
              {lastRun.message}
            </Text>
          )}
        </Stack>
      </Card>
    </TestDetailSection>
  );
}

function getRunSummary(
  run: TestOverviewRunState | null | undefined,
  neverRunMessage: string,
): { status: keyof typeof STATUS_ICONS; message: string } {
  const time = run?.relativeTime;
  const selected = run?.scope === "selected";
  switch (run?.status) {
    case undefined:
      return { status: "idle", message: neverRunMessage };
    case "loading":
      return { status: "idle", message: t`Loading…` };
    case "unavailable":
      return { status: "idle", message: t`No run results available.` };
    case "started":
      return { status: "running", message: t`Run in progress…` };
    case "passed":
      if (selected) {
        return {
          status: "passed",
          message: time ? t`Passed ${time}.` : t`Passed.`,
        };
      }
      return {
        status: "passed",
        message: time ? t`Last run passed ${time}.` : t`Last run passed.`,
      };
    case "timeout":
      if (selected) {
        return {
          status: "failed",
          message: time ? t`Timed out ${time}.` : t`Timed out.`,
        };
      }
      return {
        status: "failed",
        message: time ? t`Last run timed out ${time}.` : t`Last run timed out.`,
      };
    case "missing":
      return {
        status: "failed",
        message: t`This run couldn't find the test.`,
      };
    case "refused":
      return { status: "failed", message: t`This run couldn't start.` };
    case "forbidden":
      return {
        status: "failed",
        message: t`You don't have access to this run.`,
      };
    case "error":
    case "failed":
      if (selected) {
        return {
          status: "failed",
          message: time ? t`Failed ${time}.` : t`Failed.`,
        };
      }
      return {
        status: "failed",
        message: time ? t`Last run failed ${time}.` : t`Last run failed.`,
      };
  }
}
