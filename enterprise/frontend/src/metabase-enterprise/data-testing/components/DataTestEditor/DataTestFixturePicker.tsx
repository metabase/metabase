import { msgid, ngettext, t } from "ttag";

import { Select, Text } from "metabase/ui";
import { useListTestFixturesQuery } from "metabase-enterprise/api";
import type { TestFixture } from "metabase-types/api";

type DataTestFixturePickerProps = {
  label: string;
  fixtureId: string | null;
  onChange: (fixtureId: string) => void;
};

export function DataTestFixturePicker({
  label,
  fixtureId,
  onChange,
}: DataTestFixturePickerProps) {
  const { data: fixtures = [], isLoading, error } = useListTestFixturesQuery();
  const fixture = fixtures.find(({ entity_id }) => entity_id === fixtureId);
  const options = fixtures.map(({ entity_id, name }) => ({
    value: entity_id,
    label: name,
  }));
  const hasUnknownFixture = fixtureId !== null && fixture === undefined;
  const data =
    hasUnknownFixture && !isLoading
      ? [...options, { value: fixtureId, label: fixtureId }]
      : options;

  return (
    <>
      <Select
        aria-label={label}
        placeholder={
          isLoading ? t`Loading test fixtures…` : t`Pick a test fixture`
        }
        data={data}
        value={fixtureId}
        searchable
        nothingFoundMessage={t`No test fixtures found`}
        error={error != null ? t`Couldn't load the test fixtures` : undefined}
        onChange={(value) => {
          if (value !== null) {
            onChange(value);
          }
        }}
      />
      <FixtureSummary
        fixture={fixture}
        isUnknown={hasUnknownFixture && !isLoading}
      />
    </>
  );
}

type FixtureSummaryProps = {
  fixture: TestFixture | undefined;
  isUnknown: boolean;
};

function FixtureSummary({ fixture, isUnknown }: FixtureSummaryProps) {
  if (isUnknown) {
    return (
      <Text c="text-secondary" fz="sm">
        {t`This test fixture doesn't exist or you can't see it.`}
      </Text>
    );
  }
  if (fixture === undefined) {
    return null;
  }
  const rowCount = fixture.rows.length;
  const columnNames = fixture.columns.map(({ name }) => name).join(", ");
  return (
    <Text c="text-secondary" fz="sm">
      {ngettext(
        msgid`${rowCount} row with columns ${columnNames}`,
        `${rowCount} rows with columns ${columnNames}`,
        rowCount,
      )}
    </Text>
  );
}
