import { useState } from "react";
import { c, t } from "ttag";

import { EditableText } from "metabase/common/components/EditableText";
import { QUESTION_NAME_MAX_LENGTH } from "metabase/common/utils/card";
import { PLUGIN_CONTENT_VERIFICATION } from "metabase/plugins";
import { getAnalysisKindInfo } from "metabase/product-analytics-core";
import { Flex, Title } from "metabase/ui";
import type {
  ModerationReview,
  ProductAnalyticsKind,
} from "metabase-types/api";

// EditableText's padding and border, so its text lines up with a plain title.
const EDITABLE_TEXT_INSET = "calc(-0.25rem - 1px)";

type AnalysisTitleProps = {
  kind: ProductAnalyticsKind;
  /** The picked table's name, once there is one. */
  tableName: string | undefined;
  /** A saved analysis shows its name. */
  savedName?: string;
  moderationReviews?: ModerationReview[];
  /**
   * Makes a saved analysis's name editable, as in the query builder. Resolves
   * to whether the name was saved; the title goes back to the saved name when
   * it wasn't.
   */
  onRename?: (name: string) => Promise<boolean>;
};

/**
 * The name of a saved analysis, or the title of a new one, e.g. "Habit
 * analysis on Events".
 */
export const AnalysisTitle = ({
  kind,
  tableName,
  savedName,
  moderationReviews,
  onRename,
}: AnalysisTitleProps) => (
  <Flex align="center" gap="sm">
    {savedName !== undefined && onRename !== undefined ? (
      <EditableTitle savedName={savedName} onRename={onRename} />
    ) : (
      <Title order={3} fw="normal">
        {savedName ?? getNewAnalysisTitle(kind, tableName)}
      </Title>
    )}
    <PLUGIN_CONTENT_VERIFICATION.EntityModerationIcon
      moderationReviews={moderationReviews}
    />
  </Flex>
);

type EditableTitleProps = {
  savedName: string;
  onRename: (name: string) => Promise<boolean>;
};

const EditableTitle = ({ savedName, onRename }: EditableTitleProps) => {
  // EditableText keeps what was typed unless the saved name changes, so a
  // failed rename remounts it to show the saved name again.
  const [failedRenameCount, setFailedRenameCount] = useState(0);

  const handleChange = async (name: string) => {
    if (!(await onRename(name))) {
      setFailedRenameCount((count) => count + 1);
    }
  };

  return (
    <EditableText
      key={failedRenameCount}
      initialValue={savedName}
      placeholder={t`Add title`}
      maxLength={QUESTION_NAME_MAX_LENGTH}
      fz="h3"
      lh="h3"
      m={EDITABLE_TEXT_INSET}
      onChange={handleChange}
    />
  );
};

/** The title of a new analysis, and the name it saves with. */
export const getNewAnalysisTitle = (
  kind: ProductAnalyticsKind,
  tableName: string | undefined,
) => {
  const { name } = getAnalysisKindInfo(kind);
  return tableName !== undefined
    ? c("{0} is a type of analysis, e.g. Habit; {1} is a table name")
        .t`${name} analysis on ${tableName}`
    : c("{0} is a type of analysis, e.g. Habit").t`${name} analysis`;
};
