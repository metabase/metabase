import { msgid, ngettext, t } from "ttag";

import { skipToken } from "metabase/api";
import {
  type NumberFormatter,
  useNumberFormatter,
} from "metabase/common/hooks/use-number-formatter";
import { formatRowCount } from "metabase/common/utils/format-row-count";
import { useListTestFixturesQuery } from "metabase-enterprise/api";
import type {
  DataTestInput,
  DataTestInputData,
  TestFixture,
} from "metabase-types/api";

import { getTableName } from "../../utils";
import { DataTestDataCard } from "../DataTestDataCard";
import { DataTestSection } from "../DataTestSection";

type DataTestInputsSectionProps = {
  description: string;
  inputs: DataTestInput[];
};

export function DataTestInputsSection({
  description,
  inputs,
}: DataTestInputsSectionProps) {
  const hasFixtureInput = inputs.some((input) => input.format === "fixture");
  const { data: fixtures, isLoading } = useListTestFixturesQuery(
    hasFixtureInput ? undefined : skipToken,
  );
  const formatNumber = useNumberFormatter();

  return (
    <DataTestSection label={t`Inputs`} description={description}>
      {inputs.map((input) => {
        const name = getTableName(input.table);
        const fixture =
          input.format === "fixture"
            ? fixtures?.find(({ entity_id }) => entity_id === input.fixture_id)
            : undefined;
        return (
          <DataTestDataCard
            key={name}
            name={name}
            icon="table2"
            description={getInputDescription({
              input,
              fixtures,
              fixture,
              isLoading,
              formatNumber,
            })}
            data={fixture != null ? getFixtureData(fixture) : input}
          />
        );
      })}
    </DataTestSection>
  );
}

function getFixtureData({ columns, rows }: TestFixture): DataTestInputData {
  return { format: "rows", columns, rows };
}

type InputDescriptionOpts = {
  input: DataTestInput;
  fixtures: TestFixture[] | undefined;
  fixture: TestFixture | undefined;
  isLoading: boolean;
  formatNumber: NumberFormatter;
};

function getInputDescription({
  input,
  fixtures,
  fixture,
  isLoading,
  formatNumber,
}: InputDescriptionOpts) {
  switch (input.format) {
    case "sql":
      return t`Rows returned by a query`;
    case "fixture":
      if (fixture != null) {
        const count = fixture.rows.length;
        const formattedCount = formatNumber(count);
        const fixtureName = fixture.name;
        return ngettext(
          msgid`${formattedCount} row of test fixture ${fixtureName}`,
          `${formattedCount} rows of test fixture ${fixtureName}`,
          count,
        );
      }
      if (isLoading) {
        return t`Loading test fixture…`;
      }
      if (fixtures != null) {
        return t`Missing test fixture ${input.fixture_id}`;
      }
      return t`Couldn't load test fixture ${input.fixture_id}`;
    case "rows":
      return formatRowCount(input.rows.length, formatNumber);
  }
}
