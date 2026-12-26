import { useDisclosure } from "@mantine/hooks";
import cx from "classnames";
import { useMemo } from "react";
import { t } from "ttag";

import { skipToken, useGetDatabaseQuery } from "metabase/api";
import {
  type NumberFormatter,
  useNumberFormatter,
} from "metabase/common/hooks/use-number-formatter";
import { formatRowCount } from "metabase/common/utils/format-row-count";
import { getRowCountMessage } from "metabase/common/utils/get-row-count-message";
import CS from "metabase/css/core/index.css";
import { connect } from "metabase/redux";
import { useSetting } from "metabase/settings";
import { Box, Popover, UnstyledButton } from "metabase/ui";
import type { Limit } from "metabase-lib";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import {
  HARD_AGGREGATED_ROW_LIMIT,
  HARD_ROW_LIMIT,
} from "metabase-lib/v1/queries/utils";
import type { Database, Dataset } from "metabase-types/api";

import { setLimit } from "../../../actions";
import {
  getFirstQueryResult,
  getIsResultDirty,
  getQuestion,
} from "../../../store/selectors";
import type { QueryBuilderStoreState } from "../../../store/state";
import { LimitPopover } from "../../LimitPopover";

import QuestionRowCountS from "./QuestionRowCount.module.css";

const POPOVER_ID = "limit-popover";

interface OwnProps {
  className?: string;
}

interface StateProps {
  question: Question;
  result: Dataset | null;
  isResultDirty: boolean;
}

interface DispatchProps {
  onChangeLimit: (limit: Limit) => void;
}

type QuestionRowCountProps = OwnProps & StateProps & DispatchProps;

function mapStateToProps(state: QueryBuilderStoreState) {
  // Not expected to render before question is loaded
  const question = getQuestion(state) as Question;

  return {
    question,
    result: getFirstQueryResult(state),
    isResultDirty: getIsResultDirty(state),
  };
}

const mapDispatchToProps = {
  onChangeLimit: setLimit,
};

function QuestionRowCountInner({
  question,
  result,
  isResultDirty,
  className,
  onChangeLimit,
}: QuestionRowCountProps) {
  const [opened, { close, toggle }] = useDisclosure(false);
  const databaseId = question.databaseId();
  const { data: database, isLoading: loading } = useGetDatabaseQuery(
    databaseId != null ? { id: databaseId } : skipToken,
  );
  const { isEditable, isNative } = Lib.queryDisplayInfo(question.query());
  const formatNumber = useNumberFormatter();
  const maxRowCount = useMaxRowCount(question, database);
  const message = useMemo(() => {
    if (result == null) {
      return "";
    }
    if (isNative) {
      return isResultDirty
        ? ""
        : getRowCountMessage(result, formatNumber, maxRowCount);
    }
    return isResultDirty
      ? getLimitMessage(question, result, formatNumber, maxRowCount)
      : getRowCountMessage(result, formatNumber, maxRowCount);
  }, [question, result, isResultDirty, isNative, formatNumber, maxRowCount]);

  const handleLimitChange = (limit: number | null) => {
    onChangeLimit(limit !== null && limit > 0 ? limit : null);
  };

  const canChangeLimit = !isNative && isEditable;

  const limit = canChangeLimit ? Lib.currentLimit(question.query(), -1) : null;

  if (loading) {
    return null;
  }

  if (!canChangeLimit) {
    return (
      <RowCountLabel
        className={className}
        data-testid="question-row-count"
        highlighted={limit != null}
        disabled={!canChangeLimit}
      >
        {message}
      </RowCountLabel>
    );
  }

  return (
    <Popover opened={opened} onDismiss={close} position="bottom-end">
      <Popover.Target>
        <UnstyledButton onClick={toggle} id={POPOVER_ID} aria-haspopup="dialog">
          <RowCountLabel
            className={className}
            data-testid="question-row-count"
            highlighted={limit != null}
            disabled={false}
          >
            {message}
          </RowCountLabel>
        </UnstyledButton>
      </Popover.Target>
      <Popover.Dropdown>
        <LimitPopover
          className={CS.p2}
          limit={limit}
          maxRowCount={maxRowCount}
          onChangeLimit={handleLimitChange}
          onClose={close}
        />
      </Popover.Dropdown>
    </Popover>
  );
}

/**
 * The most rows the backend returns for the question. Mirrors
 * `metabase.query-processor.middleware.constraints`: a database can override
 * the instance settings, and the limit for unaggregated queries is never above
 * the one for aggregated queries.
 */
function useMaxRowCount(question: Question, database: Database | undefined) {
  const instanceAggregatedLimit = useSetting("aggregated-query-row-limit");
  const instanceUnaggregatedLimit = useSetting("unaggregated-query-row-limit");

  const aggregatedLimit =
    database?.settings?.["aggregated-query-row-limit"] ??
    instanceAggregatedLimit ??
    HARD_AGGREGATED_ROW_LIMIT;
  const unaggregatedLimit =
    database?.settings?.["unaggregated-query-row-limit"] ??
    instanceUnaggregatedLimit ??
    HARD_ROW_LIMIT;

  return Lib.isAggregatedOutput(question.query())
    ? aggregatedLimit
    : Math.min(unaggregatedLimit, aggregatedLimit);
}

function RowCountLabel({
  disabled,
  className,
  ...props
}: {
  children: string;
  highlighted: boolean;
  disabled: boolean;
  className?: string;
}) {
  const label = t`Row count`;
  const { highlighted, ...propsForChild } = props;
  return (
    <Box
      component="span"
      className={cx(
        disabled
          ? QuestionRowCountS.RowCountStaticLabel
          : QuestionRowCountS.RowCountButton,
        {
          [QuestionRowCountS.isHighlighted]: !disabled && highlighted,
        },
        className,
      )}
      {...propsForChild}
      aria-label={label}
      aria-controls={disabled ? undefined : POPOVER_ID}
    />
  );
}

function getLimitMessage(
  question: Question,
  result: Dataset,
  formatNumber: NumberFormatter,
  maxRowCount: number,
): string {
  const limit = Lib.currentLimit(question.query(), -1);
  const isValidLimit =
    typeof limit === "number" && limit > 0 && limit <= maxRowCount;

  if (isValidLimit) {
    return t`Show ${formatRowCount(limit, formatNumber)}`;
  }

  const hasValidRowCount =
    typeof result.row_count === "number" && result.row_count > 0;

  if (hasValidRowCount) {
    // The query has been altered but we might still have the old result set,
    // so show that instead of the generic maximum
    return t`Showing ${formatRowCount(result.row_count, formatNumber)}`;
  }

  return t`Showing first ${formatRowCount(maxRowCount, formatNumber)} rows`;
}

const ConnectedQuestionRowCount = connect(
  mapStateToProps,
  mapDispatchToProps,
)(QuestionRowCountInner);

export type QuestionRowCountOpts = {
  result?: Dataset | null;
  isObjectDetail: boolean;
};

function shouldRender({ result, isObjectDetail }: QuestionRowCountOpts) {
  return result?.data && !isObjectDetail;
}

export const QuestionRowCount = Object.assign(ConnectedQuestionRowCount, {
  shouldRender,
});
