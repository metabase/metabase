import { msgid, ngettext, t } from "ttag";

import { Text } from "metabase/ui";

const EXACT_DURATION_THRESHOLD_MS = 5000;

const formatDuration = (totalSeconds: number): string => {
  const minutes = Math.floor(totalSeconds / 60);
  const seconds = totalSeconds % 60;

  if (minutes === 0) {
    return ngettext(msgid`${seconds} second`, `${seconds} seconds`, seconds);
  } else if (seconds === 0) {
    return ngettext(msgid`${minutes} minute`, `${minutes} minutes`, minutes);
  } else if (seconds === 1) {
    return ngettext(
      msgid`${minutes} minute ${seconds} second`,
      `${minutes} minutes ${seconds} second`,
      minutes,
    );
  } else {
    return ngettext(
      msgid`${minutes} minute ${seconds} seconds`,
      `${minutes} minutes ${seconds} seconds`,
      minutes,
    );
  }
};

const replyDurationLabel = (elapsedMs: number): string =>
  elapsedMs < EXACT_DURATION_THRESHOLD_MS
    ? t`Worked briefly`
    : t`Worked for ${formatDuration(Math.round(elapsedMs / 1000))}`;

type MetabotReplyDurationProps = {
  /** How long the server worked on the reply. */
  elapsedMs: number;
};

export const MetabotReplyDuration = ({
  elapsedMs,
}: MetabotReplyDurationProps) => (
  <Text size="sm" c="text-secondary" data-testid="metabot-reply-duration">
    {replyDurationLabel(elapsedMs)}
  </Text>
);
