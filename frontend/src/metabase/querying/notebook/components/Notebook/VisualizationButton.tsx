// VisualizeButton.tsx
import { t } from "ttag";

import { getRequiredColumnName } from "metabase/querying/required-filter";
import { Box, Button, Tooltip } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import { useRunVisualization } from "./use-run-visualization";

type VisualizeButtonProps = {
  question: Question;
  isDirty: boolean;
  isRunnable: boolean;
  isResultDirty: boolean;
  requiredFilterViolation?: Lib.RequiredFilterViolation | null;
  updateQuestion: (question: Question) => Promise<void>;
  runQuestionQuery: () => Promise<void>;
  setQueryBuilderMode?: (mode: string) => void;
};

export const VisualizeButton = ({
  question,
  isDirty,
  isRunnable,
  isResultDirty,
  requiredFilterViolation,
  updateQuestion,
  runQuestionQuery,
  setQueryBuilderMode,
}: VisualizeButtonProps) => {
  const { visualizeQuestion } = useRunVisualization({
    question,
    isDirty,
    isResultDirty,
    updateQuestion,
    runQuestionQuery,
    setQueryBuilderMode,
  });

  if (requiredFilterViolation) {
    const columnName = getRequiredColumnName(
      question.query(),
      requiredFilterViolation,
    );
    return (
      <Tooltip
        label={t`Pick a value for ${columnName} to run this question`}
        position="top"
      >
        {/* A disabled button gets no hover events, so the tooltip needs a wrapper as its target */}
        <Box w="fit-content">
          <Button variant="filled" size="lg" style={{ minWidth: 220 }} disabled>
            {t`Visualize`}
          </Button>
        </Box>
      </Tooltip>
    );
  }

  if (!isRunnable) {
    return null;
  }

  return (
    <Button
      variant="filled"
      size="lg"
      style={{ minWidth: 220 }}
      onClick={visualizeQuestion}
    >
      {t`Visualize`}
    </Button>
  );
};
