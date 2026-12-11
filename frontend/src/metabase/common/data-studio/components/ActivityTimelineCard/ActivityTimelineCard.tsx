import { useMemo } from "react";
import { t } from "ttag";

import { useListRevisionsQuery, useRevertRevisionMutation } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { RevisionHistoryTimeline } from "metabase/common/components/RevisionHistoryTimeline";
import { getActivityTimelineEvents } from "metabase/common/components/RevisionHistoryTimeline/utils";
import { getUser } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { getIsRemoteSyncEnabled } from "metabase/settings";
import { Box, Card, Text } from "metabase/ui";
import type { CardId, ModerationReview } from "metabase-types/api";

import S from "./ActivityTimelineCard.module.css";

type ActivityTimelineCardProps = {
  entity: "card";
  id: CardId;
  moderationReviews?: ModerationReview[];
  canWrite: boolean;
  "data-testid": string;
  onReverted?: () => void;
};

export function ActivityTimelineCard(props: ActivityTimelineCardProps) {
  return (
    <Card withBorder shadow="none" p="lg" flex={1} className={S.card}>
      <Box maw={800} pt="lg" px="lg">
        <ActivityTimeline {...props} />
      </Box>
    </Card>
  );
}

export function ActivityTimeline({
  entity,
  id,
  moderationReviews,
  canWrite,
  "data-testid": dataTestId,
  onReverted,
}: ActivityTimelineCardProps) {
  const currentUser = useSelector(getUser);
  const {
    data: revisions,
    isLoading,
    error,
  } = useListRevisionsQuery({ entity, id });
  const [revertRevision] = useRevertRevisionMutation();

  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);
  const events = useMemo(
    () =>
      getActivityTimelineEvents({
        revisions,
        moderationReviews,
        currentUser,
        isRemoteSyncEnabled,
      }),
    [moderationReviews, revisions, currentUser, isRemoteSyncEnabled],
  );

  if (isLoading || error != null) {
    return <LoadingAndErrorWrapper loading={isLoading} error={error} />;
  }

  if (events.length === 0) {
    return <Text c="text-secondary">{t`No revision history available.`}</Text>;
  }

  return (
    <RevisionHistoryTimeline
      entity={entity}
      events={events}
      revert={async (revision) => {
        await revertRevision({
          entity,
          id,
          revision_id: revision.id,
        }).unwrap();
        onReverted?.();
      }}
      canWrite={canWrite}
      data-testid={dataTestId}
    />
  );
}
