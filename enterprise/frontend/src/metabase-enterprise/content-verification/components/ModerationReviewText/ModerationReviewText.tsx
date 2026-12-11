import { skipToken, useGetUserQuery } from "metabase/api";
import {
  getIconForReview,
  getLatestModerationReview,
  getTextForReviewBanner,
} from "metabase/common/moderation/utils";
import { getUser } from "metabase/current-user";
import type {
  ModerationReviewTextForDashboardProps,
  ModerationReviewTextForQuestionProps,
} from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { getIsSyncedContentOfficial } from "metabase/settings";
import { FixedSizeIcon, Flex, Text } from "metabase/ui";
import { getRelativeTime } from "metabase/utils/time-dayjs";
import type { ModerationReview } from "metabase-types/api";

const ICON_BUTTON_SIZE = 16;

export const ModerationReviewTextForQuestion = ({
  question,
}: ModerationReviewTextForQuestionProps) => {
  const latestModerationReview = getLatestModerationReview(
    question.getModerationReviews(),
  );

  return (
    <ModerationReviewText latestModerationReview={latestModerationReview} />
  );
};

export const ModerationReviewTextForDashboard = ({
  dashboard,
}: ModerationReviewTextForDashboardProps) => {
  const latestModerationReview = getLatestModerationReview(
    dashboard.moderation_reviews || [],
  );

  return (
    <ModerationReviewText latestModerationReview={latestModerationReview} />
  );
};

const ModerationReviewText = ({
  latestModerationReview,
}: {
  latestModerationReview?: ModerationReview;
}) => {
  const { data: moderator } = useGetUserQuery(
    latestModerationReview?.moderator_id ?? skipToken,
  );
  const currentUser = useSelector(getUser);
  const isSyncedContentOfficial = useSelector(getIsSyncedContentOfficial);

  if (!latestModerationReview || isSyncedContentOfficial) {
    return null;
  }

  const { bannerText } = getTextForReviewBanner(
    latestModerationReview,
    moderator ?? null,
    currentUser,
  );

  const relativeCreationTime = getRelativeTime(
    latestModerationReview.created_at,
  );

  const { name: iconName, color: iconColor } = getIconForReview(
    latestModerationReview,
  );

  return (
    <Flex gap="sm" align="top">
      <FixedSizeIcon
        name={iconName}
        c={iconColor}
        size={ICON_BUTTON_SIZE}
        mt="xxs"
      />
      <Text>
        {bannerText} {relativeCreationTime}
      </Text>
    </Flex>
  );
};
