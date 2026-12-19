import cx from "classnames";
import { useMemo } from "react";
import { t } from "ttag";

import { useListActionsQuery, useListCollectionsQuery } from "metabase/api";
import { CollapseSection } from "metabase/common/components/CollapseSection";
import { EmptyState } from "metabase/common/components/EmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import CS from "metabase/css/core/index.css";
import { Box } from "metabase/ui";
import type { Collection, WritebackAction } from "metabase-types/api";

import S from "./ActionPicker.module.css";
import {
  getActionCollectionId,
  sortAndGroupActions,
  sortCollections,
} from "./utils";

type ActionPickerProps = {
  collections: Collection[];
  actions: WritebackAction[];
  onClick: (action: WritebackAction) => void;
  currentAction?: WritebackAction;
};

export function ActionPicker({
  collections,
  actions,
  onClick,
  currentAction,
}: ActionPickerProps) {
  const sortedCollections = useMemo(
    () => sortCollections(collections),
    [collections],
  );

  const actionsByCollection = useMemo(
    () => sortAndGroupActions(actions),
    [actions],
  );

  return (
    <div className={CS.scrollY}>
      {sortedCollections.map((collection) => (
        <CollectionActionPicker
          key={collection.id}
          collection={collection}
          actions={actionsByCollection[collection.id] ?? []}
          onClick={onClick}
          currentAction={currentAction}
        />
      ))}
      {!sortedCollections.length && (
        <EmptyState
          className={S.emptyState}
          message={t`No data actions found`}
        />
      )}
    </div>
  );
}

type CollectionActionPickerProps = {
  collection: Collection;
  actions: WritebackAction[];
  onClick: (newValue: WritebackAction) => void;
  currentAction?: WritebackAction;
};

function CollectionActionPicker({
  collection,
  actions,
  onClick,
  currentAction,
}: CollectionActionPickerProps) {
  const hasCurrentAction =
    currentAction != null &&
    getActionCollectionId(currentAction) === collection.id;

  return (
    <CollapseSection
      className={S.collectionCollapseSection}
      header={<h4>{collection.name}</h4>}
      initialState={hasCurrentAction ? "expanded" : "collapsed"}
    >
      {actions.length ? (
        <Box component="ul" px="lg" py="sm">
          {actions.map((action) => (
            <Box
              key={action.id}
              component="li"
              className={cx(CS.cursorPointer, S.itemBackground, {
                [S.selected]: currentAction?.id === action.id,
              })}
              px="md"
              py="xs"
              mb={1}
              bdrs="xxs"
              c="core-brand"
              fw="bold"
              role="button"
              aria-selected={currentAction?.id === action.id}
              onClick={() => onClick(action)}
              data-testid={`action-item-${action.name}`}
            >
              {action.name}
            </Box>
          ))}
        </Box>
      ) : (
        <Box p="lg" c="text-secondary" ta="center">
          {t`There are no actions in this collection`}
        </Box>
      )}
    </CollapseSection>
  );
}

function ActionPickerWithCollections(
  props: Omit<ActionPickerProps, "collections" | "actions">,
) {
  const {
    data: collections = [],
    isLoading: isLoadingCollections,
    error: collectionsError,
  } = useListCollectionsQuery({ namespace: "data-actions" });
  const {
    data: actions = [],
    isLoading: isLoadingActions,
    error: actionsError,
  } = useListActionsQuery({});
  const isLoading = isLoadingCollections || isLoadingActions;
  const error = collectionsError || actionsError;
  return (
    <LoadingAndErrorWrapper loading={isLoading} error={error} noWrapper>
      <ActionPicker {...props} collections={collections} actions={actions} />
    </LoadingAndErrorWrapper>
  );
}

export const ConnectedActionPicker = ActionPickerWithCollections;
