import { t } from "ttag";

import { Box, Group, Icon, Text } from "metabase/ui";
import type {
  IconName,
  RemoteSyncChangeAction,
  RemoteSyncChangeSummaryLine,
  RemoteSyncEditor,
} from "metabase-types/api";

import { EditorAvatars } from "../EditorAvatars";

import S from "./SummaryLine.module.css";

type SummaryLineProps = {
  line: RemoteSyncChangeSummaryLine;
  editors: RemoteSyncEditor[];
};

/**
 * One line of what a change to a synced item does, such as a question removed from a dashboard, marked as an add, a
 * remove or a change, with the people who made it on the right.
 */
export function SummaryLine({ line, editors }: SummaryLineProps) {
  return (
    <Group component="li" gap="sm" wrap="nowrap" miw={0}>
      <Icon
        name={getActionIcon(line.action)}
        size={12}
        className={S[line.action]}
        aria-label={getActionLabel(line.action)}
      />
      <Text miw={0}>{line.text}</Text>
      <Box ml="auto">
        <EditorAvatars editors={editors} />
      </Box>
    </Group>
  );
}

function getActionIcon(action: RemoteSyncChangeAction): IconName {
  switch (action) {
    case "add":
      return "add";
    case "remove":
      return "dash";
    case "change":
      return "pencil";
  }
}

function getActionLabel(action: RemoteSyncChangeAction): string {
  switch (action) {
    case "add":
      return t`Added`;
    case "remove":
      return t`Removed`;
    case "change":
      return t`Changed`;
  }
}
