import type { ReactNode } from "react";
import { t } from "ttag";

import { ActionIcon, Box, Button, Flex, Icon, Menu, Text } from "metabase/ui";
import type { CardId, DashboardId, TableId } from "metabase-types/api";

import type { QuestionPart } from "../CardQuerySidebar";
import { DraggableQuestionList } from "../QuestionDrag/DraggableQuestionList";
import S from "../QuestionDrag/QuestionDrag.module.css";

interface AddPanelProps {
  /** Its own questions are listed too */
  dashboardId?: DashboardId;
  isDraggable?: boolean;
  /** The button that makes something new, in the panel's header */
  newButton: ReactNode;
  onAdd: (cardId: CardId) => void;
  /** Without it, a metric is added as a question is */
  onAddMetric?: (cardId: CardId) => void;
  onAddMeasure: (measure: { measureId: number; tableId: TableId }) => void;
  onAddPart: (added: { cardId: CardId; part: QuestionPart }) => void;
  onClose: () => void;
}

/**
 * PROTOTYPE: the "Add" side panel, of a dashboard or a document.
 * Figma: "Replace the visualizer", nodes 132:7472 (the panel) and 133:8476 (the "New" menu).
 */
export function AddPanel({
  dashboardId,
  isDraggable,
  newButton,
  onAdd,
  onAddMetric,
  onAddMeasure,
  onAddPart,
  onClose,
}: AddPanelProps) {
  return (
    <Box
      component="aside"
      className={S.addPanel}
      data-testid="add-card-sidebar"
    >
      <Flex className={S.addPanelHeader}>
        <Text fw="bold" lh="1rem">{t`Add`}</Text>
        <Flex align="center" gap="md">
          {newButton}
          <ActionIcon
            variant="subtle"
            w="2rem"
            h="2rem"
            c="text-primary"
            aria-label={t`Close`}
            onClick={onClose}
          >
            <Icon name="close" />
          </ActionIcon>
        </Flex>
      </Flex>
      <DraggableQuestionList
        dashboardId={dashboardId}
        isDraggable={isDraggable}
        onAdd={onAdd}
        onAddMetric={onAddMetric}
        onAddMeasure={onAddMeasure}
        onAddPart={onAddPart}
      />
    </Box>
  );
}

/** "New": a question written in the notebook, or an SQL query when `onNewSql` is given. */
export function NewCardMenu({
  onNewQuestion,
  onNewSql,
}: {
  onNewQuestion: () => void;
  onNewSql?: () => void;
}) {
  return (
    <Menu position="bottom-end">
      <Menu.Target>
        <Button
          variant="subtle"
          size="compact-md"
          leftSection={<Icon name="add" />}
        >
          {t`New`}
        </Button>
      </Menu.Target>
      <Menu.Dropdown>
        <Menu.Item
          leftSection={<Icon name="notebook" />}
          onClick={onNewQuestion}
        >{t`Question`}</Menu.Item>
        {onNewSql != null && (
          <Menu.Item
            leftSection={<Icon name="sql" />}
            onClick={onNewSql}
          >{t`SQL query`}</Menu.Item>
        )}
      </Menu.Dropdown>
    </Menu>
  );
}
