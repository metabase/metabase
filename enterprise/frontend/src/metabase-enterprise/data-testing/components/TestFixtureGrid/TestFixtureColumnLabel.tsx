import { Stack, Text } from "metabase/ui";
import type { DataTestColumn } from "metabase-types/api";

type TestFixtureColumnLabelProps = {
  column: DataTestColumn;
};

export function TestFixtureColumnLabel({
  column,
}: TestFixtureColumnLabelProps) {
  return (
    <Stack gap={0} miw={0}>
      <Text fw="bold" truncate>
        {column.name}
      </Text>
      <Text ff="monospace" fz="sm" c="text-secondary" truncate>
        {column.cast_type}
      </Text>
    </Stack>
  );
}
