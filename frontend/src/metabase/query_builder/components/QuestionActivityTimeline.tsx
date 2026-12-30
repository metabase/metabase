import { useMemo } from "react";

import { useListRevisionsQuery } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { RevisionHistoryTimeline } from "metabase/common/components/RevisionHistoryTimeline";
import { getActivityTimelineEvents } from "metabase/common/components/RevisionHistoryTimeline/utils";
import { getSkeletonLineWidth } from "metabase/common/components/Skeletons";
import { getUser } from "metabase/current-user";
import { useDispatch, useSelector } from "metabase/redux";
import { getIsSyncedContentOfficial } from "metabase/settings";
import { Flex, Skeleton, Stack } from "metabase/ui";
import type Question from "metabase-lib/v1/Question";

import { revertToRevision } from "../actions";

const SKELETON_EVENT_COUNT = 5;

interface QuestionActivityTimelineProps {
  question: Question;
}

export function QuestionActivityTimeline({
  question,
}: QuestionActivityTimelineProps) {
  const {
    data: revisions,
    isLoading,
    error,
  } = useListRevisionsQuery({
    id: question.id(),
    entity: "card",
  });

  const currentUser = useSelector(getUser);
  const dispatch = useDispatch();

  const moderationReviews = question.getModerationReviews();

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

  if (isLoading || error) {
    return (
      <LoadingAndErrorWrapper
        loading={isLoading}
        error={error}
        loader={<TimelineSkeleton />}
      />
    );
  }

  return (
    <RevisionHistoryTimeline
      events={events}
      data-testid="saved-question-history-list"
      revert={(revision) => dispatch(revertToRevision(question.id(), revision))}
      canWrite={question.canWrite()}
      entity="card"
    />
  );
}

function TimelineSkeleton() {
  return (
    <Stack gap={0}>
      {Array.from({ length: SKELETON_EVENT_COUNT }, (_, index) => (
        <Flex key={index} align="flex-start" gap="lg" px="xl" py="lg">
          <Skeleton h={24} w={24} circle flex="none" />
          <Stack gap="sm" flex={1} pt="xxs">
            <Skeleton h={14} w={getSkeletonLineWidth(index)} radius="xs" />
            <Skeleton h={10} w={80} radius="xs" />
          </Stack>
        </Flex>
      ))}
    </Stack>
  );
}
