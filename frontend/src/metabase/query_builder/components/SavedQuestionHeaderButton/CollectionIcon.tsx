import { PLUGIN_AUDIT, PLUGIN_CONTENT_VERIFICATION } from "metabase/plugins";
import type Question from "metabase-lib/v1/Question";
import type { Collection } from "metabase-types/api";

// sometimes we want to show an icon on the question
// based on the collection it's in
export const CollectionIcon = ({
  collection,
  question,
}: {
  collection: Collection | null | undefined;
  question: Question;
}) => {
  if (!collection?.type) {
    return (
      <PLUGIN_CONTENT_VERIFICATION.EntityModerationIcon
        moderationReviews={question.getModerationReviews()}
      />
    );
  }

  return (
    <PLUGIN_AUDIT.CollectionInstanceAnalyticsIcon
      c="core-brand"
      collection={collection}
      entity={question.type()}
    />
  );
};
