import cx from "classnames";
import { type ReactNode, useMemo } from "react";
import { t } from "ttag";

import { Flex, Loader, Text } from "metabase/ui";
import type { RawSeries } from "metabase-types/api";

import type { QuestionResultLoaderChildrenProps } from "../QuestionResultLoader";
import { PREVIEW_BOX_CLASS_NAME, getPreviewErrorMessage } from "../utils";

import S from "./CustomColumnPreview.module.css";
import { PreviewGrid } from "./PreviewGrid";
import {
  type CustomColumnPreviewSpec,
  getCustomColumnPreviewData,
} from "./custom-column-preview";

type CustomColumnPreviewProps = Pick<
  QuestionResultLoaderChildrenProps,
  "rawSeries" | "result" | "error"
> & {
  preview: CustomColumnPreviewSpec;
  labelId: string;
};

type PreviewContent =
  | { type: "loading" }
  | { type: "error"; message: string }
  | { type: "empty" }
  | { type: "table"; series: RawSeries; calculatedStart: number };

/**
 * Unlike VisualizationPreview, which shows the step's rows as a table question, this shows
 * only the primary key and the inputs of the custom columns, then the custom columns after a
 * divider, with its own loading, empty and error states.
 */
export function CustomColumnPreview({
  labelId,
  preview,
  rawSeries,
  result,
  error,
}: CustomColumnPreviewProps) {
  const content = useMemo<PreviewContent>(() => {
    const errorMessage = getPreviewErrorMessage(error, result);
    if (errorMessage !== null) {
      return { type: "error", message: errorMessage };
    }
    if (rawSeries === null || result === null) {
      return { type: "loading" };
    }
    const data = getCustomColumnPreviewData(
      preview,
      result.data.cols,
      result.data.rows,
    );
    if (data === null) {
      return { type: "error", message: t`Could not fetch preview` };
    }
    if (data.rows.length === 0) {
      return { type: "empty" };
    }
    const [{ card, data: resultData }] = rawSeries;
    const { cols, rows } = data;
    return {
      type: "table",
      series: [
        {
          card,
          data: {
            ...resultData,
            cols,
            rows,
            results_metadata: { columns: cols },
          },
        },
      ],
      calculatedStart: data.calculatedStart,
    };
  }, [preview, rawSeries, result, error]);

  return (
    <PreviewBox>
      <PreviewContentView content={content} labelId={labelId} />
    </PreviewBox>
  );
}

export function CustomColumnPreviewError() {
  return (
    <PreviewBox>
      <PreviewContentView
        content={{ type: "error", message: t`Could not fetch preview` }}
      />
    </PreviewBox>
  );
}

function PreviewBox({ children }: { children: ReactNode }) {
  return (
    <Flex
      className={cx(S.root, PREVIEW_BOX_CLASS_NAME)}
      direction="column"
      data-testid="custom-column-preview"
    >
      {children}
    </Flex>
  );
}

function PreviewContentView({
  content,
  labelId,
}: {
  content: PreviewContent;
  labelId?: string;
}) {
  switch (content.type) {
    case "loading":
      return (
        <Flex align="center" justify="center" p="xl">
          <Loader size="xl" />
        </Flex>
      );
    case "error":
      return (
        <Text c="feedback-negative" fz="sm" px="md" py="sm">
          {content.message}
        </Text>
      );
    case "empty":
      return (
        <Text c="text-secondary" fz="sm" px="md" py="sm">
          {t`No results`}
        </Text>
      );
    case "table":
      return (
        <PreviewGrid
          series={content.series}
          calculatedStart={content.calculatedStart}
          labelId={labelId}
        />
      );
  }
}
