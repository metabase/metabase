import type { JSX } from "react";

import { useSelector } from "metabase/redux";
import { getIsRemoteSyncEnabled } from "metabase/settings";
import type { ModerationReview } from "metabase-types/api";

import ModerationReviewIcon from "../../containers/ModerationReviewIcon";
import { getLatestModerationReview } from "../../service";

export interface EntityModerationIconProps {
  moderationReviews?: ModerationReview[];
}

export const EntityModerationIcon = ({
  moderationReviews = [],
}: EntityModerationIconProps): JSX.Element | null => {
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);
  const review = getLatestModerationReview(moderationReviews);

  if (review && !isRemoteSyncEnabled) {
    return <ModerationReviewIcon review={review} />;
  } else {
    return null;
  }
};
