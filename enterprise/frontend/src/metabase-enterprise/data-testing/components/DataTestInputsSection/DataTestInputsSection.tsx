import { msgid, ngettext, t } from "ttag";

import { skipToken } from "metabase/api";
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
  const { data: fixtures } = useListTestFixturesQuery(
    hasFixtureInput ? undefined : skipToken,
  );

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
            description={getInputDescription(input, fixtures, fixture)}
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

function getInputDescription(
  input: DataTestInput,
  fixtures: TestFixture[] | undefined,
  fixture: TestFixture | undefined,
) {
  switch (input.format) {
    case "sql":
      return t`Rows returned by a query`;
    case "fixture":
      if (fixture != null) {
        const count = fixture.rows.length;
        const fixtureName = fixture.name;
        return ngettext(
          msgid`${count} row of test fixture ${fixtureName}`,
          `${count} rows of test fixture ${fixtureName}`,
          count,
        );
      }
      if (fixtures != null) {
        return t`Missing test fixture ${input.fixture_id}`;
      }
      return t`Rows of test fixture ${input.fixture_id}`;
    case "rows": {
      const count = input.rows.length;
      return ngettext(msgid`${count} row`, `${count} rows`, count);
    }
  }
}
