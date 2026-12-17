import { c, t } from "ttag";

import { skipToken } from "metabase/api";
import { Link } from "metabase/common/components/Link";
import {
  type NumberFormatter,
  useNumberFormatter,
} from "metabase/common/hooks/use-number-formatter";
import { formatRowCount } from "metabase/common/utils/format-row-count";
import * as Urls from "metabase/urls";
import { useListTestFixturesQuery } from "metabase-enterprise/api";
import type {
  DataTestInput,
  DataTestInputData,
  TestFixture,
} from "metabase-types/api";

export function useTestInputs(inputs: DataTestInput[]) {
  const hasFixtureInput = inputs.some((input) => input.format === "fixture");
  const {
    data: fixtures,
    isLoading,
    error,
  } = useListTestFixturesQuery(hasFixtureInput ? undefined : skipToken);
  const formatNumber = useNumberFormatter();

  return inputs.map((input) => {
    const fixture =
      input.format === "fixture"
        ? fixtures?.find(({ entity_id }) => entity_id === input.fixture_id)
        : undefined;
    return {
      ...(fixture ? getFixtureData(fixture) : input),
      table: input.table,
      caption: getInputDescription({
        input,
        fixture,
        isLoading,
        hasLoadError: error !== undefined,
        formatNumber,
      }),
    };
  });
}

function getFixtureData({ columns, rows }: TestFixture): DataTestInputData {
  return { format: "rows", columns, rows };
}

type InputDescriptionOpts = {
  input: DataTestInput;
  fixture: TestFixture | undefined;
  isLoading: boolean;
  hasLoadError: boolean;
  formatNumber: NumberFormatter;
};

function getInputDescription({
  input,
  fixture,
  isLoading,
  hasLoadError,
  formatNumber,
}: InputDescriptionOpts) {
  switch (input.format) {
    case "sql":
      return t`Rows returned by a query`;
    case "fixture":
      if (fixture !== undefined) {
        const rowCount = formatRowCount(fixture.rows.length, formatNumber);
        const fixtureLink = (
          <Link
            key="fixture"
            to={Urls.dataStudioTestFixture(fixture.id)}
            variant="brand"
          >
            {fixture.name}
          </Link>
        );
        return c(
          "{0} is a number of rows, such as '3 rows'. {1} is the name of a test fixture.",
        ).jt`${rowCount} of test fixture ${fixtureLink}`;
      }
      if (isLoading) {
        return t`Loading test fixture…`;
      }
      if (hasLoadError) {
        return t`Couldn't load test fixture ${input.fixture_id}`;
      }
      return t`Missing test fixture ${input.fixture_id}`;
    case "rows":
      return formatRowCount(input.rows.length, formatNumber);
  }
}
