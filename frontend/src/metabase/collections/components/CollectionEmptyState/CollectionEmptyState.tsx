/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import type { JSX, PropsWithChildren } from "react";
import { t } from "ttag";

import EmptyStateIcon from "assets/img/empty-states/collection.svg";
import {
  isLibraryDataCollection,
  isLibraryRootOrSubCollection,
  isLibrarySubCollection,
  isRootTrashCollection,
} from "metabase/common/collections/utils";
import { canAccessDataStudio } from "metabase/common/data-studio/selectors";
import { NewItemMenu } from "metabase/nav/components/NewItemMenu";
import type { LibrarySubCollectionType } from "metabase/plugins/oss/library";
import { useSelector } from "metabase/redux";
import { Box, Button, Icon, Stack, Text, Title } from "metabase/ui";
import type { Collection } from "metabase-types/api";

import { trackCollectionNewButtonClicked } from "./analytics";

export interface CollectionEmptyStateProps {
  collection?: Collection;
  onCreateDashboard: () => void;
}

const CollectionEmptyState = ({
  collection,
  onCreateDashboard,
}: CollectionEmptyStateProps): JSX.Element => {
  const isTrashCollection = !!collection && isRootTrashCollection(collection);
  const isArchived = !!collection?.archived;

  // The library-data description is a "publish tables" CTA; hide it from users who can't publish.
  const canPublish = useSelector(canAccessDataStudio);
  const showDescription =
    !isLibraryDataCollection({ type: collection?.type }) || canPublish;

  if (isTrashCollection) {
    return <TrashEmptyState />;
  } else if (isArchived) {
    return <ArchivedCollectionEmptyState />;
  } else {
    return (
      <DefaultCollectionEmptyState
        collection={collection}
        showDescription={showDescription}
        onCreateDashboard={onCreateDashboard}
      />
    );
  }
};

const TrashEmptyState = () => {
  return (
    <EmptyStateWrapper>
      <Icon name="trash" size={80} c="background_surface-brand-subtle" />
      <EmptyStateTitle>{t`Nothing here`}</EmptyStateTitle>
      <EmptyStateSubtitle>
        {t`Deleted items will appear here.`}
      </EmptyStateSubtitle>
    </EmptyStateWrapper>
  );
};

const ArchivedCollectionEmptyState = () => {
  return (
    <EmptyStateWrapper>
      <CollectionEmptyIcon />
      <EmptyStateTitle>{t`This collection is empty`}</EmptyStateTitle>
    </EmptyStateWrapper>
  );
};

const DefaultCollectionEmptyState = ({
  collection,
  showDescription,
  onCreateDashboard,
}: CollectionEmptyStateProps & { showDescription: boolean }) => {
  const { title, description } = getDefaultEmptyStateMessages(collection);
  const canWrite = !!collection?.can_write;
  const isSemanticLayer =
    collection != null && isLibraryRootOrSubCollection(collection);
  const showAddButton = canWrite && !isSemanticLayer;

  return (
    <EmptyStateWrapper>
      <CollectionEmptyIcon />
      <EmptyStateTitle>{title}</EmptyStateTitle>
      {showDescription && (
        <EmptyStateSubtitle>{description}</EmptyStateSubtitle>
      )}
      {showAddButton && (
        <NewItemMenu
          trigger={
            <Button
              variant="filled"
              size="lg"
              leftSection={<Icon name="add" />}
              w="12.5rem"
              onClick={() => trackCollectionNewButtonClicked()}
            >{t`New`}</Button>
          }
          collectionId={collection?.id}
          onCreateDashboard={onCreateDashboard}
        />
      )}
    </EmptyStateWrapper>
  );
};

function getDefaultEmptyStateMessages(collection: Collection | undefined) {
  if (collection != null && isLibrarySubCollection(collection)) {
    return getLibraryCollectionEmptyStateMessages(collection.type);
  }

  return {
    title: t`This collection is empty`,
    description: t`Use collections to organize questions, dashboards, models, and other collections.`,
  };
}

function getLibraryCollectionEmptyStateMessages(
  type: LibrarySubCollectionType,
) {
  if (type === "library-data") {
    return {
      title: t`No published tables yet`,
      description: t`Publish tables in the semantic layer to see them here.`,
    };
  }

  if (type === "library-dashboards") {
    return {
      title: t`No dashboards yet`,
      description: t`Put dashboards in the semantic layer to see them here.`,
    };
  }

  return {
    title: t`No metrics yet`,
    description: t`Put metrics in the semantic layer to see them here.`,
  };
}

export const CollectionEmptyIcon = (): JSX.Element => {
  return (
    <Box w="6rem">
      <img src={EmptyStateIcon} alt={t`Empty collection illustration.`} />
    </Box>
  );
};

export const EmptyStateTitle = ({ children }: PropsWithChildren) => (
  <Title order={2} c="text-primary" mt="2.5rem" mb="0.75rem">
    {children}
  </Title>
);

export const EmptyStateSubtitle = ({ children }: PropsWithChildren) => (
  <Text c="text-secondary" ta="center" lh="1.25rem" mb="1.5rem" maw="25rem">
    {children}
  </Text>
);

export const EmptyStateWrapper = ({
  children,
  ...props
}: PropsWithChildren<{ "data-testid"?: string }>) => {
  return (
    <Stack
      data-testid={props["data-testid"] || "collection-empty-state"}
      align="center"
      gap={0}
    >
      {children}
    </Stack>
  );
};

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default CollectionEmptyState;
