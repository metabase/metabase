import { useMemo } from "react";

import { UnstyledButton } from "metabase/ui";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import { describeQueryStage, getInfoStageIndex } from "./utils";

type AdHocQuestionDescriptionProps = {
  onClick?: () => void;
} & GetAdhocQuestionDescriptionProps;

type GetAdhocQuestionDescriptionProps = {
  question: Question;
};

export const shouldRenderAdhocDescription = ({
  question,
}: GetAdhocQuestionDescriptionProps) => {
  const query = question.query();
  const stageIndex = getInfoStageIndex(query);
  const aggregations = Lib.aggregations(query, stageIndex);
  const breakouts = Lib.breakouts(query, stageIndex);

  return aggregations.length > 0 || breakouts.length > 0;
};

export const getAdHocQuestionDescription = ({
  question,
}: GetAdhocQuestionDescriptionProps) => {
  const query = question.query();

  return describeQueryStage(query, getInfoStageIndex(query));
};

export const AdHocQuestionDescription = ({
  question,
  onClick,
}: AdHocQuestionDescriptionProps) => {
  const adHocDescription = useMemo(() => {
    return getAdHocQuestionDescription({ question });
  }, [question]);

  if (!adHocDescription) {
    return null;
  }

  if (!onClick) {
    return <span>{adHocDescription}</span>;
  }

  return (
    <UnstyledButton
      onClick={onClick}
      style={{ font: "inherit", color: "inherit" }}
    >
      {adHocDescription}
    </UnstyledButton>
  );
};

export { describeQueryStage, getInfoStageIndex };
