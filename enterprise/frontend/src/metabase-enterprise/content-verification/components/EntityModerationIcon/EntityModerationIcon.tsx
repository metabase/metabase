import type { JSX } from "react";

import { getLatestModerationReview } from "metabase/common/moderation/utils";
import { getUser } from "metabase/current-user";
import type { EntityModerationIconProps } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { getIsRemoteSyncEnabled } from "metabase/settings";

import ModerationReviewIcon from "../ModerationReviewIcon";

export const EntityModerationIcon = ({
  moderationReviews = [],
}: EntityModerationIconProps): JSX.Element | null => {
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);
  const currentUser = useSelector(getUser);
  const review = getLatestModerationReview(moderationReviews);

  if (review && !isRemoteSyncEnabled) {
    return <ModerationReviewIcon review={review} currentUser={currentUser} />;
  } else {
    return null;
  }
};
