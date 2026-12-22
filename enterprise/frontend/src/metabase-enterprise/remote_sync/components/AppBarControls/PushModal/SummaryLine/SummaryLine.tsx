import { t } from "ttag";

import { Group, Icon, Text } from "metabase/ui";
import type {
  IconName,
  RemoteSyncChangeAction,
  RemoteSyncChangeSummaryLine,
} from "metabase-types/api";

import S from "./SummaryLine.module.css";

type SummaryLineProps = {
  line: RemoteSyncChangeSummaryLine;
  component?: "div" | "li";
  compact?: boolean;
};

/**
 * One line of what a change to a synced item does, such as a question removed from a dashboard, marked as an add, a
 * remove or a change.
 */
export function SummaryLine({
  line,
  component = "div",
  compact = false,
}: SummaryLineProps) {
  return (
    <Group
      component={component}
      gap={compact ? 6 : "sm"}
      wrap="nowrap"
      align="center"
      miw={0}
    >
      <Icon
        name={getActionIcon(line.action)}
        size={compact ? 10 : 12}
        className={S[line.action]}
        aria-label={getActionLabel(line.action)}
      />
      <Text
        fz={compact ? "sm" : "md"}
        c={compact ? "text-secondary" : "text-primary"}
        truncate={compact}
      >
        {line.text}
      </Text>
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
