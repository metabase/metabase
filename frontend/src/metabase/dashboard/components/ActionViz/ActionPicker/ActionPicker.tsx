import cx from "classnames";
import type { MouseEvent } from "react";
import { useMemo, useState } from "react";
import { t } from "ttag";

import {
  useListActionsQuery,
  useListCollectionsQuery,
  useSearchQuery,
} from "metabase/api";
import { CollapseSection } from "metabase/common/components/CollapseSection";
import { EmptyState } from "metabase/common/components/EmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { canAccessDataStudio } from "metabase/common/data-studio/selectors";
import { useToggle } from "metabase/common/hooks/use-toggle";
import CS from "metabase/css/core/index.css";
import { getUserIsAdmin } from "metabase/current-user";
import { ActionCreator } from "metabase/querying/action-creator";
import { useSelector } from "metabase/redux";
import {
  ActionIcon,
  Box,
  Button,
  Flex,
  Icon,
  Modal,
  PREVENT_AUTOCOMPLETE_CLIPPING_MODAL_PROPS,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import type { Card, WritebackAction } from "metabase-types/api";

import S from "./ActionPicker.module.css";
import {
  getDataActions,
  getModelActions,
  sortAndGroupModelActions,
} from "./utils";

type ActionPickerModel = Pick<Card, "id" | "name" | "database_id">;

export function ActionPicker({
  models,
  modelActions,
  dataActions,
  onClick,
  currentAction,
}: {
  models: ActionPickerModel[];
  modelActions: WritebackAction[];
  dataActions: WritebackAction[];
  onClick: (action: WritebackAction) => void;
  currentAction?: WritebackAction;
}) {
  const canCreateDataActions = useSelector(
    (state) => canAccessDataStudio(state) && getUserIsAdmin(state),
  );
  const sortedModels =
    useMemo(
      () => models?.toSorted((a, b) => a.name.localeCompare(b.name)),
      [models],
    ) ?? [];

  const modelActionsByModel = useMemo(
    () => sortAndGroupModelActions(modelActions),
    [modelActions],
  );

  return (
    <div className={CS.scrollY}>
      {sortedModels.map((model) => (
        <ModelActionPicker
          key={model.id}
          model={model}
          modelActions={modelActionsByModel[model.id] ?? []}
          onClick={onClick}
          currentAction={currentAction}
        />
      ))}
      {dataActions.length > 0 && (
        <DataActionPicker
          dataActions={dataActions}
          onClick={onClick}
          currentAction={currentAction}
        />
      )}
      {!sortedModels.length && !dataActions.length && (
        <EmptyState
          className={S.emptyState}
          message={t`No actions found`}
          action={canCreateDataActions && t`Create new action`}
          link={Urls.dataStudioActions()}
        />
      )}
    </div>
  );
}

function DataActionPicker({
  onClick,
  dataActions,
  currentAction,
}: {
  onClick: (newValue: WritebackAction) => void;
  dataActions: WritebackAction[];
  currentAction?: WritebackAction;
}) {
  return (
    <Box className={S.modelCollapseSection}>
      <Box component="h4" px="lg" pt="md">{t`Data actions`}</Box>
      <Box component="ul" px="lg" py="sm">
        {dataActions.map((action) => (
          <ActionItem
            key={action.id}
            action={action}
            isSelected={currentAction?.id === action.id}
            onClick={onClick}
          />
        ))}
      </Box>
    </Box>
  );
}

function ActionItem({
  action,
  isSelected,
  onClick,
  onEdit,
}: {
  action: WritebackAction;
  isSelected: boolean;
  onClick: (action: WritebackAction) => void;
  onEdit?: (action: WritebackAction) => void;
}) {
  return (
    <Flex
      component="li"
      className={cx(CS.cursorPointer, S.itemBackground, {
        [S.selected]: isSelected,
      })}
      justify="space-between"
      align="center"
      px="md"
      py="xs"
      mb={1}
      bdrs="xxs"
      c="core-brand"
      fw="bold"
      role="button"
      aria-selected={isSelected}
      onClick={() => onClick(action)}
      data-testid={`action-item-${action.name}`}
    >
      <span>{action.name}</span>
      {onEdit && action.can_write && (
        <ActionIcon
          variant="subtle"
          onClick={(event: MouseEvent<HTMLButtonElement>) => {
            // we have a click listener on the parent
            event.stopPropagation();
            onEdit(action);
          }}
        >
          <Icon name="pencil" />
        </ActionIcon>
      )}
    </Flex>
  );
}

function ModelActionPicker({
  onClick,
  model,
  modelActions,
  currentAction,
}: {
  onClick: (newValue: WritebackAction) => void;
  model: ActionPickerModel;
  modelActions: WritebackAction[];
  currentAction?: WritebackAction;
}) {
  const isAdmin = useSelector(getUserIsAdmin);
  const [editingActionId, setEditingActionId] = useState<number | undefined>(
    undefined,
  );

  const [
    isActionCreatorOpen,
    { toggle: toggleIsActionCreatorVisible, turnOff: hideActionCreator },
  ] = useToggle();

  const closeModal = () => {
    hideActionCreator();
    setEditingActionId(undefined);
  };

  const hasCurrentAction = currentAction?.model_id === model.id;

  const handleModalSubmit = (updatedAction: WritebackAction) => {
    onClick(updatedAction);
  };

  const newActionButton = isAdmin && (
    <Button
      variant="subtle"
      m="0.25rem 0.75rem"
      onClick={toggleIsActionCreatorVisible}
    >
      {t`Create new action`}
    </Button>
  );

  return (
    <>
      <CollapseSection
        className={S.modelCollapseSection}
        header={<h4>{model.name}</h4>}
        initialState={hasCurrentAction ? "expanded" : "collapsed"}
      >
        {modelActions.length ? (
          <Box component="ul" px="lg" py="sm">
            {modelActions.map((action) => (
              <ActionItem
                key={action.id}
                action={action}
                isSelected={currentAction?.id === action.id}
                onClick={onClick}
                onEdit={(action) => {
                  setEditingActionId(action.id);
                  toggleIsActionCreatorVisible();
                }}
              />
            ))}
            {newActionButton}
          </Box>
        ) : (
          <Box p="lg" c="text-secondary" ta="center">
            <div>{t`There are no actions for this model`}</div>
            {newActionButton}
          </Box>
        )}
      </CollapseSection>
      <Modal
        {...PREVENT_AUTOCOMPLETE_CLIPPING_MODAL_PROPS}
        opened={isActionCreatorOpen}
        onClose={closeModal}
        size="95%"
        withCloseButton={false}
        padding={0}
      >
        <ActionCreator
          modelId={model.id}
          databaseId={model.database_id}
          actionId={editingActionId}
          onClose={closeModal}
          onSubmit={handleModalSubmit}
        />
      </Modal>
    </>
  );
}

type ActionPickerWithModelsProps = {
  currentAction?: WritebackAction;
  onClick: (action: WritebackAction) => void;
};

function ActionPickerWithModels({
  currentAction,
  onClick,
}: ActionPickerWithModelsProps) {
  const {
    data: searchResponse,
    isLoading: isLoadingSearch,
    error: searchError,
  } = useSearchQuery({ models: ["dataset"], context: "entity-picker" });
  const {
    data: actions = [],
    isLoading: isLoadingActions,
    error: actionsError,
  } = useListActionsQuery({});
  const {
    data: dataActionCollections = [],
    isLoading: isLoadingCollections,
    error: collectionsError,
  } = useListCollectionsQuery({ namespace: "data-actions" });
  const models = (searchResponse?.data ?? []).flatMap((result) =>
    typeof result.id === "number"
      ? [
          {
            id: result.id,
            name: result.name,
            database_id: result.database_id,
          },
        ]
      : [],
  );
  const modelActions = getModelActions(actions);
  const dataActions = getDataActions(actions, dataActionCollections);
  const isLoading = isLoadingSearch || isLoadingActions || isLoadingCollections;
  const error = searchError || actionsError || collectionsError;
  return (
    <LoadingAndErrorWrapper loading={isLoading} error={error} noWrapper>
      <ActionPicker
        models={models}
        modelActions={modelActions}
        dataActions={dataActions}
        onClick={onClick}
        currentAction={currentAction}
      />
    </LoadingAndErrorWrapper>
  );
}

export const ConnectedActionPicker = ActionPickerWithModels;
