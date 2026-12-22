import { useMemo } from "react";
import { t } from "ttag";

import {
  isQuestionDirty,
  isQuestionRunnable,
} from "metabase/querying/common/utils/question";
import { getRequiredFilterState } from "metabase/querying/required-filter";
import { Button } from "metabase/ui";

import { useSdkQuestionContext } from "../../context";
import { useRunVisualization } from "../../hooks/use-run-visualization";

/**
 * A button that triggers the visualization of the current question.
 *
 * @function
 * @category InteractiveQuestion
 */
export const VisualizationButton = () => {
  const { question, originalQuestion } = useSdkQuestionContext();
  const { visualizeQuestion } = useRunVisualization();

  const isRunnable = useMemo(
    () =>
      question !== undefined &&
      isQuestionRunnable(
        question,
        isQuestionDirty(question, originalQuestion),
      ) &&
      getRequiredFilterState(question, originalQuestion).violation == null,
    [question, originalQuestion],
  );

  if (!isRunnable) {
    return null;
  }

  return (
    <Button
      variant="filled"
      style={{ minWidth: 220 }}
      onClick={visualizeQuestion}
    >
      {t`Visualize`}
    </Button>
  );
};
