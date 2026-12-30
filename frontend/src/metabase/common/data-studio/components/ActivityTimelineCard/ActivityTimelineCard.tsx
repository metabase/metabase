import { useMemo } from "react";
import { t } from "ttag";

import { useListRevisionsQuery, useRevertRevisionMutation } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { RevisionHistoryTimeline } from "metabase/common/components/RevisionHistoryTimeline";
import { getActivityTimelineEvents } from "metabase/common/components/RevisionHistoryTimeline/utils";
import { getUser } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { getIsSyncedContentOfficial } from "metabase/settings";
import { Box, Card, Text } from "metabase/ui";
import type { CardId, ModerationReview } from "metabase-types/api";

import S from "./ActivityTimelineCard.module.css";

type ActivityTimelineCardProps = {
  entity: "card";
  id: CardId;
  moderationReviews?: ModerationReview[];
  canWrite: boolean;
  "data-testid": string;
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

function ActivityTimeline({
  entity,
  id,
  moderationReviews,
  canWrite,
  "data-testid": dataTestId,
}: ActivityTimelineCardProps) {
  const currentUser = useSelector(getUser);
  const {
    data: revisions,
    isLoading,
    error,
  } = useListRevisionsQuery({ entity, id });
  const [revertRevision] = useRevertRevisionMutation();

  const isSyncedContentOfficial = useSelector(getIsSyncedContentOfficial);
  const events = useMemo(
    () =>
      getActivityTimelineEvents({
        revisions,
        moderationReviews,
        currentUser,
        isSyncedContentOfficial,
      }),
    [moderationReviews, revisions, currentUser, isSyncedContentOfficial],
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
      revert={(revision) =>
        revertRevision({ entity, id, revision_id: revision.id }).unwrap()
      }
      canWrite={canWrite}
      data-testid={dataTestId}
    />
  );
}
