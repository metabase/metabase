import { useState } from "react";
import { t } from "ttag";

import {
  skipToken,
  useGetCardQuery,
  useGetCollectionQuery,
  useGetDashboardQuery,
} from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { Sidesheet } from "metabase/common/components/Sidesheet";
import {
  NOT_FOUND_ITEM,
  parseItem,
} from "metabase/embedding/permission-preview/item";
import { ActionIcon, Box, Button, Flex, Icon, Stack, Title } from "metabase/ui";
import { useGetPermissionDebugQuery } from "metabase-enterprise/api";
import type {
  IconName,
  PermissionDebugAction,
  PermissionDebugAnswer,
  PermissionPreviewId,
  UserId,
} from "metabase-types/api";

import type { PreviewTarget } from "../types";

import { ExplainAccessBody, OpeningCard } from "./ExplainAccessBody";
import {
  CollectionDetail,
  type ExplainDetail,
  TableDetail,
} from "./ExplainAccessDetail";
import { BodyText, ItemLine, VerdictView } from "./ExplainAccessParts";
import { type DataItemType, getCollectionVerdict } from "./explain";

interface ExplainAccessProps {
  target: PreviewTarget;
  /** The person to explain: a group's stand-in, `undefined` until its preview started */
  userId?: UserId;
  /** The group preview whose attribute values apply */
  previewId?: PermissionPreviewId;
  /** The item the frame shows, as `type/id` */
  item: string;
  /** Over the frame, for a window too narrow to show it beside the frame */
  isSheet: boolean;
  onClose: () => void;
}

/** Says why the person can or can't open the item the frame shows */
export function ExplainAccess({
  target,
  userId,
  previewId,
  item,
  isSheet,
  onClose,
}: ExplainAccessProps) {
  const [opened, setOpened] = useState<{
    item: string;
    detail: ExplainDetail;
  } | null>(null);
  // Once the frame shows another item, its panel starts from the cards again
  if (opened && opened.item !== item) {
    setOpened(null);
  }
  const detail = opened?.item === item ? opened.detail : null;
  const backButton = detail && (
    <Button
      variant="subtle"
      size="compact-md"
      leftSection={<Icon name="chevronleft" />}
      onClick={() => setOpened(null)}
    >
      {t`Back`}
    </Button>
  );
  const content = (
    <ExplainAccessContent
      key={item}
      target={target}
      userId={userId}
      previewId={previewId}
      item={item}
      detail={detail}
      onOpenDetail={(detail) => setOpened({ item, detail })}
    />
  );

  if (isSheet) {
    return (
      <Sidesheet
        isOpen
        size="sm"
        withOverlay={false}
        title={
          <Flex component="span" align="center" gap="sm">
            {backButton}
            {t`Explain access`}
          </Flex>
        }
        onClose={onClose}
      >
        {content}
      </Sidesheet>
    );
  }
  return (
    <Box
      component="aside"
      aria-label={t`Explain access`}
      w="30rem"
      flex="none"
      h="100%"
      style={{
        overflowY: "auto",
        borderLeft: "1px solid var(--mb-color-border-neutral)",
      }}
    >
      <Flex px="xl" pt="xl" pb="lg" align="center" justify="space-between">
        <Flex align="center" gap="sm">
          {backButton}
          <Title order={4} lh="1.25rem">{t`Explain access`}</Title>
        </Flex>
        <ActionIcon
          aria-label={t`Close`}
          variant="subtle"
          size="md"
          onClick={onClose}
        >
          <Icon name="close" />
        </ActionIcon>
      </Flex>
      <Box px="xl" pb="xl">
        {content}
      </Box>
    </Box>
  );
}

type ExplainAccessContentProps = Pick<
  ExplainAccessProps,
  "target" | "userId" | "previewId" | "item"
> &
  DetailProps;

interface DetailProps {
  /** The status whose reason is shown instead of the item's cards */
  detail: ExplainDetail | null;
  onOpenDetail: (detail: ExplainDetail) => void;
}

function ExplainAccessContent({
  target,
  userId,
  previewId,
  item,
  detail,
  onOpenDetail,
}: ExplainAccessContentProps) {
  const parsed = parseItem(item);
  const person = { userId, previewId };
  const props = { target, person, detail, onOpenDetail };

  if (parsed?.type === "question") {
    return <ExplainedQuestion {...props} id={parsed.id} />;
  }
  if (parsed?.type === "dashboard") {
    return <ExplainedDashboard {...props} id={parsed.id} />;
  }
  if (parsed?.type === "collection" && parsed.id !== "all") {
    return <ExplainedCollection {...props} id={parsed.id} />;
  }
  return (
    <BodyText c="text-secondary">
      {item === NOT_FOUND_ITEM
        ? t`Couldn't explain this access.`
        : t`Open a question, dashboard or collection to see why they can or can't open it.`}
    </BodyText>
  );
}

type ExplainedPerson = Pick<ExplainAccessProps, "userId" | "previewId">;

interface ExplainedItemProps extends DetailProps {
  target: PreviewTarget;
  person: ExplainedPerson;
  id: number;
}

