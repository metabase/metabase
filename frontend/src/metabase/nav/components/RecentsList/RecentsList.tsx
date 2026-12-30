import { type ReactNode, forwardRef } from "react";
import { t } from "ttag";

import { useListRecentsQuery } from "metabase/api";
import {
  ItemIcon,
  LoadingSection,
  ResultNameSection,
  ResultTitle,
  SearchResultContainer,
} from "metabase/common/components/SearchResult";
import { SearchResultLink } from "metabase/common/components/SearchResultLink";
import {
  MeasuredSkeleton,
  SkeletonSwap,
} from "metabase/common/components/Skeletons";
import { useListKeyboardNavigation } from "metabase/common/hooks/use-list-keyboard-navigation";
import { getTranslatedEntityName } from "metabase/common/utils/model-names";
import { PLUGIN_CONTENT_VERIFICATION } from "metabase/plugins";
import { useNavigate } from "metabase/router";
import { Group, Loader, Paper, Stack, Title } from "metabase/ui";
import { getName } from "metabase/utils/name";
import type {
  RecentContexts,
  RecentItem,
  UnrestrictedLinkEntity,
} from "metabase-types/api";

import { SearchEmptyState } from "../SearchEmptyState";

import { SAMPLE_RECENT_ITEMS } from "./constants";
import {
  getDisplayedRecents,
  getItemUrl,
  getModeratedStatus,
  isItemActive,
  isItemLoading,
} from "./utils";

const RECENTS_CONTEXT: RecentContexts[] = ["selections", "views"];

type RecentsListProps = {
  className?: string;
  onClick?: (entity: UnrestrictedLinkEntity) => void;
};

export function RecentsList({ className, onClick }: RecentsListProps) {
  const navigate = useNavigate();
  const { data = [], isLoading } = useListRecentsQuery(
    { context: RECENTS_CONTEXT },
    { refetchOnMountOrArgChange: true },
  );

  const handleItemSelect = (item: RecentItem) => {
    if (onClick) {
      onClick({
        ...item,
        description: item.description ?? undefined,
        name: getName(item),
      });
      return;
    }
    const url = getItemUrl(item);
    if (url) {
      navigate(url);
    }
  };

  return (
    <Paper withBorder className={className}>
      <SkeletonSwap
        loading={isLoading === true}
        skeleton={<RecentsListSkeleton />}
      >
        <RecentsListContent
          items={getDisplayedRecents(data)}
          onItemSelect={handleItemSelect}
        />
      </SkeletonSwap>
    </Paper>
  );
}

type RecentsListContentProps = {
  items: RecentItem[];
  onItemSelect: (item: RecentItem) => void;
};

function RecentsListContent({ items, onItemSelect }: RecentsListContentProps) {
  const { getRef, cursorIndex } = useListKeyboardNavigation<
    RecentItem,
    HTMLDivElement
  >({ list: items, onEnter: onItemSelect });

  if (items.length === 0) {
    return (
      <Stack gap="lg" px="sm" py="lg">
        <Title order={4} px="sm">{t`Recently viewed`}</Title>
        <SearchEmptyState message={t`Nothing here`} icon="folder" />
      </Stack>
    );
  }

  return (
    <RecentsListSection data-testid="recents-list-container">
      {items.map((item, index) => (
        <RecentsListItem
          key={`${item.model}:${item.id}`}
          ref={getRef(item)}
          item={item}
          isSelected={cursorIndex === index}
          onClick={() => onItemSelect(item)}
        />
      ))}
    </RecentsListSection>
  );
}

function RecentsListSkeleton() {
  return (
    <RecentsListSection>
      <MeasuredSkeleton>
        {SAMPLE_RECENT_ITEMS.map((item) => (
          <RecentsListItem
            key={`${item.model}:${item.id}`}
            item={item}
            isSelected={false}
          />
        ))}
      </MeasuredSkeleton>
    </RecentsListSection>
  );
}

type RecentsListSectionProps = {
  children: ReactNode;
  "data-testid"?: string;
};

function RecentsListSection({
  children,
  "data-testid": testId,
}: RecentsListSectionProps) {
  return (
    <Stack gap="sm" px="sm" pt="lg" pb="sm" data-testid={testId}>
      <Title order={4} px="sm">{t`Recently viewed`}</Title>
      <Stack gap={0}>{children}</Stack>
    </Stack>
  );
}

type RecentsListItemProps = {
  item: RecentItem;
  isSelected: boolean;
  onClick?: () => void;
};

const RecentsListItem = forwardRef<HTMLDivElement, RecentsListItemProps>(
  function RecentsListItem({ item, isSelected, onClick }, ref) {
    const isActive = isItemActive(item);

    return (
      <SearchResultContainer
        ref={ref}
        isActive={isActive}
        isSelected={isSelected}
        data-testid="recently-viewed-item"
        onClick={onClick}
      >
        <ItemIcon active={isActive} item={item} type={item.model} />
        <ResultNameSection justify="center" gap="xxs">
          <Group gap="xxs" align="center" wrap="nowrap">
            <ResultTitle data-testid="recently-viewed-item-title" truncate>
              {getName(item)}
            </ResultTitle>
            <PLUGIN_CONTENT_VERIFICATION.ModerationStatusIcon
              status={getModeratedStatus(item)}
              filled
              size={14}
            />
          </Group>
          <SearchResultLink>
            {getTranslatedEntityName(item.model)}
          </SearchResultLink>
        </ResultNameSection>
        {isItemLoading(item) && (
          <LoadingSection px="xxs">
            <Loader />
          </LoadingSection>
        )}
      </SearchResultContainer>
    );
  },
);
