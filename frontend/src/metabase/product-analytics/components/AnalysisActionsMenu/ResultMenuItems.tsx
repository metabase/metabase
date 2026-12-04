import { t } from "ttag";

import { QuestionDownloadWidget } from "metabase/common/components/QuestionDownloadWidget";
import { useDownloadData } from "metabase/common/components/QuestionDownloadWidget/use-download-data";
import { canDownloadResults } from "metabase/common/utils/dataset";
import {
  getCopyIneligibleReason,
  getCopyMode,
  useCopyResults,
} from "metabase/querying/common/hooks/use-copy-results";
import { useSetting } from "metabase/settings";
import { Icon, Menu } from "metabase/ui";
import type Question from "metabase-lib/v1/Question";
import type { Dataset } from "metabase-types/api";

export type AnalysisRunResult = {
  question: Question;
  dataset: Dataset;
};

type ResultMenuItemsProps = {
  result: AnalysisRunResult | undefined;
  onStartDownload: () => void;
};

export const ResultMenuItems = ({
  result,
  onStartDownload,
}: ResultMenuItemsProps) => (
  <>
    {result !== undefined ? (
      <CopyResultsItem result={result} />
    ) : (
      <Menu.Item leftSection={<Icon name="clipboard" />} disabled>
        {t`Copy to clipboard`}
      </Menu.Item>
    )}
    <Menu.Item
      leftSection={<Icon name="download" />}
      disabled={result === undefined || !canDownloadResults(result.dataset)}
      closeMenuOnClick={false}
      onClick={onStartDownload}
    >
      {t`Download results`}
    </Menu.Item>
  </>
);

type CopyResultsItemProps = {
  result: AnalysisRunResult;
};

const CopyResultsItem = ({
  result: { question, dataset },
}: CopyResultsItemProps) => {
  const pivotedCopyEnabled = useSetting("enable-pivoted-exports") ?? true;
  const copyResults = useCopyResults({
    question,
    result: dataset,
    isPivotResult: false,
    pivotedCopyEnabled,
  });
  const ineligibleReason = getCopyIneligibleReason(
    question,
    dataset,
    false,
    pivotedCopyEnabled,
  );

  return (
    <Menu.Item
      leftSection={<Icon name="clipboard" />}
      disabled={ineligibleReason !== null}
      onClick={copyResults}
    >
      {getCopyMode(question) === "results"
        ? t`Copy results to clipboard`
        : t`Copy chart to clipboard`}
    </Menu.Item>
  );
};

type DownloadOptionsProps = {
  result: AnalysisRunResult;
  onDownload: () => void;
};

export const DownloadOptions = ({
  result: { question, dataset },
  onDownload,
}: DownloadOptionsProps) => {
  const [, handleDownload] = useDownloadData({
    question,
    result: dataset,
    visualizationSettings: question.settings(),
  });

  return (
    <QuestionDownloadWidget
      question={question}
      result={dataset}
      p="sm"
      onDownload={async (opts) => {
        onDownload();
        await handleDownload(opts);
      }}
    />
  );
};
