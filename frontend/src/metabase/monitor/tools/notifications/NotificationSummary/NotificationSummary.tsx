import { dayjs } from "metabase/dayjs";
import { FixedSizeIcon, Flex, Stack, Text, Tooltip } from "metabase/ui";
import type { NotificationRunSummary } from "metabase-types/api";

import { formatRelativeDate } from "../NotificationsAdminPage/utils";

import S from "./NotificationSummary.module.css";

type Props = {
  run: NotificationRunSummary | null;
  isCompact?: boolean;
};

export const NotificationSummary = ({ run, isCompact }: Props) => {
  const isFailing = run?.status === "failing";
  const isSkipped = run?.status === "skipped";
  const error = isFailing || isSkipped ? run.error : null;

  if (!run) {
    return formatRelativeDate(null);
  }

  return (
    <Stack gap="xxs">
      <Flex gap="sm" align="center">
        <Tooltip label={dayjs(run.at).fromNow()}>
          <Text size="md" c="text-primary" component="span">
            {formatRelativeDate(run.at)}
          </Text>
        </Tooltip>
        {isCompact && isFailing && (
          <Tooltip label={error} disabled={!error}>
            <FixedSizeIcon name="warning_round" c="feedback-negative" />
          </Tooltip>
        )}
      </Flex>
      {!isCompact && isFailing && (
        <Flex align="center" gap="xxs">
          {error && (
            <Text size="sm" c="feedback-negative" className={S.ErrorText}>
              {error}
            </Text>
          )}
          <FixedSizeIcon name="warning_round" c="feedback-negative" />
        </Flex>
      )}
      {!isCompact && isSkipped && error && (
        <Text size="sm" c="text-secondary" className={S.ErrorText}>
          {error}
        </Text>
      )}
    </Stack>
  );
};
