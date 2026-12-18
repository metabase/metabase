import { useRomansVersion } from "metabase/common/components/PrototypeBar/use-romans-version";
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
  const [isRomansVersion] = useRomansVersion();
  // PROTOTYPE: in a table, Roman's version lets the date take the cell's color.
  const dateColor = isRomansVersion && isCompact ? undefined : "text-primary";
  const isFailing = run?.status === "failing";
  const error = isFailing ? run.error : null;

  if (!run) {
    return formatRelativeDate(null);
  }

  return (
    <Stack gap="xxs">
      <Flex gap="sm" align="center">
        <Tooltip label={dayjs(run.at).fromNow()}>
          <Text size="md" c={dateColor} component="span">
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
    </Stack>
  );
};