type ExplainedCollectionProps = Omit<ExplainedItemProps, "id"> & {
  id: number | "root";
};

function getRequest(
  { userId, previewId }: ExplainedPerson,
  id: number | "root",
  actionType: PermissionDebugAction,
) {
  return userId === undefined
    ? skipToken
    : {
        user_id: userId,
        preview_id: previewId,
        model_id: id,
        action_type: actionType,
      };
}

function ExplainedQuestion({ person, id, ...props }: ExplainedItemProps) {
  const card = useGetCardQuery({ id });
  const read = useGetPermissionDebugQuery(getRequest(person, id, "card/read"));
  const query = useGetPermissionDebugQuery(
    getRequest(person, id, "card/query"),
  );
  const download = useGetPermissionDebugQuery(
    getRequest(person, id, "card/download-data"),
  );

  return (
    <ExplainedData
      {...props}
      itemType="question"
      name={card.currentData?.name ?? ""}
      icon="table2"
      error={read.error ?? query.error ?? download.error}
      read={read.currentData}
      query={query.currentData}
      download={download.currentData}
      isLoadingDownload={!download.currentData}
    />
  );
}

function ExplainedDashboard({ person, id, ...props }: ExplainedItemProps) {
  const dashboard = useGetDashboardQuery({ id });
  const read = useGetPermissionDebugQuery(
    getRequest(person, id, "dashboard/read"),
  );
  const query = useGetPermissionDebugQuery(
    getRequest(person, id, "dashboard/query"),
  );

  return (
    <ExplainedData
      {...props}
      itemType="dashboard"
      name={dashboard.currentData?.name ?? ""}
      icon="dashboard"
      error={read.error ?? query.error ?? dashboard.error}
      read={read.currentData}
      query={query.currentData}
    />
  );
}

interface ExplainedDataProps extends DetailProps {
  target: PreviewTarget;
  itemType: DataItemType;
  name: string;
  icon: IconName;
  error: unknown;
  read: PermissionDebugAnswer | undefined;
  query: PermissionDebugAnswer | undefined;
  download?: PermissionDebugAnswer;
  isLoadingDownload?: boolean;
}

/** A question or a dashboard: its cards, or the reason for one of their statuses */
function ExplainedData({
  target,
  itemType,
  name,
  icon,
  error,
  read,
  query,
  download,
  isLoadingDownload = false,
  detail,
  onOpenDetail,
}: ExplainedDataProps) {
  const answers = read && query && { read, query };
  const table =
    detail?.kind === "table"
      ? query?.reasons.tables?.find(
          (table) => table["table-id"] === detail.tableId,
        )
      : undefined;
  const collection =
    detail?.kind === "collection" ? read?.reasons.collection : undefined;
  const hasDetailView = collection != null || (table != null && query != null);

  return (
    <Stack gap="xl">
      {table ? (
        <ItemLine
          name={table.name}
          database={table["db-name"]}
          icon="table2"
          target={target}
        />
      ) : (
        <ItemLine name={name} icon={icon} target={target} />
      )}
      <LoadingAndErrorWrapper
        loading={!error && !(answers && !isLoadingDownload)}
        error={error ? t`Couldn't explain this access.` : null}
      >
        {answers && !isLoadingDownload && (
          <>
            {collection && (
              <CollectionDetail target={target} collection={collection} />
            )}
            {detail?.kind === "table" && table && query && (
              <TableDetail
                target={target}
                permission={detail.permission}
                table={table}
                reasons={query.reasons}
              />
            )}
            {/* Hidden, not unmounted, so Back finds the folds as they were left */}
            <Box display={hasDetailView ? "none" : undefined}>
              <ExplainAccessBody
                target={target}
                itemType={itemType}
                answers={answers}
                download={download}
                onOpenDetail={onOpenDetail}
              />
            </Box>
          </>
        )}
      </LoadingAndErrorWrapper>
    </Stack>
  );
}

function ExplainedCollection({
  target,
  person,
  id,
  detail,
  onOpenDetail,
}: ExplainedCollectionProps) {
  const collection = useGetCollectionQuery({ id });
  const read = useGetPermissionDebugQuery(
    getRequest(person, id, "collection/read"),
  );
  const reasons = read.currentData?.reasons.collection;

  return (
    <Stack gap="xl">
      <ItemLine
        name={collection.currentData?.name ?? ""}
        icon="collection"
        target={target}
      />
      <LoadingAndErrorWrapper
        loading={!read.error && !read.currentData}
        // An answer with no collection means there is no such collection
        error={
          read.error || (read.currentData && !reasons)
            ? t`Couldn't explain this access.`
            : null
        }
      >
        {reasons &&
          (detail?.kind === "collection" ? (
            <CollectionDetail target={target} collection={reasons} />
          ) : (
            <Stack gap="xl">
              <VerdictView verdict={getCollectionVerdict(target, reasons)} />
              <OpeningCard
                itemType="collection"
                collection={reasons}
                target={target}
                onOpenDetail={onOpenDetail}
              />
            </Stack>
          ))}
      </LoadingAndErrorWrapper>
    </Stack>
  );
}
