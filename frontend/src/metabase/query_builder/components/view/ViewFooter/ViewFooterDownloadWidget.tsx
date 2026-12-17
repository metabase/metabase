import cx from "classnames";

import CS from "metabase/css/core/index.css";
import { getPreExistingQuestionId } from "metabase/querying/required-filter";
import { useSelector } from "metabase/redux";

import {
  getFirstQueryResult,
  getOriginalQuestion,
  getQuestion,
  getVisualizationSettings,
} from "../../../store/selectors";
import { QuestionDownloadPopover } from "../../QuestionDownloadPopover";

export const ViewFooterDownloadWidget = () => {
  const question = useSelector(getQuestion);
  const result = useSelector(getFirstQueryResult);
  const visualizationSettings = useSelector(getVisualizationSettings);
  const originalQuestion = useSelector(getOriginalQuestion);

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
        editedQuestionId={getPreExistingQuestionId(originalQuestion)}
      />
    )
  );
};
