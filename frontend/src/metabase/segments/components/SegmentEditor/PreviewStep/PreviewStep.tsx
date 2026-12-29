import { useMemo } from "react";
import { P, match } from "ts-pattern";
import { t } from "ttag";

import { skipToken, useGetAdhocQueryQuery } from "metabase/api";
import { Link } from "metabase/common/components/Link";
import { useQuestionFromOptsBuilder } from "metabase/metadata-store";
import {
  DefaultFilterNote,
  RequiredFilterEmptyState,
  withRequiredFilterDefault,
} from "metabase/querying/required-filter";
import { Button, Flex, Loader, Stack, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";

import { ClauseStep } from "../ClauseStep";

type PreviewStepProps = {
  query: Lib.Query | undefined;
  stageIndex: number;
};

export function PreviewStep({ query, stageIndex }: PreviewStepProps) {
  return query ? (
    <PreviewQuery query={query} stageIndex={stageIndex} />
  ) : (
    <ClauseStep />
  );
}

type PreviewQueryProps = {
  query: Lib.Query;
  stageIndex: number;
};

function PreviewQuery({ query, stageIndex }: PreviewQueryProps) {
  // The required filter is added to the preview only, never to the segment's definition.
  const previewQuery = useMemo(() => withRequiredFilterDefault(query), [query]);
  const countQuery = useMemo(
    () =>
      previewQuery.type === "query"
        ? Lib.aggregateByCount(previewQuery.query, stageIndex)
        : undefined,
    [previewQuery, stageIndex],
  );
  const { data, isFetching } = useGetAdhocQueryQuery(
    countQuery ? Lib.toJsQuery(countQuery) : skipToken,
  );
  const count = data?.data?.rows?.[0]?.[0];

  const buildQuestion = useQuestionFromOptsBuilder();
  const previewUrl = Urls.newQuestion(
    buildQuestion({ dataset_query: Lib.toJsQuery(previewQuery.query) }),
  );

  return (
    <ClauseStep>
      <Stack gap="sm">
        {previewQuery.type === "needs-value" && (
          <RequiredFilterEmptyState
            query={previewQuery.query}
            violation={previewQuery.violation}
          />
        )}
        <Flex gap="lg" align="center">
          {match({ isFetching, count })
            .with({ isFetching: true }, () => <Loader />)
            .with({ isFetching: false, count: P.nonNullable }, () => (
              <Text fw="bold">{t`${count} rows`}</Text>
            ))
            .otherwise(() => null)}
          {previewQuery.type === "needs-value" ? (
            <Button variant="filled" disabled>
              {t`Preview`}
            </Button>
          ) : (
            <Button
              component={Link}
              to={previewUrl}
              target="_blank"
              variant="filled"
            >
              {t`Preview`}
            </Button>
          )}
        </Flex>
        {previewQuery.type === "query" &&
          previewQuery.defaultFilterName != null && (
            <DefaultFilterNote filterName={previewQuery.defaultFilterName} />
          )}
      </Stack>
    </ClauseStep>
  );
}
