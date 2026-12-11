import { t } from "ttag";

import { Box, Flex } from "metabase/ui";
import * as Lib from "metabase-lib";

import type { NotebookStepProps } from "../../types";
import { AggregateStep } from "../AggregateStep";
import { CustomAggregationEditor } from "../AggregateStep/CustomAggregationEditor";
import { BreakoutStep } from "../BreakoutStep";
import { useNotebookEditor } from "../NotebookEditorProvider";

export function SummarizeStep({
  step,
  color,
  isLastOpened,
  readOnly,
  ...props
}: NotebookStepProps) {
  const { activeEditor } = useNotebookEditor();
  const editor = activeEditor?.stepId === step.id ? activeEditor : null;
  const editedAggregation =
    editor?.target.type === "edit" ? editor.target.clause : null;
  const isMetric = step.question.type() === "metric";

  const hasBreakouts = Lib.breakouts(step.query, step.stageIndex).length > 0;
  const showBreakouts = !isMetric && (!readOnly || hasBreakouts);

  return (
    <>
      <Flex
        align={{ md: "center" }}
        direction={{ base: "column", md: "row" }}
        gap={{ base: "sm", md: isMetric ? "lg" : "sm" }}
      >
        <Box
          w={{ base: "100%", md: isMetric ? "100%" : "50%" }}
          flex="1 1 auto"
        >
          <AggregateStep
            step={step}
            color={color}
            isLastOpened={isLastOpened}
            readOnly={readOnly}
            {...props}
          />
        </Box>
        {showBreakouts && <Box c={color} fw="bold">{t`by`}</Box>}
        {showBreakouts && (
          <Box w={{ base: "100%", md: "50%" }}>
            <BreakoutStep
              step={step}
              color={color}
              isLastOpened={false}
              readOnly={readOnly}
              {...props}
            />
          </Box>
        )}
      </Flex>
      {editor !== null && editedAggregation !== null && (
        <CustomAggregationEditor
          key={editor.session}
          query={step.query}
          stageIndex={step.stageIndex}
          aggregation={editedAggregation}
          reportTimezone={props.reportTimezone}
          draftPreview={props.draftPreview}
          updateQuery={props.updateQuery}
        />
      )}
    </>
  );
}
