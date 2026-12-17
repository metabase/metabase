import type { ReactNode } from "react";
import { msgid, ngettext, t } from "ttag";

import { RingProgress } from "../../feedback/RingProgress";
import { Group, Stack } from "../../layout";
import { Text } from "../../typography/Text";
import { Card } from "../Card";

import { TestResultIndicator } from "./TestResultIndicator";
import { type TestResultSet, getResultSummary } from "./outcomes";

export interface TestResultSummaryProps extends TestResultSet {
  "aria-label"?: string;
  details?: ReactNode;
}

export function TestResultSummary(props: TestResultSummaryProps) {
  const { loading, incomplete, details } = props;
  const { title, outcome, percent, counts, total } = getResultSummary(props);
  const { passed, failed, error, running, none } = counts;
  const metrics = [
    { label: incomplete ? t`Visible tests` : t`Tests`, value: total },
    { label: t`Passed`, value: passed },
    { label: t`Failed`, value: failed },
    ...(error ? [{ label: t`Errors`, value: error }] : []),
    ...(running ? [{ label: t`In progress`, value: running }] : []),
    ...(none ? [{ label: t`No result`, value: none }] : []),
  ];
  return (
    <Card
      withBorder
      shadow="none"
      flex="none"
      role="group"
      aria-label={props["aria-label"] ?? t`Latest test results`}
    >
      <Stack gap="md">
        <Group gap="xl">
          <Group gap="md" wrap="nowrap">
            <TestResultIndicator outcome={outcome} size={28} />
            <Stack gap="xs">
              <Text role="status" fw="bold" size="lg">
                {title}
              </Text>
              {!loading && total > 0 && (
                <Text c="text-secondary" size="sm">
                  {incomplete
                    ? ngettext(
                        msgid`${passed} of ${total} visible test passed`,
                        `${passed} of ${total} visible tests passed`,
                        total,
                      )
                    : t`${passed} of ${total} passed`}
                </Text>
              )}
            </Stack>
            {percent !== undefined && (
              <RingProgress
                role="img"
                aria-label={t`Pass rate: ${percent}%`}
                size={64}
                thickness={6}
                style={{ flexShrink: 0 }}
                sections={[
                  { value: (100 * passed) / total, color: "feedback-positive" },
                  { value: (100 * failed) / total, color: "feedback-negative" },
                  { value: (100 * error) / total, color: "feedback-warning" },
                ]}
                label={
                  <Text fw="bold" ta="center" size="sm">
                    {percent}%
                  </Text>
                }
              />
            )}
          </Group>
          {!loading && total > 0 && (
            <Group gap="xl" component="dl" m={0}>
              {metrics.map(({ label, value }) => (
                <Stack gap="xs" key={label}>
                  <Text component="dt" c="text-secondary" size="sm">
                    {label}
                  </Text>
                  <Text component="dd" m={0} fw="bold" size="lg">
                    {value}
                  </Text>
                </Stack>
              ))}
            </Group>
          )}
        </Group>
        {details}
      </Stack>
    </Card>
  );
}
