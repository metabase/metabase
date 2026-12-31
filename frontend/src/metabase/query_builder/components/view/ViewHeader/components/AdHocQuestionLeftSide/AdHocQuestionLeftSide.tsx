import type React from "react";
import { useMemo } from "react";
import { t } from "ttag";

import { MODAL_TYPES } from "metabase/querying/constants";
import { getSaveRequiredFilterViolation } from "metabase/querying/required-filter";
import type { QueryModalType } from "metabase/redux/store";
import { Box, Flex } from "metabase/ui";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import { ViewHeading, ViewSubHeading } from "../../../ViewSection";
import ViewTitleHeaderS from "../../ViewTitleHeader.module.css";
import { QuestionDataSource } from "../QuestionDataSource";
import { QuestionDescription } from "../QuestionDescription";

import AdHocQuestionLeftSideS from "./AdHocQuestionLeftSide.module.css";

interface AdHocQuestionLeftSideProps {
  question: Question;
  originalQuestion?: Question;
  isNative: boolean;
  isObjectDetail?: boolean;
  isSummarized?: boolean;
  onOpenModal: (key: QueryModalType) => void;
}

export function AdHocQuestionLeftSide(
  props: AdHocQuestionLeftSideProps,
): React.JSX.Element {
  const {
    question,
    originalQuestion,
    isNative,
    isObjectDetail,
    isSummarized,
    onOpenModal,
  } = props;

  const query = question.query();
  const { isEditable } = Lib.queryDisplayInfo(query);
  const saveRequiredFilterViolation = useMemo(
    () => getSaveRequiredFilterViolation({ question, originalQuestion }),
    [question, originalQuestion],
  );
  const canSave =
    isEditable &&
    Lib.canSave(query, question.type()) &&
    saveRequiredFilterViolation == null;

  return (
    <Box className={AdHocQuestionLeftSideS.AdHocLeftSideRoot}>
      <Flex align="center" wrap="nowrap">
        <ViewHeading
          className={ViewTitleHeaderS.AdHocViewHeading}
          c="text-secondary"
        >
          {isNative ? (
            t`New question`
          ) : (
            <QuestionDescription
              question={question}
              isNative={isNative}
              originalQuestion={originalQuestion}
              isObjectDetail={isObjectDetail}
              onClick={
                canSave ? () => onOpenModal(MODAL_TYPES.SAVE) : undefined
              }
            />
          )}
        </ViewHeading>
      </Flex>
      <ViewSubHeading className={ViewTitleHeaderS.ViewHeaderLeftSubHeading}>
        {isSummarized && (
          <QuestionDataSource
            question={question}
            originalQuestion={undefined} // can be removed, needed for typings
            isObjectDetail={isObjectDetail}
            subHead
          />
        )}
      </ViewSubHeading>
    </Box>
  );
}
