import cx from "classnames";

import CS from "metabase/css/core/index.css";
import { useSelector } from "metabase/redux";

import {
  getFirstQueryResult,
  getPreExistingQuestionId,
  getQuestion,
  getRequiredFilterStoredCardId,
  getVisualizationSettings,
} from "../../../store/selectors";
import { QuestionDownloadPopover } from "../../QuestionDownloadPopover";

export const ViewFooterDownloadWidget = () => {
  const question = useSelector(getQuestion);
  const result = useSelector(getFirstQueryResult);
  const visualizationSettings = useSelector(getVisualizationSettings);
  const editedQuestionId = useSelector(getPreExistingQuestionId);
  const storedCardId = useSelector(getRequiredFilterStoredCardId);

  return (
    question &&
    result &&
    QuestionDownloadPopover.shouldRender({ result }) && (
      <QuestionDownloadPopover
        className={cx(CS.hide, CS.smShow)}
        question={question}
        result={result}
        visualizationSettings={visualizationSettings}
        dashcardId={question.card().dashcardId}
        dashboardId={question.card().dashboardId}
        editedQuestionId={editedQuestionId}
        storedCardId={storedCardId}
      />
    )
  );
};
